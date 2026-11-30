package com.jefferyforbes.flowdebugger.cli.transport

/**
 * Response envelope returned by [LoopbackSocketClient].
 */
internal data class LoopbackHttpReply(
    val statusCode: Int,
    val body: String,
    val error: String? = null
)
