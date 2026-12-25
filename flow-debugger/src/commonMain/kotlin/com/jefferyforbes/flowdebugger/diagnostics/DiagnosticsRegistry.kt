package com.jefferyforbes.flowdebugger.diagnostics

import com.jefferyforbes.flowdebugger.controller.FlowDebuggerController
import com.jefferyforbes.flowdebugger.controller.PlatformLock
import com.jefferyforbes.flowdebugger.telemetry.TelemetryEventKind
import com.jefferyforbes.flowdebugger.telemetry.TelemetryRingBuffer
import com.jefferyforbes.flowdebugger.telemetry.TelemetrySanitizer
import kotlin.coroutines.cancellation.CancellationException

/**
 * Thread-safe registry for app-defined debug diagnostics checks evaluated alongside
 * built-in HTTP failure and uncaught exception telemetry checks via `GET /v1/diagnostics`.
 */
object DiagnosticsRegistry {

    private const val RESERVED_PREFIX = "runtime."

    private val lock = PlatformLock()
    private val checks = LinkedHashMap<String, () -> DiagnosticCheckResult>()

    fun register(id: String, check: () -> DiagnosticCheckResult) {
        val normalizedId = id.trim()
        require(normalizedId.isNotEmpty()) { "Diagnostic check id must not be blank" }
        require(!normalizedId.startsWith(RESERVED_PREFIX, ignoreCase = true)) {
            "Diagnostic check id '$normalizedId' cannot use reserved '$RESERVED_PREFIX' prefix"
        }
        lock.withLock {
            checks[normalizedId] = check
        }
    }

    fun unregister(id: String) {
        lock.withLock {
            checks.remove(id.trim())
        }
    }

    fun clear() {
        lock.withLock {
            checks.clear()
        }
    }

    fun evaluate(): DiagnosticsReport {
        val snapshot = lock.withLock { checks.entries.map { it.key to it.value } }
        val results = mutableListOf<DiagnosticCheckResult>()

        for ((id, check) in snapshot) {
            val evaluated = try {
                check()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                DiagnosticCheckResult(
                    id = id,
                    passed = false,
                    severity = DiagnosticSeverity.Error,
                    summary = "${e::class.simpleName ?: "Exception"}: ${e.message ?: "Diagnostic check threw"}"
                )
            }
            results += evaluated.copy(
                id = id,
                summary = TelemetrySanitizer.sanitizeText(evaluated.summary),
                attributes = TelemetrySanitizer.sanitizeAttributes(evaluated.attributes)
            )
        }

        val events = TelemetryRingBuffer.query(limit = TelemetryRingBuffer.DEFAULT_CAPACITY)
        val failedHttpEvents = events.filter { ev ->
            ev.kind == TelemetryEventKind.Http &&
                !ev.faultInjected &&
                (ev.statusCode == null || ev.statusCode <= 0 || ev.statusCode >= 500)
        }
        val exceptionEvents = events.filter { ev ->
            ev.kind == TelemetryEventKind.Exception && !ev.faultInjected
        }

        results += DiagnosticCheckResult(
            id = "runtime.http_failures",
            passed = failedHttpEvents.isEmpty(),
            severity = DiagnosticSeverity.Error,
            summary = if (failedHttpEvents.isEmpty()) {
                "No non-injected HTTP failures recorded"
            } else {
                val sample = failedHttpEvents.takeLast(3).joinToString(", ") { "${it.name}:${it.statusCode ?: 0}" }
                TelemetrySanitizer.sanitizeText("${failedHttpEvents.size} HTTP failure(s): $sample")
            },
            attributes = mapOf("count" to failedHttpEvents.size.toString())
        )

        results += DiagnosticCheckResult(
            id = "runtime.uncaught_exceptions",
            passed = exceptionEvents.isEmpty(),
            severity = DiagnosticSeverity.Error,
            summary = if (exceptionEvents.isEmpty()) {
                "No uncaught exceptions recorded"
            } else {
                TelemetrySanitizer.sanitizeText("${exceptionEvents.size} uncaught exception(s): ${exceptionEvents.last().name}")
            },
            attributes = mapOf("count" to exceptionEvents.size.toString())
        )

        val failedErrors = results.count { !it.passed && it.severity == DiagnosticSeverity.Error }
        val failedWarnings = results.count { !it.passed && it.severity == DiagnosticSeverity.Warning }

        return DiagnosticsReport(
            healthy = failedErrors == 0,
            activeScreen = FlowDebuggerController.activeScreenName.value,
            failedErrors = failedErrors,
            failedWarnings = failedWarnings,
            failedHttpCount = failedHttpEvents.size,
            exceptionCount = exceptionEvents.size,
            checks = results
        )
    }
}
