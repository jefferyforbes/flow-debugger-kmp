package com.jefferyforbes.flowdebugger.faults

import com.jefferyforbes.flowdebugger.controller.PlatformLock
import kotlin.concurrent.Volatile
import kotlin.coroutines.cancellation.CancellationException

/**
 * Thread-safe registry for autonomous fault injection (clock skew, offline mode,
 * and HTTP route overrides) controlled via DevServer `/v1/faults`.
 */
object FaultRegistry {

    data class HttpFaultOverride(
        val statusCode: Int,
        val delayMs: Long = 0L,
        val body: String? = null
    ) {
        init {
            require(statusCode in 100..599) {
                "HTTP fault statusCode must be in 100..599, got $statusCode"
            }
        }
    }

    private val lock = PlatformLock()

    @Volatile
    var clockOffsetMs: Long = 0L
        private set

    @Volatile
    var offlineMode: Boolean = false
        private set

    @Volatile
    var persistedAcrossRestart: Boolean = false
        private set

    @Volatile
    var consumeOnce: Boolean = false
        private set

    @Volatile
    internal var persistHook: ((revision: Long, snapshot: PersistedFaultSnapshot?) -> Boolean)? = null

    private var persistRevision: Long = 0L
    private val httpOverrides = mutableMapOf<String, HttpFaultOverride>()

    internal fun hasPersistenceStore(): Boolean = persistHook != null

    private data class FaultStateSnapshot(
        val clockOffsetMs: Long,
        val offlineMode: Boolean,
        val httpOverrides: Map<String, HttpFaultOverride>,
        val persistedAcrossRestart: Boolean,
        val consumeOnce: Boolean
    )

    private data class PersistPlan(
        val call: Pair<((Long, PersistedFaultSnapshot?) -> Boolean), PersistedFaultSnapshot?>?,
        val revision: Long,
        val needsWrite: Boolean,
        val needsDelete: Boolean,
        val shouldPersist: Boolean,
        val effectiveConsumeOnce: Boolean,
        val previous: FaultStateSnapshot
    )

    fun configure(
        clockOffsetMs: Long? = null,
        offlineMode: Boolean? = null,
        overrides: Map<String, HttpFaultOverride> = emptyMap(),
        reset: Boolean = false,
        persist: Boolean? = null,
        consumeOnce: Boolean? = null
    ): Boolean {
        require(!(persist == false && consumeOnce == true)) {
            "consumeOnce=true cannot be combined with persist=false"
        }
        val effectivePersistRequest: Boolean? = if (consumeOnce == true) true else persist
        val plan = lock.withLock {
            val previous = FaultStateSnapshot(
                clockOffsetMs = this.clockOffsetMs,
                offlineMode = this.offlineMode,
                httpOverrides = httpOverrides.toMap(),
                persistedAcrossRestart = this.persistedAcrossRestart,
                consumeOnce = this.consumeOnce
            )
            if (reset) {
                this.clockOffsetMs = 0L
                this.offlineMode = false
                httpOverrides.clear()
                this.persistedAcrossRestart = false
                this.consumeOnce = false
            }
            if (clockOffsetMs != null) {
                this.clockOffsetMs = clockOffsetMs
            }
            if (offlineMode != null) {
                this.offlineMode = offlineMode
            }
            for ((rawKey, spec) in overrides) {
                httpOverrides[normalizeOverrideKey(rawKey)] = spec
            }
            val nextPersist = when (effectivePersistRequest) {
                true -> true
                false -> false
                null -> this.persistedAcrossRestart
            }
            val nextConsumeOnce = when {
                !nextPersist -> false
                consumeOnce != null -> consumeOnce
                else -> this.consumeOnce
            }
            val hook = persistHook
            val needsWrite = nextPersist && hook != null
            val needsDelete = !nextPersist && (reset || effectivePersistRequest == false) && hook != null
            val call: Pair<((Long, PersistedFaultSnapshot?) -> Boolean), PersistedFaultSnapshot?>? = when {
                needsWrite -> hook to currentSnapshotLocked(consumeOnce = nextConsumeOnce)
                needsDelete -> hook to null
                else -> null
            }
            val nextRev = if (call != null || nextPersist != previous.persistedAcrossRestart || reset || effectivePersistRequest != null) {
                ++persistRevision
            } else {
                persistRevision
            }
            if (!nextPersist) {
                this.persistedAcrossRestart = false
                this.consumeOnce = false
            }
            PersistPlan(
                call = call,
                revision = nextRev,
                needsWrite = needsWrite,
                needsDelete = needsDelete,
                shouldPersist = nextPersist,
                effectiveConsumeOnce = nextConsumeOnce,
                previous = previous
            )
        }
        val persistedOk = if (plan.call != null) {
            try {
                plan.call.first.invoke(plan.revision, plan.call.second)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            }
        } else {
            false
        }
        lock.withLock {
            if (persistRevision == plan.revision) {
                when {
                    plan.needsWrite && !persistedOk -> {
                        this.clockOffsetMs = plan.previous.clockOffsetMs
                        this.offlineMode = plan.previous.offlineMode
                        httpOverrides.clear()
                        httpOverrides.putAll(plan.previous.httpOverrides)
                        this.persistedAcrossRestart = plan.previous.persistedAcrossRestart
                        this.consumeOnce = plan.previous.consumeOnce
                    }
                    plan.needsDelete && !persistedOk -> {
                        this.persistedAcrossRestart = plan.previous.persistedAcrossRestart
                        this.consumeOnce = plan.previous.consumeOnce
                    }
                    else -> {
                        val nowPersisted = plan.shouldPersist && persistedOk
                        this.persistedAcrossRestart = nowPersisted
                        this.consumeOnce = nowPersisted && plan.effectiveConsumeOnce
                    }
                }
            }
        }
        return if (plan.needsWrite || plan.needsDelete || plan.shouldPersist) persistedOk else true
    }

