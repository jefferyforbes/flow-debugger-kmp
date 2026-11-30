package com.jefferyforbes.flowdebugger.server

import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

actual object FlowDebuggerDevServer {

    actual class Handle internal constructor(
        actual val port: Int,
        actual val token: String,
        actual val discoveryPath: String?,
        private val serverSocket: ServerSocket,
        private val job: Job,
        private val running: AtomicBoolean
    ) {
        actual val isRunning: Boolean
            get() = running.get() && !serverSocket.isClosed

        actual fun stop() {
            if (!running.compareAndSet(true, false)) return
            runCatching { serverSocket.close() }
            job.cancel()
            discoveryPath?.let { path -> runCatching { File(path).delete() } }
        }
    }

    private const val HEX_CHARS = "0123456789abcdef"
    private val secureRandom = SecureRandom()

    actual fun start(
        port: Int,
        discoveryId: String?,
        dispatcher: CoroutineDispatcher?
    ): Handle {
        val loopback = InetAddress.getByName("127.0.0.1")
        val serverSocket = ServerSocket(port.coerceAtLeast(0), 50, loopback)
        val boundPort = serverSocket.localPort
        val token = generateTokenHex()
        val discoveryPath = writeDesktopDiscoveryFile(boundPort, token, discoveryId)
        val running = AtomicBoolean(true)
        val ioDispatcher = dispatcher ?: Dispatchers.IO
        val scope = CoroutineScope(SupervisorJob() + ioDispatcher)

        val acceptJob = scope.launch {
            while (isActive && running.get() && !serverSocket.isClosed) {
                val client = try {
                    serverSocket.accept()
                } catch (_: SocketException) {
                    break
                } catch (_: Throwable) {
                    continue
                }
                launch { handleClientSocket(client, token) }
            }
        }

        return Handle(boundPort, token, discoveryPath, serverSocket, acceptJob, running)
    }

    private fun handleClientSocket(socket: Socket, expectedToken: String) {
        socket.use { client ->
            runCatching {
                client.soTimeout = 5000
                val input = client.getInputStream()
                val responseBytes = DevServerRouter.handleRawBytes(
                    readChunk = { buf -> input.read(buf) },
                    expectedToken = expectedToken
                )
                val out = client.getOutputStream()
                out.write(responseBytes)
                out.flush()
            }
        }
    }

    private fun generateTokenHex(byteCount: Int = 24): String {
        val raw = ByteArray(byteCount)
        secureRandom.nextBytes(raw)
        val out = StringBuilder(byteCount * 2)
        for (b in raw) {
            val v = b.toInt() and 0xFF
            out.append(HEX_CHARS[v ushr 4])
            out.append(HEX_CHARS[v and 0x0F])
        }
        return out.toString()
    }

    private fun writeDesktopDiscoveryFile(port: Int, token: String, discoveryId: String?): String? {
        val home = System.getProperty("user.home")?.takeIf { it.isNotBlank() } ?: return null
        val dir = File(home, ".flow-debugger/instances")
        dir.mkdirs()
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
        file.writeText(payload, StandardCharsets.UTF_8)
        runCatching {
            Files.setPosixFilePermissions(file.toPath(), PosixFilePermissions.fromString("rw-------"))
        }
        return file.absolutePath
    }
}
