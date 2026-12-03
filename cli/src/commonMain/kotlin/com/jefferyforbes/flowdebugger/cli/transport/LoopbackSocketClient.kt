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

internal fun isHttpKeepAliveResponse(
    statusLine: String,
    headerLines: List<String>,
    hasContentLength: Boolean
): Boolean {
    if (!hasContentLength) return false
    val isHttp11 = statusLine.trimStart().startsWith("HTTP/1.1", ignoreCase = true)
    val connectionTokens = headerLines
        .filter { it.startsWith("Connection:", ignoreCase = true) }
        .flatMap { it.substringAfter(':').split(',') }
        .map { it.trim().lowercase() }
    val connectionClose = "close" in connectionTokens
    val connectionKeepAlive = "keep-alive" in connectionTokens
    return !connectionClose && (isHttp11 || connectionKeepAlive)
}
