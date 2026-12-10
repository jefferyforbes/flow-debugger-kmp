package com.jefferyforbes.flowdebugger.server

import com.jefferyforbes.flowdebugger.controller.FlowDebuggerController
import com.jefferyforbes.flowdebugger.dispatch.PlatformDispatcher
import com.jefferyforbes.flowdebugger.inspector.PlatformSettlementMonitor
import com.jefferyforbes.flowdebugger.inspector.ScreenCaptureOptions
import com.jefferyforbes.flowdebugger.inspector.SemanticOracleDetector
import com.jefferyforbes.flowdebugger.inspector.SemanticScreenSnapshotBuilder
import com.jefferyforbes.flowdebugger.model.ActAndSettleResult
import com.jefferyforbes.flowdebugger.model.FlowStep
import com.jefferyforbes.flowdebugger.model.LayoutAuditReport
import com.jefferyforbes.flowdebugger.model.PlatformAuditOutcome
import com.jefferyforbes.flowdebugger.model.PlatformDispatchOutcome
import com.jefferyforbes.flowdebugger.model.SemanticScreenSnapshot
import com.jefferyforbes.flowdebugger.telemetry.TelemetryEvent
import com.jefferyforbes.flowdebugger.telemetry.TelemetryEventKind
import com.jefferyforbes.flowdebugger.telemetry.TelemetryRingBuffer
import kotlin.time.TimeSource
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Handles `/v1/audit`, `/v1/screen`, `/v1/act`, and `/v1/act/batch` routes for [DevServerRouter].
 */
internal object DevServerActHandler {

    private data class ParsedActPayload(
        val step: FlowStep,
        val timeoutMs: Long,
        val minQuietFrames: Int,
        val minTouch: Int,
        val diffOnly: Boolean,
        val includeScreenshot: Boolean,
        val captureOptions: ScreenCaptureOptions,
        val includeEvents: Boolean = false
    )

    private sealed interface ActParseOutcome {
        data class Valid(val payload: ParsedActPayload) : ActParseOutcome
        data class MissingElement(val reason: String) : ActParseOutcome
        data object Invalid : ActParseOutcome
    }

    private data class ParsedBatchPayload(
        val stepObjects: List<JsonObject>,
        val stopOnFailure: Boolean,
        val settleBetweenSteps: Boolean,
        val timeoutMs: Long,
        val minQuietFrames: Int,
        val minTouch: Int,
        val diffOnly: Boolean,
        val includeScreenshot: Boolean,
        val captureOptions: ScreenCaptureOptions,
        val includeEvents: Boolean = false
    )

    private data class BatchStepOutcome(
        val stepName: String,
        val dispatched: Boolean,
        val settled: Boolean,
        val entry: JsonObject
    )

    private data class BatchRunSummary(
        val lastStepName: String,
        val allDispatched: Boolean,
        val lastSettled: Boolean,
        val stepResults: List<JsonObject>,
        val invalidIndex: Int? = null
    )

    private data class BatchResponseContext(
        val summary: BatchRunSummary,
        val preSnapshot: SemanticScreenSnapshot,
        val parsed: ParsedBatchPayload,
        val screenshot: Pair<String, String>?,
        val settleDurationMs: Long,
        val events: List<TelemetryEvent>
    )

    private data class ActResponseMeta(
        val diffOnly: Boolean = false,
        val screenshot: Pair<String, String>? = null,
        val settleDurationMs: Long? = null,
        val events: List<TelemetryEvent> = emptyList(),
        val step: FlowStep? = null,
        val oracleEvents: List<TelemetryEvent> = events
    )

    fun handleAudit(query: Map<String, String>): HttpFrameCodec.HttpResponse {
        val minTouch = resolveMinTouch(query)
        return when (val outcome = PlatformDispatcher.auditLayoutOutcome(minTouch)) {
            is PlatformAuditOutcome.Supported -> {
                FlowDebuggerController.updateLastAuditReport(outcome.report)
                DevServerRouter.okJson(DevServerRouter.json.encodeToString(LayoutAuditReport.serializer(), outcome.report))
            }
            is PlatformAuditOutcome.Unsupported -> DevServerRouter.errorResponse(501, "Not Implemented", outcome.reason)
            is PlatformAuditOutcome.Error -> DevServerRouter.errorResponse(500, "Internal Server Error", outcome.reason)
        }
    }

