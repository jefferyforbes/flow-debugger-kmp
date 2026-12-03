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
    @SerialName("interactive_elements") val interactiveElements: List<CrawlElement> = emptyList(),
    @SerialName("touch_target_violations_count") val touchTargetViolationsCount: Int = 0,
    @SerialName("is_terminal") val isTerminal: Boolean = false,
    @SerialName("environment") val environment: Map<String, String> = emptyMap(),
    @SerialName("structural_hash") val structuralHash: String = "",
    @SerialName("content_hash") val contentHash: String = "",
    @SerialName("layout_defects_count") val layoutDefectsCount: Int = 0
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
        ): String = StateFingerprintEngine.fingerprint(
            activityName = signature.activityName,
            screenWidthDp = signature.screenWidthDp,
            screenHeightDp = signature.screenHeightDp,
            elements = signature.elements,
            environment = environment
        ).combinedHash

        fun computeStateHash(
            activityName: String,
            screenWidthDp: Int,
            screenHeightDp: Int,
            elements: List<CrawlElement>
        ): String = computeStateHash(ScreenSignature(activityName, screenWidthDp, screenHeightDp, elements))
    }
}
