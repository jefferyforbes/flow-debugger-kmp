package com.jefferyforbes.flowdebugger.server

import kotlinx.coroutines.CoroutineDispatcher

actual object FlowDebuggerDevServer {

    actual class Handle internal constructor(
        private val delegate: JvmLoopbackDevServer.Handle
    ) {
        actual val port: Int get() = delegate.port
        actual val token: String get() = delegate.token
        actual val discoveryPath: String? get() = delegate.discoveryPath
        actual val isRunning: Boolean get() = delegate.isRunning

        actual fun stop() {
            delegate.stop()
        }
    }

    actual fun start(
        port: Int,
        discoveryId: String?,
        dispatcher: CoroutineDispatcher?
    ): Handle = Handle(
        JvmLoopbackDevServer.start(
            port = port,
            dispatcher = dispatcher
        )
    )
}
