package com.jefferyforbes.flowdebugger

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import com.jefferyforbes.flowdebugger.controller.FlowDebuggerController
import com.jefferyforbes.flowdebugger.dispatch.PlatformDispatcher
import com.jefferyforbes.flowdebugger.inspector.AuditReportWriter
import com.jefferyforbes.flowdebugger.receiver.FlowDebuggerBroadcastReceiver
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.slot
import io.mockk.spyk
import io.mockk.unmockkAll
import io.mockk.verify
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.assertj.core.api.Assertions.assertThat
import org.junit.After
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PullTabSuppressionAndOrderedReplyTest {

    private val testDispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        FlowDebugger.isInitialized = true
        FlowDebuggerBroadcastReceiver.resetForTesting()
        FlowDebuggerController.resetForTesting()
        PlatformDispatcher.clearActivityForTesting()
    }

    @After
    fun tearDown() {
        unmockkAll()
        FlowDebugger.resetForTesting()
        FlowDebuggerBroadcastReceiver.resetForTesting()
        FlowDebuggerController.resetForTesting()
        PlatformDispatcher.clearActivityForTesting()
        Dispatchers.resetMain()
    }

    @Test
    fun `pull-tab suppression lease auto-expires after ttl and supports multiple tokens`() = runTest(testDispatcher) {
        FlowDebuggerController.playbackDispatcherOverride = testDispatcher

        FlowDebuggerController.beginPullTabSuppression("cap_1", ttlMs = 1_000L)
        FlowDebuggerController.beginPullTabSuppression("cap_2", ttlMs = 2_000L)
        assertThat(FlowDebuggerController.isPullTabSuppressed.value).isTrue()

        FlowDebuggerController.endPullTabSuppression("cap_1")
        assertThat(FlowDebuggerController.isPullTabSuppressed.value).isTrue()

        advanceTimeBy(1_500L)
        runCurrent()
        assertThat(FlowDebuggerController.isPullTabSuppressed.value).isTrue()

        advanceTimeBy(600L)
        runCurrent()
        assertThat(FlowDebuggerController.isPullTabSuppressed.value).isFalse()
    }

    @Test
    fun `ordered STATUS and SUPPRESS_UI and RESTORE_UI reply via setResult`() {
        val receiver = spyk(FlowDebuggerBroadcastReceiver())
        every { receiver.isOrderedBroadcast } returns true
        every { receiver.goAsync() } returns null
        val codeSlot = slot<Int>()
        val dataSlot = mutableListOf<String?>()
        every { receiver.setResult(capture(codeSlot), captureNullable(dataSlot), any()) } returns Unit

        val ctx = mockk<Context>(relaxed = true).apply {
            every { applicationInfo } returns ApplicationInfo().apply { flags = ApplicationInfo.FLAG_DEBUGGABLE }
        }

        val suppressIntent = mockk<Intent>(relaxed = true).apply {
            every { action } returns "com.jefferyforbes.flowdebugger.SUPPRESS_UI"
            every { getStringExtra(any()) } returns null
            every { getStringExtra("token") } returns "tok_12345678"
            every { getLongExtra("ttl_ms", any()) } returns 5_000L
        }
        receiver.onReceive(ctx, suppressIntent)
        assertThat(FlowDebuggerController.isPullTabSuppressed.value).isTrue()

        val statusIntent = mockk<Intent>(relaxed = true).apply {
            every { action } returns "com.jefferyforbes.flowdebugger.STATUS"
            every { getStringExtra(any()) } returns null
            every { getStringExtra("req_id") } returns "req_abc12345"
        }
        receiver.onReceive(ctx, statusIntent)
        assertThat(codeSlot.captured).isEqualTo(Activity.RESULT_OK)
        assertThat(dataSlot.last()).contains("\"reqId\":\"req_abc12345\"")
        assertThat(dataSlot.last()).contains("\"isPullTabSuppressed\":true")

        val restoreIntent = mockk<Intent>(relaxed = true).apply {
            every { action } returns "com.jefferyforbes.flowdebugger.RESTORE_UI"
            every { getStringExtra(any()) } returns null
            every { getStringExtra("token") } returns "tok_12345678"
        }
        receiver.onReceive(ctx, restoreIntent)
        assertThat(FlowDebuggerController.isPullTabSuppressed.value).isFalse()
        assertThat(dataSlot.last()).contains("\"suppressed\":false")
    }

    @Test
    fun `ordered AUDIT_LAYOUT returns inline when small and spills to reqId file above 48 KiB`() {
        val tempDir = Files.createTempDirectory("fd_req_audit_test").toFile()
        try {
            val staleFile = File(tempDir, "fd_audit_stale123.json").apply {
                writeText("{}")
                setLastModified(System.currentTimeMillis() - 120_000L)
            }
            val ctx = mockk<Context>(relaxed = true).apply {
                every { applicationInfo } returns ApplicationInfo().apply { flags = ApplicationInfo.FLAG_DEBUGGABLE }
                every { filesDir } returns tempDir
            }

            val receiver = spyk(FlowDebuggerBroadcastReceiver())
            every { receiver.isOrderedBroadcast } returns true
            val replies = mutableListOf<String?>()
            every { receiver.setResult(Activity.RESULT_OK, captureNullable(replies), any()) } returns Unit

            mockkObject(FlowDebuggerController)
            val smallPayload = """{"activity":"Main","density":2.0}"""
            val largePayload = """{"activity":"Dense","blob":"${"a".repeat(52_000)}"}"""
            every { FlowDebuggerController.auditLayout() } returnsMany listOf(smallPayload, largePayload)

            val smallIntent = mockk<Intent>(relaxed = true).apply {
                every { action } returns "com.jefferyforbes.flowdebugger.AUDIT_LAYOUT"
                every { getStringExtra(any()) } returns null
                every { getStringExtra("req_id") } returns "req_small_01"
                every { getIntExtra(any(), any()) } returns -1
            }
            receiver.onReceive(ctx, smallIntent)
            assertThat(replies.last()).isEqualTo(smallPayload)

            val largeIntent = mockk<Intent>(relaxed = true).apply {
                every { action } returns "com.jefferyforbes.flowdebugger.AUDIT_LAYOUT"
                every { getStringExtra(any()) } returns null
                every { getStringExtra("req_id") } returns "req_large_02"
                every { getIntExtra(any(), any()) } returns -1
            }
            receiver.onReceive(ctx, largeIntent)
            assertThat(replies.last()).contains("\"fd_transport\":\"file\"")
            assertThat(replies.last()).contains("files/fd_audit_req_large_02.json")
            assertThat(File(tempDir, "fd_audit_req_large_02.json").readText()).isEqualTo(largePayload)
            assertThat(staleFile.exists()).isFalse()
            verify(exactly = 2) { FlowDebuggerController.auditLayout() }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `suppression ack escapes special token chars, stale watchdog preserves renewed lease, and spill failure returns compact error`() = runTest(testDispatcher) {
        FlowDebuggerController.playbackDispatcherOverride = testDispatcher
        FlowDebuggerController.beginPullTabSuppression("tok_shared", ttlMs = 1_000L)
        advanceTimeBy(600L)
        FlowDebuggerController.beginPullTabSuppression("tok_shared", ttlMs = 2_000L)
        advanceTimeBy(600L)
        runCurrent()
        assertThat(FlowDebuggerController.isPullTabSuppressed.value).isTrue()
        advanceTimeBy(1_600L)
        runCurrent()
        assertThat(FlowDebuggerController.isPullTabSuppressed.value).isFalse()

        val receiver = spyk(FlowDebuggerBroadcastReceiver())
        every { receiver.isOrderedBroadcast } returns true
        every { receiver.goAsync() } returns null
        val replies = mutableListOf<String?>()
        every { receiver.setResult(Activity.RESULT_OK, captureNullable(replies), any()) } returns Unit

        val ctx = mockk<Context>(relaxed = true).apply {
            every { applicationInfo } returns ApplicationInfo().apply { flags = ApplicationInfo.FLAG_DEBUGGABLE }
            every { filesDir } returns null
        }

        val restoreSpecial = mockk<Intent>(relaxed = true).apply {
            every { action } returns "com.jefferyforbes.flowdebugger.RESTORE_UI"
            every { getStringExtra(any()) } returns null
            every { getStringExtra("token") } returns """tok"injected\\1"""
        }
        receiver.onReceive(ctx, restoreSpecial)
        val restoreObj = Json.parseToJsonElement(replies.last()!!).jsonObject
        assertThat(restoreObj["suppressed"]?.jsonPrimitive?.content).isEqualTo("false")
        assertThat(restoreObj["token"]?.jsonPrimitive?.content).isEqualTo("""tok"injected\\1""")

        mockkObject(FlowDebuggerController)
        val hugePayload = """{"activity":"Huge","blob":"${"x".repeat(52_000)}"}"""
        every { FlowDebuggerController.auditLayout() } returns hugePayload
        val largeIntent = mockk<Intent>(relaxed = true).apply {
            every { action } returns "com.jefferyforbes.flowdebugger.AUDIT_LAYOUT"
            every { getStringExtra(any()) } returns null
            every { getStringExtra("req_id") } returns "req_fail_01"
            every { getIntExtra(any(), any()) } returns -1
        }
        receiver.onReceive(ctx, largeIntent)
        val errorObj = Json.parseToJsonElement(replies.last()!!).jsonObject
        assertThat(errorObj["fd_transport"]?.jsonPrimitive?.content).isEqualTo("error")
        assertThat(errorObj["reason"]?.jsonPrimitive?.content).isEqualTo("spill_write_failed")

        assertThat(AuditReportWriter.writeReqScopedAuditFile(ctx, "../escape", "{}")).isNull()
    }

    @Test
    fun `AuditReportWriter enforces inline byte cutoff fresh file retention blank token fallback and atomic prefixes`() {
        val tempDir = Files.createTempDirectory("fd_audit_writer_bounds").toFile()
        try {
            assertThat(AuditReportWriter.atomicTempPrefix("a")).isEqualTo("audit_a.")
            assertThat(AuditReportWriter.atomicTempPrefix("ab")).isEqualTo("ab.")

            val freshFile = File(tempDir, "fd_audit_recent99.json").apply {
                writeText("""{"fresh":true}""")
            }
            val unrelatedFile = File(tempDir, "other_recent.json").apply {
                writeText("keep")
                setLastModified(System.currentTimeMillis() - 180_000L)
            }
            val written = AuditReportWriter.writeReqScopedAuditFile(
                context = mockk<Context>(relaxed = true).apply { every { filesDir } returns tempDir },
                reqId = "cur_1",
                jsonString = """{"ok":true}"""
            )
            assertThat(written).isNotNull()
            assertThat(freshFile.exists()).isTrue()
            assertThat(unrelatedFile.exists()).isTrue()

            val receiver = spyk(FlowDebuggerBroadcastReceiver())
            every { receiver.isOrderedBroadcast } returns true
            every { receiver.goAsync() } returns null
            val replies = mutableListOf<String?>()
            every { receiver.setResult(Activity.RESULT_OK, captureNullable(replies), any()) } returns Unit
            val ctx = mockk<Context>(relaxed = true).apply {
                every { applicationInfo } returns ApplicationInfo().apply { flags = ApplicationInfo.FLAG_DEBUGGABLE }
                every { filesDir } returns tempDir
            }
            mockkObject(FlowDebuggerController)
            val exactInline = """{"d":"${"x".repeat(49_144)}"}"""
            assertThat(exactInline.encodeToByteArray().size).isEqualTo(49_152)
            val overByOne = """{"d":"${"x".repeat(49_145)}"}"""
            assertThat(overByOne.encodeToByteArray().size).isEqualTo(49_153)
            every { FlowDebuggerController.auditLayout(32) } returnsMany listOf(exactInline, overByOne)

            val inlineIntent = mockk<Intent>(relaxed = true).apply {
                every { action } returns "com.jefferyforbes.flowdebugger.AUDIT_LAYOUT"
                every { getStringExtra(any()) } returns null
                every { getIntExtra(any(), any()) } returns -1
                every { getIntExtra("min_touch_target", any()) } returns 32
            }
            receiver.onReceive(ctx, inlineIntent)
            assertThat(replies.last()).isEqualTo(exactInline)

            receiver.onReceive(ctx, inlineIntent)
            assertThat(replies.last()).contains("files/fd_audit_latest.json")
            assertThat(replies.last()).contains("\"req_id\":\"latest\"")

            val blankSuppress = mockk<Intent>(relaxed = true).apply {
                every { action } returns "com.jefferyforbes.flowdebugger.SUPPRESS_UI"
                every { getStringExtra(any()) } returns "   "
                every { getLongExtra("ttl_ms", any()) } returns 5_000L
            }
            receiver.onReceive(ctx, blankSuppress)
            assertThat(FlowDebuggerController.isPullTabSuppressed.value).isTrue()

            val blankRestore = mockk<Intent>(relaxed = true).apply {
                every { action } returns "com.jefferyforbes.flowdebugger.RESTORE_UI"
                every { getStringExtra(any()) } returns "   "
            }
            receiver.onReceive(ctx, blankRestore)
            assertThat(FlowDebuggerController.isPullTabSuppressed.value).isFalse()
            assertThat(replies.last()).contains("\"token\":\"default_capture\"")
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
