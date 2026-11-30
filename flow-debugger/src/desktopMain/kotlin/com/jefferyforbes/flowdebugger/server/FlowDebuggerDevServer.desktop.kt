package com.jefferyforbes.flowdebugger.server

import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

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
            discoveryWriter = { boundPort, token -> writeDesktopDiscoveryFile(boundPort, token, discoveryId) },
            onStop = { discoveryPath ->
                discoveryPath?.let { path -> runCatching { File(path).delete() } }
            },
            dispatcher = dispatcher
        )
    )

    private fun writeDesktopDiscoveryFile(port: Int, token: String, discoveryId: String?): String? {
        val home = System.getProperty("user.home")?.takeIf { it.isNotBlank() } ?: return null
        val dir = File(home, ".flow-debugger/instances")
        if (!dir.exists() && !dir.mkdirs() && !dir.isDirectory) return null
        val pid = ProcessHandle.current().pid()
        val safeId = discoveryId?.replace(Regex("[^A-Za-z0-9._-]"), "_")?.takeIf { it.isNotBlank() }
        val fileName = if (safeId != null) "${safeId}_$pid.json" else "$pid.json"
        val file = File(dir, fileName)
        val payload = buildJsonObject {
            put("port", port)
            put("token", token)
            put("pid", pid)
            put("platform", "desktop")
            safeId?.let { put("id", it) }
        }.toString()
        val tempPath = runCatching {
            val perms = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))
            Files.createTempFile(dir.toPath(), ".tmp_", ".json", perms)
        }.getOrElse {
            Files.createTempFile(dir.toPath(), ".tmp_", ".json")
        }
        try {
            Files.writeString(tempPath, payload, StandardCharsets.UTF_8)
            try {
                Files.move(tempPath, file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tempPath, file.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } catch (t: Throwable) {
            runCatching { Files.deleteIfExists(tempPath) }
            throw t
        }
        return file.absolutePath
    }
}
