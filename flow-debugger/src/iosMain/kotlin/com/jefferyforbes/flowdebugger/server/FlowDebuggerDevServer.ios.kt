@file:OptIn(
    ExperimentalForeignApi::class,
    ExperimentalNativeApi::class,
    BetaInteropApi::class
)

package com.jefferyforbes.flowdebugger.server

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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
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
import platform.posix.POLLIN
import platform.posix.SOCK_STREAM
import platform.posix.SOL_SOCKET
import platform.posix.SO_REUSEADDR
import platform.posix.accept
import platform.posix.arc4random_buf
import platform.posix.bind
import platform.posix.close
import platform.posix.getpid
import platform.posix.getsockname
import platform.posix.listen
import platform.posix.poll
import platform.posix.pollfd
import platform.posix.recv
import platform.posix.send
import platform.posix.setsockopt
import platform.posix.sockaddr
import platform.posix.sockaddr_in
import platform.posix.socket
import platform.posix.socklen_tVar

actual object FlowDebuggerDevServer {

    actual class Handle internal constructor(
        actual val port: Int,
        actual val token: String,
        actual val discoveryPath: String?,
        private val serverFd: Int,
        private val job: Job,
        private val runningFlag: AtomicInt
    ) {
        actual val isRunning: Boolean
            get() = runningFlag.value == 1

        actual fun stop() {
            if (!runningFlag.compareAndSet(1, 0)) return
            if (serverFd >= 0) {
                close(serverFd)
            }
            job.cancel()
            discoveryPath?.let { path ->
                runCatching { NSFileManager.defaultManager.removeItemAtPath(path, null) }
            }
        }
    }

    private const val HEX_CHARS = "0123456789abcdef"

    actual fun start(
        port: Int,
        discoveryId: String?,
        dispatcher: CoroutineDispatcher?
    ): Handle {
        val serverFd = socket(AF_INET, SOCK_STREAM, 0)
        require(serverFd >= 0) { "Failed to create iOS DevServer socket" }

        val boundPort = bindAndListen(serverFd, port.coerceAtLeast(0))
        val token = generateTokenHex()
        val discoveryPath = writeIosDiscoveryFile(boundPort, token, discoveryId)
        val runningFlag = AtomicInt(1)
        val serverDispatcher = dispatcher ?: Dispatchers.Default
        val scope = CoroutineScope(SupervisorJob() + serverDispatcher)

        val acceptJob = scope.launch {
            while (isActive && runningFlag.value == 1) {
                if (!pollReadable(serverFd, timeoutMs = 100)) continue
                val clientFd = accept(serverFd, null, null)
                if (clientFd < 0) continue
                try {
                    handleClientFd(clientFd, token)
                } finally {
                    close(clientFd)
                }
            }
        }

        return Handle(boundPort, token, discoveryPath, serverFd, acceptJob, runningFlag)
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

    private fun handleClientFd(clientFd: Int, expectedToken: String) {
        val responseBytes = DevServerRouter.handleRawBytes(
            readChunk = { buf -> readFromFd(clientFd, buf) },
            expectedToken = expectedToken
        )
        writeAllToFd(clientFd, responseBytes)
    }

    private fun readFromFd(fd: Int, buffer: ByteArray): Int {
        if (buffer.isEmpty()) return 0
        return buffer.usePinned { pinned ->
            recv(fd, pinned.addressOf(0), buffer.size.convert(), 0).toInt()
        }
    }

    private fun writeAllToFd(fd: Int, bytes: ByteArray) {
        var offset = 0
        bytes.usePinned { pinned ->
            while (offset < bytes.size) {
                val sent = send(fd, pinned.addressOf(offset), (bytes.size - offset).convert(), 0).toInt()
                if (sent <= 0) break
                offset += sent
            }
        }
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
        val out = StringBuilder(byteCount * 2)
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            out.append(HEX_CHARS[v ushr 4])
            out.append(HEX_CHARS[v and 0x0F])
        }
        return out.toString()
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
