package com.jefferyforbes.flowdebugger.cli.crawl

import com.jefferyforbes.flowdebugger.cli.CliRuntime
import com.jefferyforbes.flowdebugger.cli.SafeJson
import com.jefferyforbes.flowdebugger.cli.adb.AdbRunner
import com.jefferyforbes.flowdebugger.cli.capture.CaptureAnnotationRenderer
import com.jefferyforbes.flowdebugger.cli.capture.CaptureAnnotationResolver
import com.jefferyforbes.flowdebugger.cli.capture.CaptureAnnotationSpec
import com.jefferyforbes.flowdebugger.cli.capture.CaptureBanner
import com.jefferyforbes.flowdebugger.cli.capture.CaptureCallout
import com.jefferyforbes.flowdebugger.cli.capture.CaptureHighlight
import com.jefferyforbes.flowdebugger.cli.codegen.JourneyTestExporter
import com.jefferyforbes.flowdebugger.cli.platform.CompareFiles
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlin.math.roundToInt

/**
 * Writes self-contained reproducer bundles (`flow.json`, `semantics.json`, annotated `capture.png`,
 * `logs.txt`, and `bundle.json`) for crawl crashes, ANRs, and `--assert-touch` violations.
 */
internal object ReproducerBundleWriter {

    private const val MAX_VIOLATION_HIGHLIGHTS = 5
    private val SAFE_SHELL_ARG_REGEX = Regex("^[A-Za-z0-9_./:@%+=,-]+$")
    private val prettyJson = Json { prettyPrint = true; encodeDefaults = true }

    internal data class EmitRequest(
        val bundleRootDir: String,
        val bundleId: String,
        val reason: ReproducerReason,
        val targetPackage: String,
        val graph: CrawlStateGraph,
        val failingStateHash: String,
        val rootStateHash: String? = null,
        val triggeringTransition: CrawlTransition? = null,
        val failingElementId: String? = null,
        val rawAuditJson: String? = null,
        val fallbackScreenshotPng: ByteArray? = null,
        val logsExcerpt: String = "",
        val errorSummary: String? = null,
        val adb: AdbRunner? = null,
        val driverMode: String = "adb"
    )

    private data class BundlePaths(
        val bundleDir: String,
        val flowPath: String,
        val semanticsPath: String,
        val logsPath: String,
        val capturePath: String,
        val manifestPath: String,
        val testPath: String
    )

    private data class EmittedCapture(
        val hasCapture: Boolean,
        val annotated: Boolean
    )

    private data class BundleEmissionContext(
        val request: EmitRequest,
        val cleanBundleId: String,
        val paths: BundlePaths,
        val failingNode: CrawlStateNode?,
        val stepCount: Int,
        val capture: EmittedCapture,
        val wroteTest: Boolean
    )

    fun emit(request: EmitRequest): ReproducerBundleInfo {
        val (cleanBundleId, paths) = prepareBundleDir(request)
        val flowPayload = buildFlowPayload(request, cleanBundleId)
        CompareFiles.write(paths.flowPath, flowPayload.manifestJson)
        val wroteTest = CompareFiles.write(
            paths.testPath,
            JourneyTestExporter.exportFromFlowManifest(cleanBundleId, flowPayload.manifestJson)
        )
        val semanticsJson = request.rawAuditJson?.takeIf { it.isNotBlank() } ?: "{}"
        CompareFiles.write(paths.semanticsPath, semanticsJson)
        CompareFiles.write(paths.logsPath, request.logsExcerpt.ifBlank { "No diagnostic logs captured." })

        val failingNode = request.graph.getNode(request.failingStateHash)
        val capture = emitBundleCapture(request, paths.capturePath, failingNode, flowPayload.stepCount, semanticsJson)
        val ctx = BundleEmissionContext(request, cleanBundleId, paths, failingNode, flowPayload.stepCount, capture, wroteTest)
        writeBundleManifest(ctx)
        return buildBundleInfo(ctx)
    }

    private fun prepareBundleDir(request: EmitRequest): Pair<String, BundlePaths> {
        val cleanRoot = request.bundleRootDir.trim().trimEnd('/', '\\')
        require(cleanRoot.isNotEmpty()) { "bundleRootDir must not be blank" }
        val cleanBundleId = request.bundleId.trim()
        require(isSafeBundleId(cleanBundleId)) {
            "Invalid bundleId '${request.bundleId}': must be a single safe directory name"
        }
        val bundleDir = "$cleanRoot/$cleanBundleId"
        CompareFiles.mkdirs(bundleDir)
        return cleanBundleId to BundlePaths(
            bundleDir = bundleDir,
            flowPath = "$bundleDir/flow.json",
            semanticsPath = "$bundleDir/semantics.json",
            logsPath = "$bundleDir/logs.txt",
            capturePath = "$bundleDir/capture.png",
            manifestPath = "$bundleDir/bundle.json",
            testPath = "$bundleDir/reproducer_test.kt"
        )
    }