    fun handleScreenSync(query: Map<String, String>): HttpFrameCodec.HttpResponse =
        buildScreenResponse(query, screenshot = DevServerCaptureHandler.captureInlineScreenshotIfRequested(query, bodyObj = null))

    suspend fun handleScreen(
        query: Map<String, String>,
        awaitOverlayRedraw: Boolean
    ): HttpFrameCodec.HttpResponse {
        val includeScreenshot = query["include_screenshot"]?.toBooleanStrictOrNull() == true
        val screenshot = if (includeScreenshot) {
            DevServerCaptureHandler.captureInlineScreenshot(
                DevServerCaptureHandler.parseCaptureOptions(query),
                awaitOverlayRedraw
            )
        } else {
            null
        }
        return buildScreenResponse(query, screenshot)
    }

    fun handleActSync(request: HttpFrameCodec.HttpRequest): HttpFrameCodec.HttpResponse =
        when (val outcome = parseActPayload(request)) {
            is ActParseOutcome.Valid -> executeAct(outcome.payload, settled = true)
            is ActParseOutcome.MissingElement -> DevServerRouter.errorResponse(422, "Unprocessable Entity", outcome.reason)
            ActParseOutcome.Invalid -> DevServerRouter.errorResponse(400, "Bad Request", "Invalid FlowStep or act payload")
        }

    suspend fun handleAct(
        request: HttpFrameCodec.HttpRequest,
        awaitSettlement: Boolean
    ): HttpFrameCodec.HttpResponse {
        val parsed = when (val outcome = parseActPayload(request)) {
            is ActParseOutcome.Valid -> outcome.payload
            is ActParseOutcome.MissingElement -> return DevServerRouter.errorResponse(422, "Unprocessable Entity", outcome.reason)
            ActParseOutcome.Invalid -> return DevServerRouter.errorResponse(400, "Bad Request", "Invalid FlowStep or act payload")
        }
        val preSnapshot = captureSnapshotOrEmpty(parsed.minTouch)
        val beforeSeq = TelemetryRingBuffer.latestSeq()
        val actMark = TimeSource.Monotonic.markNow()
        return when (val outcome = PlatformDispatcher.dispatchStepOutcome(parsed.step)) {
            PlatformDispatchOutcome.Dispatched ->
                completeDispatchedAct(parsed, awaitSettlement, preSnapshot, beforeSeq, actMark)
            is PlatformDispatchOutcome.Unsupported -> DevServerRouter.errorResponse(501, "Not Implemented", outcome.reason)
            is PlatformDispatchOutcome.Failed -> DevServerRouter.errorResponse(422, "Unprocessable Entity", outcome.reason)
        }
    }

    fun handleActBatchSync(request: HttpFrameCodec.HttpRequest): HttpFrameCodec.HttpResponse {
        val parsed = parseBatchPayload(request)
            ?: return DevServerRouter.errorResponse(400, "Bad Request", "Invalid batch payload (expected 1..20 steps)")
        val preSnapshot = captureSnapshotOrEmpty(parsed.minTouch)
        val beforeSeq = TelemetryRingBuffer.latestSeq()
        val batchMark = TimeSource.Monotonic.markNow()
        val summary = runBatchStepsSync(parsed)
        summary.invalidIndex?.let {
            return DevServerRouter.errorResponse(400, "Bad Request", "Invalid step object at index $it")
        }
        val screenshot = if (parsed.includeScreenshot) {
            DevServerCaptureHandler.captureInlineScreenshotSync(parsed.captureOptions)
        } else {
            null
        }
        val events = if (parsed.includeEvents) TelemetryRingBuffer.query(sinceSeq = beforeSeq) else emptyList()
        return buildBatchActResponse(
            BatchResponseContext(summary, preSnapshot, parsed, screenshot, batchMark.elapsedNow().inWholeMilliseconds, events)
        )
    }

