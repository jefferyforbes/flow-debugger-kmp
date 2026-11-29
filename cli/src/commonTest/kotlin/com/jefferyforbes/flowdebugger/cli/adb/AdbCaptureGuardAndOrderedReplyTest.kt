package com.jefferyforbes.flowdebugger.cli.adb

import com.jefferyforbes.flowdebugger.cli.compare.record.StableCapture
import com.jefferyforbes.flowdebugger.cli.fixtures.FakeAdbRunner
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class AdbCaptureGuardAndOrderedReplyTest {

    @Test
    fun `OrderedBroadcastResult distinguishes inline json file pointer and unhandled result zero`() {
        val inlineStdout = """Broadcasting: Intent { act=com.jefferyforbes.flowdebugger.STATUS }
Broadcast completed: result=-1, data="{"activeScreen":"Home","isPullTabSuppressed":true}""""
        val inlineReply = OrderedBroadcastResult.parse(inlineStdout)
        assertIs<OrderedBroadcastResult.Reply.InlineAuditOrStatus>(inlineReply)
        assertTrue(inlineReply.json.contains("Home"))

        val pointerStdout = """Broadcast completed: result=-1, data="{"fd_transport":"file","path":"files/fd_audit_req_12345678.json","req_id":"req_12345678"}""""
        val pointerReply = OrderedBroadcastResult.parse(pointerStdout)
        assertIs<OrderedBroadcastResult.Reply.FilePointer>(pointerReply)
        assertEquals("files/fd_audit_req_12345678.json", pointerReply.path)
        assertEquals("req_12345678", pointerReply.reqId)

        assertTrue(OrderedBroadcastResult.isExplicitUnhandledResultZero("Broadcast completed: result=0"))
        assertIs<OrderedBroadcastResult.Reply.UnhandledOrEmpty>(
            OrderedBroadcastResult.parse("Broadcast completed: result=0")
        )
    }

    @Test
    fun `AdbCaptureGuard restores pull tab in finally even when capture throws`() {
        val fakeAdb = FakeAdbRunner { args ->
            val cmd = args.joinToString(" ")
            if (cmd.contains("SUPPRESS_UI")) AdbResult(0, """Broadcast completed: result=-1, data="{"suppressed":true}"""")
            else AdbResult(0, "")
        }
        val client = AdbAuditClient(fakeAdb, sleepFn = {})

        var caught = false
        try {
            AdbCaptureGuard.withSuppressedPullTab(client, "com.example.app", suppress = true) {
                throw IllegalStateException("screencap failed")
            }
        } catch (_: IllegalStateException) {
            caught = true
        }
        assertTrue(caught)
        assertEquals(1, fakeAdb.count("SUPPRESS_UI"))
        assertEquals(1, fakeAdb.count("RESTORE_UI"))
    }

    @Test
    fun `StableCapture flags FLAG_SECURE output rather than treating it as a valid PNG`() {
        assertTrue(StableCapture.isFlagSecureText("Error: FLAG_SECURE set on window".encodeToByteArray()))
        assertTrue(StableCapture.isFlagSecureText("Status: -1".encodeToByteArray()))
        assertFalse(StableCapture.isFlagSecureText(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)))
    }

    @Test
    fun `ordered parser ignores trailing bundle quotes handles empty result zero and rejects unsafe spill paths`() {
        val trailingStdout = """Broadcast completed: result=-1, data="{"activeScreen":"Cart"}", extras: Bundle["extra_quote"]"""
        val parsed = OrderedBroadcastResult.parse(trailingStdout)
        assertIs<OrderedBroadcastResult.Reply.InlineAuditOrStatus>(parsed)
        assertTrue(parsed.json.contains("Cart"))

        assertTrue(OrderedBroadcastResult.isExplicitUnhandledResultZero("Broadcast completed: result=0, data=\"\""))

        val fakeAdb = FakeAdbRunner { args ->
            val cmd = args.joinToString(" ")
            when {
                cmd.contains("am broadcast") -> AdbResult(
                    0,
                    """Broadcast completed: result=-1, data="{"fd_transport":"file","path":"files/../../etc/passwd","req_id":"r1"}""""
                )
                else -> AdbResult(1, "")
            }
        }
        val client = AdbAuditClient(fakeAdb, sleepFn = {}, driverMode = AdbAuditClient.DRIVER_SDK)
        assertEquals(null, client.captureAuditJson("com.example.app", maxAttempts = 1))
        assertEquals(0, fakeAdb.count("etc/passwd"))
        assertIs<AdbTransportError.MalformedPayload>(client.lastTransportError)
    }

    @Test
    fun `AdbCaptureGuard generates unique tokens and sendUnicodeText rejects null active IME`() {
        val tokens = mutableListOf<String>()
        val fakeAdb = FakeAdbRunner { args ->
            val tokenIdx = args.indexOf("--es").takeIf { it >= 0 && it + 2 < args.size && args[it + 1] == "token" }
            if (tokenIdx != null && args.any { it.contains("SUPPRESS_UI") }) {
                tokens += args[tokenIdx + 2]
            }
            val cmd = args.joinToString(" ")
            when {
                cmd.contains("SUPPRESS_UI") -> AdbResult(0, """Broadcast completed: result=-1, data="{"suppressed":true}"""")
                cmd.contains("ime list -s") -> AdbResult(0, "com.android.adbkeyboard/.AdbIME")
                cmd.contains("default_input_method") -> AdbResult(0, "null")
                else -> AdbResult(0, "")
            }
        }
        val client = AdbAuditClient(fakeAdb, sleepFn = {})
        AdbCaptureGuard.withSuppressedPullTab(client, "com.example.app") {}
        AdbCaptureGuard.withSuppressedPullTab(client, "com.example.app") {}
        assertEquals(2, tokens.distinct().size)
        assertFalse(client.sendInputText("héllo", clearFirst = false, autoSwitchIme = false))
    }
}
