package com.jefferyforbes.flowdebugger.server

import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore

/**
 * Shared JVM loopback HTTP/1.1 DevServer socket host for Android and Desktop targets.
 */
internal object JvmLoopbackDevServer {

    private const val ACCEPT_ERROR_BACKOFF_MS = 50L
    private const val MAX_CONSECUTIVE_ACCEPT_ERRORS = 16
    private const val MAX_CONCURRENT_CLIENTS = 16
    private val secureRandom = SecureRandom()

    class Handle internal constructor(
        val port: Int,
        val token: String,
        val discoveryPath: String?,
        private val serverSocket: ServerSocket,
        private val job: Job,
        private val scope: CoroutineScope,
        private val running: AtomicBoolean,
        private val onStop: () -> Unit = {}
    ) {
        val isRunning: Boolean
            get() = running.get() && !serverSocket.isClosed

        fun stop() {
            if (!running.compareAndSet(true, false)) return
            runCatching { serverSocket.close() }
            job.cancel()
            scope.cancel()
            onStop()
        }
    }

    fun start(
        port: Int,
        discoveryWriter: (boundPort: Int, token: String) -> String? = { _, _ -> null },
        onStop: (discoveryPath: String?) -> Unit = {},
        dispatcher: CoroutineDispatcher? = null
    ): Handle {
        val loopback = InetAddress.getByName("127.0.0.1")
        val serverSocket = ServerSocket(port.coerceAtLeast(0), 50, loopback)
        val boundPort = serverSocket.localPort
        val token = generateTokenHex()
        val discoveryPath = try {
            discoveryWriter(boundPort, token)
        } catch (t: Throwable) {
            runCatching { serverSocket.close() }
            throw t
        }
        val running = AtomicBoolean(true)
        val ioDispatcher = dispatcher ?: Dispatchers.IO
        val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
        val clientGate = Semaphore(MAX_CONCURRENT_CLIENTS)
        val stopCallback = { onStop(discoveryPath) }

        val acceptJob = scope.launch(start = CoroutineStart.ATOMIC) {
            runAcceptLoop(serverSocket, token, running, clientGate, stopCallback)
        }

        return Handle(
            port = boundPort,
            token = token,
            discoveryPath = discoveryPath,
            serverSocket = serverSocket,
            job = acceptJob,
            scope = scope,
            running = running,
            onStop = stopCallback
        )
    }

    private suspend fun CoroutineScope.runAcceptLoop(
        serverSocket: ServerSocket,
        token: String,
        running: AtomicBoolean,
        clientGate: Semaphore,
        onStop: () -> Unit
    ) {
        var consecutiveErrors = 0
        try {
            while (isActive && running.get() && !serverSocket.isClosed) {
                val client = acceptNextClient(serverSocket, running)
                if (client != null) {
                    consecutiveErrors = 0
                    dispatchAcceptedClient(client, token, clientGate)
                    continue
                }
                if (!running.get() || serverSocket.isClosed) break
                if (++consecutiveErrors >= MAX_CONSECUTIVE_ACCEPT_ERRORS) break
                delay(ACCEPT_ERROR_BACKOFF_MS)
            }
        } finally {
            running.set(false)
            runCatching { serverSocket.close() }
            onStop()
        }
    }

    private suspend fun CoroutineScope.dispatchAcceptedClient(
        client: Socket,
        token: String,
        clientGate: Semaphore
    ) {
        var permitAcquired = false
        var launchedJob: Job? = null
        try {
            clientGate.acquire()
            permitAcquired = true
            launchedJob = launch(start = CoroutineStart.ATOMIC) {
                try {
                    handleClientSocket(client, token)
                } finally {
                    runCatching { client.close() }
                    clientGate.release()
                }
            }
        } finally {
            if (launchedJob == null) {
                runCatching { client.close() }
                if (permitAcquired) clientGate.release()
            }
        }
    }

    private fun acceptNextClient(serverSocket: ServerSocket, running: AtomicBoolean): Socket? =
        try {
            serverSocket.accept()
        } catch (_: SocketException) {
            running.set(false)
            null
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }

    private const val MAX_REQUESTS_PER_CONN = 100

    private suspend fun handleClientSocket(socket: Socket, expectedToken: String) {
        socket.use { client ->
            try {
                client.soTimeout = 5000
                client.tcpNoDelay = true
                val input = client.getInputStream()
                val out = client.getOutputStream()
                val frameReader = BufferedFrameReader { buf -> input.read(buf) }
                var requestsServed = 0
                while (requestsServed < MAX_REQUESTS_PER_CONN) {
                    if (!serveClientFrame(frameReader, out, expectedToken)) break
                    requestsServed++
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                // Client socket error or timeout; connection closes cleanly
            }
        }
    }

    private suspend fun serveClientFrame(
        frameReader: BufferedFrameReader,
        out: OutputStream,
        expectedToken: String
    ): Boolean {
        frameReader.beginFrame()
        val (responseBytes, keepAlive) = DevServerRouter.handleConnectionFrameSuspend(
            reader = frameReader,
            expectedToken = expectedToken
        )
        if (!frameReader.sawBytesInCurrentFrame) return false
        out.write(responseBytes)
        out.flush()
        return keepAlive
    }

    private fun generateTokenHex(byteCount: Int = 24): String {
        val raw = ByteArray(byteCount)
        secureRandom.nextBytes(raw)
        return DevServerRouter.formatHex(raw)
    }
}
