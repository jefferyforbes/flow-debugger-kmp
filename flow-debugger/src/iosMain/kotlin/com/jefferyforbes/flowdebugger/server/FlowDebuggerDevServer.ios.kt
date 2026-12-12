@file:OptIn(
    ExperimentalForeignApi::class,
    ExperimentalNativeApi::class,
    BetaInteropApi::class
)

package com.jefferyforbes.flowdebugger.server

import com.jefferyforbes.flowdebugger.controller.PlatformLock
import kotlin.concurrent.AtomicInt
import kotlin.experimental.ExperimentalNativeApi
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import platform.Foundation.NSBundle
import platform.Foundation.NSDocumentDirectory
import platform.Foundation.NSFileManager
import platform.Foundation.NSString
import platform.Foundation.NSURL
import platform.Foundation.NSUTF8StringEncoding
import platform.Foundation.NSUserDomainMask
import platform.Foundation.create
import platform.Foundation.writeToFile
import platform.posix.AF_INET
import platform.posix.EINTR
import platform.posix.POLLIN
import platform.posix.SHUT_RDWR
import platform.posix.SOCK_STREAM
import platform.posix.SOL_SOCKET
import platform.posix.SO_NOSIGPIPE
import platform.posix.SO_RCVTIMEO
import platform.posix.SO_REUSEADDR
import platform.posix.SO_SNDTIMEO
import platform.posix.accept
import platform.posix.arc4random_buf
import platform.posix.bind
import platform.posix.close
import platform.posix.errno
import platform.posix.getpid
import platform.posix.getsockname
import platform.posix.listen
import platform.posix.poll
import platform.posix.pollfd
import platform.posix.recv
import platform.posix.send
import platform.posix.setsockopt
import platform.posix.shutdown
import platform.posix.sockaddr
import platform.posix.sockaddr_in
import platform.posix.socket
import platform.posix.socklen_tVar
import platform.posix.timeval

