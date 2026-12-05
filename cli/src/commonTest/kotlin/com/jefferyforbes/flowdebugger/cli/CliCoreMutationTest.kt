package com.jefferyforbes.flowdebugger.cli

import com.jefferyforbes.flowdebugger.cli.adb.Adb
import com.jefferyforbes.flowdebugger.cli.adb.AdbAuditClient
import com.jefferyforbes.flowdebugger.cli.adb.AdbResult
import com.jefferyforbes.flowdebugger.cli.adb.SelectorResolver
import com.jefferyforbes.flowdebugger.cli.compare.CompareCommand
import com.jefferyforbes.flowdebugger.cli.compare.model.CompareSpec
import com.jefferyforbes.flowdebugger.cli.compare.record.SettlementPoller
import com.jefferyforbes.flowdebugger.cli.compare.record.StepDriver
import com.jefferyforbes.flowdebugger.cli.fixtures.FakeAdbRunner
import com.jefferyforbes.flowdebugger.cli.fixtures.FakeProcessExecutor
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CliCoreMutationTest {

    @AfterTest
    fun tearDown() {
        CliRuntime.sleeperOverride = null
    }

    @Test
    fun `CliPlatformUtils handles JSON recovery logcat blocks parent dir temp dir and backup replacement`() {
        // escapeAdbShellArg boundary chars: '+', '-', '=', ',', '@', ':', '/', '.', '_'
        assertEquals("a+b-c=d,e@f:g/h.i_j", CliPlatformUtils.escapeAdbShellArg("a+b-c=d,e@f:g/h.i_j"))
        assertEquals("''", CliPlatformUtils.escapeAdbShellArg(""))

        // extractBalancedJsonObjectsRecoveringPrefix with string escapes, maxRestarts=0, truncated JSON
        val nested = """{"a":"x\"}{\\y"} prefix { broken\n{"b":2}"""
        val objs = CliPlatformUtils.extractBalancedJsonObjectsRecoveringPrefix(nested)
        assertEquals(listOf("""{"a":"x\"}{\\y"}""", """{"b":2}"""), objs)

        // Truncated object starting with {"k": breaks early without skipping
        val truncated = """{"unclosed":1"""
        assertTrue(CliPlatformUtils.extractBalancedJsonObjectsRecoveringPrefix(truncated).isEmpty())

        // Non-object brace '{' followed by non-quote skips forward and finds next object
        val nonJsonBrace = """{not_json {"ok":true}"""
        assertEquals(listOf("""{"ok":true}"""), CliPlatformUtils.extractBalancedJsonObjectsRecoveringPrefix(nonJsonBrace))

        // maxRestarts=1 boundary
        val twoBadLines = "{\n{\n{\"c\":3}"
        assertEquals(emptyList(), CliPlatformUtils.extractBalancedJsonObjectsRecoveringPrefix(twoBadLines, maxRestarts = 0))
        assertEquals(listOf("""{"c":3}"""), CliPlatformUtils.extractBalancedJsonObjectsRecoveringPrefix(twoBadLines, maxRestarts = 2))

        // parseLogcatAuditOutput with FLOW_DEBUGGER_AUDIT blocks, untagged continuation lines, and logcat headers
        val logcat = """
            --------- beginning of main
            01-01 00:00:00.000  100  100 I Flow: FLOW_DEBUGGER_AUDIT: {"first":1}
            01-01 00:00:00.001  100  100 I Flow: FLOW_DEBUGGER_AUDIT: {"second":
              "line2"}
            01-01 00:00:00.002  100  100 D Tag: next log line stops untagged block
        """.trimIndent()
        val parsedLog = CliPlatformUtils.parseLogcatAuditOutput(logcat)
        assertEquals("{\"second\":\n  \"line2\"}", parsedLog)

        // resolveParentDir & resolveTempDir across HostOs
        assertEquals(".", CliPlatformUtils.resolveParentDir(""))
        assertEquals("/", CliPlatformUtils.resolveParentDir("/file.txt", HostOs.MACOSX))
        assertEquals("C:\\", CliPlatformUtils.resolveParentDir("C:\\file.txt", HostOs.WINDOWS))
        assertEquals("C:\\", CliPlatformUtils.resolveTempDir(HostOs.WINDOWS) { if (it == "TMPDIR") "C:" else null })
        assertEquals("/var/tmp", CliPlatformUtils.resolveTempDir(HostOs.LINUX) { if (it == "TMP") "/var/tmp/" else null })
        assertEquals("/tmp", CliPlatformUtils.resolveTempDir(HostOs.LINUX) { null })
        assertEquals(".", CliPlatformUtils.resolveTempDir(HostOs.WINDOWS) { null })

        // replaceFileWithBackup failure and rollback branches
        val files = mutableMapOf("src" to "new", "dst" to "old")
        val ops = CliPlatformUtils.BackupFileOps(
            exists = { it in files },
            rename = { s, d ->
                if (s == "src" && d == "dst") false
                else if (s == "dst" && d.startsWith("dst.bak")) {
                    files[d] = files.remove(s)!!; true
                } else false
            },
            remove = { files.remove(it) != null }
        )
        assertFalse(CliPlatformUtils.replaceFileWithBackup("missing", "dst", ops, 1) { 1L })
        assertTrue(CliPlatformUtils.replaceFileWithBackup("src", "src", ops, 1) { 1L })
        assertFalse(CliPlatformUtils.replaceFileWithBackup("src", "dst", ops, 1) { 1L })
        // When rename(src, dst) fails after backup, rollback fails above too; verify normal backup+restore path
        val files2 = mutableMapOf("src" to "new", "dst" to "old")
        var restored = false
        val opsRollback = CliPlatformUtils.BackupFileOps(
            exists = { it in files2 },
            rename = { s, d ->
                when {
                    s == "src" && d == "dst" -> false
                    s == "dst" && d.startsWith("dst.bak") -> { files2[d] = files2.remove(s)!!; true }
                    s.startsWith("dst.bak") && d == "dst" -> { restored = true; files2[d] = files2.remove(s)!!; true }
                    else -> false
                }
            },
            remove = { files2.remove(it) != null }
        )
        assertFalse(CliPlatformUtils.replaceFileWithBackup("src", "dst", opsRollback, 1) { 2L })
        assertTrue(restored)
    }

    @Test
    fun `BroadcastArgBuilders StepDriver SettlementPoller and CompareCommand cover edge boundaries`() {
        CliRuntime.sleeperOverride = {}

        // BroadcastArgBuilders: -k/-v flags, missing value, scenario -s missing, dispatch-step trailing --step
        assertNull(BroadcastArgBuilders.buildStateToggleArgs(listOf("-k")))
        assertNull(BroadcastArgBuilders.buildStateToggleArgs(listOf("-v")))
        assertEquals(
            listOf("--es", "toggle_key", "dark", "--ez", "toggle_value", "true"),
            BroadcastArgBuilders.buildStateToggleArgs(listOf("-k", "dark", "-v", "true"))
        )
        assertNull(BroadcastArgBuilders.buildScenarioArgs(listOf("-s")))
        assertEquals(
            listOf("--es", "scenario", "vip", "--ez", "reset_existing", "true"),
            BroadcastArgBuilders.buildScenarioArgs(listOf("-s", "vip", "--reset"))
        )
        assertEquals(listOf("--step"), BroadcastArgBuilders.buildDispatchStepArgs(listOf("--step")))
        assertEquals(
            listOf("--es", "step", "{}"),
            BroadcastArgBuilders.buildDispatchStepArgs(listOf("--step", "{}"))
        )
        // Missing value for --es triple
        assertNull(BroadcastArgBuilders.buildDispatchStepArgs(listOf("--es", "k")))

        // StepDriver viewport center calculation & scroll directions
        val adbCalls = mutableListOf<List<String>>()
        val auditJson = """
            {
              "activity": "ScrollAct",
              "density": 2.0,
              "screen_width_dp": 400,
              "screen_height_dp": 800,
              "interactive_elements": []
            }
        """.trimIndent()
        val fakeAdb = FakeAdbRunner { args ->
            adbCalls += args
            when {
                args.contains("cat") -> AdbResult(0, auditJson)
                else -> AdbResult(0, "")
            }
        }
        val exec = FakeProcessExecutor(
            onRun = { argv, _, _ -> adbCalls += argv; 0 },
            onCapture = { argv, _ ->
                adbCalls += argv
                when {
                    argv.contains("cat") -> 0 to auditJson
                    else -> 0 to ""
                }
            }
        )
        val rawSpec = SafeJson.parseObjectOrNull(
            """
            {
              "package": "com.app",
              "steps": [
                {"name": "start", "type": "activity", "target": "ScrollAct"},
                {"name": "ScrollUp", "type": "scroll", "target": "list", "direction": "up"}
              ]
            }
            """.trimIndent()
        )!!
        val spec = CompareSpec(rawSpec, "/tmp/out", "com.app", "ScrollAct", 2, 1.0, null, null, null, false, null, null, null, "stills")
        val auditClient = AdbAuditClient(fakeAdb, driverMode = AdbAuditClient.DRIVER_SDK, sleepFn = {})
        val driver = StepDriver(spec, Adb(null, exec), "baseline", exec, auditClient)
        driver.goTo(1)
        val swipeCmd = adbCalls.last { it.contains("swipe") }
        // viewport center: (400 * 2.0) / 2 = 400, (800 * 2.0) / 2 = 800; direction up -> dy=+500 -> endY=1300
        assertEquals("400", swipeCmd[swipeCmd.indexOf("swipe") + 1])
        assertEquals("800", swipeCmd[swipeCmd.indexOf("swipe") + 2])
        assertEquals("400", swipeCmd[swipeCmd.indexOf("swipe") + 3])
        assertEquals("1300", swipeCmd[swipeCmd.indexOf("swipe") + 4])

        // SettlementPoller: awaitStepReady, awaitHotReloadAck, awaitStableTarget drift & reset
        var pollCount = 0
        val pollAdb = FakeAdbRunner { args ->
            val joined = args.joinToString(" ")
            when {
                joined.contains("STATUS") -> {
                    pollCount++
                    if (pollCount == 1) AdbResult(1, "not ready")
                    else AdbResult(0, "Broadcast completed: result=1, data=\"{\"activePreset\":{\"currentStep\":2}}\"")
                }
                joined.contains("AUDIT_LAYOUT") || joined.contains("cat files/layout_audit.json") -> {
                    val body = when (pollCount++) {
                        0 -> """{"activity":"A","views":[]}"""
                        1 -> """{"activity":"A","views":[{"id":"btn","test_tag":"btn","class":"Button","bounds_dp":{"left":10,"top":20,"right":90,"bottom":68,"width":80,"height":48}}]}"""
                        else -> """{"activity":"A","views":[{"id":"btn","test_tag":"btn","class":"Button","bounds_dp":{"left":12,"top":22,"right":92,"bottom":70,"width":80,"height":48}}]}"""
                    }
                    AdbResult(0, "Broadcast completed: result=1, data=\"$body\"")
                }
                else -> AdbResult(0, "")
            }
        }
        val pollClient = AdbAuditClient(pollAdb, driverMode = AdbAuditClient.DRIVER_SDK, sleepFn = {})
        assertTrue(SettlementPoller.awaitStepReady(pollClient, "com.app", expectedStep = 2, maxAttempts = 3, intervalMs = 0L))
        pollCount = 0
        assertTrue(SettlementPoller.awaitHotReloadAck(pollClient, "com.app"))

        pollCount = 0
        val stable = SettlementPoller.awaitStableTarget(
            auditClient = pollClient,
            pkg = "com.app",
            query = SelectorResolver.SelectorQuery(resourceId = "btn"),
            matchAnyFallbackField = false,
            timeoutMs = 300L,
            pollIntervalMs = 100L
        )
        assertTrue(stable is SelectorResolver.Outcome.Found)

        // CompareCommand help, invalid options & usage
        assertEquals(0, CompareCommand.run(listOf("--help"), null) { null })
        assertEquals(1, CompareCommand.run(listOf("--min-touch-target"), null) { null })
        assertEquals(1, CompareCommand.run(listOf("--serial"), null) { null })
        assertEquals(1, CompareCommand.run(listOf("--serial", "emu-1", "--min-touch-target", "32", "nonexistent_spec_r3.json"), null) { null })

        // extractBalancedJsonObjectsRecoveringPrefix whitespace skipping & isSafeAdbShellArgChar ASCII boundaries
        assertEquals(emptyList(), CliPlatformUtils.extractBalancedJsonObjectsRecoveringPrefix("{   \n\t \"k\":1"))
        assertEquals(listOf("""{"k":1}"""), CliPlatformUtils.extractBalancedJsonObjectsRecoveringPrefix("{ x\n{\"k\":1}"))
        assertEquals("AZaz09_./:=,@+-", CliPlatformUtils.escapeAdbShellArg("AZaz09_./:=,@+-"))
        assertEquals("'a b'", CliPlatformUtils.escapeAdbShellArg("a b"))
    }
}