    fun restorePersisted(snapshot: PersistedFaultSnapshot) {
        val clearPlan: Pair<((Long, PersistedFaultSnapshot?) -> Boolean), Long>? = lock.withLock {
            if (persistRevision > 0L) {
                return@withLock null
            }
            this.clockOffsetMs = snapshot.clockOffsetMs
            this.offlineMode = snapshot.offlineMode
            httpOverrides.clear()
            for ((rawKey, spec) in snapshot.httpOverrides) {
                if (spec.statusCode in 100..599) {
                    httpOverrides[normalizeOverrideKey(rawKey)] = HttpFaultOverride(
                        statusCode = spec.statusCode,
                        delayMs = spec.delayMs.coerceAtLeast(0L),
                        body = spec.body
                    )
                }
            }
            if (snapshot.consumeOnce) {
                this.persistedAcrossRestart = false
                this.consumeOnce = false
                val rev = ++persistRevision
                persistHook?.let { it to rev }
            } else {
                this.persistedAcrossRestart = persistHook != null
                this.consumeOnce = false
                null
            }
        }
        if (clearPlan != null) {
            try {
                clearPlan.first.invoke(clearPlan.second, null)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Best effort deletion of consumed fault snapshot
            }
        }
    }

    private fun currentSnapshotLocked(consumeOnce: Boolean): PersistedFaultSnapshot =
        PersistedFaultSnapshot(
            clockOffsetMs = clockOffsetMs,
            offlineMode = offlineMode,
            httpOverrides = httpOverrides.mapValues { (_, v) ->
                PersistedHttpFaultOverride(
                    statusCode = v.statusCode,
                    delayMs = v.delayMs,
                    body = v.body
                )
            },
            consumeOnce = consumeOnce
        )

    private fun normalizeOverrideKey(rawKey: String): String {
        val trimmed = rawKey.trim()
        val spaceIdx = trimmed.indexOf(' ')
        if (spaceIdx > 0) {
            val method = trimmed.substring(0, spaceIdx).trim().uppercase()
            val path = trimmed.substring(spaceIdx + 1).trim().substringBefore('?').ifBlank { "/" }
            return "$method $path"
        }
        return trimmed.substringBefore('?').ifBlank { "/" }
    }

    fun overrideFor(path: String): HttpFaultOverride? = overrideFor(path, method = null)

    fun overrideFor(path: String, method: String?): HttpFaultOverride? = lock.withLock {
        val normalizedPath = path.substringBefore('?').ifBlank { "/" }
        val normalizedMethod = method?.trim()?.uppercase()?.takeIf { it.isNotEmpty() }
        if (normalizedMethod != null) {
            httpOverrides["$normalizedMethod $normalizedPath"]?.let { return@withLock it }
        }
        httpOverrides[normalizedPath]?.let { return@withLock it }
        matchWildcardOverrideLocked(normalizedPath, normalizedMethod)
    }

    fun currentTimeMillis(systemTimeMs: Long): Long {
        val offset = clockOffsetMs
        val sum = systemTimeMs + offset
        return if (((systemTimeMs xor sum) and (offset xor sum)) < 0L) {
            if (offset >= 0L) Long.MAX_VALUE else Long.MIN_VALUE
        } else {
            sum
        }
    }

    fun snapshotHttpOverrides(): Map<String, HttpFaultOverride> = lock.withLock { httpOverrides.toMap() }

    private fun matchWildcardOverrideLocked(path: String, method: String?): HttpFaultOverride? {
        var bestMatch: HttpFaultOverride? = null
        var bestScore = -1
        for ((pattern, override) in httpOverrides) {
            val score = wildcardMatchScore(pattern, path, method)
            if (score > bestScore) {
                bestScore = score
                bestMatch = override
            }
        }
        return bestMatch
    }

    private fun wildcardMatchScore(pattern: String, path: String, method: String?): Int {
        val spaceIdx = pattern.indexOf(' ')
        val patternMethod = if (spaceIdx > 0) pattern.substring(0, spaceIdx).uppercase() else null
        val patternPath = if (spaceIdx > 0) pattern.substring(spaceIdx + 1) else pattern
        if (patternMethod != null && patternMethod != method) return -1
        if (!patternPath.endsWith("*")) return -1
        val prefix = patternPath.dropLast(1)
        if (!path.startsWith(prefix)) return -1
        val methodBonus = if (patternMethod != null) 10_000 else 0
        return methodBonus + prefix.length
    }

    fun clear() {
        val clearPlan: Pair<((Long, PersistedFaultSnapshot?) -> Boolean), Long>? = lock.withLock {
            clockOffsetMs = 0L
            offlineMode = false
            httpOverrides.clear()
            persistedAcrossRestart = false
            consumeOnce = false
            val rev = ++persistRevision
            persistHook?.let { it to rev }
        }
        if (clearPlan != null) {
            try {
                clearPlan.first.invoke(clearPlan.second, null)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Best effort deletion
            }
        }
    }

    internal fun resetForTesting() {
        lock.withLock {
            clockOffsetMs = 0L
            offlineMode = false
            httpOverrides.clear()
            persistedAcrossRestart = false
            consumeOnce = false
            persistRevision = 0L
            persistHook = null
        }
    }
}