actual object FlowDebuggerDevServer {

    internal class ServerSocketGuard(private val serverFd: Int) {
        private val lock = PlatformLock()
        private var closed = false

        fun shutdownActive() {
            lock.withLock {
                if (!closed && serverFd >= 0) {
                    shutdown(serverFd, SHUT_RDWR)
                }
            }
        }

        fun closeOnce() {
            lock.withLock {
                if (!closed && serverFd >= 0) {
                    closed = true
                    close(serverFd)
                }
            }
        }
    }

    actual class Handle internal constructor(
        actual val port: Int,
        actual val token: String,
        actual val discoveryPath: String?,
        private val socketGuard: ServerSocketGuard,
        private val job: Job,
        private val scope: CoroutineScope,
        private val runningFlag: AtomicInt
    ) {
        actual val isRunning: Boolean
            get() = runningFlag.value == 1

        actual fun stop() {
            if (!runningFlag.compareAndSet(1, 0)) return
            socketGuard.shutdownActive()
            job.cancel()
            scope.cancel()
            discoveryPath?.let { path ->
                runCatching { NSFileManager.defaultManager.removeItemAtPath(path, null) }
            }
        }
    }

    private const val MAX_CONCURRENT_CLIENTS = 16
    private const val CLIENT_TIMEOUT_SEC = 5L

    actual fun start(
        port: Int,
        discoveryId: String?,
        dispatcher: CoroutineDispatcher?
    ): Handle {
        val serverFd = socket(AF_INET, SOCK_STREAM, 0)
        require(serverFd >= 0) { "Failed to create iOS DevServer socket" }
        val socketGuard = ServerSocketGuard(serverFd)

        return try {
            configureNoSigpipe(serverFd)
            val boundPort = bindAndListen(serverFd, port.coerceAtLeast(0))
            val token = generateTokenHex()
            val discoveryPath = writeIosDiscoveryFile(boundPort, token, discoveryId)
            val runningFlag = AtomicInt(1)
            val serverDispatcher = dispatcher ?: Dispatchers.IO
            val scope = CoroutineScope(SupervisorJob() + serverDispatcher)
            val clientGate = Semaphore(MAX_CONCURRENT_CLIENTS)

            val acceptJob = scope.launch(start = CoroutineStart.ATOMIC) {
                try {
                    while (isActive && runningFlag.value == 1) {
                        if (!pollReadable(serverFd, timeoutMs = 100)) continue
                        clientGate.acquire()
                        acceptAndDispatchClient(serverFd, token, clientGate)
                    }
                } finally {
                    runningFlag.value = 0
                    socketGuard.closeOnce()
                }
            }

            Handle(boundPort, token, discoveryPath, socketGuard, acceptJob, scope, runningFlag)
        } catch (t: Throwable) {
            socketGuard.closeOnce()
            throw t
        }
    }

    private fun CoroutineScope.acceptAndDispatchClient(
        serverFd: Int,
        token: String,
        clientGate: Semaphore
    ) {
        var clientFd = -1
        var launchedJob: Job? = null
        try {
            clientFd = accept(serverFd, null, null)
            if (clientFd >= 0) {
                configureClientSocket(clientFd)
                val acceptedFd = clientFd
                launchedJob = launch(start = CoroutineStart.ATOMIC) {
                    try {
                        handleClientFd(acceptedFd, token)
                    } finally {
                        close(acceptedFd)
                        clientGate.release()
                    }
                }
                clientFd = -1
            }
        } finally {
            if (launchedJob == null) {
                if (clientFd >= 0) close(clientFd)
                clientGate.release()
            }
        }
    }

    private fun bindAndListen(serverFd: Int, requestedPort: Int): Int = memScoped {
        val reuse = alloc<kotlinx.cinterop.IntVar>()
        reuse.value = 1
        setsockopt(serverFd, SOL_SOCKET, SO_REUSEADDR, reuse.ptr, sizeOf<kotlinx.cinterop.IntVar>().convert())

        val addr = alloc<sockaddr_in>()
        addr.sin_len = sizeOf<sockaddr_in>().toUByte()
        addr.sin_family = AF_INET.convert()
        addr.sin_port = toNetworkUShort(requestedPort)
        addr.sin_addr.s_addr = if (Platform.isLittleEndian) 0x0100007Fu else 0x7F000001u

        val bindResult = bind(serverFd, addr.ptr.reinterpret<sockaddr>(), sizeOf<sockaddr_in>().convert())
        require(bindResult == 0) { "Failed to bind 127.0.0.1:$requestedPort" }
        require(listen(serverFd, 16) == 0) { "Failed to listen on loopback DevServer socket" }

        val boundAddr = alloc<sockaddr_in>()
        val len = alloc<socklen_tVar>()
        len.value = sizeOf<sockaddr_in>().convert()
        val sockNameRc = getsockname(serverFd, boundAddr.ptr.reinterpret<sockaddr>(), len.ptr)
        require(sockNameRc == 0) { "getsockname failed" }
        fromNetworkUShort(boundAddr.sin_port)
    }

    private fun pollReadable(fd: Int, timeoutMs: Int): Boolean = memScoped {
        val pfd = alloc<pollfd>()
        pfd.fd = fd
        pfd.events = POLLIN.convert()
        pfd.revents = 0
        poll(pfd.ptr, 1.convert(), timeoutMs) > 0 && (pfd.revents.toInt() and POLLIN) != 0
    }

    private fun configureNoSigpipe(fd: Int) = memScoped {
        val flag = alloc<kotlinx.cinterop.IntVar>()
        flag.value = 1
        setsockopt(fd, SOL_SOCKET, SO_NOSIGPIPE, flag.ptr, sizeOf<kotlinx.cinterop.IntVar>().convert())
    }

    private fun configureClientSocket(fd: Int) = memScoped {
        configureNoSigpipe(fd)
        val tv = alloc<timeval>()
        tv.tv_sec = CLIENT_TIMEOUT_SEC
        tv.tv_usec = 0
        setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, tv.ptr, sizeOf<timeval>().convert())
        setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, tv.ptr, sizeOf<timeval>().convert())
    }

    private const val MAX_REQUESTS_PER_CONN = 100

    private suspend fun handleClientFd(clientFd: Int, expectedToken: String) {
        val frameReader = BufferedFrameReader { buf -> readFromFd(clientFd, buf) }
        var requestsServed = 0
        while (requestsServed < MAX_REQUESTS_PER_CONN) {
            if (requestsServed > 0 &&
                !frameReader.hasBufferedBytes() &&
                !pollReadable(clientFd, (CLIENT_TIMEOUT_SEC * 1000).toInt())
            ) {
                break
            }
            if (!serveClientFrame(frameReader, clientFd, expectedToken)) break
            requestsServed++
        }
    }

    private suspend fun serveClientFrame(
        frameReader: BufferedFrameReader,
        clientFd: Int,
        expectedToken: String
    ): Boolean {
        frameReader.beginFrame()
        val (responseBytes, keepAlive) = DevServerRouter.handleConnectionFrameSuspend(
            reader = frameReader,
            expectedToken = expectedToken,
            allowKeepAlive = true
        )
        if (!frameReader.sawBytesInCurrentFrame) return false
        return writeAllToFd(clientFd, responseBytes) && keepAlive
    }

    private fun readFromFd(fd: Int, buffer: ByteArray): Int {
        if (buffer.isEmpty()) return 0
        return buffer.usePinned { pinned ->
            while (true) {
                val n = recv(fd, pinned.addressOf(0), buffer.size.convert(), 0).toInt()
                if (n < 0 && errno == EINTR) continue
                return@usePinned n
            }
            -1
        }
    }

    private fun writeAllToFd(fd: Int, bytes: ByteArray): Boolean {
        var offset = 0
        bytes.usePinned { pinned ->
            while (offset < bytes.size) {
                val sent = send(fd, pinned.addressOf(offset), (bytes.size - offset).convert(), 0).toInt()
                if (sent < 0) {
                    if (errno == EINTR) continue
                    break
                }
                if (sent == 0) break
                offset += sent
            }
        }
        return offset == bytes.size
    }

    private fun toNetworkUShort(value: Int): UShort {
        val v = value and 0xFFFF
        return if (Platform.isLittleEndian) {
            (((v and 0xFF) shl 8) or ((v ushr 8) and 0xFF)).toUShort()
        } else {
            v.toUShort()
        }
    }

    private fun fromNetworkUShort(networkValue: UShort): Int {
        val v = networkValue.toInt() and 0xFFFF
        return if (Platform.isLittleEndian) {
            ((v and 0xFF) shl 8) or ((v ushr 8) and 0xFF)
        } else {
            v
        }
    }

    private fun generateTokenHex(byteCount: Int = 24): String {
        val bytes = ByteArray(byteCount)
        bytes.usePinned { pinned ->
            arc4random_buf(pinned.addressOf(0), byteCount.convert())
        }
        return DevServerRouter.formatHex(bytes)
    }

    private fun writeIosDiscoveryFile(port: Int, token: String, discoveryId: String?): String? {
        val dirs = NSFileManager.defaultManager.URLsForDirectory(NSDocumentDirectory, NSUserDomainMask)
        val docUrl = dirs.firstOrNull() as? NSURL ?: return null
        val basePath = docUrl.path ?: return null
        val filePath = "$basePath/flow_debugger_devserver.json"
        val bundleId = NSBundle.mainBundle.bundleIdentifier
        val payload = buildJsonObject {
            put("port", port)
            put("token", token)
            put("pid", getpid())
            put("platform", "ios")
            bundleId?.let { put("bundle_id", it) }
            discoveryId?.let { put("id", it) }
        }.toString()
        val nsText = NSString.create(string = payload)
        return if (nsText.writeToFile(filePath, atomically = true, encoding = NSUTF8StringEncoding, error = null)) {
            filePath
        } else {
            null
        }
    }
}
