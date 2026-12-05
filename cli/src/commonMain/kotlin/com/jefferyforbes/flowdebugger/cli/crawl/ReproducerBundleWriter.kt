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

    fun emit(request: EmitRequest): ReproducerBundleInfo {
        val cleanRoot = request.bundleRootDir.trim().trimEnd('/', '\\')
        require(cleanRoot.isNotEmpty()) { "bundleRootDir must not be blank" }
        val cleanBundleId = request.bundleId.trim()
        require(isSafeBundleId(cleanBundleId)) {
            "Invalid bundleId '${request.bundleId}': must be a single safe directory name"
        }
        val bundleDir = "$cleanRoot/$cleanBundleId"
        CompareFiles.mkdirs(bundleDir)

        val flowPath = "$bundleDir/flow.json"
        val semanticsPath = "$bundleDir/semantics.json"
        val logsPath = "$bundleDir/logs.txt"
        val capturePath = "$bundleDir/capture.png"
        val manifestPath = "$bundleDir/bundle.json"

        val pathTargetHash = request.triggeringTransition?.fromHash ?: request.failingStateHash
        val flowPayload = FlowPathGenerator.generateManifestJson(
            graph = request.graph,
            targetPackage = request.targetPackage,
            targetStateHash = pathTargetHash,
            terminalStep = request.triggeringTransition,
            flowId = cleanBundleId,
            flowName = "Reproducer (${request.reason.wireName()})",
            rootStateHash = request.rootStateHash
        )
        CompareFiles.write(flowPath, flowPayload.manifestJson)

        val semanticsJson = request.rawAuditJson?.takeIf { it.isNotBlank() } ?: "{}"
        CompareFiles.write(semanticsPath, semanticsJson)

        val logsText = request.logsExcerpt.ifBlank { "No diagnostic logs captured." }
        CompareFiles.write(logsPath, logsText)

        val hasCapture = acquireScreenshot(request, capturePath)
        val failingNode = request.graph.getNode(request.failingStateHash)
        val captureAnnotated = if (hasCapture) {
            annotateCapture(capturePath, request, failingNode, flowPayload.stepCount, semanticsJson)
        } else {
            false
        }

        val replayCommand = buildReplayCommand(request.driverMode, request.targetPackage, flowPath)

        val files = ReproducerBundleFiles(
            flow = "flow.json",
            semantics = "semantics.json",
            capture = if (hasCapture) "capture.png" else null,
            logs = "logs.txt",
            manifest = "bundle.json"
        )
        val manifest = ReproducerBundleManifest(
            id = cleanBundleId,
            reason = request.reason,
            failingStateHash = request.failingStateHash,
            failingActivity = failingNode?.activityName.orEmpty(),
            targetPackage = request.targetPackage,
            stepCount = flowPayload.stepCount,
            errorMessage = request.errorSummary,
            captureAnnotated = captureAnnotated,
            replayCommand = replayCommand,
            files = files
        )
        CompareFiles.write(manifestPath, prettyJson.encodeToString(manifest))

        return ReproducerBundleInfo(
            id = cleanBundleId,
            reason = request.reason,
            bundleDir = bundleDir,
            failingStateHash = request.failingStateHash,
            failingActivity = failingNode?.activityName.orEmpty(),
            stepCount = flowPayload.stepCount,
            flowPath = flowPath,
            semanticsPath = semanticsPath,
            capturePath = if (hasCapture) capturePath else null,
            logsPath = logsPath,
            manifestPath = manifestPath,
            errorSummary = request.errorSummary
        )
    }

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
