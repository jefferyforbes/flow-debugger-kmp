package com.jefferyforbes.flowdebugger.cli.capture

import com.jefferyforbes.flowdebugger.cli.CliPlatformUtils
import com.jefferyforbes.flowdebugger.cli.platform.CompareFiles

/**
 * Parsed CLI configuration for the `capture` command, including output path, overlay toggle flags,
 * and optional custom annotations.
 */
data class CaptureCommandOptions(
    val outputPath: String = "screen_layout_audit.png",
    val keepOverlays: Boolean = false,
    val enableBoundsOverlay: Boolean = true,
    val enableTouchOverlay: Boolean = true,
    val minTouchTargetDp: Int = 48,
    val annotationSpec: CaptureAnnotationSpec = CaptureAnnotationSpec(),
    val keepPullTab: Boolean = false
) {
    companion object {
        fun fromCliArgs(args: List<String>): Pair<CaptureCommandOptions?, String?> {
            val state = OptionScanState()
            var idx = 0
            while (idx < args.size) {
                idx = consumeCaptureArg(args, idx, state)
                if (state.error != null) return null to state.error
            }
            return buildCaptureOptions(state)
        }

        private fun consumeCaptureArg(args: List<String>, idx: Int, state: OptionScanState): Int {
            val arg = args[idx]
            if (consumeBooleanFlag(arg, state)) return idx + 1
            return consumeValueFlag(args, idx, arg, state)
        }

        private fun consumeBooleanFlag(arg: String, state: OptionScanState): Boolean {
            when (arg) {
                "--keep-overlays" -> state.keepOverlays = true
                "--keep-pull-tab" -> state.keepPullTab = true
                "--no-bounds" -> state.enableBounds = false
                "--no-touch" -> state.enableTouch = false
                "--no-overlays", "--clean" -> {
                    state.enableBounds = false
                    state.enableTouch = false
                }
                else -> return false
            }
            return true
        }

        private fun consumeValueFlag(args: List<String>, idx: Int, arg: String, state: OptionScanState): Int {
            return when (arg) {
                "-o", "--output" -> assignStringFlag(args, idx, state) { state.outputPath = it }
                "-a", "--annotations" -> assignStringFlag(args, idx, state) { state.annotationsFile = it }
                "--min-touch-target", "--target-dp" -> assignMinTouchTargetFlag(args, idx, arg, state)
                "-P", "--platform" -> assignPlatformFlag(args, idx, arg, state)
                "-b", "--banner" -> assignBannerFlag(args, idx, arg, state)
                "--highlight" -> assignHighlightFlag(args, idx, arg, state)
                "--callout" -> assignCalloutFlag(args, idx, arg, state)
                else -> idx + 1
            }
        }

        private fun assignStringFlag(
            args: List<String>,
            idx: Int,
            state: OptionScanState,
            assign: (String) -> Unit
        ): Int {
            val flag = args[idx]
            val v = CliPlatformUtils.readNextFlagValue(args, idx)
            if (v == null) {
                val label = if (flag == "-o" || flag == "--output") "output file path" else "annotation JSON path"
                state.error = "Missing $label after '$flag'."
            } else {
                assign(v)
            }
            return idx + 2
        }

        private fun assignMinTouchTargetFlag(args: List<String>, idx: Int, arg: String, state: OptionScanState): Int {
            val v = CliPlatformUtils.readNextFlagValue(args, idx) ?: run {
                state.error = "Missing minimum touch target dp value after '$arg'."
                return idx + 2
            }
            val parsed = v.toIntOrNull()
            if (parsed == null || parsed <= 0) {
                state.error = "Invalid minimum touch target dp '$v'. Must be a positive integer."
            } else {
                state.minTouchTargetDp = parsed
            }
            return idx + 2
        }

        private fun assignPlatformFlag(args: List<String>, idx: Int, arg: String, state: OptionScanState): Int {
            val v = CliPlatformUtils.readNextFlagValue(args, idx) ?: run {
                state.error = "Missing platform name after '$arg'."
                return idx + 2
            }
            when (val p = v.trim().lowercase()) {
                "ios" -> state.minTouchTargetDp = 44
                "desktop", "macos", "web" -> state.minTouchTargetDp = 24
                "android" -> state.minTouchTargetDp = 48
                else -> state.error = "Unknown platform '$p'. Valid platforms are: android (48dp), ios (44dp), desktop/web (24dp)."
            }
            return idx + 2
        }

        private fun assignBannerFlag(args: List<String>, idx: Int, arg: String, state: OptionScanState): Int {
            val v = CliPlatformUtils.readNextFlagValue(args, idx) ?: run {
                state.error = "Missing banner value after '$arg'."
                return idx + 2
            }
            val parsed = CaptureAnnotationParser.parseInlineBanner(v)
            if (parsed == null) state.error = "Invalid --banner syntax '$v'." else state.inlineBanner = parsed
            return idx + 2
        }

        private fun assignHighlightFlag(args: List<String>, idx: Int, arg: String, state: OptionScanState): Int {
            val v = CliPlatformUtils.readNextFlagValue(args, idx) ?: run {
                state.error = "Missing highlight value after '$arg'."
                return idx + 2
            }
            val parsed = CaptureAnnotationParser.parseInlineHighlight(v)
            if (parsed == null) state.error = "Invalid --highlight syntax '$v'." else state.inlineHighlights.add(parsed)
            return idx + 2
        }

        private fun assignCalloutFlag(args: List<String>, idx: Int, arg: String, state: OptionScanState): Int {
            val v = CliPlatformUtils.readNextFlagValue(args, idx) ?: run {
                state.error = "Missing callout value after '$arg'."
                return idx + 2
            }
            val parsed = CaptureAnnotationParser.parseInlineCallout(v)
            if (parsed == null) state.error = "Invalid --callout syntax '$v'." else state.inlineCallouts.add(parsed)
            return idx + 2
        }

        private fun buildCaptureOptions(state: OptionScanState): Pair<CaptureCommandOptions?, String?> {
            val baseSpec = loadBaseAnnotationSpec(state.annotationsFile)
            if (baseSpec.second != null) return null to baseSpec.second
            val inlineSpec = CaptureAnnotationSpec(
                banner = state.inlineBanner,
                highlights = state.inlineHighlights,
                callouts = state.inlineCallouts
            )
            val merged = CaptureAnnotationParser.merge(baseSpec.first, inlineSpec)
            return CaptureCommandOptions(
                outputPath = state.outputPath,
                keepOverlays = state.keepOverlays,
                enableBoundsOverlay = state.enableBounds,
                enableTouchOverlay = state.enableTouch,
                minTouchTargetDp = state.minTouchTargetDp,
                annotationSpec = merged,
                keepPullTab = state.keepPullTab
            ) to null
        }

        private fun loadBaseAnnotationSpec(filePath: String?): Pair<CaptureAnnotationSpec?, String?> {
            if (filePath == null) return null to null
            val jsonText = CompareFiles.read(filePath)
                ?: return null to "Unable to read annotations file '$filePath'."
            val parsed = CaptureAnnotationParser.parseJsonSpec(jsonText)
                ?: return null to "Malformed annotations JSON in '$filePath'."
            return parsed to null
        }

        private class OptionScanState {
            var outputPath: String = "screen_layout_audit.png"
            var keepOverlays: Boolean = false
            var keepPullTab: Boolean = false
            var enableBounds: Boolean = true
            var enableTouch: Boolean = true
            var minTouchTargetDp: Int = 48
            var annotationsFile: String? = null
            var inlineBanner: CaptureBanner? = null
            val inlineHighlights = mutableListOf<CaptureHighlight>()
            val inlineCallouts = mutableListOf<CaptureCallout>()
            var error: String? = null
        }
    }
}