    suspend fun handleActBatch(
        request: HttpFrameCodec.HttpRequest,
        awaitSettlement: Boolean
    ): HttpFrameCodec.HttpResponse {
        val parsed = parseBatchPayload(request)
            ?: return DevServerRouter.errorResponse(400, "Bad Request", "Invalid batch payload (expected 1..20 steps)")
        val preSnapshot = captureSnapshotOrEmpty(parsed.minTouch)
        val beforeSeq = TelemetryRingBuffer.latestSeq()
        val batchMark = TimeSource.Monotonic.markNow()
        val summary = runBatchStepsSuspend(parsed, awaitSettlement)
        summary.invalidIndex?.let {
            return DevServerRouter.errorResponse(400, "Bad Request", "Invalid step object at index $it")
        }
        val screenshot = if (parsed.includeScreenshot) {
            DevServerCaptureHandler.captureInlineScreenshot(parsed.captureOptions, awaitOverlayRedraw = true)
        } else {
            null
        }
        val events = if (parsed.includeEvents) TelemetryRingBuffer.query(sinceSeq = beforeSeq) else emptyList()
        return buildBatchActResponse(
            BatchResponseContext(summary, preSnapshot, parsed, screenshot, batchMark.elapsedNow().inWholeMilliseconds, events)
        )
    }

    private fun buildScreenResponse(
        query: Map<String, String>,
        screenshot: Pair<String, String>?
    ): HttpFrameCodec.HttpResponse {
        val minTouch = resolveMinTouch(query)
        val interactiveOnly = query["interactive_only"]?.toBooleanStrictOrNull() ?: false
        return when (val outcome = PlatformDispatcher.auditLayoutOutcome(minTouch)) {
            is PlatformAuditOutcome.Supported -> {
                FlowDebuggerController.updateLastAuditReport(outcome.report)
                val fullSnapshot = SemanticScreenSnapshotBuilder.fromReport(outcome.report, interactiveOnly = false)
                FlowDebuggerController.cacheScreenSnapshot(
                    minTouch,
                    FlowDebuggerController.activeScreenName.value,
                    fullSnapshot,
                    PlatformSettlementMonitor.captureLayoutSignature()
                )
                val baseSnapshot = if (interactiveOnly) {
                    SemanticScreenSnapshotBuilder.fromReport(outcome.report, interactiveOnly = true)
                } else {
                    fullSnapshot
                }
                val responseSnapshot = if (screenshot != null) {
                    baseSnapshot.copy(screenshotBase64 = screenshot.first, screenshotMimeType = screenshot.second)
                } else {
                    baseSnapshot
                }
                DevServerRouter.okJson(DevServerRouter.json.encodeToString(SemanticScreenSnapshot.serializer(), responseSnapshot))
            }
            is PlatformAuditOutcome.Unsupported -> DevServerRouter.errorResponse(501, "Not Implemented", outcome.reason)
            is PlatformAuditOutcome.Error -> DevServerRouter.errorResponse(500, "Internal Server Error", outcome.reason)
        }
    }

    private fun parseActPayload(request: HttpFrameCodec.HttpRequest): ActParseOutcome {
        val bodyObj = DevServerRouter.parseBodyObject(request.body) ?: return ActParseOutcome.Invalid
        val minTouch = resolveIntOption(bodyObj, request.query, "min_touch", FlowDebuggerController.minTouchTargetDp.value)
            .coerceAtLeast(1)
        val step = when (val resolution = DevServerWaitAndSelectorHelper.resolveStepFromObject(bodyObj, minTouch, DevServerRouter.json)) {
            is DevServerWaitAndSelectorHelper.StepResolution.Resolved -> resolution.step
            is DevServerWaitAndSelectorHelper.StepResolution.MissingElement ->
                return ActParseOutcome.MissingElement(resolution.reason)
            DevServerWaitAndSelectorHelper.StepResolution.InvalidPayload -> return ActParseOutcome.Invalid
        }
        return ActParseOutcome.Valid(buildParsedActPayload(step, bodyObj, request.query, minTouch))
    }

    private fun buildParsedActPayload(
        step: FlowStep,
        bodyObj: JsonObject,
        query: Map<String, String>,
        minTouch: Int
    ): ParsedActPayload {
        val timeoutMs = resolveLongOption(bodyObj, query, "timeout_ms", 1_500L).coerceIn(50L, 3_500L)
        val minQuiet = resolveIntOption(bodyObj, query, "min_quiet_frames", 2).coerceIn(1, 5)
        val diffOnly = resolveBoolOption(bodyObj, query, "diff_only", false)
        val includeScreenshot = resolveBoolOption(bodyObj, query, "include_screenshot", false)
        val includeEvents = resolveBoolOption(bodyObj, query, "include_events", false)
        val captureOptions = DevServerWaitAndSelectorHelper.parseCaptureOptionsFromObj(bodyObj, query)
        return ParsedActPayload(step, timeoutMs, minQuiet, minTouch, diffOnly, includeScreenshot, captureOptions, includeEvents)
    }

