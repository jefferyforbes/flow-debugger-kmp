package com.jefferyforbes.flowdebugger.server

import kotlinx.coroutines.CoroutineDispatcher

/**
 * Embedded loopback-only HTTP/1.1 DevServer exposing Flow Debugger runtime control,
 * manifest hot-reload, step dispatch, and live layout audits across Desktop, iOS, and Android.
 */
expect object FlowDebuggerDevServer {

    class Handle {
        val port: Int
        val token: String
        val discoveryPath: String?
        val isRunning: Boolean
        fun stop()
    }

    fun start(
        port: Int = 0,
        discoveryId: String? = null,
        dispatcher: CoroutineDispatcher? = null
    ): Handle
}
