package com.jefferyforbes.flowdebugger.diagnostics

import com.jefferyforbes.flowdebugger.controller.FlowDebuggerController
import com.jefferyforbes.flowdebugger.telemetry.TelemetryEventKind
import com.jefferyforbes.flowdebugger.telemetry.TelemetryRingBuffer
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DiagnosticsRegistryTest {

    @BeforeTest
    fun setUp() {
        DiagnosticsRegistry.clear()
        TelemetryRingBuffer.resetForTesting()
        FlowDebuggerController.resetForTesting()
    }

    @AfterTest
    fun tearDown() {
        DiagnosticsRegistry.clear()
        TelemetryRingBuffer.resetForTesting()
        FlowDebuggerController.resetForTesting()
    }

    @Test
    fun `evaluate returns healthy when checks pass and only warnings fail`() {
        DiagnosticsRegistry.register("app.config") {
            DiagnosticCheckResult(
                id = "app.config",
                passed = true,
                severity = DiagnosticSeverity.Error,
                summary = "Configured",
                attributes = mapOf("auth_token" to "super-secret", "env" to "debug")
            )
        }
        DiagnosticsRegistry.register("app.oauth") {
            DiagnosticCheckResult(
                id = "app.oauth",
                passed = false,
                severity = DiagnosticSeverity.Warning,
                summary = "Sandbox client ID"
            )
        }

        val report = DiagnosticsRegistry.evaluate()
        assertTrue(report.healthy)
        assertEquals(0, report.failedErrors)
        assertEquals(1, report.failedWarnings)
        assertEquals(0, report.failedHttpCount)
        assertEquals(0, report.exceptionCount)
        val configCheck = report.checks.first { it.id == "app.config" }
        assertEquals("[REDACTED]", configCheck.attributes["auth_token"])
        assertEquals("debug", configCheck.attributes["env"])
    }

    @Test
    fun `evaluate flags non injected http failures and exceptions while ignoring injected faults`() {
        TelemetryRingBuffer.record(TelemetryEventKind.Http, "POST /v1/auth/refresh", statusCode = 500, faultInjected = true)
        TelemetryRingBuffer.record(TelemetryEventKind.Http, "POST /v1/auth/google", statusCode = 0, faultInjected = false)
        TelemetryRingBuffer.record(TelemetryEventKind.Exception, "IllegalStateException", faultInjected = false)

        val report = DiagnosticsRegistry.evaluate()
        assertFalse(report.healthy)
        assertEquals(1, report.failedHttpCount)
        assertEquals(1, report.exceptionCount)
        assertEquals(2, report.failedErrors)
        assertFalse(report.checks.first { it.id == "runtime.http_failures" }.passed)
        assertFalse(report.checks.first { it.id == "runtime.uncaught_exceptions" }.passed)
    }

    @Test
    fun `evaluate converts throwing check into failed error result`() {
        DiagnosticsRegistry.register("boom") {
            error("boom failure")
        }

        val report = DiagnosticsRegistry.evaluate()
        assertFalse(report.healthy)
        assertEquals(1, report.failedErrors)
        val check = report.checks.first { it.id == "boom" }
        assertFalse(check.passed)
        assertEquals(DiagnosticSeverity.Error, check.severity)
    }

    @Test
    fun `register rejects reserved runtime prefix and forces registered id`() {
        assertFailsWith<IllegalArgumentException> {
            DiagnosticsRegistry.register("runtime.http_failures") {
                DiagnosticCheckResult(id = "runtime.http_failures", passed = true, summary = "spoof")
            }
        }
        DiagnosticsRegistry.register("app.custom") {
            DiagnosticCheckResult(id = "runtime.uncaught_exceptions", passed = true, summary = "ok")
        }
        val report = DiagnosticsRegistry.evaluate()
        assertTrue(report.checks.any { it.id == "app.custom" })
        assertEquals(1, report.checks.count { it.id == "runtime.uncaught_exceptions" })
    }

    @Test
    fun `evaluate redacts secrets in summary exception messages and attributes`() {
        val fakeJwt = "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjMifQ.signature123"
        DiagnosticsRegistry.register("app.leak") {
            DiagnosticCheckResult(
                id = "app.leak",
                passed = false,
                severity = DiagnosticSeverity.Warning,
                summary = "Failed https://user:pass@api.example.com/v1?access_token=abc Bearer secretTok $fakeJwt",
                attributes = mapOf(
                    "google-api-key" to "AIzaSecret",
                    "user_email" to "dev@example.com",
                    "detail" to "header Bearer tok123 and $fakeJwt"
                )
            )
        }
        DiagnosticsRegistry.register("app.throw_secret") {
            error("Bad URL https://admin:pw@host.test/auth?token=xyz")
        }

        val report = DiagnosticsRegistry.evaluate()
        val leakCheck = report.checks.first { it.id == "app.leak" }
        assertFalse(leakCheck.summary.contains("pass@"))
        assertFalse(leakCheck.summary.contains("access_token=abc"))
        assertFalse(leakCheck.summary.contains("secretTok"))
        assertFalse(leakCheck.summary.contains(fakeJwt))
        assertEquals("[REDACTED]", leakCheck.attributes["google-api-key"])
        assertEquals("[REDACTED]", leakCheck.attributes["user_email"])
        assertFalse(leakCheck.attributes["detail"].orEmpty().contains("tok123"))
        assertFalse(leakCheck.attributes["detail"].orEmpty().contains(fakeJwt))

        val throwCheck = report.checks.first { it.id == "app.throw_secret" }
        assertFalse(throwCheck.summary.contains("admin:pw"))
        assertFalse(throwCheck.summary.contains("token=xyz"))
    }

    @Test
    fun `evaluate treats negative http status codes as failures and rethrows cancellation`() {
        TelemetryRingBuffer.record(TelemetryEventKind.Http, "GET /v1/tasks", statusCode = -1, faultInjected = false)
        val report = DiagnosticsRegistry.evaluate()
        assertFalse(report.healthy)
        assertEquals(1, report.failedHttpCount)

        DiagnosticsRegistry.register("app.cancelled") {
            throw CancellationException("cancelled")
        }
        assertFailsWith<CancellationException> {
            DiagnosticsRegistry.evaluate()
        }
    }

    @Test
    fun `evaluate redacts secrets inside http and exception event names`() {
        TelemetryRingBuffer.record(
            TelemetryEventKind.Http,
            "GET https://user:pw@api.test/v1?access_token=secret123",
            statusCode = 500,
            faultInjected = false
        )
        TelemetryRingBuffer.record(
            TelemetryEventKind.Exception,
            "IllegalStateException Bearer topsecretvalue",
            faultInjected = false
        )

        val report = DiagnosticsRegistry.evaluate()
        val httpSummary = report.checks.first { it.id == "runtime.http_failures" }.summary
        val excSummary = report.checks.first { it.id == "runtime.uncaught_exceptions" }.summary
        assertFalse(httpSummary.contains("pw@"))
        assertFalse(httpSummary.contains("secret123"))
        assertFalse(excSummary.contains("topsecretvalue"))
    }
}