    private suspend fun completeDispatchedAct(
        parsed: ParsedActPayload,
        awaitSettlement: Boolean,
        preSnapshot: SemanticScreenSnapshot,
        beforeSeq: Long,
        actMark: TimeSource.Monotonic.ValueTimeMark
    ): HttpFrameCodec.HttpResponse {
        FlowDebuggerController.invalidateScreenSnapshotCache()
        val settled = if (awaitSettlement) {
            PlatformSettlementMonitor.awaitSettled(parsed.timeoutMs, parsed.minQuietFrames)
        } else {
            true
        }
        val settleDurationMs = actMark.elapsedNow().inWholeMilliseconds
        TelemetryRingBuffer.record(
            kind = TelemetryEventKind.FrameMetrics,
            name = "act:${parsed.step.name}",
            durationMs = settleDurationMs,
            attributes = mapOf("settled" to settled.toString())
        )
        val postOutcome = PlatformDispatcher.auditLayoutOutcome(parsed.minTouch)
        val screenshot = captureOptionalActScreenshot(parsed)
        val actEvents = TelemetryRingBuffer.query(sinceSeq = beforeSeq)
        val meta = ActResponseMeta(
            diffOnly = parsed.diffOnly,
            screenshot = screenshot,
            settleDurationMs = settleDurationMs,
            events = if (parsed.includeEvents) actEvents else emptyList(),
            step = parsed.step,
            oracleEvents = actEvents
        )
        return buildActResponse(parsed.step.name, settled, preSnapshot, postOutcome, meta)
    }

    private suspend fun captureOptionalActScreenshot(parsed: ParsedActPayload): Pair<String, String>? =
        if (parsed.includeScreenshot) {
            DevServerCaptureHandler.captureInlineScreenshot(parsed.captureOptions, awaitOverlayRedraw = true)
        } else {
            null
        }

    private fun executeAct(parsed: ParsedActPayload, settled: Boolean): HttpFrameCodec.HttpResponse {
        val preSnapshot = captureSnapshotOrEmpty(parsed.minTouch)
        val beforeSeq = TelemetryRingBuffer.latestSeq()
        val actMark = TimeSource.Monotonic.markNow()
        return when (val outcome = PlatformDispatcher.dispatchStepOutcome(parsed.step)) {
            PlatformDispatchOutcome.Dispatched -> {
                FlowDebuggerController.invalidateScreenSnapshotCache()
                val settleDurationMs = actMark.elapsedNow().inWholeMilliseconds
                val postOutcome = PlatformDispatcher.auditLayoutOutcome(parsed.minTouch)
                val screenshot = if (parsed.includeScreenshot) {
                    DevServerCaptureHandler.captureInlineScreenshotSync(parsed.captureOptions)
                } else {
                    null
                }
                val actEvents = TelemetryRingBuffer.query(sinceSeq = beforeSeq)
                val meta = ActResponseMeta(
                    diffOnly = parsed.diffOnly,
                    screenshot = screenshot,
                    settleDurationMs = settleDurationMs,
                    events = if (parsed.includeEvents) actEvents else emptyList(),
                    step = parsed.step,
                    oracleEvents = actEvents
                )
                buildActResponse(parsed.step.name, settled, preSnapshot, postOutcome, meta)
            }
            is PlatformDispatchOutcome.Unsupported -> DevServerRouter.errorResponse(501, "Not Implemented", outcome.reason)
            is PlatformDispatchOutcome.Failed -> DevServerRouter.errorResponse(422, "Unprocessable Entity", outcome.reason)
        }
    }

    private fun parseBatchPayload(request: HttpFrameCodec.HttpRequest): ParsedBatchPayload? {
        val bodyObj = DevServerRouter.parseBodyObject(request.body) ?: return null
        val stepsElement = bodyObj["steps"] as? JsonArray ?: return null
        if (stepsElement.isEmpty() || stepsElement.size > 20) return null
        val stepObjects = stepsElement.mapNotNull { it as? JsonObject }
        if (stepObjects.size != stepsElement.size) return null
        return ParsedBatchPayload(
            stepObjects = stepObjects,
            stopOnFailure = DevServerRouter.bodyBool(bodyObj, "stop_on_failure") ?: true,
            settleBetweenSteps = DevServerRouter.bodyBool(bodyObj, "settle_between_steps") ?: true,
            timeoutMs = resolveIntOption(bodyObj, request.query, "timeout_ms", 1_500).toLong().coerceIn(50L, 3_500L),
            minQuietFrames = resolveIntOption(bodyObj, request.query, "min_quiet_frames", 2).coerceIn(1, 5),
            minTouch = resolveIntOption(bodyObj, request.query, "min_touch", FlowDebuggerController.minTouchTargetDp.value).coerceAtLeast(1),
            diffOnly = resolveBoolOption(bodyObj, request.query, "diff_only", false),
            includeScreenshot = resolveBoolOption(bodyObj, request.query, "include_screenshot", false),
            captureOptions = DevServerWaitAndSelectorHelper.parseCaptureOptionsFromObj(bodyObj, request.query),
            includeEvents = resolveBoolOption(bodyObj, request.query, "include_events", false)
        )
    }

