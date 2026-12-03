package com.jefferyforbes.flowdebugger.cli.crawl

import com.jefferyforbes.flowdebugger.cli.adb.AdbResult
import com.jefferyforbes.flowdebugger.cli.adb.AdbRunner
import com.jefferyforbes.flowdebugger.cli.fixtures.FakeAdbRunner
import com.jefferyforbes.flowdebugger.cli.transport.LoopbackHttpReply
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CrawlFailureDetectorTest {

    @Test
    fun `detectAndroidFailure identifies ANR and Crash from dumpsys window logcat and pidof while ignoring transport errors`() {
        // 1. ANR dialog in dumpsys window
        val anrDialogAdb = FakeAdbRunner { args ->
            val cmd = args.joinToString(" ")
            when {
                cmd.contains("dumpsys window") -> AdbResult(0, "Window{1 u0 Application Not Responding: com.example.app}")
                else -> AdbResult(0, "")
            }
        }
        val anrFromDialog = CrawlFailureDetector.detectAndroidFailure(anrDialogAdb, "com.example.app", "01-01 00:00:00.000", "h0", true)
        assertNotNull(anrFromDialog)
        assertEquals(ReproducerReason.Anr, anrFromDialog.reason)
        assertTrue(anrFromDialog.logsExcerpt.contains("Application Not Responding"))

        // 2. Crash dialog in dumpsys window
        val crashDialogAdb = FakeAdbRunner { args ->
            if (args.joinToString(" ").contains("dumpsys window")) {
                AdbResult(0, "mCurrentFocus=Window{2 u0 Application Error: com.example.app}")
            } else {
                AdbResult(0, "")
            }
        }
        val crashFromDialog = CrawlFailureDetector.detectAndroidFailure(crashDialogAdb, "com.example.app", null, "h0", false)
        assertNotNull(crashFromDialog)
        assertEquals(ReproducerReason.Crash, crashFromDialog.reason)

        // 3. Logcat ANR with -b fallback
        val logcatAnrAdb = FakeAdbRunner { args ->
            val cmd = args.joinToString(" ")
            when {
                cmd.contains("logcat") && cmd.contains("-b crash") -> AdbResult(1, "buffer unsupported")
                cmd.contains("logcat") -> AdbResult(0, "E ActivityManager: ANR in com.example.app (com.example.app/.MainActivity)\nReason: Input dispatching timed out")
                else -> AdbResult(0, "")
            }
        }
        val anrFromLogcat = CrawlFailureDetector.detectAndroidFailure(logcatAnrAdb, "com.example.app", null, "h0", true)
        assertNotNull(anrFromLogcat)
        assertEquals(ReproducerReason.Anr, anrFromLogcat.reason)
        assertTrue(anrFromLogcat.logsExcerpt.contains("ANR in com.example.app"))

        // 4. Foreign process FATAL EXCEPTION is ignored, target FATAL EXCEPTION triggers Crash
        val foreignCrashAdb = FakeAdbRunner { args ->
            if (args.joinToString(" ").contains("logcat")) {
                AdbResult(0, "FATAL EXCEPTION: main\nProcess: com.other.unrelated, PID: 999\njava.lang.NullPointerException")
            } else {
                AdbResult(0, "")
            }
        }
        assertNull(CrawlFailureDetector.detectAndroidFailure(foreignCrashAdb, "com.example.app", null, "h0", false))

        val targetCrashAdb = FakeAdbRunner { args ->
            if (args.joinToString(" ").contains("logcat")) {
                AdbResult(0, "E AndroidRuntime: FATAL EXCEPTION: main\nE AndroidRuntime: Process: com.example.app, PID: 123\njava.lang.IllegalStateException: boom")
            } else {
                AdbResult(0, "")
            }
        }
        val crashFromLogcat = CrawlFailureDetector.detectAndroidFailure(targetCrashAdb, "com.example.app", null, "h0", false)
        assertNotNull(crashFromLogcat)
        assertEquals(ReproducerReason.Crash, crashFromLogcat.reason)
        assertTrue(crashFromLogcat.logsExcerpt.contains("IllegalStateException: boom"))

        // 5. pidof non-zero confirms death when hasPriorActivity=true, unless ADB transport error
        val deadPidAdb = FakeAdbRunner { args ->
            if (args.joinToString(" ").contains("pidof")) AdbResult(1, "") else AdbResult(0, "")
        }
        val deadCrash = CrawlFailureDetector.detectAndroidFailure(deadPidAdb, "com.example.app", null, "h0", hasPriorActivity = true)
        assertNotNull(deadCrash)
        assertEquals(ReproducerReason.Crash, deadCrash.reason)
        assertNull(CrawlFailureDetector.detectAndroidFailure(deadPidAdb, "com.example.app", null, "h0", hasPriorActivity = false))

        val offlineAdb = FakeAdbRunner { args ->
            if (args.joinToString(" ").contains("pidof")) AdbResult(1, "error: device offline") else AdbResult(0, "")
        }
        assertNull(CrawlFailureDetector.detectAndroidFailure(offlineAdb, "com.example.app", null, "h0", hasPriorActivity = true))
    }

    @Test
    fun `detectDevServerFailure distinguishes disconnects 500s unhandled 422 exceptions from benign 422s`() {
        class StubRunner(
            private val reply: LoopbackHttpReply?,
            private val status: String?
        ) : SemanticCrawlActionRunner {
            override fun fetchAuditJson(minTouchTargetDp: Int) = null
            override fun executeCrawlAction(element: CrawlElement, inputValue: String?) = AdbResult(0, "")
            override fun executeCrawlBacktrack() = AdbResult(0, "")
            override fun lastHttpReply(): LoopbackHttpReply? = reply
            override fun fetchStatusJson(): String? = status
        }

        // 1. Disconnected + status null -> Crash
        val disconnected = CrawlFailureDetector.detectDevServerFailure(
            runner = StubRunner(LoopbackHttpReply(-1, "", "Connection refused"), null),
            initialLastError = null,
            pkg = "devserver.app",
            stateHash = "h0",
            duringAction = true
        )
        assertNotNull(disconnected)
        assertEquals(ReproducerReason.Crash, disconnected.reason)
        assertTrue(disconnected.logsExcerpt.contains("Connection refused"))

        // 2. HTTP 500 with stack_trace -> Crash
        val http500 = CrawlFailureDetector.detectDevServerFailure(
            runner = StubRunner(
                LoopbackHttpReply(500, """{"error":"IllegalStateException: Boom","stack_trace":"IllegalStateException: Boom\n\tat Foo.kt:12"}"""),
                """{"activeScreen":"Main","playbackState":"stopped","lastError":"IllegalStateException: Boom"}"""
            ),
            initialLastError = null,
            pkg = "devserver.app",
            stateHash = "h0",
            duringAction = true
        )
        assertNotNull(http500)
        assertTrue(http500.logsExcerpt.contains("Foo.kt:12"))

        // 3. HTTP 422 benign "not found" duringAction -> null (not a crash)
        val benign422 = CrawlFailureDetector.detectDevServerFailure(
            runner = StubRunner(
                LoopbackHttpReply(422, """{"error":"TAP target 'missing' not found"}"""),
                """{"lastError":"TAP target 'missing' not found"}"""
            ),
            initialLastError = null,
            pkg = "devserver.app",
            stateHash = "h0",
            duringAction = true
        )
        assertNull(benign422)

        // 4. HTTP 422 unhandled exception with stack trace duringAction -> Crash
        val exception422 = CrawlFailureDetector.detectDevServerFailure(
            runner = StubRunner(
                LoopbackHttpReply(422, """{"error":"IllegalStateException: Boom"}"""),
                """{"lastError":"IllegalStateException: Boom\n\tat App.kt:42"}"""
            ),
            initialLastError = null,
            pkg = "devserver.app",
            stateHash = "h0",
            duringAction = true
        )
        assertNotNull(exception422)
        assertTrue(exception422.logsExcerpt.contains("App.kt:42"))

        // 5. Healthy status with unchanged initialLastError -> null
        val healthy = CrawlFailureDetector.detectDevServerFailure(
            runner = StubRunner(LoopbackHttpReply(200, "{}"), """{"lastError":"old_err"}"""),
            initialLastError = "old_err",
            pkg = "devserver.app",
            stateHash = "h0",
            duringAction = false
        )
        assertNull(healthy)
    }

    @Test
    fun `buildTouchViolationLogsExcerpt formats ADB and DevServer summaries and truncates long logs`() {
        val longLines = (1..200).joinToString("\n") { "E AndroidRuntime: com.example.app line $it" }
        val adb = FakeAdbRunner { args ->
            if (args.joinToString(" ").contains("logcat")) AdbResult(0, longLines) else AdbResult(0, "")
        }
        val adbLogs = CrawlFailureDetector.buildTouchViolationLogsExcerpt(
            adb = adb,
            pkg = "com.example.app",
            activity = "MainActivity",
            stateHash = "h0",
            violationsCount = 2,
            startLogcatCursor = null
        )
        assertTrue(adbLogs.contains("Reason: touch_violation"))
        assertTrue(adbLogs.contains("com.example.app line 200"))

        val emptyAdbLogs = CrawlFailureDetector.buildTouchViolationLogsExcerpt(
            adb = FakeAdbRunner(),
            pkg = "com.example.app",
            activity = "MainActivity",
            stateHash = "h0",
            violationsCount = 1,
            startLogcatCursor = "01-01 00:00:00.000"
        )
        assertTrue(emptyAdbLogs.contains("No crash/ANR logcat errors recorded."))

        // Additional edge cases: last_error snake_case, Fatal signal, Force finishing, foreign >>>, >16KB truncation, buildLogcatArgs
        assertEquals("snake_err", CrawlFailureDetector.extractStatusLastError("""{"last_error":"snake_err"}"""))
        assertNull(CrawlFailureDetector.extractStatusLastError("   "))
        assertEquals(
            listOf("logcat", "-d", "-T", "01-01 00:00:00.000", "-b", "crash", "-b", "main", "-t", "50"),
            CrawlFailureDetector.buildLogcatArgs("01-01 00:00:00.000", 50, includeBuffers = true)
        )
        assertEquals(
            listOf("logcat", "-d", "-t", "50"),
            CrawlFailureDetector.buildLogcatArgs(null, 50, includeBuffers = false)
        )

        val nativeTombstoneAdb = FakeAdbRunner { args ->
            if (args.joinToString(" ").contains("logcat")) {
                AdbResult(0, "Fatal signal 11 (SIGSEGV) in tid 10 (main), pid 10 (com.example.app)\n>>> com.example.app <<<")
            } else {
                AdbResult(0, "")
            }
        }
        val nativeCrash = CrawlFailureDetector.detectAndroidFailure(nativeTombstoneAdb, "com.example.app", null, "h0", false)
        assertNotNull(nativeCrash)
        assertTrue(nativeCrash.logsExcerpt.contains("--- Logcat Excerpt ---"))

        val forceFinishAdb = FakeAdbRunner { args ->
            if (args.joinToString(" ").contains("logcat")) {
                AdbResult(0, "W ActivityTaskManager: Force finishing activity com.example.app/.MainActivity")
            } else {
                AdbResult(0, "")
            }
        }
        assertNotNull(CrawlFailureDetector.detectAndroidFailure(forceFinishAdb, "com.example.app", null, "h0", false))

        val foreignNativeAdb = FakeAdbRunner { args ->
            if (args.joinToString(" ").contains("logcat")) {
                AdbResult(0, "Fatal signal 11 (SIGSEGV)\n>>> com.other.app <<<")
            } else {
                AdbResult(0, "")
            }
        }
        assertNull(CrawlFailureDetector.detectAndroidFailure(foreignNativeAdb, "com.example.app", null, "h0", false))

        // > 16KB logcat triggers byte truncation marker
        val hugeLine = "E AndroidRuntime: com.example.app " + "X".repeat(300)
        val hugeLogcat = (1..80).joinToString("\n") { hugeLine }
        val hugeAdb = FakeAdbRunner { args ->
            if (args.joinToString(" ").contains("logcat")) AdbResult(0, hugeLogcat) else AdbResult(0, "")
        }
        val hugeLogs = CrawlFailureDetector.buildTouchViolationLogsExcerpt(hugeAdb, "com.example.app", "MainActivity", "h0", 1, null)
        assertTrue(hugeLogs.endsWith("... [truncated]"))

        // Assert exact DevServer logsExcerpt fields (activeScreen, playbackState, Reply Body) & statusCode=0 with reachable status
        class StatusOnlyRunner(private val reply: LoopbackHttpReply?, private val status: String?) :
            SemanticCrawlActionRunner, AdbRunner {
            override fun run(args: List<String>) = AdbResult(0, "")
            override fun fetchAuditJson(minTouchTargetDp: Int) = null
            override fun executeCrawlAction(element: CrawlElement, inputValue: String?) = AdbResult(0, "")
            override fun executeCrawlBacktrack() = AdbResult(0, "")
            override fun lastHttpReply(): LoopbackHttpReply? = reply
            override fun fetchStatusJson(): String? = status
        }
        val bodyOnly500 = CrawlFailureDetector.detectDevServerFailure(
            runner = StatusOnlyRunner(
                LoopbackHttpReply(500, """{"error":"boom"}"""),
                """{"activeScreen":"HomeScreen","playbackState":"stopped","lastError":"boom"}"""
            ),
            initialLastError = null,
            pkg = "devserver.app",
            stateHash = "h_ds",
            duringAction = true
        )!!
        assertTrue(bodyOnly500.logsExcerpt.contains("Package: devserver.app"))
        assertTrue(bodyOnly500.logsExcerpt.contains("State Hash: h_ds"))
        assertTrue(bodyOnly500.logsExcerpt.contains("Reply Body: {\"error\":\"boom\"}"))
        assertTrue(bodyOnly500.logsExcerpt.contains("activeScreen: HomeScreen"))
        assertTrue(bodyOnly500.logsExcerpt.contains("playbackState: stopped"))
        assertTrue(bodyOnly500.logsExcerpt.contains("lastError:\nboom"))

        val touchDsLogs = CrawlFailureDetector.buildTouchViolationLogsExcerpt(
            adb = StatusOnlyRunner(LoopbackHttpReply(200, ""), """{"activeScreen":"Cart","lastError":null}"""),
            pkg = "devserver.app",
            activity = "Cart",
            stateHash = "h_cart",
            violationsCount = 2,
            startLogcatCursor = null
        )
        assertTrue(touchDsLogs.contains("Reason: touch_violation"))
        assertTrue(touchDsLogs.contains("activeScreen: Cart"))

        // statusCode == 0 when /v1/status IS reachable does not falsely trigger disconnect duringAction
        assertNull(
            CrawlFailureDetector.detectDevServerFailure(
                runner = StatusOnlyRunner(LoopbackHttpReply(0, ""), """{"activeScreen":"Home"}"""),
                initialLastError = null,
                pkg = "devserver.app",
                stateHash = "h0",
                duringAction = true
            )
        )

        // pidof death includes Process Check line and omits Logcat Excerpt header when logcat is blank
        val silentPidAdb = FakeAdbRunner { args ->
            if (args.joinToString(" ").contains("pidof")) AdbResult(1, "dead") else AdbResult(0, "")
        }
        val silentPidFail = CrawlFailureDetector.detectAndroidFailure(silentPidAdb, "com.example.app", null, "h_pid", true)!!
        assertTrue(silentPidFail.logsExcerpt.contains("Process Check: pidof com.example.app -> exit=1 dead"))
        assertTrue(!silentPidFail.logsExcerpt.contains("--- Logcat Excerpt ---"))

        val dialogAnrAdb = FakeAdbRunner { args ->
            if (args.joinToString(" ").contains("dumpsys window")) {
                AdbResult(0, "Window{1 u0 Application Not Responding: com.example.app}")
            } else {
                AdbResult(0, "")
            }
        }
        val dialogAnr = CrawlFailureDetector.detectAndroidFailure(dialogAnrAdb, "com.example.app", null, "h_anr", true)!!
        assertTrue(dialogAnr.logsExcerpt.contains("Window Dialog: Window{1 u0 Application Not Responding: com.example.app}"))
    }
}
