package com.jefferyforbes.flowdebugger.cli.crawl

import com.jefferyforbes.flowdebugger.cli.adb.AdbResult
import com.jefferyforbes.flowdebugger.cli.transport.LoopbackHttpReply

/**
 * Capability interface allowing non-ADB transports (e.g. [com.jefferyforbes.flowdebugger.cli.transport.DevServerAdbRunner])
 * to execute semantic UI actions directly via `POST /v1/act` during [AutonomousCrawlerEngine] exploration.
 */
internal interface SemanticCrawlActionRunner {
    fun fetchAuditJson(minTouchTargetDp: Int): String?
    fun executeCrawlAction(element: CrawlElement, inputValue: String? = null): AdbResult
    fun executeCrawlAction(
        element: CrawlElement,
        inputValue: String? = null,
        minTouchTargetDp: Int
    ): AdbResult = executeCrawlAction(element, inputValue)
    fun executeCrawlBacktrack(): AdbResult
    fun lastHttpReply(): LoopbackHttpReply? = null
    fun fetchStatusJson(): String? = null
    fun capturePngBytes(): ByteArray? = null
    fun consumePostActionSnapshotJson(): String? = null
}