    private fun runBatchStepsSync(parsed: ParsedBatchPayload): BatchRunSummary {
        val stepResults = mutableListOf<JsonObject>()
        var allDispatched = true
        var lastStepName = "batch"
        for ((index, stepObj) in parsed.stepObjects.withIndex()) {
            val stepOutcome = executeSingleBatchStepSync(index, stepObj, parsed.minTouch)
                ?: return BatchRunSummary(lastStepName, false, true, stepResults, invalidIndex = index)
            lastStepName = stepOutcome.stepName
            stepResults += stepOutcome.entry
            if (!stepOutcome.dispatched) {
                allDispatched = false
                if (parsed.stopOnFailure) break
            }
        }
        return BatchRunSummary(lastStepName, allDispatched, true, stepResults)
    }

    private suspend fun runBatchStepsSuspend(
        parsed: ParsedBatchPayload,
        awaitSettlement: Boolean
    ): BatchRunSummary {
        val stepResults = mutableListOf<JsonObject>()
        var allDispatched = true
        var lastSettled = true
        var lastStepName = "batch"
        for ((index, stepObj) in parsed.stepObjects.withIndex()) {
            val stepOutcome = executeSingleBatchStepSuspend(index, stepObj, parsed, awaitSettlement)
                ?: return BatchRunSummary(lastStepName, false, lastSettled, stepResults, invalidIndex = index)
            lastStepName = stepOutcome.stepName
            lastSettled = stepOutcome.settled
            stepResults += stepOutcome.entry
            if (!stepOutcome.dispatched) {
                allDispatched = false
                if (parsed.stopOnFailure) break
            }
        }
        return BatchRunSummary(lastStepName, allDispatched, lastSettled, stepResults)
    }

    private fun executeSingleBatchStepSync(
        index: Int,
        stepObj: JsonObject,
        minTouch: Int
    ): BatchStepOutcome? {
        val step = when (val res = DevServerWaitAndSelectorHelper.resolveStepFromObject(stepObj, minTouch, DevServerRouter.json)) {
            is DevServerWaitAndSelectorHelper.StepResolution.Resolved -> res.step
            is DevServerWaitAndSelectorHelper.StepResolution.MissingElement ->
                return BatchStepOutcome("step_$index", false, true, batchErrorEntry(index, "step_$index", res.reason))
            DevServerWaitAndSelectorHelper.StepResolution.InvalidPayload -> return null
        }
        return when (val outcome = PlatformDispatcher.dispatchStepOutcome(step)) {
            PlatformDispatchOutcome.Dispatched -> {
                FlowDebuggerController.invalidateScreenSnapshotCache()
                BatchStepOutcome(step.name, true, true, batchSuccessEntry(index, step.name, settled = true))
            }
            is PlatformDispatchOutcome.Unsupported ->
                BatchStepOutcome(step.name, false, false, batchErrorEntry(index, step.name, outcome.reason))
            is PlatformDispatchOutcome.Failed ->
                BatchStepOutcome(step.name, false, false, batchErrorEntry(index, step.name, outcome.reason))
        }
    }