    private fun buildFlowPayload(request: EmitRequest, cleanBundleId: String): FlowPathGenerator.FlowJsonPayload {
        val pathTargetHash = request.triggeringTransition?.fromHash ?: request.failingStateHash
        return FlowPathGenerator.generateManifestJson(
            graph = request.graph,
            targetPackage = request.targetPackage,
            targetStateHash = pathTargetHash,
            terminalStep = request.triggeringTransition,
            options = FlowPathGenerator.ManifestOptions(
                flowId = cleanBundleId,
                flowName = "Reproducer (${request.reason.wireName()})",
                rootStateHash = request.rootStateHash
            )
        )
    }

    private fun emitBundleCapture(
        request: EmitRequest,
        capturePath: String,
        failingNode: CrawlStateNode?,
        stepCount: Int,
        semanticsJson: String
    ): EmittedCapture {
        val hasCapture = acquireScreenshot(request, capturePath)
        val annotated = hasCapture && annotateCapture(capturePath, request, failingNode, stepCount, semanticsJson)
        return EmittedCapture(hasCapture, annotated)
    }

    private fun writeBundleManifest(ctx: BundleEmissionContext) {
        val files = ReproducerBundleFiles(
            flow = "flow.json",
            semantics = "semantics.json",
            capture = "capture.png".takeIf { ctx.capture.hasCapture },
            logs = "logs.txt",
            manifest = "bundle.json",
            test = "reproducer_test.kt".takeIf { ctx.wroteTest }
        )
        val manifest = ReproducerBundleManifest(
            id = ctx.cleanBundleId,
            reason = ctx.request.reason,
            failingStateHash = ctx.request.failingStateHash,
            failingActivity = ctx.failingNode?.activityName.orEmpty(),
            targetPackage = ctx.request.targetPackage,
            stepCount = ctx.stepCount,
            errorMessage = ctx.request.errorSummary,
            captureAnnotated = ctx.capture.annotated,
            replayCommand = buildReplayCommand(ctx.request.driverMode, ctx.request.targetPackage, ctx.paths.flowPath),
            files = files
        )
        CompareFiles.write(ctx.paths.manifestPath, prettyJson.encodeToString(manifest))
    }

    private fun buildBundleInfo(ctx: BundleEmissionContext): ReproducerBundleInfo = ReproducerBundleInfo(
        id = ctx.cleanBundleId,
        reason = ctx.request.reason,
        bundleDir = ctx.paths.bundleDir,
        failingStateHash = ctx.request.failingStateHash,
        failingActivity = ctx.failingNode?.activityName.orEmpty(),
        stepCount = ctx.stepCount,
        flowPath = ctx.paths.flowPath,
        semanticsPath = ctx.paths.semanticsPath,
        capturePath = ctx.paths.capturePath.takeIf { ctx.capture.hasCapture },
        logsPath = ctx.paths.logsPath,
        manifestPath = ctx.paths.manifestPath,
        errorSummary = ctx.request.errorSummary,
        testPath = ctx.paths.testPath.takeIf { ctx.wroteTest }
    )

    private fun isSafeBundleId(bundleId: String): Boolean {
        if (bundleId.isEmpty()) return false
        if (bundleId.contains("..")) return false
        if (bundleId.contains('/') || bundleId.contains('\\')) return false
        if (bundleId.startsWith('.') || bundleId.endsWith('.')) return false
        if (bundleId.any { it.code < 0x20 || it.code == 0x7F }) return false
        return true
    }

    private fun acquireScreenshot(request: EmitRequest, capturePath: String): Boolean {
        val adb = request.adb
        if (adb is SemanticCrawlActionRunner) {
            return acquireDevServerScreenshot(adb, request, capturePath)
        }
        if (adb != null && acquireAdbScreenshot(adb, capturePath)) {
            return true
        }
        val fallback = request.fallbackScreenshotPng ?: return false
        return fallback.isNotEmpty() && CliRuntime.writeFileBytes(capturePath, fallback)
    }

    private fun acquireDevServerScreenshot(
        runner: SemanticCrawlActionRunner,
        request: EmitRequest,
        capturePath: String
    ): Boolean {
        val bytes = if (request.reason == ReproducerReason.TouchViolation) {
            request.fallbackScreenshotPng ?: runner.capturePngBytes()
        } else {
            runner.capturePngBytes() ?: request.fallbackScreenshotPng
        }
        return bytes != null && bytes.isNotEmpty() && CliRuntime.writeFileBytes(capturePath, bytes)
    }

