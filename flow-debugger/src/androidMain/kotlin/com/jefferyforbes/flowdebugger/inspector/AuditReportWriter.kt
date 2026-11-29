package com.jefferyforbes.flowdebugger.inspector

import android.app.Activity
import android.content.Context
import android.util.Log
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Serializes chunked Logcat emission and atomic disk persistence for layout audit reports.
 */
internal object AuditReportWriter {

    private const val TAG = "FLOW_DEBUGGER_AUDIT"
    private const val AUDIT_FILE_PATH = "/data/local/tmp/layout_audit.json"
    private const val REQ_AUDIT_FILE_PREFIX = "fd_audit_"
    private const val STALE_REQ_AUDIT_MAX_AGE_MS = 60_000L
    private val REQ_ID_SAFE_REGEX = Regex("^[A-Za-z0-9_-]{4,64}$")

    private val auditIoSupervisor = SupervisorJob()
    private val auditIoScope = CoroutineScope(Dispatchers.IO + auditIoSupervisor)

    @Volatile
    var auditIoDispatcher: CoroutineDispatcher = Dispatchers.IO

    private val auditIoMutex = Mutex()
    private val auditSeq = AtomicLong(0L)

    @Volatile
    private var lastAuditIoJob: Job? = null

    fun dispatchAuditOutputAsync(
        activity: Activity,
        jsonString: String,
        emitLogcat: Boolean = true
    ) {
        val externalDir = try {
            activity.getExternalFilesDir(null)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        val internalDir = try {
            activity.filesDir
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        val seq = auditSeq.incrementAndGet()
        lastAuditIoJob = auditIoScope.launch(auditIoDispatcher) {
            auditIoMutex.withLock {
                if (seq != auditSeq.get()) return@withLock
                if (emitLogcat) {
                    logAuditJsonChunked(jsonString)
                }
                if (seq != auditSeq.get()) return@withLock
                writeAuditReportToDisk(externalDir, internalDir, jsonString)
            }
        }
    }

    internal fun writeReqScopedAuditFile(
        context: Context,
        reqId: String,
        jsonString: String
    ): File? {
        if (!REQ_ID_SAFE_REGEX.matches(reqId)) return null
        val filesDir = try {
            context.filesDir
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        } ?: return null
        val fileName = "$REQ_AUDIT_FILE_PREFIX$reqId.json"
        val target = File(filesDir, fileName)
        if (isSymlink(target)) return null
        pruneStaleReqScopedFiles(filesDir)
        writeAtomicallySafely(
            targetFile = target,
            content = jsonString,
            restrictToOwnerOnly = true,
            allowFallback = false
        )
        return target.takeIf { isSafeExistingRegularTarget(it) }
    }

    private fun pruneStaleReqScopedFiles(filesDir: File) {
        val cutoff = System.currentTimeMillis() - STALE_REQ_AUDIT_MAX_AGE_MS
        val children = try {
            filesDir.listFiles()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        } ?: return
        for (child in children) {
            pruneSingleStaleReqFile(child, cutoff)
        }
    }

    private fun pruneSingleStaleReqFile(child: File, cutoff: Long) {
        val isReqJson = child.name.startsWith(REQ_AUDIT_FILE_PREFIX) && child.name.endsWith(".json")
        if (!isReqJson || child.lastModified() !in 1L until cutoff || isSymlink(child)) return
        try {
            if (!child.delete()) {
                Log.w(TAG, "Failed to prune stale audit spillover file: ${child.name}")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Ignore deletion failures during best-effort cleanup
        }
    }

    fun awaitAuditIoForTesting() {
        runBlocking {
            lastAuditIoJob?.join()
            for (child in auditIoSupervisor.children.toList()) {
                child.join()
            }
        }
    }

    fun shutdown() {
        auditIoSupervisor.cancelChildren()
        lastAuditIoJob = null
    }

    fun resetForTesting() {
        shutdown()
        auditIoDispatcher = Dispatchers.IO
    }

    fun atomicTempPrefix(fileName: String): String {
        return if (fileName.length >= 2) "$fileName." else "audit_$fileName."
    }

    private fun isSymlink(file: File): Boolean {
        return try {
            Files.isSymbolicLink(file.toPath())
        } catch (_: LinkageError) {
            isSymlinkByCanonicalPath(file)
        } catch (_: UnsupportedOperationException) {
            isSymlinkByCanonicalPath(file)
        } catch (_: IOException) {
            true
        } catch (_: SecurityException) {
            true
        }
    }

    private fun isSymlinkByCanonicalPath(file: File): Boolean {
        return try {
            val parent = file.parentFile ?: file.absoluteFile.parentFile
            val canonicalParent = parent?.canonicalFile ?: return true
            val expectedPath = File(canonicalParent, file.name).path
            file.canonicalPath != expectedPath
        } catch (_: IOException) {
            true
        } catch (_: SecurityException) {
            true
        }
    }

    private fun isSafeExistingRegularTarget(targetFile: File): Boolean {
        if (isSymlink(targetFile)) return false
        return try {
            Files.isRegularFile(targetFile.toPath(), LinkOption.NOFOLLOW_LINKS)
        } catch (_: LinkageError) {
            targetFile.exists() && targetFile.isFile
        } catch (_: UnsupportedOperationException) {
            targetFile.exists() && targetFile.isFile
        } catch (_: IOException) {
            false
        } catch (_: SecurityException) {
            false
        }
    }

    private fun createRestrictedTempFile(parent: File?, prefix: String, restrictToOwnerOnly: Boolean): File {
        val tempFile = File.createTempFile(prefix, ".tmp", parent)
        if (restrictToOwnerOnly) {
            val permsApplied = tempFile.setReadable(false, false) &&
                tempFile.setReadable(true, true) &&
                tempFile.setWritable(false, false) &&
                tempFile.setWritable(true, true)
            if (!permsApplied) {
                runCatching { Log.w(TAG, "Unable to restrict audit temp file permissions") }
            }
        }
        return tempFile
    }

    fun writeAtomicallySafely(
        targetFile: File,
        content: String,
        restrictToOwnerOnly: Boolean = true,
        allowFallback: Boolean = true
    ) {
        if (isSymlink(targetFile)) return
        var tempFile: File? = null
        try {
            val parent = targetFile.parentFile ?: targetFile.absoluteFile.parentFile
            tempFile = createRestrictedTempFile(parent, atomicTempPrefix(targetFile.name), restrictToOwnerOnly)
            commitTempReportFile(tempFile, targetFile, content, allowFallback)
        } catch (e: CancellationException) {
            throw e
        } catch (_: IOException) {
            if (allowFallback) writeFallbackBestEffort(targetFile, content)
        } catch (_: SecurityException) {
            if (allowFallback) writeFallbackBestEffort(targetFile, content)
        } finally {
            cleanupTempFile(tempFile)
        }
    }

    private fun commitTempReportFile(
        tempFile: File,
        targetFile: File,
        content: String,
        allowFallback: Boolean
    ) {
        tempFile.writeText(content)
        if (isSymlink(targetFile)) return
        if (!tempFile.renameTo(targetFile) && allowFallback) {
            writeFallbackBestEffort(targetFile, content)
        }
    }

    private fun cleanupTempFile(tempFile: File?) {
        if (tempFile != null && tempFile.exists() && !tempFile.delete()) {
            tempFile.deleteOnExit()
        }
    }

    private fun logAuditJsonChunked(jsonString: String) {
        try {
            val maxLineLength = 3500
            var lineStart = 0
            val len = jsonString.length
            while (lineStart < len) {
                val nl = jsonString.indexOf('\n', lineStart)
                val lineEnd = if (nl >= 0) nl else len
                logLineChunks(jsonString, lineStart, lineEnd, maxLineLength)
                lineStart = if (nl >= 0) nl + 1 else len
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: RuntimeException) {
            println(jsonString)
        }
    }

    private fun logLineChunks(jsonString: String, lineStart: Int, lineEnd: Int, maxLineLength: Int) {
        var pos = lineStart
        while (pos < lineEnd) {
            val end = minOf(pos + maxLineLength, lineEnd)
            Log.i(TAG, jsonString.substring(pos, end))
            pos = end
        }
    }

    private fun writeAuditReportToDisk(externalDir: File?, internalDir: File?, jsonString: String) {
        if (externalDir != null && externalDir.path.isNotBlank()) {
            writeAtomicallySafely(File(externalDir, "layout_audit.json"), jsonString, restrictToOwnerOnly = false)
        }
        if (internalDir != null && internalDir.path.isNotBlank()) {
            writeAtomicallySafely(File(internalDir, "layout_audit.json"), jsonString, restrictToOwnerOnly = true)
        }
        writeTmpAuditFileIfPermitted(jsonString)
    }

    private fun writeTmpAuditFileIfPermitted(jsonString: String) {
        try {
            val tmpFile = File(AUDIT_FILE_PATH)
            if (isSymlink(tmpFile)) return
            val parent = tmpFile.parentFile
            val canWriteToTmp = (parent != null && parent.exists() && parent.canWrite()) ||
                (isSafeExistingRegularTarget(tmpFile) && tmpFile.canWrite())
            if (canWriteToTmp) {
                writeAtomicallySafely(tmpFile, jsonString, restrictToOwnerOnly = false, allowFallback = false)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Best effort file write on device; inaccessible on non-rooted Android 10+
        }
    }

    private fun writeFallbackBestEffort(targetFile: File, content: String) {
        if (!isSafeExistingRegularTarget(targetFile)) return
        try {
            targetFile.writeText(content)
        } catch (nested: CancellationException) {
            throw nested
        } catch (_: IOException) {
            // Best effort
        } catch (_: SecurityException) {
            // Best effort
        }
    }
}
