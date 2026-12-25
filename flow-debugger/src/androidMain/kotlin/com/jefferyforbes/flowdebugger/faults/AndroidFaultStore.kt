package com.jefferyforbes.flowdebugger.faults

import android.os.StrictMode
import java.io.File
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.serialization.json.Json

/**
 * Persists and restores [FaultRegistry] snapshots in app-private storage so cold-start
 * fault injection rules survive `am force-stop` on debuggable Android builds.
 */
internal object AndroidFaultStore {

    internal const val FAULT_FILE_NAME = "flow_debugger_persisted_faults.json"

    private val ioLock = Any()
    private var lastAppliedRevision: Long = 0L

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    internal fun resetForTesting() {
        synchronized(ioLock) {
            lastAppliedRevision = 0L
        }
    }

    fun attachAndRestore(filesDir: File?) {
        attachAndRestore { filesDir }
    }

    fun attachAndRestore(filesDirProvider: () -> File?) {
        val filesDir = withPermittedDiskIo {
            try {
                filesDirProvider()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
        } ?: return
        val file = File(filesDir, FAULT_FILE_NAME)

        // Read any existing cold-start snapshot BEFORE exposing persistHook so a concurrent
        // configure() cannot be clobbered by an older snapshot during startup.
        val restoredSnapshot = synchronized(ioLock) {
            withPermittedDiskIo {
                if (!file.exists() || !file.isFile) {
                    null
                } else {
                    val decoded = try {
                        json.decodeFromString(PersistedFaultSnapshot.serializer(), file.readText(Charsets.UTF_8))
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        null
                    }
                    if (decoded == null) {
                        val deleted = deleteFile(file)
                        if (!deleted) {
                            return@withPermittedDiskIo null
                        }
                    }
                    decoded
                }
            }
        }

        FaultRegistry.persistHook = { revision, snapshot ->
            synchronized(ioLock) {
                if (revision <= lastAppliedRevision) {
                    return@synchronized true
                }
                val applied = try {
                    withPermittedDiskIo {
                        if (snapshot == null) {
                            deleteFile(file)
                        } else {
                            val encoded = json.encodeToString(PersistedFaultSnapshot.serializer(), snapshot)
                            writePrivateAtomic(filesDir, file, encoded, revision)
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    false
                }
                if (applied) {
                    lastAppliedRevision = revision
                }
                applied
            }
        }

        if (restoredSnapshot != null) {
            FaultRegistry.restorePersisted(restoredSnapshot)
        }
    }

    private fun writePrivateAtomic(dir: File, target: File, content: String, revision: Long): Boolean {
        if (!dir.exists() && !dir.mkdirs() && !dir.isDirectory) return false
        val temp = File(dir, ".$FAULT_FILE_NAME.$revision.tmp")
        if (temp.exists() && !temp.delete()) return false
        return try {
            if (!temp.createNewFile()) return false
            if (!applyOwnerOnlyPermissions(temp)) {
                deleteFile(temp)
                return false
            }
            temp.writeText(content, Charsets.UTF_8)
            if (temp.renameTo(target)) {
                true
            } else {
                deleteFile(temp)
                false
            }
        } catch (e: CancellationException) {
            deleteFile(temp)
            throw e
        } catch (_: Exception) {
            deleteFile(temp)
            false
        }
    }

    private fun applyOwnerOnlyPermissions(file: File): Boolean =
        file.setReadable(false, false) &&
            file.setReadable(true, true) &&
            file.setWritable(false, false) &&
            file.setWritable(true, true)

    private fun deleteFile(file: File): Boolean = !file.exists() || file.delete()

    private fun <T> withPermittedDiskIo(block: () -> T): T {
        val oldPolicy = try {
            StrictMode.allowThreadDiskWrites()
        } catch (_: Exception) {
            null
        }
        return try {
            block()
        } finally {
            if (oldPolicy != null) {
                try {
                    StrictMode.setThreadPolicy(oldPolicy)
                } catch (_: Exception) {
                    // Best effort policy restore
                }
            }
        }
    }
}
