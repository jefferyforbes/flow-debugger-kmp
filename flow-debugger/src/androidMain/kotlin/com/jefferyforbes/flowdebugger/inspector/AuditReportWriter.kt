package com.jefferyforbes.flowdebugger.inspector

import android.app.Activity
import android.util.Log
import java.io.File
import java.io.IOException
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

    private val auditIoSupervisor = SupervisorJob()
    private val auditIoScope = CoroutineScope(Dispatchers.IO + auditIoSupervisor)

    @Volatile
    var auditIoDispatcher: CoroutineDispatcher = Dispatchers.IO

    private val auditIoMutex = Mutex()
    private val auditSeq = AtomicLong(0L)

    @Volatile
    private var lastAuditIoJob: Job? = null

    fun dispatchAuditOutputAsync(activity: Activity, jsonString: String) {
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
                logAuditJsonChunked(jsonString)
                if (seq != auditSeq.get()) return@withLock
                writeAuditReportToDisk(externalDir, internalDir, jsonString)
            }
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

    fun writeAtomicallySafely(targetFile: File, content: String) {
        var tempFile: File? = null
        try {
            val parent = targetFile.parentFile ?: targetFile.absoluteFile.parentFile
            val prefix = atomicTempPrefix(targetFile.name)
            tempFile = File.createTempFile(prefix, ".tmp", parent).apply {
                setReadable(false, false)
                setReadable(true, true)
                setWritable(false, false)
                setWritable(true, true)
            }
            tempFile.writeText(content)
            if (!tempFile.renameTo(targetFile)) {
                targetFile.writeText(content)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: IOException) {
            writeFallbackBestEffort(targetFile, content)
        } catch (_: SecurityException) {
            writeFallbackBestEffort(targetFile, content)
        } finally {
            if (tempFile != null && tempFile.exists()) {
                tempFile.delete()
            }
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
            writeAtomicallySafely(File(externalDir, "layout_audit.json"), jsonString)
        }
        if (internalDir != null && internalDir.path.isNotBlank()) {
            writeAtomicallySafely(File(internalDir, "layout_audit.json"), jsonString)
        }
        writeTmpAuditFileIfPermitted(jsonString)
    }

    private fun writeTmpAuditFileIfPermitted(jsonString: String) {
        try {
            val tmpFile = File(AUDIT_FILE_PATH)
            val parent = tmpFile.parentFile
            val canWriteToTmp = (parent != null && parent.exists() && parent.canWrite()) ||
                (tmpFile.exists() && tmpFile.canWrite())
            if (canWriteToTmp) {
                writeAtomicallySafely(tmpFile, jsonString)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Best effort file write on device; inaccessible on non-rooted Android 10+
        }
    }

    private fun writeFallbackBestEffort(targetFile: File, content: String) {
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
