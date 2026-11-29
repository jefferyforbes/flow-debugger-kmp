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

    @Test
    fun `AdbAuditClient pulls ordered FilePointer cleans file retries uiautomator --compressed and restores IME in finally`() {
        val fakeAdb = FakeAdbRunner { args ->
            val cmd = args.joinToString(" ")
            when {
                cmd.contains("AUDIT_LAYOUT") -> AdbResult(0, """Broadcast completed: result=-1, data="{"fd_transport":"file","path":"files/fd_audit_r1.json","req_id":"r1"}"""")
                cmd.contains("cat files/fd_audit_r1.json") -> AdbResult(0, """{"activity":"Main","views":[]}""")
                cmd.contains("uiautomator dump --compressed") -> AdbResult(0, "UI hierchary dumped to: /data/local/tmp/ok.xml")
                cmd.contains("uiautomator dump /dev/tty") -> AdbResult(1, "")
                cmd.contains("uiautomator dump") -> AdbResult(1, "ERROR: could not get idle state.")
                cmd.contains("exec-out cat") -> AdbResult(0, """<hierarchy rotation="0"><node text="Hi" clickable="true" bounds="[0,0][100,100]" /></hierarchy>""")
                cmd.contains("wm density") -> AdbResult(0, "Physical density: 320")
                cmd.contains("wm size") -> AdbResult(0, "Physical size: 1080x2400")
                cmd.contains("ime list -s") -> AdbResult(0, "com.android.adbkeyboard/.AdbIME\ncom.google.latin/.LatinIME")
                cmd.contains("default_input_method") -> AdbResult(0, "com.google.latin/.LatinIME")
                cmd.contains("ADB_INPUT_B64") -> AdbResult(1, "broadcast failed")
                else -> AdbResult(0, "")
            }
        }
        val client = AdbAuditClient(fakeAdb, sleepFn = {}, driverMode = AdbAuditClient.DRIVER_AUTO, allowLogcatFallback = false)

        val sdkJson = client.captureAuditJson("com.example.app", maxAttempts = 1)
        assertTrue(sdkJson?.contains("\"Main\"") == true)
        assertEquals("flow-debugger-sdk", client.lastAuditSource)
        assertEquals(1, fakeAdb.count("rm -f files/fd_audit_r1.json"))

        val uiaClient = AdbAuditClient(fakeAdb, sleepFn = {}, driverMode = AdbAuditClient.DRIVER_UIAUTOMATOR, allowLogcatFallback = false)
        val uiaJson = uiaClient.captureAuditJson("com.example.app", maxAttempts = 1)
        assertTrue(uiaJson?.contains("\"uiautomator\"") == true)
        assertTrue(uiaJson.contains("\"density\": 2.0"))
        assertTrue(uiaJson.contains("\"screen_width_dp\": 540"))
        assertTrue(uiaJson.contains("\"screen_height_dp\": 1200"))
        assertEquals("uiautomator", uiaClient.lastAuditSource)
        assertEquals(1, fakeAdb.count("uiautomator dump --compressed"))

        // sendRestoreUi failure & success, captureLogcatCursor valid & invalid
        assertFalse(AdbAuditClient(FakeAdbRunner { AdbResult(1, "err") }, sleepFn = {}).sendRestoreUi("com.example.app", "t1"))
        assertTrue(uiaClient.sendRestoreUi("com.example.app", "t1"))

        // autoSwitchIme restores previous IME even when broadcast fails
        val inputOk = client.sendInputText("Café", clearFirst = false, autoSwitchIme = true, allowAsciiFallback = false)
        assertFalse(inputOk)
        assertTrue(fakeAdb.calls.any { it.joinToString(" ").contains("ime set com.android.adbkeyboard/.AdbIME") })
        assertTrue(fakeAdb.calls.any { it.joinToString(" ").contains("ime set com.google.latin/.LatinIME") })

        // allowAsciiFallback succeeds via stock adb input text when ADBKeyboard absent
        val stockAdb = FakeAdbRunner { args ->
            val cmd = args.joinToString(" ")
            when {
                cmd.contains("ime list -s") -> AdbResult(0, "com.google.latin/.LatinIME")
                cmd.contains("input text") -> AdbResult(0, "")
                cmd.contains("date +") -> AdbResult(0, "11-28 12:34:56.000")
                cmd.contains("STATUS") -> AdbResult(0, """Broadcast completed: result=0""")
                cmd.contains("logcat -d") -> AdbResult(0, "--------- beginning of main\n11-28 12:34:56.000  100  100 I FLOW_DEBUGGER_STATUS: {\"activeScreen\":\n11-28 12:34:56.001  100  100 I OTHER_TAG: noise\n")
                else -> AdbResult(0, "")
            }
        }
        val stockClient = AdbAuditClient(stockAdb, sleepFn = {}, allowLogcatFallback = true)
        assertTrue(stockClient.sendInputText("Café", clearFirst = false, autoSwitchIme = false, allowAsciiFallback = true))
        assertTrue(stockAdb.calls.any { it.contains("Cafe") })
        assertEquals("11-28 12:34:56.000", stockClient.captureLogcatCursor())
        assertEquals(null, client.captureLogcatCursor())
        val parsedLogcatStatus = AdbAuditClient.parseStatusJsonFromLogcat(
            "--------- beginning of main\n11-28 12:34:56.001  100  100 I FLOW_DEBUGGER_STATUS: {\"a\":1,\n11-28 12:34:56.002  100  100 I FLOW_DEBUGGER_STATUS: \"b\":2}\n11-28 12:34:56.003  100  100 I OTHER: ignored"
        )
        assertEquals("{\"a\":1,\n\"b\":2}", parsedLogcatStatus)

        // DRIVER_AUTO caches repeated result=0 -> goes straight to uiautomator after consecutive unhandled probes; DRIVER_SDK does not fallback
        var autoUiaBroadcasts = 0
        val autoAdb = FakeAdbRunner { args ->
            val cmd = args.joinToString(" ")
            when {
                cmd.contains("AUDIT_LAYOUT") -> {
                    autoUiaBroadcasts++
                    AdbResult(0, "Broadcast completed: result=0")
                }
                cmd.contains("uiautomator dump") -> AdbResult(0, "UI hierchary dumped to: /data/local/tmp/ok.xml")
                cmd.contains("exec-out cat") -> AdbResult(0, """<hierarchy rotation="0"><node text="Hi" clickable="true" bounds="[0,0][100,100]" /></hierarchy>""")
                cmd.contains("wm density") -> AdbResult(0, "Physical density: 160")
                cmd.contains("wm size") -> AdbResult(0, "Physical size: 400x800")
                cmd.contains("cmd uimode night") -> AdbResult(0, "Night mode: custom schedule")
                cmd.contains("font_scale") -> AdbResult(0, "1.25")
                else -> AdbResult(0, "")
            }
        }
        val autoClient = AdbAuditClient(autoAdb, sleepFn = {}, driverMode = AdbAuditClient.DRIVER_AUTO, allowLogcatFallback = false)
        assertTrue(autoClient.captureAuditJson("com.example.auto", maxAttempts = 1)?.contains("\"uiautomator\"") == true)
        assertEquals(1, autoUiaBroadcasts)
        assertTrue(autoClient.captureAuditJson("com.example.auto", maxAttempts = 1)?.contains("\"uiautomator\"") == true)
        assertEquals(2, autoUiaBroadcasts)
        assertTrue(autoClient.captureAuditJson("com.example.auto", maxAttempts = 1)?.contains("\"uiautomator\"") == true)
        assertEquals(2, autoUiaBroadcasts)

        val sdkStrict = AdbAuditClient(autoAdb, sleepFn = {}, driverMode = AdbAuditClient.DRIVER_SDK, allowLogcatFallback = false)
        assertEquals(null, sdkStrict.captureAuditJson("com.example.strict", maxAttempts = 1))

        val baseline = autoClient.captureDisplayBaseline()
        assertEquals("custom_schedule", baseline.nightMode)
        assertEquals(1.25f, baseline.fontScale)
        assertTrue(autoClient.restoreDisplayBaseline("com.example.auto", baseline))

        // Clamp font scale, custom_bedtime, maxAttempts <= 0, mFocusedApp fallback, distinct req_id
        val statusReqIds = mutableListOf<String>()
        val extraAdb = FakeAdbRunner { args ->
            val cmd = args.joinToString(" ")
            when {
                cmd.contains("STATUS") -> {
                    val idx = args.indexOf("req_id")
                    if (idx >= 0 && idx + 1 < args.size) statusReqIds.add(args[idx + 1])
                    AdbResult(0, """Broadcast completed: result=-1, data="{"activeScreen":"S"}"""")
                }
                cmd.contains("cmd uimode night") -> AdbResult(0, "Night mode: custom bedtime")
                cmd.contains("font_scale") -> AdbResult(0, "9.5")
                cmd.contains("dumpsys window") -> AdbResult(0, "mCurrentFocus=null\nmFocusedApp=ActivityRecord{abc u0 com.fallback.pkg/.Act}")
                else -> AdbResult(0, "")
            }
        }
        val extraClient = AdbAuditClient(extraAdb, sleepFn = {})
        assertEquals(null, extraClient.captureAuditJson("com.fallback.pkg", maxAttempts = 0))
        assertEquals(null, extraClient.fetchStatusJson("com.fallback.pkg", maxAttempts = 0))
        assertEquals("com.fallback.pkg", extraClient.resolveActivePackage())
        val clBaseline = extraClient.captureDisplayBaseline()
        assertEquals("custom_bedtime", clBaseline.nightMode)
        assertEquals(2.0f, clBaseline.fontScale)
        assertTrue(extraClient.fetchStatusJson("com.fallback.pkg")?.contains("activeScreen") == true)
        assertTrue(extraClient.fetchStatusJson("com.fallback.pkg")?.contains("activeScreen") == true)
        assertEquals(2, statusReqIds.size)
        assertTrue(statusReqIds[0] != statusReqIds[1])
    }
}
