package com.jefferyforbes.flowdebugger.telemetry

import com.jefferyforbes.flowdebugger.controller.PlatformLock
import kotlin.time.TimeSource

/**
 * Bounded, thread-safe in-process ring buffer capturing HTTP traffic, exceptions,
 * navigation changes, frame settlement timings, and custom app breadcrumbs.
 */
object TelemetryRingBuffer {

    const val DEFAULT_CAPACITY: Int = 256
    private const val MAX_ATTRIBUTE_VALUE_LEN: Int = 512

    private val SENSITIVE_KEY_TOKENS = setOf(
        "authorization",
        "cookie",
        "set-cookie",
        "token",
        "password",
        "passwd",
        "secret",
        "api_key",
        "apikey",
        "x-api-key",
        "x-flowdebugger-token"
    )

    private val lock = PlatformLock()
    private val epochMark = TimeSource.Monotonic.markNow()
    private val events = ArrayDeque<TelemetryEvent>(DEFAULT_CAPACITY)
    private var nextSeq: Long = 1L
    private var maxCapacity: Int = DEFAULT_CAPACITY

    internal var clockProvider: () -> Long = { epochMark.elapsedNow().inWholeMilliseconds }

    fun record(
        kind: TelemetryEventKind,
        name: String,
        statusCode: Int? = null,
        durationMs: Long? = null,
        faultInjected: Boolean = false,
        attributes: Map<String, String> = emptyMap()
    ): TelemetryEvent {
        val sanitized = sanitizeAttributes(attributes)
        val cleanName = name.take(256)
        return lock.withLock {
            val event = TelemetryEvent(
                seq = nextSeq++,
                timestampMs = clockProvider(),
                kind = kind,
                name = cleanName,
                statusCode = statusCode,
                durationMs = durationMs,
                faultInjected = faultInjected,
                attributes = sanitized
            )
            while (events.size >= maxCapacity) {
                events.removeFirst()
            }
            events.addLast(event)
            event
        }
    }

    fun query(
        sinceSeq: Long = 0L,
        kind: TelemetryEventKind? = null,
        limit: Int = 50
    ): List<TelemetryEvent> {
        val boundedLimit = limit.coerceIn(1, DEFAULT_CAPACITY)
        return lock.withLock {
            val filtered = events.filter { ev ->
                ev.seq > sinceSeq && (kind == null || ev.kind == kind)
            }
            if (filtered.size > boundedLimit) {
                filtered.takeLast(boundedLimit)
            } else {
                filtered
            }
        }
    }

    fun latestSeq(): Long = lock.withLock { nextSeq - 1L }

    fun size(): Int = lock.withLock { events.size }

    fun clear() {
        lock.withLock {
            events.clear()
        }
    }

    internal fun resetForTesting(capacity: Int = DEFAULT_CAPACITY) {
        lock.withLock {
            events.clear()
            nextSeq = 1L
            maxCapacity = capacity.coerceIn(1, 1024)
            clockProvider = { epochMark.elapsedNow().inWholeMilliseconds }
        }
    }

    internal fun parseKindOrNull(raw: String?): TelemetryEventKind? {
        val normalized = raw?.trim()?.lowercase() ?: return null
        return when (normalized) {
            "http" -> TelemetryEventKind.Http
            "exception" -> TelemetryEventKind.Exception
            "navigation" -> TelemetryEventKind.Navigation
            "frame_metrics", "framemetrics", "frame" -> TelemetryEventKind.FrameMetrics
            "breadcrumb" -> TelemetryEventKind.Breadcrumb
            else -> null
        }
    }

    private fun sanitizeAttributes(attributes: Map<String, String>): Map<String, String> {
        if (attributes.isEmpty()) return emptyMap()
        val result = LinkedHashMap<String, String>(attributes.size)
        for ((k, v) in attributes) {
            val lower = k.lowercase()
            val isSensitive = SENSITIVE_KEY_TOKENS.any { token -> lower.contains(token) }
            result[k] = if (isSensitive) "[REDACTED]" else v.take(MAX_ATTRIBUTE_VALUE_LEN)
        }
        return result
    }
}
