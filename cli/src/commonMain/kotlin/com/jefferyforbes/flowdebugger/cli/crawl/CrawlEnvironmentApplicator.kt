package com.jefferyforbes.flowdebugger.cli.crawl

import com.jefferyforbes.flowdebugger.cli.SafeJson
import com.jefferyforbes.flowdebugger.cli.adb.AdbAuditClient
import com.jefferyforbes.flowdebugger.cli.platform.CompareFiles

/**
 * Combinatorial parameter matrix resolution and environment applicator (font scale, night mode,
 * scenario/state-toggle broadcasts) extracted from [AutonomousCrawlerEngine].
 */
internal object CrawlEnvironmentApplicator {

    private val VALID_NIGHT_MODES = setOf("yes", "no", "auto", "custom_schedule", "custom_bedtime")
    private const val ENVIRONMENT_SETTLE_DELAY_MS = 150L

    fun resolveTestEnvironments(config: CrawlCommandConfig): List<Map<String, String>> {
        val matrixPath = config.matrixPath?.takeIf { it.isNotBlank() } ?: return listOf(emptyMap())
        val content = CompareFiles.read(matrixPath)
            ?: throw IllegalArgumentException("Matrix file not found or unreadable: '$matrixPath'")
        val parsedParams = parseParameterMatrixJson(content)
        require(parsedParams.isNotEmpty()) { "Matrix file '$matrixPath' contains no valid parameters" }
        return CombinatorialCoverageEngine.generateCoveringArray(parsedParams, strength = config.strength)
    }

    fun parseParameterMatrixJson(rawJson: String): List<ParameterDefinition> {
        val element = SafeJson.parseObjectOrNull(rawJson) ?: return emptyList()
        val paramsArray = SafeJson.arrayOrNull(element["parameters"]) ?: return emptyList()
        return paramsArray.mapNotNull { item ->
            val obj = SafeJson.objOrNull(item) ?: return@mapNotNull null
            val name = SafeJson.strOrNull(obj["name"]) ?: return@mapNotNull null
            val values = SafeJson.arrayOrNull(obj["values"])?.mapNotNull { SafeJson.primitiveTextOrNull(it) }.orEmpty()
            if (values.isNotEmpty()) ParameterDefinition(name, values) else null
        }
    }

    fun applyEnvironment(
        pkg: String,
        adbClient: AdbAuditClient,
        env: Map<String, String>,
        sleepFn: (Long) -> Unit,
        logWarn: (String) -> Unit
    ) {
        if (env.isEmpty()) return
        env.forEach { (key, value) -> applyEnvironmentEntry(pkg, adbClient, key, value, logWarn) }
        adbClient.invalidateDisplayCache()
        sleepFn(ENVIRONMENT_SETTLE_DELAY_MS)
    }

    private fun applyEnvironmentEntry(
        pkg: String,
        adbClient: AdbAuditClient,
        key: String,
        value: String,
        logWarn: (String) -> Unit
    ) {
        when (key.lowercase()) {
            "font_scale" -> applyFontScaleEntry(adbClient, value, logWarn)
            "night_mode", "ui_mode", "dark_mode", "theme" -> applyNightModeEntry(adbClient, value, logWarn)
            "scenario", "active_scenario" -> sendEnvironmentBroadcast(
                pkg = pkg,
                adbClient = adbClient,
                action = "SCENARIO",
                extras = listOf("--es", "scenario", value),
                failureMessage = "Scenario broadcast failed ($value)",
                logWarn = logWarn
            )
            else -> sendEnvironmentBroadcast(
                pkg = pkg,
                adbClient = adbClient,
                action = "ACTION",
                extras = listOf("--es", "action", "state_toggle", "--es", "scenario", "$key=$value"),
                failureMessage = "State toggle broadcast failed ($key=$value)",
                logWarn = logWarn
            )
        }
    }

    private fun applyFontScaleEntry(adbClient: AdbAuditClient, value: String, logWarn: (String) -> Unit) {
        val scale = value.trim().toFloatOrNull()?.takeIf { it.isFinite() && it in 0.5f..2.0f }
        if (scale == null || !adbClient.applyFontScale(scale)) {
            logWarn("Invalid/failed font_scale=$value")
        }
    }

    private fun applyNightModeEntry(adbClient: AdbAuditClient, value: String, logWarn: (String) -> Unit) {
        val night = normalizeNightModeValue(value).takeIf { it in VALID_NIGHT_MODES }
        if (night == null || !adbClient.applyNightMode(night)) {
            logWarn("Invalid/failed night_mode=$value")
        }
    }

    private fun sendEnvironmentBroadcast(
        pkg: String,
        adbClient: AdbAuditClient,
        action: String,
        extras: List<String>,
        failureMessage: String,
        logWarn: (String) -> Unit
    ) {
        if (adbClient.sendActionBroadcast(pkg, action, extras).exitCode != 0) {
            logWarn(failureMessage)
        }
    }

    internal fun normalizeNightModeValue(raw: String): String = when (raw.trim().lowercase()) {
        "dark", "yes", "true" -> "yes"
        "light", "no", "false" -> "no"
        else -> raw.trim().lowercase()
    }
}
