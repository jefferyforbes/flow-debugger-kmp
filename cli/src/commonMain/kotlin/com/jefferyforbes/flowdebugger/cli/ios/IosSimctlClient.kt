package com.jefferyforbes.flowdebugger.cli.ios

import com.jefferyforbes.flowdebugger.cli.CliRuntime
import com.jefferyforbes.flowdebugger.cli.capture.CaptureAnnotationRenderer
import com.jefferyforbes.flowdebugger.cli.capture.CaptureAnnotationResolver
import com.jefferyforbes.flowdebugger.cli.capture.CaptureCommandOptions
import com.jefferyforbes.flowdebugger.cli.platform.CompareFiles
import com.jefferyforbes.flowdebugger.cli.SafeJson

/**
 * Bridge for automating iOS Simulator targets running Flow Debugger via `xcrun simctl`
 * (`openurl`, `io screenshot`, and `get_app_container`).
 */
internal object IosSimctlClient {

    internal const val AUDIT_REPORT_RELATIVE_PATH = "Documents/flow_debugger_audit.json"

    internal fun resolveSimulatorTarget(explicitDevice: String?): String =
        explicitDevice?.trim()?.takeIf { it.isNotEmpty() } ?: "booted"

    internal fun openUrl(device: String?, url: String): Pair<Int, String> {
        val target = resolveSimulatorTarget(device)
        return CliRuntime.captureProcess(listOf("xcrun", "simctl", "openurl", target, url), mergeStderr = true)
    }

    internal fun captureScreenshot(device: String?, outputPath: String): Pair<Int, String> {
        val target = resolveSimulatorTarget(device)
        return CliRuntime.captureProcess(
            listOf("xcrun", "simctl", "io", target, "screenshot", outputPath),
            mergeStderr = true
        )
    }

    internal fun resolveDataContainer(device: String?, bundleId: String): String? {
        val target = resolveSimulatorTarget(device)
        val (code, out) = CliRuntime.captureProcess(
            listOf("xcrun", "simctl", "get_app_container", target, bundleId, "data"),
            mergeStderr = true
        )
        if (code != 0) return null
        return out.lineSequence().firstOrNull { it.isNotBlank() }?.trim()
    }

    internal fun fetchAuditJson(device: String?, bundleId: String, minTouchTargetDp: Int): String? {
        val (openCode, _) = openUrl(device, "flowdebugger://audit?min_touch=${minTouchTargetDp.coerceAtLeast(1)}")
        if (openCode != 0) return null
        CliRuntime.sleepMs(200)
        val container = resolveDataContainer(device, bundleId) ?: return null
        val normalizedContainer = container.trimEnd('/')
        return CompareFiles.read("$normalizedContainer/$AUDIT_REPORT_RELATIVE_PATH")
    }

    internal fun dispatchSimpleCommand(device: String?, command: String): Int {
        val slug = when (command.lowercase()) {
            "play", "pause", "stop", "next", "prev", "toggle" -> command.lowercase()
            "clear-toggles", "clear_toggles" -> "clear_toggles"
            else -> return 1
        }
        val (code, out) = openUrl(device, "flowdebugger://$slug")
        if (code != 0) {
            CliRuntime.printStderr("[-] Error: simctl openurl '$slug' failed: ${out.trim()}")
            return 1
        }
        return 0
    }

    internal fun dispatchOverlay(device: String?, type: String, enabled: Boolean): Int {
        val query = when (type.lowercase()) {
            "bounds" -> "bounds=$enabled"
            "touch" -> "touch=$enabled"
            else -> "bounds=$enabled&touch=$enabled"
        }
        val (code, out) = openUrl(device, "flowdebugger://overlay?$query")
        if (code != 0) {
            CliRuntime.printStderr("[-] Error: simctl overlay failed: ${out.trim()}")
            return 1
        }
        return 0
    }

    internal fun dispatchPreset(device: String?, presetId: String, autoPlay: Boolean): Int {
        val encodedPreset = percentEncode(presetId)
        val (code, out) = openUrl(device, "flowdebugger://preset?id=$encodedPreset&play=$autoPlay")
        if (code != 0) {
            CliRuntime.printStderr("[-] Error: simctl preset failed: ${out.trim()}")
            return 1
        }
        return 0
    }

    internal fun percentEncode(raw: String): String {
        val bytes = raw.encodeToByteArray()
        val out = StringBuilder(bytes.size)
        for (b in bytes) {
            val code = b.toInt() and 0xFF
            val isUnreserved = (code in 'A'.code..'Z'.code) ||
                (code in 'a'.code..'z'.code) ||
                (code in '0'.code..'9'.code) ||
                code == '-'.code || code == '_'.code || code == '.'.code || code == '~'.code
            if (isUnreserved) {
                out.append(code.toChar())
            } else {
                out.append('%')
                out.append(HEX_DIGITS[code ushr 4])
                out.append(HEX_DIGITS[code and 0x0F])
            }
        }
        return out.toString()
    }

    private const val HEX_DIGITS = "0123456789ABCDEF"

    internal fun dispatchDelay(device: String?, seconds: Int): Int {
        val (code, out) = openUrl(device, "flowdebugger://delay?seconds=$seconds")
        if (code != 0) {
            CliRuntime.printStderr("[-] Error: simctl delay failed: ${out.trim()}")
            return 1
        }
        return 0
    }

    internal fun captureAndAnnotate(
        device: String?,
        bundleId: String?,
        options: CaptureCommandOptions
    ): Int {
        if (options.enableBoundsOverlay || options.enableTouchOverlay) {
            val query = "bounds=${options.enableBoundsOverlay}&touch=${options.enableTouchOverlay}"
            openUrl(device, "flowdebugger://overlay?$query")
            if (!bundleId.isNullOrBlank()) {
                openUrl(device, "flowdebugger://audit?min_touch=${options.minTouchTargetDp}")
            }
            CliRuntime.sleepMs(250)
        }
        return try {
            val (code, out) = captureScreenshot(device, options.outputPath)
            if (code != 0) {
                CliRuntime.printStderr("[-] Error capturing iOS simulator screenshot: ${out.trim()}")
                return 1
            }
            if (!applyCaptureAnnotationsIfRequested(device, bundleId, options)) return 1
            CliRuntime.writeStdoutLine("[+] Annotated iOS simulator screenshot captured: ${options.outputPath}")
            0
        } finally {
            if (!options.keepOverlays && (options.enableBoundsOverlay || options.enableTouchOverlay)) {
                openUrl(device, "flowdebugger://overlay?bounds=false&touch=false")
            }
        }
    }

    private fun applyCaptureAnnotationsIfRequested(
        device: String?,
        bundleId: String?,
        options: CaptureCommandOptions
    ): Boolean {
        if (!options.annotationSpec.hasAnnotations()) return true
        val auditObj = if (!bundleId.isNullOrBlank()) {
            fetchAuditJson(device, bundleId, options.minTouchTargetDp)?.let { SafeJson.parseObjectOrNull(it) }
        } else {
            null
        }
        val resolved = CaptureAnnotationResolver.resolveHighlights(options.annotationSpec.highlights, auditObj)
        val updatedSpec = options.annotationSpec.copy(highlights = resolved)
        if (!CaptureAnnotationRenderer.renderOntoImage(options.outputPath, updatedSpec)) {
            CliRuntime.printStderr("[-] Error rendering custom annotations onto ${options.outputPath}")
            return false
        }
        return true
    }
}
