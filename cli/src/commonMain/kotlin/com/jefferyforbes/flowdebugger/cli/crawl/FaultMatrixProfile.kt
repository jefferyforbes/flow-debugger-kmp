package com.jefferyforbes.flowdebugger.cli.crawl

import com.jefferyforbes.flowdebugger.cli.SafeJson
import com.jefferyforbes.flowdebugger.cli.platform.CompareFiles
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Fault injection profile evaluated during autonomous chaos crawling (`--fault-matrix`).
 */
@Serializable
data class FaultMatrixProfile(
    @SerialName("name") val name: String,
    @SerialName("offline_mode") val offlineMode: Boolean = false,
    @SerialName("clock_offset_ms") val clockOffsetMs: Long = 0L,
    @SerialName("http_overrides") val httpOverrides: Map<String, HttpOverrideSpec> = emptyMap()
) {
    @Serializable
    data class HttpOverrideSpec(
        @SerialName("status_code") val statusCode: Int,
        @SerialName("delay_ms") val delayMs: Long = 0L,
        @SerialName("body") val body: String? = null
    )

    fun toOverridesJsonOrNull(): JsonObject? {
        if (httpOverrides.isEmpty()) return null
        return buildJsonObject {
            for ((route, spec) in httpOverrides) {
                put(
                    route,
                    buildJsonObject {
                        put("status_code", spec.statusCode)
                        put("delay_ms", spec.delayMs)
                        spec.body?.let { put("body", it) }
                    }
                )
            }
        }
    }

    companion object {
        private const val ONE_DAY_MS = 86_400_000L

        val BUILTIN_PROFILES: Map<String, FaultMatrixProfile> = mapOf(
            "normal" to FaultMatrixProfile(name = "normal"),
            "offline" to FaultMatrixProfile(name = "offline", offlineMode = true),
            "server_500" to FaultMatrixProfile(
                name = "server_500",
                httpOverrides = mapOf("/*" to HttpOverrideSpec(statusCode = 500))
            ),
            "rate_limit_429" to FaultMatrixProfile(
                name = "rate_limit_429",
                httpOverrides = mapOf("/*" to HttpOverrideSpec(statusCode = 429))
            ),
            "slow_network" to FaultMatrixProfile(
                name = "slow_network",
                httpOverrides = mapOf("/*" to HttpOverrideSpec(statusCode = 504, delayMs = 750L))
            ),
            "clock_skew" to FaultMatrixProfile(
                name = "clock_skew",
                clockOffsetMs = ONE_DAY_MS
            )
        )

        fun resolveSpec(spec: String): Pair<List<FaultMatrixProfile>?, String?> {
            val trimmed = spec.trim()
            if (trimmed.isEmpty()) return null to "Fault matrix spec must not be blank."
            if (trimmed.endsWith(".json") || CompareFiles.fileExists(trimmed)) {
                return parseJsonFile(trimmed)
            }
            val names = trimmed.split(',').map { it.trim().lowercase() }.filter { it.isNotEmpty() }
            if (names.isEmpty()) return null to "Fault matrix spec contains no profile names."
            val resolved = mutableListOf<FaultMatrixProfile>()
            for (name in names) {
                val preset = BUILTIN_PROFILES[name]
                    ?: return null to "Unknown fault-matrix preset '$name'. Valid presets: ${BUILTIN_PROFILES.keys.sorted().joinToString(", ")}."
                resolved += preset
            }
            return resolved to null
        }

        private fun parseJsonFile(path: String): Pair<List<FaultMatrixProfile>?, String?> {
            val content = CompareFiles.read(path)
                ?: return null to "Unable to read fault matrix file '$path'."
            val root = SafeJson.parseObjectOrNull(content)
                ?: return null to "Invalid JSON object in fault matrix file '$path'."
            val arr = SafeJson.arrayOrNull(root["profiles"])
                ?: return null to "Fault matrix file '$path' must contain a 'profiles' array."
            val profiles = arr.mapNotNull { parseProfileObject(SafeJson.objOrNull(it)) }
            if (profiles.isEmpty()) {
                return null to "Fault matrix file '$path' contains no valid profiles."
            }
            return profiles to null
        }

        private fun parseProfileObject(obj: JsonObject?): FaultMatrixProfile? {
            if (obj == null) return null
            val name = SafeJson.strOrNull(obj["name"])?.takeIf { it.isNotBlank() } ?: return null
            val offline = SafeJson.boolOrNull(obj["offline_mode"]) ?: false
            val clockOffset = SafeJson.longOrNull(obj["clock_offset_ms"]) ?: 0L
            val overridesObj = SafeJson.objOrNull(obj["http_overrides"])
            val overrides = buildMap {
                overridesObj?.forEach { (route, el) ->
                    val specObj = SafeJson.objOrNull(el) ?: return@forEach
                    val status = SafeJson.intOrNull(specObj["status_code"]) ?: return@forEach
                    val delay = SafeJson.longOrNull(specObj["delay_ms"])?.coerceAtLeast(0L) ?: 0L
                    val body = SafeJson.strOrNull(specObj["body"])
                    put(route, HttpOverrideSpec(statusCode = status, delayMs = delay, body = body))
                }
            }
            return FaultMatrixProfile(
                name = name,
                offlineMode = offline,
                clockOffsetMs = clockOffset,
                httpOverrides = overrides
            )
        }
    }
}
