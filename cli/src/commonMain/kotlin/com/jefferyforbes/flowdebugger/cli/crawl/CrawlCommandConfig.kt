package com.jefferyforbes.flowdebugger.cli.crawl

/**
 * Execution parameters and constraints for autonomous UI crawling and state exploration.
 */
data class CrawlCommandConfig(
    val maxDepth: Int = 10,
    val maxStates: Int = 30,
    val strength: Int = 3,
    val delayMs: Long = 250L,
    val assertTouch: Boolean = false,
    val minTouchTargetDp: Int = 48,
    val outputPath: String? = null,
    val matrixPath: String? = null,
    val bundleDir: String? = null,
    val baselinePath: String? = null,
    val format: String = "text",
    val assertRegressions: Boolean = false,
    val transitionRetries: Int = DEFAULT_TRANSITION_RETRIES,
    val summaryOutPath: String? = null,
    val sarifOutPath: String? = null,
    val faultMatrixSpec: String? = null,
    val configMatrixSpec: String? = null
) {
    companion object {
        const val DEFAULT_BUNDLE_DIR = ".artifacts/flow-debugger/reproducers"
        const val DEFAULT_TRANSITION_RETRIES = 1
    }
}
