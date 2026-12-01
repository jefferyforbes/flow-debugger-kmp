package com.jefferyforbes.flowdebugger.cli.transport

/**
 * Low-level loopback TCP (`127.0.0.1`) HTTP/1.1 client implemented cleanly without
 * third-party network dependencies across JVM and POSIX Kotlin/Native targets.
 */
internal expect object LoopbackSocketClient {

    fun request(
        port: Int,
        method: String,
        path: String,
        token: String? = null,
        body: String? = null,
        socketTimeoutMs: Int = 5000
    ): LoopbackHttpReply
}
