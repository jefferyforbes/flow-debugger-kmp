@file:OptIn(ExperimentalEncodingApi::class)

package com.jefferyforbes.flowdebugger.cli.adb

import com.jefferyforbes.flowdebugger.cli.fixtures.FakeAdbRunner
import com.jefferyforbes.flowdebugger.cli.adb.AdbAuditClient
import com.jefferyforbes.flowdebugger.cli.adb.AdbResult
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AdbAuditClientTest {

    @Test
    fun `package-accepting methods reject invalid package names before running adb`() {
        val fakeAdb = FakeAdbRunner()
        val client = AdbAuditClient(fakeAdb, sleepFn = {})
        val invalidPackages = listOf("", "   ", "singleword", "123.invalid.pkg", "com.app; rm -rf /")

        for (badPkg in invalidPackages) {
            assertFailsWith<IllegalArgumentException> { client.clearAuditArtifacts(badPkg) }
            assertFailsWith<IllegalArgumentException> { client.triggerAudit(badPkg) }
            assertFailsWith<IllegalArgumentException> { client.pullAuditJsonOnce(badPkg) }
            assertFailsWith<IllegalArgumentException> { client.captureAuditJson(badPkg) }
            assertFailsWith<IllegalArgumentException> { client.fetchStatusJson(badPkg) }
            assertFailsWith<IllegalArgumentException> { client.sendActionBroadcast(badPkg, "PLAY") }
            assertFailsWith<IllegalArgumentException> {
                client.restoreDisplayBaseline(badPkg, AdbAuditClient.DisplayBaseline())
            }
        }
        assertEquals(0, fakeAdb.callCount)
    }

    @Test
    fun `resolveActivePackage skips system windows and falls back to resumed activity`() {
        val fakeAdb = FakeAdbRunner(
            responses = mapOf(
                "dumpsys window" to AdbResult(
                    0,
                    """
                    mCurrentFocus=Window{1234 u0 com.android.systemui/com.android.systemui.Shade}
                    mFocusedApp=ActivityRecord{5678 u0 com.google.android.gms/.auth.LoginActivity}
                    """.trimIndent()
                ),
                "dumpsys activity activities" to AdbResult(
                    0,
                    "  mResumedActivity: ActivityRecord{999 u0 com.example.shop/.MainActivity t12}"
                )
            )
        )
        val client = AdbAuditClient(fakeAdb, sleepFn = {})

        assertEquals("com.example.shop", client.resolveActivePackage())
        assertEquals(1, fakeAdb.count("dumpsys window"))
        assertEquals(1, fakeAdb.count("dumpsys activity activities"))
    }

    @Test
    fun `resolveActivePackage returns null when window and activity dumps yield no valid package`() {
        val fakeAdb = FakeAdbRunner(
            responses = mapOf(
                "dumpsys window" to AdbResult(0, "mCurrentFocus=null"),
                "dumpsys activity activities" to AdbResult(1, "error: device offline")
            )
        )
        val client = AdbAuditClient(fakeAdb, sleepFn = {})

        assertNull(client.resolveActivePackage())
    }

    @Test
    fun `captureAuditJson cleans stale files and pulls without wiping logcat`() {
        val validJson = """{"activity":"HomeActivity","touch_target_violations_count":0}"""
        val fakeAdb = FakeAdbRunner(
            responses = mapOf(
                "run-as com.example.app cat files/layout_audit.json" to AdbResult(0, validJson)
            )
        )
        val sleeps = mutableListOf<Long>()
        val client = AdbAuditClient(fakeAdb, sleepFn = { sleeps += it })

        val result = client.captureAuditJson("com.example.app", minTouchTargetDp = 44)
        assertEquals(validJson, result)
        assertTrue(sleeps.isEmpty())

        assertEquals(0, fakeAdb.count("logcat -c"))
        val runAsRmIdx = fakeAdb.calls.indexOfFirst { it.contains("run-as") && it.contains("rm") }
        val tmpRmIdx = fakeAdb.calls.indexOfFirst { it.contains("/data/local/tmp/layout_audit.json") && it.contains("rm") }
        val broadcastIdx = fakeAdb.calls.indexOfFirst {
            it.contains("am") && it.contains("broadcast") && it.contains("com.jefferyforbes.flowdebugger.AUDIT_LAYOUT")
        }

        assertTrue(runAsRmIdx >= 0)
        assertTrue(tmpRmIdx > runAsRmIdx)
        assertTrue(broadcastIdx > tmpRmIdx)
        assertTrue(fakeAdb.calls[broadcastIdx].contains("--receiver-ordered"))
        assertTrue(fakeAdb.calls[broadcastIdx].contains("--ei"))
        assertTrue(fakeAdb.calls[broadcastIdx].contains("44"))
    }

    @Test
    fun `captureAuditJson falls back to uiautomator when SDK broadcast is unhandled`() {
        val ttyXml = """
            <hierarchy rotation="0">
              <node index="0" text="Settings" resource-id="com.android.settings:id/title" class="android.widget.TextView" package="com.android.settings" content-desc="" clickable="true" enabled="true" focusable="true" scrollable="false" long-clickable="false" password="false" bounds="[0,0][80,80]" />
            </hierarchy>
            UI hierchary dumped to: /dev/tty
        """.trimIndent()
        val fakeAdb = FakeAdbRunner { args ->
            val cmd = args.joinToString(" ")
            when {
                cmd.contains("am broadcast") -> AdbResult(0, "Broadcast completed: result=0")
                cmd.contains("uiautomator dump /dev/tty") -> AdbResult(0, ttyXml)
                cmd.contains("wm density") -> AdbResult(0, "Physical density: 320")
                cmd.contains("wm size") -> AdbResult(0, "Physical size: 824x1830")
                else -> AdbResult(1, "")
            }
        }
        val client = AdbAuditClient(fakeAdb, sleepFn = {})
        val result = client.captureAuditJson("com.android.settings", minTouchTargetDp = 48)
        assertNotNull(result)
        assertTrue(result.contains("\"audit_source\": \"uiautomator\""))
        assertEquals("uiautomator", client.lastAuditSource)
        assertEquals(0, fakeAdb.count("logcat -c"))
    }

    @Test
    fun `captureAuditJson sleeps between misses in sdk mode and returns null after maxAttempts`() {
        val fakeAdb = FakeAdbRunner(defaultResult = AdbResult(1, ""))
        val sleeps = mutableListOf<Long>()
        val client = AdbAuditClient(fakeAdb, sleepFn = { sleeps += it }, driverMode = AdbAuditClient.DRIVER_SDK)

        val result = client.captureAuditJson(
            pkg = "com.example.app",
            minTouchTargetDp = 48,
            maxAttempts = 3,
            intervalMs = 200L
        )

        assertNull(result)
        assertEquals(listOf(200L, 200L), sleeps)
        assertEquals(0, fakeAdb.count("min_touch_target"))
    }

    @Test
    fun `pullAuditJsonOnce skips malformed and truncated files and falls back to logcat`() {
        val logcatPayload = """
            04-18 10:20:30.123  1234  5678 I FLOW_DEBUGGER_AUDIT: {
            04-18 10:20:30.124  1234  5678 I FLOW_DEBUGGER_AUDIT:   "activity": "Checkout",
            04-18 10:20:30.125  1234  5678 I FLOW_DEBUGGER_AUDIT:   "touch_target_violations_count": 2
            04-18 10:20:30.126  1234  5678 I FLOW_DEBUGGER_AUDIT: }
        """.trimIndent()
        val fakeAdb = FakeAdbRunner(
            responses = mapOf(
                "run-as com.example.app cat" to AdbResult(1, "run-as: package not debuggable"),
                "/sdcard/Android/data/com.example.app/files/layout_audit.json" to AdbResult(0, "{\"truncated\":"),
                "/data/local/tmp/layout_audit.json" to AdbResult(0, "[{\"not\":\"object\"}]"),
                "logcat -d -s FLOW_DEBUGGER_AUDIT:I" to AdbResult(0, logcatPayload)
            )
        )
        val client = AdbAuditClient(fakeAdb, sleepFn = {})

        val pulled = client.pullAuditJsonOnce("com.example.app")
        assertNotNull(pulled)
        assertTrue(pulled.contains("\"Checkout\""))
        assertTrue(pulled.startsWith("{") && pulled.endsWith("}"))
    }

    @Test
    fun `fetchStatusJson uses ordered broadcast or cursor logcat without wiping logcat`() {
        val validStatus = """{"activeScreen":"Cart","playbackState":"IDLE"}"""
        var pollCount = 0
        val fakeAdb = FakeAdbRunner { args ->
            if (args.contains("logcat") && args.contains("FLOW_DEBUGGER_STATUS:I")) {
                pollCount++
                if (pollCount == 1) {
                    AdbResult(0, "04-18 10:00:00.000 100 100 I FLOW_DEBUGGER_STATUS: {\"incomplete\":")
                } else {
                    AdbResult(0, "04-18 10:00:00.100 100 100 I FLOW_DEBUGGER_STATUS: $validStatus")
                }
            } else {
                AdbResult(0, "")
            }
        }
        val sleeps = mutableListOf<Long>()
        val client = AdbAuditClient(fakeAdb, sleepFn = { sleeps += it })

        val status = client.fetchStatusJson("com.example.app", maxAttempts = 3, intervalMs = 50L)
        assertEquals(validStatus, status)
        assertEquals(listOf(50L), sleeps)
        assertEquals(0, fakeAdb.count("logcat -c"))
        assertEquals(1, fakeAdb.count("com.jefferyforbes.flowdebugger.STATUS"))
    }

    @Test
    fun `display baseline captures values clamps font scale and restores safely on uimode error`() {
        val fakeAdb = FakeAdbRunner { args ->
            val cmd = args.joinToString(" ")
            when {
                cmd.contains("settings get system font_scale") -> AdbResult(0, "3.2")
                cmd.contains("cmd uimode night") && args.size == 4 -> AdbResult(0, "Night mode: yes")
                cmd.contains("cmd uimode night") && args.size == 5 -> AdbResult(1, "Error: uimode restricted")
                else -> AdbResult(0, "")
            }
        }
        val client = AdbAuditClient(fakeAdb, sleepFn = {})

        val baseline = client.captureDisplayBaseline()
        assertEquals(2.0f, baseline.fontScale)
        assertEquals("yes", baseline.nightMode)

        client.restoreDisplayBaseline(
            "com.example.app",
            AdbAuditClient.DisplayBaseline(fontScale = 0.1f, nightMode = "corrupt; rm -rf /")
        )
        assertTrue(fakeAdb.calls.any { it == listOf("shell", "settings", "put", "system", "font_scale", "0.5") })
        assertTrue(fakeAdb.calls.any { it == listOf("shell", "cmd", "uimode", "night", "no") })
        assertTrue(
            fakeAdb.calls.any {
                it == listOf(
                    "shell", "am", "broadcast",
                    "-a", "com.jefferyforbes.flowdebugger.ACTION",
                    "-p", "com.example.app",
                    "--es", "action", "clear_toggles"
                )
            }
        )
    }

    @Test
    fun `sendInputText clears field on empty input even when clearFirst is false`() {
        val fakeAdb = FakeAdbRunner()
        val client = AdbAuditClient(fakeAdb, sleepFn = {})

        assertTrue(client.sendInputText("", clearFirst = false))
        assertEquals(1, fakeAdb.count("KEYCODE_MOVE_END"))
        assertEquals(1, fakeAdb.count("KEYCODE_DEL"))
        assertEquals(0, fakeAdb.count("input text"))
    }

    @Test
    fun `sendInputText escapes mksh metacharacters encodes whitespace and splits control keys`() {
        val fakeAdb = FakeAdbRunner()
        val client = AdbAuditClient(fakeAdb, sleepFn = {})

        val payload = "<script>test'\"& \$;|\n   \t\\`()*?~#{}[]!"
        assertTrue(client.sendInputText(payload, clearFirst = true))

        assertEquals(1, fakeAdb.count("KEYCODE_MOVE_END"))
        assertEquals(1, fakeAdb.count("KEYCODE_DEL"))
        assertEquals(1, fakeAdb.count("KEYCODE_ENTER"))
        assertEquals(1, fakeAdb.count("KEYCODE_TAB"))

        val textArgs = fakeAdb.calls
            .filter { it.size == 4 && it[1] == "input" && it[2] == "text" }
            .map { it[3] }
        assertEquals(3, textArgs.size)
        assertEquals("\\<script\\>test\\'\\\"\\&%s\\$\\;\\|", textArgs[0])
        assertEquals("%s%s%s", textArgs[1])
        assertEquals("\\\\\\`\\(\\)\\*\\?\\~\\#\\{\\}\\[\\]\\!", textArgs[2])
    }

    @Test
    fun `sendInputText chunks long ASCII strings to 64 chars or fewer without splitting escapes`() {
        val fakeAdb = FakeAdbRunner()
        val client = AdbAuditClient(fakeAdb, sleepFn = {})

        val maxBoundary = "A".repeat(256)
        assertTrue(client.sendInputText(maxBoundary, clearFirst = false))

        val plainChunks = fakeAdb.calls
            .filter { it.size == 4 && it[1] == "input" && it[2] == "text" }
            .map { it[3] }
        assertEquals(4, plainChunks.size)
        assertTrue(plainChunks.all { it.length == 64 })

        fakeAdb.calls.clear()
        val boundaryAcrossEscape = "A".repeat(63) + "$ " + "B".repeat(63)
        assertTrue(client.sendInputText(boundaryAcrossEscape, clearFirst = false))

        val escapedChunks = fakeAdb.calls
            .filter { it.size == 4 && it[1] == "input" && it[2] == "text" }
            .map { it[3] }
        assertTrue(escapedChunks.all { it.length <= 64 })
        assertFalse(escapedChunks.any { it.endsWith("\\") || it.endsWith("%") })
    }

    @Test
    fun `sendInputText uses ADBKeyboard base64 broadcast when enabled and falls back cleanly on stock IME`() {
        val rtlArabic = "\u0645\u0631\u062d\u0628\u0627 \u0628\u0643"
        val adbKeyboardAdb = FakeAdbRunner(
            responses = mapOf(
                "ime list -s" to AdbResult(0, "com.google.android.inputmethod.latin/.LatinIME\ncom.android.adbkeyboard/.AdbIME")
            )
        )
        val adbKeyboardClient = AdbAuditClient(adbKeyboardAdb, sleepFn = {})
        assertTrue(adbKeyboardClient.sendInputText(rtlArabic, clearFirst = true))

        val b64Call = adbKeyboardAdb.calls.firstOrNull { it.contains("ADB_INPUT_B64") }
        assertNotNull(b64Call)
        val encodedArg = b64Call.last()
        assertEquals(rtlArabic, Base64.decode(encodedArg).decodeToString())

        val stockImeAdb = FakeAdbRunner(
            responses = mapOf(
                "ime list -s" to AdbResult(0, "com.google.android.inputmethod.latin/.LatinIME")
            )
        )
        val warnings = mutableListOf<String>()
        val stockClient = AdbAuditClient(stockImeAdb, sleepFn = {}).also {
            it.warningLogger = { msg -> warnings += msg }
        }
        assertFalse(stockClient.sendInputText("\uD83D\uDE80\u2728", clearFirst = true))
        assertEquals(1, stockImeAdb.count("ime list -s"))
        assertEquals(0, stockImeAdb.count("ADB_INPUT_B64"))
        assertEquals(0, stockImeAdb.count("KEYCODE_DEL"))
        assertEquals(1, warnings.size)
        assertTrue(warnings.first().contains("ADBKeyboard"))
    }

    @Test
    fun `readAuditFromLogcat reassembles nested objects and skips prior truncated blocks`() {
        val nestedPrettyLogcat = """
            04-18 10:20:00.000  1234  5678 I FLOW_DEBUGGER_AUDIT: {
            04-18 10:20:00.001  1234  5678 I FLOW_DEBUGGER_AUDIT:   "incomplete":
            04-18 10:20:30.100  1234  5678 I FLOW_DEBUGGER_AUDIT: {
            04-18 10:20:30.101  1234  5678 I FLOW_DEBUGGER_AUDIT:   "activity": "BasketActivity",
            04-18 10:20:30.102  1234  5678 I FLOW_DEBUGGER_AUDIT:   "interactive_elements": [
            04-18 10:20:30.103  1234  5678 I FLOW_DEBUGGER_AUDIT:     {
            04-18 10:20:30.104  1234  5678 I FLOW_DEBUGGER_AUDIT:       "id": "pay_btn",
            04-18 10:20:30.105  1234  5678 I FLOW_DEBUGGER_AUDIT:       "width_dp": 48
            04-18 10:20:30.106  1234  5678 I FLOW_DEBUGGER_AUDIT:     }
            04-18 10:20:30.107  1234  5678 I FLOW_DEBUGGER_AUDIT:   ],
            04-18 10:20:30.108  1234  5678 I FLOW_DEBUGGER_AUDIT:   "touch_target_violations_count": 0
            04-18 10:20:30.109  1234  5678 I FLOW_DEBUGGER_AUDIT: }
        """.trimIndent()
        val fakeAdb = FakeAdbRunner(
            responses = mapOf(
                "run-as com.example.app cat" to AdbResult(1, "denied"),
                "/sdcard/Android/data/com.example.app/files/layout_audit.json" to AdbResult(1, ""),
                "/data/local/tmp/layout_audit.json" to AdbResult(1, ""),
                "logcat -d -s FLOW_DEBUGGER_AUDIT:I" to AdbResult(0, nestedPrettyLogcat)
            )
        )
        val client = AdbAuditClient(fakeAdb, sleepFn = {})
        val pulled = client.pullAuditJsonOnce("com.example.app")
        assertNotNull(pulled)
        assertTrue(pulled.contains("\"BasketActivity\""))
        assertTrue(pulled.contains("\"interactive_elements\""))
        assertTrue(pulled.contains("\"pay_btn\""))
    }

    @Test
    fun `display baseline maps custom uimode formats and decoupled helpers validate scale and night mode`() {
        val fakeAdb = FakeAdbRunner { args ->
            val cmd = args.joinToString(" ")
            when {
                cmd.contains("settings get system font_scale") -> AdbResult(0, "1.3")
                cmd.contains("cmd uimode night") && args.size == 4 -> AdbResult(0, "Night mode: custom (type=schedule)")
                else -> AdbResult(0, "")
            }
        }
        val client = AdbAuditClient(fakeAdb, sleepFn = {})
        val baseline = client.captureDisplayBaseline()
        assertEquals(1.3f, baseline.fontScale)
        assertEquals("custom_schedule", baseline.nightMode)

        assertTrue(client.applyDisplayBaseline(AdbAuditClient.DisplayBaseline(fontScale = 4.0f, nightMode = "custom_bedtime")))
        assertTrue(fakeAdb.calls.any { it == listOf("shell", "settings", "put", "system", "font_scale", "2.0") })
        assertTrue(fakeAdb.calls.any { it == listOf("shell", "cmd", "uimode", "night", "custom_bedtime") })
        assertEquals(0, fakeAdb.count("clear_toggles"))

        assertTrue(client.clearStateToggles("com.example.app"))
        assertEquals(1, fakeAdb.count("clear_toggles"))
    }

    @Test
    fun `sendUnicodeText warns and aborts when ADBKeyboard is installed but inactive`() {
        val warnings = mutableListOf<String>()
        val fakeAdb = FakeAdbRunner(
            responses = mapOf(
                "ime list -s" to AdbResult(0, "com.google.android.inputmethod.latin/.LatinIME\ncom.android.adbkeyboard/.AdbIME"),
                "settings get secure default_input_method" to AdbResult(0, "com.google.android.inputmethod.latin/.LatinIME")
            )
        )
        val client = AdbAuditClient(fakeAdb, sleepFn = {}).also { it.warningLogger = { msg -> warnings += msg } }
        assertFalse(client.sendInputText("\u0645\u0631\u062d\u0628\u0627", clearFirst = true))
        assertEquals(0, fakeAdb.count("ADB_INPUT_B64"))
        assertTrue(warnings.single().contains("inactive"))
    }

    @Test
    fun `sendUnicodeText fails closed when querying default_input_method fails`() {
        val warnings = mutableListOf<String>()
        val fakeAdb = FakeAdbRunner(
            responses = mapOf(
                "ime list -s" to AdbResult(0, "com.android.adbkeyboard/.AdbIME"),
                "settings get secure default_input_method" to AdbResult(1, "permission denied")
            )
        )
        val client = AdbAuditClient(fakeAdb, sleepFn = {}).also { it.warningLogger = { msg -> warnings += msg } }
        assertFalse(client.sendInputText("\u0645\u0631\u062d\u0628\u0627", clearFirst = true))
        assertEquals(0, fakeAdb.count("KEYCODE_DEL"))
        assertEquals(0, fakeAdb.count("ADB_INPUT_B64"))
        assertTrue(warnings.single().contains("active IME"))
    }

    @Test
    fun `extractFirstBalancedJsonObject handles leading whitespace logcat tags and nested braces`() {
        val fakeAdb = FakeAdbRunner()
        val client = AdbAuditClient(fakeAdb, sleepFn = {})

        // Leading whitespace
        val whitespaceInput = "   {\"activity\": \"Main\"}"
        assertEquals("{\"activity\": \"Main\"}", client.extractFirstBalancedJsonObject(whitespaceInput))

        // Logcat prefix and trailing text
        val prefixedInput = "11-16 12:00:00.000 1234 1234 I FLOW_AUDIT: {\"activity\": \"Home\", \"count\": 2} [end]"
        assertEquals("{\"activity\": \"Home\", \"count\": 2}", client.extractFirstBalancedJsonObject(prefixedInput))

        // Nested objects with braces inside strings
        val complexInput = "[TAG] {\"title\": \"A {test}\", \"nested\": {\"valid\": true}} trailing"
        assertEquals("{\"title\": \"A {test}\", \"nested\": {\"valid\": true}}", client.extractFirstBalancedJsonObject(complexInput))

        // Stray closing brace before opening brace
        val strayInput = "some prefix } before {\"activity\": \"Detail\"}"
        assertEquals("{\"activity\": \"Detail\"}", client.extractFirstBalancedJsonObject(strayInput))

        // No valid JSON or unclosed brace
        assertNull(client.extractFirstBalancedJsonObject("plain logcat line without json"))
        assertNull(client.extractFirstBalancedJsonObject("{\"unclosed\": true"))
        assertNull(client.extractFirstBalancedJsonObject("} stray only"))
    }

    @Test
    fun `extractLastValidJsonObject tolerates leading whitespace and logcat prefixes across multiple lines`() {
        val fakeAdb = FakeAdbRunner()
        val client = AdbAuditClient(fakeAdb, sleepFn = {})

        val logcatLines = listOf(
            "11-16 10:00:00.000 100 100 I FLOW: {\"activity\": \"FirstActivity\"}",
            "random unformatted logcat line",
            "11-16 10:00:01.000 100 100 I FLOW: {\"activity\": \"SecondActivity\", \"touch_target_violations_count\": 0}"
        )

        val extracted = client.extractLastValidJsonObject(logcatLines, requireAuditRoot = true)
        assertEquals("{\"activity\": \"SecondActivity\", \"touch_target_violations_count\": 0}", extracted)

        // Multiline chunk with indentation
        val multiline = listOf(
            "   {\"activity\": \"IndentedActivity\",",
            "    \"touch_target_violations_count\": 1}"
        )
        val extractedMultiline = client.extractLastValidJsonObject(multiline, requireAuditRoot = true)
        assertNotNull(extractedMultiline)
        assertTrue(extractedMultiline.contains("IndentedActivity"))
        assertTrue(extractedMultiline.startsWith("{"))

        // Non-audit root filtering
        val nonAuditLines = listOf("[TAG] {\"unknown_key\": 42}")
        assertNull(client.extractLastValidJsonObject(nonAuditLines, requireAuditRoot = true))
        assertEquals("{\"unknown_key\": 42}", client.extractLastValidJsonObject(nonAuditLines, requireAuditRoot = false))
    }

    @Test
    fun `extractLastValidJsonObject handles same-line noise braces unclosed prefixes and nested multiline status json`() {
        val client = AdbAuditClient(FakeAdbRunner(), sleepFn = {})

        // Same-line noise brace before valid JSON after an older line
        val sameLineNoise = listOf(
            "{\"activity\": \"Old\"}",
            "D/Tag: {info} {\"activity\": \"New\"}"
        )
        assertEquals("{\"activity\": \"New\"}", client.extractLastValidJsonObject(sameLineNoise, requireAuditRoot = true))

        // Unclosed prefix brace before valid JSON
        val unclosedPrefix = listOf(
            "{\"activity\": \"Old\"}",
            "D/Tag: {broken {\"activity\": \"Recovered\"}"
        )
        assertEquals("{\"activity\": \"Recovered\"}", client.extractLastValidJsonObject(unclosedPrefix, requireAuditRoot = true))

        // Nested multiline JSON with requireAuditRoot = false must return outer root, not inner {"v": 1}
        val nestedStatus = listOf(
            "{",
            "  \"activeScreen\": \"Cart\",",
            "  \"meta\": {",
            "    \"v\": 1",
            "  }",
            "}"
        )
        val extractedStatus = client.extractLastValidJsonObject(nestedStatus, requireAuditRoot = false)
        assertNotNull(extractedStatus)
        assertTrue(extractedStatus.contains("\"activeScreen\""))
        assertTrue(extractedStatus.contains("\"meta\""))

        // Truncated outer JSON must not peel into inner nested fragment
        val truncatedNested = listOf("{\"unclosed\": {\"nested\": 1}")
        assertNull(client.extractLastValidJsonObject(truncatedNested, requireAuditRoot = false))
    }

    @Test
    fun `captureAuditJson skips transient error json file and polls until valid audit arrives`() {
        var catAttempts = 0
        val fakeAdb = FakeAdbRunner { args ->
            val cmd = args.joinToString(" ")
            when {
                cmd.contains("cat files/layout_audit.json") -> {
                    catAttempts++
                    if (catAttempts == 1) AdbResult(0, """{"error": "No active activity"}""")
                    else AdbResult(0, """{"activity": "HomeActivity", "touch_target_violations_count": 0}""")
                }
                else -> AdbResult(0, "")
            }
        }
        val client = AdbAuditClient(fakeAdb, sleepFn = {})
        val result = client.captureAuditJson("com.example.app", maxAttempts = 3, intervalMs = 0L)
        assertEquals("""{"activity": "HomeActivity", "touch_target_violations_count": 0}""", result)
        assertEquals(2, catAttempts)
    }

    @Test
    fun `sendActionBroadcast escapes JSON and mksh metacharacters at ADB boundary while preserving safe tokens`() {
        val fakeAdb = FakeAdbRunner()
        val client = AdbAuditClient(fakeAdb, sleepFn = {})

        assertFailsWith<IllegalArgumentException> {
            client.sendActionBroadcast("com.example.app", "   ")
        }
        assertFailsWith<IllegalArgumentException> {
            client.sendActionBroadcast("com.example.app", "DISPATCH_STEP", listOf("--es", "step", "bad\u0000payload"))
        }
        assertEquals(0, fakeAdb.callCount)

        client.sendActionBroadcast(
            "com.example.app",
            "DISPATCH_STEP",
            listOf("--es", "step", "{\"name\":\"tap btn\",\"type\":\"TAP\"}", "--es", "inject", "a; rm -rf /")
        )
        assertEquals(
            listOf(
                "shell", "am", "broadcast",
                "-a", "com.jefferyforbes.flowdebugger.DISPATCH_STEP",
                "-p", "com.example.app",
                "--es", "step", "'{\"name\":\"tap btn\",\"type\":\"TAP\"}'",
                "--es", "inject", "'a; rm -rf /'"
            ),
            fakeAdb.calls.last()
        )

        client.sendActionBroadcast("com.example.app", "STATE_TOGGLE", listOf("--es", "empty_val", ""))
        assertEquals(
            listOf(
                "shell", "am", "broadcast",
                "-a", "com.jefferyforbes.flowdebugger.STATE_TOGGLE",
                "-p", "com.example.app",
                "--es", "empty_val", "''"
            ),
            fakeAdb.calls.last()
        )

        client.sendActionBroadcast("com.example.app", "com.custom.ACTION WITH SPACE", listOf("--es", "k", "safe_value"))
        assertEquals(
            listOf(
                "shell", "am", "broadcast",
                "-a", "'com.custom.ACTION WITH SPACE'",
                "-p", "com.example.app",
                "--es", "k", "safe_value"
            ),
            fakeAdb.calls.last()
        )
    }

    @Test
    fun `pullAuditJsonOnce and fetchStatusJson reject non-object JSON payloads`() {
        // Arrange
        val nonObjectPayloads = listOf("null", "[1, 2]", "123", "\"str\"", "{bad")
        var currentPayload = "null"
        val fakeAdb = FakeAdbRunner { args ->
            val cmd = args.joinToString(" ")
            when {
                cmd.contains("cat files/layout_audit.json") -> AdbResult(0, currentPayload)
                cmd.contains("FLOW_DEBUGGER_STATUS:I") -> AdbResult(0, "FLOW_DEBUGGER_STATUS: $currentPayload")
                else -> AdbResult(0, "")
            }
        }
        val client = AdbAuditClient(fakeAdb, sleepFn = {})

        // Act & Assert
        for (payload in nonObjectPayloads) {
            currentPayload = payload
            assertNull(client.pullAuditJsonOnce("com.example.app"))
            assertNull(client.fetchStatusJson("com.example.app", maxAttempts = 1, intervalMs = 0L))
            assertNull(client.extractLastValidJsonObject(listOf(payload), requireAuditRoot = false))
        }
    }

    @Test
    fun `parseStatusJsonFromLogcat extracts last complete multiline or wrapped status object`() {
        // Arrange
        val multilineLogcat = """
            --------- beginning of main
            11-21 09:00:00.000 100 100 I FLOW_DEBUGGER_STATUS: {"activePreset":{"currentStep":0}}
            11-21 09:00:00.500 100 100 D OtherTag: {"ignored": true}
            11-21 09:00:01.000 100 100 I FLOW_DEBUGGER_STATUS: {
              "activePreset": {
                "id": "checkout",
                "currentStep": 2
              }
            }
            11-21 09:00:01.200 100 100 I OtherTag: trailing noise
        """.trimIndent()
        val wrappedPad = "a".repeat(3500)
        val chunkedLogcat = "11-21 09:00:02.000 100 100 I FLOW_DEBUGGER_STATUS: {\"pad\":\"$wrappedPad\"," +
            "\n11-21 09:00:02.001 100 100 I FLOW_DEBUGGER_STATUS: \"activePreset\":{\"currentStep\":4}}"

        // Act
        val parsedMultiline = AdbAuditClient.parseStatusJsonFromLogcat(multilineLogcat)
        val parsedChunked = AdbAuditClient.parseStatusJsonFromLogcat(chunkedLogcat)

        // Assert
        assertNotNull(parsedMultiline)
        assertTrue(parsedMultiline.contains("\"currentStep\": 2"))
        assertNotNull(parsedChunked)
        assertTrue(parsedChunked.contains("\"currentStep\":4"))
        assertNull(AdbAuditClient.parseStatusJsonFromLogcat(""))
        assertNull(AdbAuditClient.parseStatusJsonFromLogcat("   \n  "))
        assertNull(AdbAuditClient.parseStatusJsonFromLogcat("11-21 09:00:00.000 100 100 I FLOW_DEBUGGER_STATUS: {\"broken\":"))
        assertNull(AdbAuditClient.parseStatusJsonFromLogcat("11-21 09:00:00.000 100 100 I OTHER_TAG: {\"activePreset\":{\"currentStep\":1}}"))
    }

    @Test
    fun `display baseline clearActiveField and sendUnicodeText return false when ADB steps fail`() {
        var failStep = ""
        val warnings = mutableListOf<String>()
        val fakeAdb = FakeAdbRunner { args ->
            val cmd = args.joinToString(" ")
            when {
                failStep.isNotEmpty() && cmd.contains(failStep) -> AdbResult(1, "err:$failStep")
                cmd.contains("ime list -s") -> AdbResult(0, if (failStep == "NO_ADB_IME") "com.google.android.inputmethod.latin" else "com.android.adbkeyboard/.AdbIME")
                cmd.contains("default_input_method") -> AdbResult(0, if (failStep == "INACTIVE_IME") "com.google.android.inputmethod.latin" else "com.android.adbkeyboard/.AdbIME")
                else -> AdbResult(0, "")
            }
        }
        val client = AdbAuditClient(fakeAdb, sleepFn = {})
        client.warningLogger = { warnings += it }

        // clearAuditArtifacts removes stale files without touching logcat
        assertTrue(client.clearAuditArtifacts("com.example.app"))
        assertEquals(0, fakeAdb.count("logcat -c"))

        // applyDisplayBaseline & restoreDisplayBaseline partial failures
        failStep = "font_scale"
        assertFalse(client.applyDisplayBaseline(AdbAuditClient.DisplayBaseline(1.5f, "yes")))
        assertFalse(client.restoreDisplayBaseline("com.example.app", AdbAuditClient.DisplayBaseline()))

        failStep = "uimode night"
        assertFalse(client.applyDisplayBaseline(AdbAuditClient.DisplayBaseline(1.0f, "no")))

        failStep = "clear_toggles"
        assertFalse(client.clearStateToggles("com.example.app"))
        assertFalse(client.restoreDisplayBaseline("com.example.app", AdbAuditClient.DisplayBaseline()))

        // clearActiveField failure paths & ASCII chunk failure
        failStep = "KEYCODE_MOVE_END"
        assertFalse(client.sendInputText("abc", clearFirst = true))
        failStep = "KEYCODE_DEL"
        assertFalse(client.sendInputText("abc", clearFirst = true))
        failStep = "input text"
        assertFalse(client.sendInputText("abc", clearFirst = false))

        // sendUnicodeText failure paths
        failStep = "ime list"
        assertFalse(client.sendInputText("héllo", clearFirst = false))
        failStep = "NO_ADB_IME"
        assertFalse(client.sendInputText("héllo", clearFirst = false))
        failStep = "default_input_method"
        assertFalse(client.sendInputText("héllo", clearFirst = false))
        failStep = "INACTIVE_IME"
        assertFalse(client.sendInputText("héllo", clearFirst = false))
        failStep = "ADB_INPUT_B64"
        assertFalse(client.sendInputText("héllo", clearFirst = false))

        // Success path & IME auto-switch / ASCII fallback
        failStep = ""
        assertTrue(client.sendInputText("héllo", clearFirst = true))
        assertTrue(client.sendInputText("héllo", clearFirst = false, autoSwitchIme = true, allowAsciiFallback = true))
        failStep = "INACTIVE_IME"
        assertTrue(client.sendInputText("héllo", clearFirst = false, autoSwitchIme = true, allowAsciiFallback = false))
        assertTrue(fakeAdb.calls.any { it.contains("ime") && it.contains("set") })
        failStep = "NO_ADB_IME"
        assertTrue(client.sendInputText("héllo", clearFirst = false, autoSwitchIme = true, allowAsciiFallback = true))
        failStep = ""
        assertTrue(client.restoreDisplayBaseline("com.example.app", AdbAuditClient.DisplayBaseline(1.0f, "no")))
    }
}
