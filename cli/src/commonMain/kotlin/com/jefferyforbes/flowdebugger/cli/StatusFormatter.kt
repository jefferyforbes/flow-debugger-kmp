package com.jefferyforbes.flowdebugger.cli

import kotlinx.serialization.json.JsonObject

/**
 * Formats parsed `FLOW_DEBUGGER_STATUS` JSON payloads into human-readable CLI report lines.
 */
internal object StatusFormatter {

    fun formatParsedStatusLines(root: JsonObject): List<String> {
        val lines = mutableListOf<String>()
        val (presetName, presetId, stepLabel) = extractPresetSummary(root)
        val drawerOpen = SafeJson.boolOrNull(root["isOpen"])?.toString() ?: "unknown"
        val keepScreenOn = SafeJson.boolOrNull(root["isKeepScreenOn"]) ?: false
        val touchOverlay = SafeJson.boolOrNull(root["touchBoundsOverlay"]) ?: false
        val layoutOverlay = SafeJson.boolOrNull(root["layoutBoundsOverlay"]) ?: false

        lines.add("Active Screen:          ${root.strField("activeScreen", "unknown")}")
        lines.add("Drawer Open:            $drawerOpen")
        lines.add("Playback State:         ${root.strField("playbackState", "unknown")}")
        lines.add("Keep Screen Awake:      $keepScreenOn")
        lines.add("Active Preset:          $presetName ($presetId)")
        lines.add("Current Step:           $stepLabel")
        lines.add("Delay Interval:         ${root.intField("delaySeconds", 3)}s")
        lines.add("Touch Bounds Overlay:   $touchOverlay")
        lines.add("Layout Bounds Overlay:  $layoutOverlay")
        appendOptionalStatusDetails(lines, root)
        return lines
    }

    private fun extractPresetSummary(root: JsonObject): Triple<String, String, String> {
        val presetObj = SafeJson.objOrNull(root["activePreset"])
        val presetName = presetObj?.strField("name", "Unknown") ?: "Unknown"
        val presetId = presetObj?.strField("id", "Unknown") ?: "Unknown"
        val currentStepZeroBased = presetObj?.intField("currentStep", 0) ?: 0
        val totalSteps = presetObj?.intField("totalSteps", 0) ?: 0
        val stepLabel = CliPlatformUtils.formatStepProgressLabel(currentStepZeroBased, totalSteps)
        return Triple(presetName, presetId, stepLabel)
    }

    private fun appendOptionalStatusDetails(lines: MutableList<String>, root: JsonObject) {
        val violations = root.intField("lastAuditViolations", -1)
        if (violations >= 0) lines.add("Last Audit Violations:  $violations")
        SafeJson.strOrNull(root["activeScenario"])
            ?.takeIf { it.isNotBlank() }
            ?.let { lines.add("Active Scenario:        $it") }
        formatTogglesLine(root)?.let { lines.add(it) }
        formatExtrasLine(root)?.let { lines.add(it) }
        SafeJson.strOrNull(root["lastError"])
            ?.takeIf { it.isNotBlank() }
            ?.let { lines.add("Last Error:             $it") }
    }

    private fun formatTogglesLine(root: JsonObject): String? {
        val toggles = SafeJson.objOrNull(root["activeStateToggles"]) ?: return null
        if (toggles.isEmpty()) return null
        val togglesStr = toggles.entries.mapNotNull { entry ->
            val value = SafeJson.boolOrNull(entry.value)?.toString()
                ?: SafeJson.strOrNull(entry.value)
                ?: return@mapNotNull null
            "${entry.key}=$value"
        }.joinToString(", ")
        return if (togglesStr.isNotEmpty()) "Active State Toggles:   $togglesStr" else null
    }

    private fun formatExtrasLine(root: JsonObject): String? {
        val extras = SafeJson.objOrNull(root["activeStateExtras"]) ?: return null
        if (extras.isEmpty()) return null
        val extrasStr = extras.entries.mapNotNull { entry ->
            val value = SafeJson.primitiveTextOrNull(entry.value) ?: return@mapNotNull null
            "${entry.key}=$value"
        }.joinToString(", ")
        return if (extrasStr.isNotEmpty()) "Active State Extras:    $extrasStr" else null
    }

    private fun JsonObject.strField(key: String, default: String): String =
        SafeJson.strOrNull(this[key]) ?: default

    private fun JsonObject.intField(key: String, default: Int): Int =
        SafeJson.intOrNull(this[key]) ?: default
}
