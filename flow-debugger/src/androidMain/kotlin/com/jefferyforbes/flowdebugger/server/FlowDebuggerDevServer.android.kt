package com.jefferyforbes.flowdebugger.server

import java.io.File
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

actual object FlowDebuggerDevServer {

    private const val DISCOVERY_FILE_NAME = "flow_debugger_devserver.json"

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

    internal fun startWithDiscoveryDir(
        filesDir: File,
        packageName: String,
        port: Int = 0,
        dispatcher: CoroutineDispatcher? = null
    ): Handle = Handle(
        JvmLoopbackDevServer.start(
            port = port,
            discoveryWriter = { boundPort, token ->
                writeAndroidDiscoveryFile(filesDir, packageName, boundPort, token)
            },
            onStop = { discoveryPath ->
                discoveryPath?.let { path -> runCatching { File(path).delete() } }
            },
            dispatcher = dispatcher
        )
    )

    private fun writeAndroidDiscoveryFile(
        filesDir: File,
        packageName: String,
        port: Int,
        token: String
    ): String? {
        if (!filesDir.exists() && !filesDir.mkdirs() && !filesDir.isDirectory) return null
        val target = File(filesDir, DISCOVERY_FILE_NAME)
        val temp = File(filesDir, ".$DISCOVERY_FILE_NAME.tmp")
        val payload = buildJsonObject {
            put("port", port)
            put("token", token)
            put("package", packageName)
            put("pid", android.os.Process.myPid())
            put("platform", "android")
        }.toString()
        return try {
            temp.writeText(payload, Charsets.UTF_8)
            temp.setReadable(false, false)
            temp.setReadable(true, true)
            temp.setWritable(false, false)
            temp.setWritable(true, true)
            if (!temp.renameTo(target)) {
                target.writeText(payload, Charsets.UTF_8)
                target.setReadable(false, false)
                target.setReadable(true, true)
                target.setWritable(false, false)
                target.setWritable(true, true)
                temp.delete()
            }
            target.absolutePath
        } catch (_: Throwable) {
            runCatching { temp.delete() }
            null
        }
    }
}
