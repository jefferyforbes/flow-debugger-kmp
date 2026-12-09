package com.jefferyforbes.flowdebugger.cli.crawl

import com.jefferyforbes.flowdebugger.cli.SafeJson
import com.jefferyforbes.flowdebugger.cli.transport.DevServerClient

/**
 * Sweeps accessibility and lifecycle cells (`font_2x`, `dark`, `rtl`, `recreate`) over a
 * live DevServer endpoint via `POST /v1/env` and restores defaults in `finally`.
 */
internal object ConfigMatrixSweeper {

    fun sweep(
        endpoint: DevServerClient.EndpointConfig,
        cells: List<ConfigMatrixCell>,
        minTouchTargetDp: Int = 48
    ): List<ConfigMatrixOutcome> {
        val outcomes = mutableListOf<ConfigMatrixOutcome>()
        try {
            for (cell in cells) {
                outcomes += evaluateCell(endpoint, cell, minTouchTargetDp)
            }
        } finally {
            DevServerClient.configureEnv(endpoint, DevServerClient.EnvConfigRequest(reset = true))
        }
        return outcomes
    }

    private fun evaluateCell(
        endpoint: DevServerClient.EndpointConfig,
        cell: ConfigMatrixCell,
        minTouchTargetDp: Int
    ): ConfigMatrixOutcome {
        val envReply = DevServerClient.configureEnv(
            endpoint = endpoint,
            request = DevServerClient.EnvConfigRequest(
                fontScale = cell.fontScale,
                darkMode = cell.darkMode,
                rtl = cell.rtl,
                orientation = cell.orientation,
                recreate = cell.recreate,
                reset = false
            )
        )
        if (envReply.statusCode !in 200..299) {
            return ConfigMatrixOutcome(
                cell = cell.name,
                passed = false,
                failureReason = "Failed to apply env cell '${cell.name}': HTTP ${envReply.statusCode}"
            )
        }
        DevServerClient.waitForIdle(endpoint)
        val screenReply = DevServerClient.fetchScreenJson(endpoint, minTouchTargetDp)
        if (screenReply.statusCode !in 200..299) {
            return ConfigMatrixOutcome(
                cell = cell.name,
                passed = false,
                failureReason = "Screen audit failed under '${cell.name}': HTTP ${screenReply.statusCode}"
            )
        }
        val obj = SafeJson.parseObjectOrNull(screenReply.body)
        val touchViolations = SafeJson.intOrNull(obj?.get("touch_target_violations_count")) ?: 0
        val errorDefects = SafeJson.arrayOrNull(obj?.get("defects")).orEmpty()
            .mapNotNull { SafeJson.objOrNull(it) }
            .count { SafeJson.strOrNull(it["severity"])?.uppercase() == "ERROR" }
        val reason = buildList {
            if (touchViolations > 0) add("$touchViolations touch violation(s)")
            if (errorDefects > 0) add("$errorDefects ERROR layout defect(s)")
        }.takeIf { it.isNotEmpty() }?.joinToString("; ")
        return ConfigMatrixOutcome(
            cell = cell.name,
            passed = reason == null,
            touchViolationsCount = touchViolations,
            errorDefectsCount = errorDefects,
            failureReason = reason
        )
    }
}