    private suspend fun executeSingleBatchStepSuspend(
        index: Int,
        stepObj: JsonObject,
        parsed: ParsedBatchPayload,
        awaitSettlement: Boolean
    ): BatchStepOutcome? {
        val step = when (val res = DevServerWaitAndSelectorHelper.resolveStepFromObject(stepObj, parsed.minTouch, DevServerRouter.json)) {
            is DevServerWaitAndSelectorHelper.StepResolution.Resolved -> res.step
            is DevServerWaitAndSelectorHelper.StepResolution.MissingElement ->
                return BatchStepOutcome("step_$index", false, false, batchErrorEntry(index, "step_$index", res.reason))
            DevServerWaitAndSelectorHelper.StepResolution.InvalidPayload -> return null
        }
        return when (val outcome = PlatformDispatcher.dispatchStepOutcome(step)) {
            PlatformDispatchOutcome.Dispatched -> {
                FlowDebuggerController.invalidateScreenSnapshotCache()
                val shouldSettle = awaitSettlement && (parsed.settleBetweenSteps || index == parsed.stepObjects.lastIndex)
                val settled = if (shouldSettle) PlatformSettlementMonitor.awaitSettled(parsed.timeoutMs, parsed.minQuietFrames) else true
                BatchStepOutcome(step.name, true, settled, batchSuccessEntry(index, step.name, settled))
            }
            is PlatformDispatchOutcome.Unsupported ->
                BatchStepOutcome(step.name, false, false, batchErrorEntry(index, step.name, outcome.reason))
            is PlatformDispatchOutcome.Failed ->
                BatchStepOutcome(step.name, false, false, batchErrorEntry(index, step.name, outcome.reason))
        }
    }

    private fun batchSuccessEntry(index: Int, name: String, settled: Boolean): JsonObject = buildJsonObject {
        put("index", index)
        put("name", name)
        put("dispatched", true)
        put("settled", settled)
    }

    private fun batchErrorEntry(index: Int, name: String, error: String): JsonObject = buildJsonObject {
        put("index", index)
        put("name", name)
        put("dispatched", false)
        put("error", error)
    }

    private fun buildBatchActResponse(ctx: BatchResponseContext): HttpFrameCodec.HttpResponse =
        when (val postOutcome = PlatformDispatcher.auditLayoutOutcome(ctx.parsed.minTouch)) {
            is PlatformAuditOutcome.Supported -> {
                FlowDebuggerController.updateLastAuditReport(postOutcome.report)
                val afterSnapshot = SemanticScreenSnapshotBuilder.fromReport(postOutcome.report)
                FlowDebuggerController.cacheScreenSnapshot(
                    afterSnapshot.targetThresholdDp,
                    FlowDebuggerController.activeScreenName.value,
                    afterSnapshot,
                    PlatformSettlementMonitor.captureLayoutSignature()
                )
                val actResult = SemanticScreenSnapshotBuilder.buildActResult(
                    stepName = ctx.summary.lastStepName,
                    dispatched = ctx.summary.allDispatched,
                    settled = ctx.summary.lastSettled,
                    before = ctx.preSnapshot,
                    after = afterSnapshot,
                    options = SemanticScreenSnapshotBuilder.ActResultOptions(
                        diffOnly = ctx.parsed.diffOnly,
                        screenshotBase64 = ctx.screenshot?.first,
                        screenshotMimeType = ctx.screenshot?.second
                    )
                ).copy(settleDurationMs = ctx.settleDurationMs, events = ctx.events)
                val actObj = DevServerRouter.json.encodeToJsonElement(ActAndSettleResult.serializer(), actResult)
                DevServerRouter.okJson(
                    buildJsonObject {
                        put("stepsExecuted", ctx.summary.stepResults.size)
                        put("allDispatched", ctx.summary.allDispatched)
                        put("settled", ctx.summary.lastSettled)
                        put("stepResults", buildJsonArray { ctx.summary.stepResults.forEach { add(it) } })
                        put("result", actObj)
                    }.toString()
                )
            }
            is PlatformAuditOutcome.Unsupported -> DevServerRouter.errorResponse(501, "Not Implemented", postOutcome.reason)
            is PlatformAuditOutcome.Error -> DevServerRouter.errorResponse(500, "Internal Server Error", postOutcome.reason)
        }