    private fun acquireAdbScreenshot(adb: AdbRunner, capturePath: String): Boolean {
        val deviceTmp = "/sdcard/flow_debugger_repro_${CliRuntime.processId()}.png"
        return try {
            val capRes = adb.run(listOf("shell", "screencap", "-p", deviceTmp))
            if (capRes.exitCode != 0) return false
            val pullRes = adb.run(listOf("pull", deviceTmp, capturePath))
            pullRes.exitCode == 0 && CliRuntime.fileExists(capturePath)
        } finally {
            adb.run(listOf("shell", "rm", "-f", deviceTmp))
        }
    }

    private fun annotateCapture(
        capturePath: String,
        request: EmitRequest,
        failingNode: CrawlStateNode?,
        stepCount: Int,
        semanticsJson: String
    ): Boolean {
        val auditObj = SafeJson.parseObjectOrNull(semanticsJson)
        val reasonTag = request.reason.wireName().uppercase()
        val subtitle = failingNode?.activityName?.takeIf { it.isNotBlank() } ?: request.targetPackage
        val banner = CaptureBanner(
            title = "REPRODUCER: $reasonTag",
            subtitle = subtitle,
            tag = reasonTag,
            badge = "$stepCount STEPS",
            accentColor = "#DC2626",
            position = "top"
        )
        val rawHighlights = buildHighlights(request, failingNode)
        val resolvedHighlights = CaptureAnnotationResolver.resolveHighlights(rawHighlights, auditObj)
        val calloutDesc = request.errorSummary?.take(90) ?: "Replay via flow_debugger push + play"
        val callouts = listOf(
            CaptureCallout(
                title = "Reproducer Bundle",
                badge = reasonTag,
                badgeColor = "#DC2626",
                desc = calloutDesc
            )
        )
        val spec = CaptureAnnotationSpec(
            banner = banner,
            highlights = resolvedHighlights,
            callouts = callouts
        )
        val rendered = CaptureAnnotationRenderer.renderOntoImage(capturePath, spec)
        if (!rendered) {
            CliRuntime.printStderr("[!] Warning: Could not annotate reproducer screenshot (ffmpeg unavailable or failed); keeping raw capture at $capturePath")
        }
        return rendered
    }

    private fun buildHighlights(request: EmitRequest, failingNode: CrawlStateNode?): List<CaptureHighlight> {
        val density = failingNode?.density?.takeIf { it.isFinite() && it > 0f } ?: 1.0f
        if (request.reason == ReproducerReason.TouchViolation && failingNode != null) {
            val violating = failingNode.interactiveElements
                .filter { !it.passes48dp }
                .take(MAX_VIOLATION_HIGHLIGHTS)
            if (violating.isNotEmpty()) {
                return violating.map { elem ->
                    CaptureHighlight(
                        box = elementPixelBox(elem, density),
                        target = elem.id,
                        label = "${elem.widthDp}x${elem.heightDp}dp",
                        color = "#EF4444"
                    )
                }
            }
        }
        val targetId = request.triggeringTransition?.targetElementId ?: request.failingElementId
        val targetKey = request.triggeringTransition?.targetElementKey
        if (!targetId.isNullOrBlank()) {
            val matched = failingNode?.interactiveElements?.let { elements ->
                targetKey?.let { key -> elements.firstOrNull { it.uniqueKey() == key } }
                    ?: elements.firstOrNull { it.id == targetId }
            }
            val box = matched?.let { elementPixelBox(it, density) }
            return listOf(
                CaptureHighlight(
                    box = box,
                    target = targetId,
                    label = targetId,
                    color = "#EF4444"
                )
            )
        }
        return emptyList()
    }

    private fun buildReplayCommand(driverMode: String, targetPackage: String, flowPath: String): String {
        val driverFlag = if (driverMode == "devserver" || driverMode == "simctl") "--driver $driverMode " else ""
        val quotedTargetPackage = shellQuoteIfNeeded(targetPackage)
        val quotedFlowPath = shellQuoteIfNeeded(flowPath)
        return "flow_debugger ${driverFlag}-p $quotedTargetPackage push $quotedFlowPath && " +
            "flow_debugger ${driverFlag}-p $quotedTargetPackage play"
    }

    internal fun shellQuoteIfNeeded(arg: String): String {
        if (arg.isNotEmpty() && SAFE_SHELL_ARG_REGEX.matches(arg)) return arg
        return "'" + arg.replace("'", "'\\''") + "'"
    }

    private fun elementPixelBox(elem: CrawlElement, density: Float): List<Int>? {
        if (elem.widthDp <= 0 || elem.heightDp <= 0) return null
        val x1 = (elem.leftDp * density).roundToInt()
        val y1 = (elem.topDp * density).roundToInt()
        val x2 = ((elem.leftDp + elem.widthDp) * density).roundToInt()
        val y2 = ((elem.topDp + elem.heightDp) * density).roundToInt()
        return if (x2 > x1 && y2 > y1) listOf(x1, y1, x2, y2) else null
    }
}
