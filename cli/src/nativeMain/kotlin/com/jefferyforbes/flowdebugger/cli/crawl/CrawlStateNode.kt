package com.jefferyforbes.flowdebugger.cli.crawl

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Representation of a unique discovered UI state node in the crawled application graph.
 */
@Serializable
data class CrawlStateNode(
    @SerialName("id") val id: String,
    @SerialName("hash") val hash: String,
    @SerialName("activity") val activityName: String,
    @SerialName("screen_width_dp") val screenWidthDp: Int,
    @SerialName("screen_height_dp") val screenHeightDp: Int,
    @SerialName("density") val density: Float,
    @SerialName("interactive_elements") val interactiveElements: List<CrawlElement>,
    @SerialName("touch_target_violations_count") val touchTargetViolationsCount: Int,
    @SerialName("is_terminal") val isTerminal: Boolean = false,
    @SerialName("environment") val environment: Map<String, String> = emptyMap()
) {
    /** Structural UI layout properties bundled to keep [computeStateHash] parameter counts bounded. */
    data class ScreenSignature(
        val activityName: String,
        val screenWidthDp: Int,
        val screenHeightDp: Int,
        val elements: List<CrawlElement>
    )

    companion object {
        fun computeStateHash(
            signature: ScreenSignature,
            environment: Map<String, String> = emptyMap()
        ): String {
            val sortedSigs = signature.elements
                .map { "${it.id}|${it.className}|${it.leftDp},${it.topDp},${it.widthDp},${it.heightDp}" }
                .sorted()
                .joinToString(";")
            val base = "${signature.activityName}|${signature.screenWidthDp}|${signature.screenHeightDp}|$sortedSigs"
            val raw = if (environment.isEmpty()) {
                base
            } else {
                val envSuffix = environment.entries
                    .sortedBy { it.key }
                    .joinToString("|") { (k, v) -> "env:$k=$v" }
                "$base|$envSuffix"
            }
            return fnv1a64Hex(raw)
        }

        fun computeStateHash(
            activityName: String,
            screenWidthDp: Int,
            screenHeightDp: Int,
            elements: List<CrawlElement>
        ): String = computeStateHash(ScreenSignature(activityName, screenWidthDp, screenHeightDp, elements))

        private fun fnv1a64Hex(input: String): String {
            var hash = -3750763034362895579L // 0xcbf29ce484222325L (FNV offset basis)
            val prime = 1099511628211L       // 0x100000001b3L (FNV prime)
            for (ch in input) {
                hash = hash xor ch.code.toLong()
                hash *= prime
            }
            val unsignedHex = (hash.toULong()).toString(16)
            return unsignedHex.padStart(16, '0')
        }
    }
}