    private fun buildActResponse(
        stepName: String,
        settled: Boolean,
        preSnapshot: SemanticScreenSnapshot,
        postOutcome: PlatformAuditOutcome,
        meta: ActResponseMeta = ActResponseMeta()
    ): HttpFrameCodec.HttpResponse = when (postOutcome) {
        is PlatformAuditOutcome.Supported -> {
            FlowDebuggerController.updateLastAuditReport(postOutcome.report)
            val afterSnapshot = SemanticScreenSnapshotBuilder.fromReport(postOutcome.report)
            FlowDebuggerController.cacheScreenSnapshot(
                afterSnapshot.targetThresholdDp,
                FlowDebuggerController.activeScreenName.value,
                afterSnapshot,
                PlatformSettlementMonitor.captureLayoutSignature()
            )
            val oracleDefects = collectPostActOracleDefects(meta.step, settled, preSnapshot, afterSnapshot, meta.oracleEvents)
            val enrichedAfter = if (oracleDefects.isNotEmpty()) {
                afterSnapshot.copy(
                    defects = afterSnapshot.defects + oracleDefects,
                    layoutIssuesCount = afterSnapshot.layoutIssuesCount + oracleDefects.size
                )
            } else {
                afterSnapshot
            }
            val result = SemanticScreenSnapshotBuilder.buildActResult(
                stepName = stepName,
                dispatched = true,
                settled = settled,
                before = preSnapshot,
                after = enrichedAfter,
                options = SemanticScreenSnapshotBuilder.ActResultOptions(
                    diffOnly = meta.diffOnly,
                    screenshotBase64 = meta.screenshot?.first,
                    screenshotMimeType = meta.screenshot?.second
                )
            ).copy(settleDurationMs = meta.settleDurationMs, events = meta.events)
            DevServerRouter.okJson(DevServerRouter.json.encodeToString(ActAndSettleResult.serializer(), result))
        }
        is PlatformAuditOutcome.Unsupported -> DevServerRouter.errorResponse(501, "Not Implemented", postOutcome.reason)
        is PlatformAuditOutcome.Error -> DevServerRouter.errorResponse(500, "Internal Server Error", postOutcome.reason)
    }

    private fun collectPostActOracleDefects(
        step: FlowStep?,
        settled: Boolean,
        before: SemanticScreenSnapshot,
        after: SemanticScreenSnapshot,
        events: List<TelemetryEvent>
    ): List<SemanticScreenSnapshot.DefectSummary> {
        val out = mutableListOf<SemanticScreenSnapshot.DefectSummary>()
        if (step != null) {
            val targetLabel = step.selector?.testTag ?: step.selector?.resourceId ?: step.target.ifBlank { step.name }
            SemanticOracleDetector.detectDeadTap(
                stepType = step.type,
                targetId = targetLabel,
                beforeFingerprint = before.screenFingerprint,
                afterFingerprint = after.screenFingerprint,
                events = events
            )?.let(out::add)
        }
        SemanticOracleDetector.detectStuckLoading(settled, after)?.let(out::add)
        return out
    }

    private fun captureSnapshotOrEmpty(minTouch: Int): SemanticScreenSnapshot {
        val signature = PlatformSettlementMonitor.captureLayoutSignature()
        val screenName = FlowDebuggerController.activeScreenName.value
        FlowDebuggerController.getCachedScreenSnapshot(minTouch, screenName, signature)?.let {
            return it
        }
        return when (val outcome = PlatformDispatcher.auditLayoutOutcome(minTouch)) {
            is PlatformAuditOutcome.Supported -> SemanticScreenSnapshotBuilder.fromReport(outcome.report).also {
                FlowDebuggerController.cacheScreenSnapshot(minTouch, screenName, it, signature)
            }
            else -> SemanticScreenSnapshot(
                screenFingerprint = "0000000000000000",
                activityName = FlowDebuggerController.activeScreenName.value,
                density = 1f,
                screenWidthDp = 0,
                screenHeightDp = 0,
                targetThresholdDp = minTouch,
                touchTargetViolationsCount = 0,
                layoutIssuesCount = 0,
                totalInteractiveElements = 0
            )
        }
    }

    private fun resolveMinTouch(query: Map<String, String>): Int {
        val requested = query["min_touch"]?.toIntOrNull()?.takeIf { it > 0 }
        return requested ?: FlowDebuggerController.minTouchTargetDp.value
    }

    private fun resolveLongOption(bodyObj: JsonObject, query: Map<String, String>, key: String, default: Long): Long =
        DevServerRouter.bodyInt(bodyObj, key)?.toLong() ?: query[key]?.toLongOrNull() ?: default

    private fun resolveIntOption(obj: JsonObject, query: Map<String, String>, key: String, default: Int): Int =
        DevServerRouter.bodyInt(obj, key) ?: query[key]?.toIntOrNull() ?: default

    private fun resolveBoolOption(obj: JsonObject, query: Map<String, String>, key: String, default: Boolean): Boolean =
        DevServerRouter.bodyBool(obj, key) ?: query[key]?.toBooleanStrictOrNull() ?: default
}
