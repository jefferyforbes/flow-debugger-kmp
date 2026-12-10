package com.jefferyforbes.flowdebugger.cli.crawl

import com.jefferyforbes.flowdebugger.cli.adb.AdbResult
import com.jefferyforbes.flowdebugger.cli.adb.AdbRunner
import com.jefferyforbes.flowdebugger.cli.fixtures.FakeAdbRunner
import com.jefferyforbes.flowdebugger.cli.transport.LoopbackHttpReply
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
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
            listOf("logcat", "-d", "-b", "crash", "-b", "main", "-T", "01-01 00:00:00.000"),
            CrawlFailureDetector.buildLogcatArgs("01-01 00:00:00.000", 50, includeBuffers = true)
        )
        assertEquals(
            listOf("logcat", "-d", "-T", "01-01 00:00:00.000"),
            CrawlFailureDetector.buildLogcatArgs("01-01 00:00:00.000", 50, includeBuffers = false)
        )
        assertEquals(
            listOf("logcat", "-d", "-t", "50"),
            CrawlFailureDetector.buildLogcatArgs(null, 50, includeBuffers = false)
        )
        val cursorCappedAdb = FakeAdbRunner { args ->
            if (args.contains("logcat")) {
                assertTrue(args.contains("-T") && !args.contains("-t"), "Expected -T without -t: $args")
                val noise = (1..500).joinToString("\n") { "I Noise: filler line $it" }
                AdbResult(0, "$noise\nFATAL EXCEPTION: main\nProcess: com.example.app, PID: 10")
            } else {
                AdbResult(0, "")
            }
        }
        val cursorCrash = CrawlFailureDetector.detectAndroidFailure(
            adb = cursorCappedAdb,
            pkg = "com.example.app",
            startLogcatCursor = "01-01 00:00:00.000",
            stateHash = "h0",
            hasPriorActivity = false
        )
        assertNotNull(cursorCrash)
        assertTrue(cursorCrash.logsExcerpt.contains("FATAL EXCEPTION: main"))
        assertTrue(!cursorCrash.logsExcerpt.contains("filler line 1\n"))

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

    @Test
    fun `detectDevServerFailure ignores benign 422 labels containing Error or Exception on both action and subsequent probe`() {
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

        val benignMessages = listOf(
            "TAP target 'Error: Retry' not found",
            "TAP target 'sub's Error: Retry' not found",
            "INPUT target 'Exception: Field' is disabled",
            "TAP target 'Throwable: Go' has no clickable action",
            "TAP target \"NullPointerException: Fake\" not clickable"
        )
        for (msg in benignMessages) {
            val escaped = msg.replace("\"", "\\\"")
            assertFalse(CrawlFailureDetector.isUnhandledExceptionError(msg), "Expected false for benign message: $msg")
            assertNull(
                CrawlFailureDetector.detectDevServerFailure(
                    runner = StubRunner(LoopbackHttpReply(422, """{"error":"$escaped"}"""), """{"lastError":"$escaped"}"""),
                    initialLastError = null,
                    pkg = "devserver.app",
                    stateHash = "h0",
                    duringAction = true
                ),
                "Expected null duringAction for benign 422: $msg"
            )
            // Subsequent null-audit probe (duringAction = false) with 200 status holding prior benign 422 must NOT escalate to Crash
            assertNull(
                CrawlFailureDetector.detectDevServerFailure(
                    runner = StubRunner(LoopbackHttpReply(200, "{}"), """{"activeScreen":"Home","lastError":"$escaped"}"""),
                    initialLastError = null,
                    pkg = "devserver.app",
                    stateHash = "h0",
                    duringAction = false
                ),
                "Expected null during probe for prior benign 422: $msg"
            )
        }

        // Real exceptions (stack trace or JVM exception prefix) still trigger Crash on probe as well as action
        assertTrue(CrawlFailureDetector.isUnhandledExceptionError("IllegalStateException: Element 'btn' not found\n\tat Foo.kt:12"))
        assertTrue(CrawlFailureDetector.isUnhandledExceptionError("NullPointerException: null object reference"))
        assertTrue(CrawlFailureDetector.isUnhandledExceptionError("java.lang.AssertionError: bad state"))
        assertNotNull(
            CrawlFailureDetector.detectDevServerFailure(
                runner = StubRunner(LoopbackHttpReply(200, "{}"), """{"lastError":"IllegalStateException: Boom\n\tat App.kt:9"}"""),
                initialLastError = null,
                pkg = "devserver.app",
                stateHash = "h0",
                duringAction = false
            )
        )
        // Unreachable /v1/status (statusJson == null) during probe still triggers Crash
        val unreachable = CrawlFailureDetector.detectDevServerFailure(
            runner = StubRunner(LoopbackHttpReply(200, "{}"), null),
            initialLastError = null,
            pkg = "devserver.app",
            stateHash = "h0",
            duringAction = false
        )
        assertNotNull(unreachable)
        assertTrue(unreachable.errorMessage.contains("DevServer unreachable"))
    }

    @Test
    fun `detectAndroidFailure enforces logcat package boundaries and isolates foreign crash blocks`() {
        fun logcatAdb(logcat: String) = FakeAdbRunner { args ->
            if (args.joinToString(" ").contains("logcat")) AdbResult(0, logcat) else AdbResult(0, "")
        }

        // 1. Prefix collision: com.example.app2 must NOT trigger Crash or ANR for com.example.app
        assertNull(CrawlFailureDetector.detectAndroidFailure(logcatAdb("FATAL EXCEPTION: main\nProcess: com.example.app2, PID: 999\njava.lang.RuntimeException: boom"), "com.example.app", null, "h0", false))
        assertNull(CrawlFailureDetector.detectAndroidFailure(logcatAdb("Fatal signal 11 (SIGSEGV)\n>>> com.example.app2 <<<"), "com.example.app", null, "h0", false))
        assertNull(CrawlFailureDetector.detectAndroidFailure(logcatAdb("W ActivityTaskManager: Force finishing activity com.example.app2/.MainActivity"), "com.example.app", null, "h0", false))
        assertNull(CrawlFailureDetector.detectAndroidFailure(logcatAdb("E ActivityManager: ANR in com.example.app2 (com.example.app2/.MainActivity)"), "com.example.app", null, "h0", false))
        assertNull(CrawlFailureDetector.detectAndroidFailure(logcatAdb("E InputDispatcher: Input dispatching timed out\nWindow: com.example.app2/MainActivity"), "com.example.app", null, "h0", false))

        // Input dispatching timed out WITH exact package in window -> ANR
        val windowAnr = CrawlFailureDetector.detectAndroidFailure(
            logcatAdb("E InputDispatcher: Input dispatching timed out\nWindow: com.example.app/MainActivity"),
            "com.example.app",
            null,
            "h0",
            false
        )
        assertNotNull(windowAnr)
        assertEquals(ReproducerReason.Anr, windowAnr.reason)

        // 2. Foreign crash block followed by unrelated heartbeat info log for target pkg -> ignored
        val foreignPlusHeartbeat = """
            12-03 17:00:00.001 E AndroidRuntime: FATAL EXCEPTION: main
            12-03 17:00:00.001 E AndroidRuntime: Process: com.other.unrelated, PID: 888
            12-03 17:00:00.001 E AndroidRuntime: java.lang.RuntimeException: foreign crash
            12-03 17:00:00.500 I Tag: com.example.app heartbeat ok
        """.trimIndent()
        assertNull(CrawlFailureDetector.detectAndroidFailure(logcatAdb(foreignPlusHeartbeat), "com.example.app", null, "h0", false))

        // 3. Crash block without Process header still ignores unrelated info line, while matching stack line at <pkg>
        val noProcessWithInfo = "FATAL EXCEPTION: main\njava.lang.RuntimeException: foreign\nI Tag: com.example.app heartbeat ok"
        assertNull(CrawlFailureDetector.detectAndroidFailure(logcatAdb(noProcessWithInfo), "com.example.app", null, "h0", false))
        val stackOnlyPrefix = "FATAL EXCEPTION: main\njava.lang.RuntimeException: other\n\tat com.example.app2.Main.onClick(Main.kt:1)"
        assertNull(CrawlFailureDetector.detectAndroidFailure(logcatAdb(stackOnlyPrefix), "com.example.app", null, "h0", false))
        val stackOnlyTarget = "FATAL EXCEPTION: main\njava.lang.RuntimeException: boom\n\tat com.example.app.Main.onClick(Main.kt:1)"
        assertNotNull(CrawlFailureDetector.detectAndroidFailure(logcatAdb(stackOnlyTarget), "com.example.app", null, "h0", false))

        // 4. Foreign crash followed by target crash -> extracts ONLY the target crash block
        val foreignThenTarget = """
            FATAL EXCEPTION: main
            Process: com.other.unrelated, PID: 111
            java.lang.RuntimeException: unrelated
            FATAL EXCEPTION: main
            Process: com.example.app, PID: 222
            java.lang.IllegalStateException: real target crash
        """.trimIndent()
        val isolatedCrash = CrawlFailureDetector.detectAndroidFailure(logcatAdb(foreignThenTarget), "com.example.app", null, "h0", false)!!
        assertEquals(ReproducerReason.Crash, isolatedCrash.reason)
        assertTrue(isolatedCrash.logsExcerpt.contains("real target crash"))
        assertFalse(isolatedCrash.logsExcerpt.contains("com.other.unrelated"))
    }

    @Test
    fun `detectDevServerFailure ignores apostrophe target labels and benign 422 action messages while catching real crashes`() {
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

        val benignMessages = listOf(
            "Target 'User's IllegalStateException: Retry' does not expose an OnClick semantics action",
            "No View or Compose host to tap 'User's RuntimeException: Go'",
            "Expected text 'IllegalStateException: Expected' on 'User's Error: Btn', found 'NullPointerException: Actual'",
            "Target 'User's IllegalStateException: Retry' failed action check"
        )
        for (msg in benignMessages) {
            assertFalse(CrawlFailureDetector.isUnhandledExceptionError(msg), "Expected benign=false for: $msg")
            val escaped = msg.replace("\"", "\\\"")
            assertNull(
                CrawlFailureDetector.detectDevServerFailure(
                    runner = StubRunner(LoopbackHttpReply(422, """{"error":"$escaped"}"""), """{"lastError":"$escaped"}"""),
                    initialLastError = null,
                    pkg = "devserver.app",
                    stateHash = "h0",
                    duringAction = true
                ),
                "Expected null duringAction for benign 422: $msg"
            )
            assertNull(
                CrawlFailureDetector.detectDevServerFailure(
                    runner = StubRunner(LoopbackHttpReply(200, "{}"), """{"lastError":"$escaped"}"""),
                    initialLastError = null,
                    pkg = "devserver.app",
                    stateHash = "h0",
                    duringAction = false
                ),
                "Expected null during probe for prior benign 422: $msg"
            )
        }

        assertTrue(CrawlFailureDetector.isUnhandledExceptionError("IllegalStateException: Can't open User's screen"))
    }

    @Test
    fun `detectAndroidFailure blocks foreign input timeout ANR bleed and foreign Fatal signal pid headers`() {
        fun logcatAdb(logcat: String) = FakeAdbRunner { args ->
            if (args.joinToString(" ").contains("logcat")) AdbResult(0, logcat) else AdbResult(0, "")
        }

        // 1. Foreign ANR in <otherPkg> + Input dispatching timed out + unrelated info heartbeat -> ignored
        val foreignAnrWithHeartbeat = """
            12-03 18:00:00 E ActivityManager: ANR in com.other.app (com.other.app/.MainActivity)
            12-03 18:00:00 E InputDispatcher: Input dispatching timed out (Waiting to send non-key event)
            12-03 18:00:00 I MyTag: com.example.app heartbeat ok
        """.trimIndent()
        assertNull(CrawlFailureDetector.detectAndroidFailure(logcatAdb(foreignAnrWithHeartbeat), "com.example.app", null, "h0", false))

        // 2. Foreign ANR in <otherPkg> in ±4 window even with WindowManager mention of target pkg -> ignored
        val foreignAnrWithSystemNeighbor = """
            12-03 18:00:00 E ActivityManager: ANR in com.other.app (com.other.app/.MainActivity)
            12-03 18:00:00 E InputDispatcher: Input dispatching timed out (Waiting to send non-key event)
            12-03 18:00:00 W WindowManager: Focused window com.example.app/.MainActivity
        """.trimIndent()
        assertNull(CrawlFailureDetector.detectAndroidFailure(logcatAdb(foreignAnrWithSystemNeighbor), "com.example.app", null, "h0", false))

        // 3. Input dispatching timed out with ONLY unrelated I/MyTag heartbeat in ±4 window -> ignored
        val isolatedTimeoutWithHeartbeat = """
            12-03 18:00:00 E InputDispatcher: Input dispatching timed out (Waiting to send non-key event)
            12-03 18:00:00 I MyTag: com.example.app heartbeat ok
        """.trimIndent()
        assertNull(CrawlFailureDetector.detectAndroidFailure(logcatAdb(isolatedTimeoutWithHeartbeat), "com.example.app", null, "h0", false))

        // 4. Input dispatching timed out attributing target package on system line or same line -> ANR detected
        val sameLineTimeout = "12-03 18:00:00 E InputDispatcher: Input dispatching timed out (com.example.app/.MainActivity)"
        assertEquals(
            ReproducerReason.Anr,
            CrawlFailureDetector.detectAndroidFailure(logcatAdb(sameLineTimeout), "com.example.app", null, "h0", false)?.reason
        )
        val reasonLineTimeout = "12-03 18:00:00 E InputDispatcher: Input dispatching timed out\nReason: com.example.app not responding"
        assertEquals(
            ReproducerReason.Anr,
            CrawlFailureDetector.detectAndroidFailure(logcatAdb(reasonLineTimeout), "com.example.app", null, "h0", false)?.reason
        )

        // 5. Foreign Fatal signal pid (<otherPkg>) without >>> ... <<< tombstone header -> ignored even with nearby target stack log
        val foreignFatalSignalNoTombstone = """
            12-03 18:00:00 F libc: Fatal signal 11 (SIGSEGV), code 1, tid 999 (RenderThread), pid 999 (com.other.app)
            12-03 18:00:00 I MyTag: at com.example.app.Foo.bar(Foo.kt:1)
        """.trimIndent()
        assertNull(CrawlFailureDetector.detectAndroidFailure(logcatAdb(foreignFatalSignalNoTombstone), "com.example.app", null, "h0", false))

        val prefixFatalSignalNoTombstone = """
            12-03 18:00:00 F libc: Fatal signal 11 (SIGSEGV), code 1, tid 999 (RenderThread), pid 999 (com.example.app2)
            12-03 18:00:00 I MyTag: at com.example.app.Foo.bar(Foo.kt:1)
        """.trimIndent()
        assertNull(CrawlFailureDetector.detectAndroidFailure(logcatAdb(prefixFatalSignalNoTombstone), "com.example.app", null, "h0", false))

        val targetFatalSignalNoTombstone =
            "12-03 18:00:00 F libc: Fatal signal 11 (SIGSEGV), code 1, tid 999 (RenderThread), pid 999 (com.example.app)"
        assertEquals(
            ReproducerReason.Crash,
            CrawlFailureDetector.detectAndroidFailure(logcatAdb(targetFatalSignalNoTombstone), "com.example.app", null, "h0", false)?.reason
        )
    }

    @Test
    fun `devserver transient five hundred is ignored only when allowed with healthy status and no new error`() {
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

        val transientReply = LoopbackHttpReply(500, """{"error":"Temporary audit/action failure"}""")
        val healthyStatus = """{"activeScreen":"Main","playbackState":"stopped"}"""
        val fatalStatus = """{"activeScreen":"Main","lastError":"FATAL EXCEPTION: main - NullPointerException"}"""

        for (duringAction in listOf(false, true)) {
            assertNull(
                CrawlFailureDetector.detectDevServerFailure(
                    runner = StubRunner(transientReply, healthyStatus),
                    initialLastError = null,
                    pkg = "devserver.app",
                    stateHash = "h0",
                    duringAction = duringAction,
                    allowTransientHttp500 = true
                )
            )
            assertNotNull(
                CrawlFailureDetector.detectDevServerFailure(
                    runner = StubRunner(transientReply, healthyStatus),
                    initialLastError = null,
                    pkg = "devserver.app",
                    stateHash = "h0",
                    duringAction = duringAction,
                    allowTransientHttp500 = false
                )
            )
            assertEquals(
                ReproducerReason.Crash,
                CrawlFailureDetector.detectDevServerFailure(
                    runner = StubRunner(transientReply, fatalStatus),
                    initialLastError = null,
                    pkg = "devserver.app",
                    stateHash = "h0",
                    duringAction = duringAction,
                    allowTransientHttp500 = true
                )?.reason
            )
            assertEquals(
                ReproducerReason.Crash,
                CrawlFailureDetector.detectDevServerFailure(
                    runner = StubRunner(transientReply, null),
                    initialLastError = null,
                    pkg = "devserver.app",
                    stateHash = "h0",
                    duringAction = duringAction,
                    allowTransientHttp500 = true
                )?.reason
            )
        }

        // L118 statusCode <= 0 boundary (0 -> disconnected, 1 -> unreachable during probe)
        val zeroReply = LoopbackHttpReply(0, "", error = null)
        val zeroFailure = CrawlFailureDetector.detectDevServerFailure(
            runner = StubRunner(zeroReply, null),
            initialLastError = null,
            pkg = "devserver.app",
            stateHash = "h0",
            duringAction = true
        )
        assertNotNull(zeroFailure)
        assertTrue(zeroFailure.errorMessage.contains("DevServer disconnected/crashed (connection closed)"))

        val statusOneProbe = CrawlFailureDetector.detectDevServerFailure(
            runner = StubRunner(LoopbackHttpReply(1, "{}", error = "timeout"), null),
            initialLastError = null,
            pkg = "devserver.app",
            stateHash = "h0",
            duringAction = false
        )
        assertNotNull(statusOneProbe)
        assertTrue(statusOneProbe.errorMessage.contains("DevServer unreachable (timeout)"))

        // extractReplyError blank JSON error falls back to reply.error, blank reply.error falls back to HTTP status
        val blankJsonReply = LoopbackHttpReply(500, """{"error":"   "}""", error = "socket err")
        val fallbackErr = CrawlFailureDetector.detectDevServerFailure(
            runner = StubRunner(blankJsonReply, healthyStatus),
            initialLastError = null,
            pkg = "devserver.app",
            stateHash = "h0",
            duringAction = true,
            allowTransientHttp500 = false
        )
        assertEquals("DevServer error: socket err", fallbackErr?.errorMessage)

        val bothBlankReply = LoopbackHttpReply(500, """{"error":"  "}""", error = "  ")
        val httpCodeFallback = CrawlFailureDetector.detectDevServerFailure(
            runner = StubRunner(bothBlankReply, healthyStatus),
            initialLastError = null,
            pkg = "devserver.app",
            stateHash = "h0",
            duringAction = false,
            allowTransientHttp500 = false
        )
        assertEquals("DevServer error: DevServer error (HTTP 500)", httpCodeFallback?.errorMessage)

        // stack_trace in reply body + error=none in buildDevServerLogsExcerpt
        val stackReply = LoopbackHttpReply(500, """{"stack_trace":"at Foo.bar(Foo.kt:1)"}""", error = null)
        val stackFailure = CrawlFailureDetector.detectDevServerFailure(
            runner = StubRunner(stackReply, healthyStatus),
            initialLastError = null,
            pkg = "devserver.app",
            stateHash = "h0",
            duringAction = false,
            allowTransientHttp500 = false
        )
        assertNotNull(stackFailure)
        assertTrue(stackFailure.logsExcerpt.contains("error=none"))
        assertTrue(stackFailure.logsExcerpt.contains("--- Reply Stack Trace ---"))
        assertTrue(stackFailure.logsExcerpt.contains("at Foo.bar(Foo.kt:1)"))

        // Force finishing activity crash excerpt & ANR Input dispatching timed out & AndroidRuntime touch excerpt
        val forceFinishAdb = FakeAdbRunner { args ->
            val cmd = args.joinToString(" ")
            when {
                cmd.contains("logcat -d") -> AdbResult(
                    0,
                    "01-01 00:00:01.000 I/ActivityTaskManager: Force finishing activity com.example.app/.MainActivity\n" +
                        "01-01 00:00:01.010 I/ActivityTaskManager: Killing process com.example.app\n"
                )
                cmd.contains("pidof") -> AdbResult(1, "")
                else -> AdbResult(0, "")
            }
        }
        val forceFinishCrash = CrawlFailureDetector.detectAndroidFailure(forceFinishAdb, "com.example.app", "01-01 00:00:00.000", "h1", false)
        assertNotNull(forceFinishCrash)
        assertEquals(ReproducerReason.Crash, forceFinishCrash.reason)
        assertTrue(forceFinishCrash.logsExcerpt.contains("Force finishing activity com.example.app/.MainActivity"))

        val inputTimeoutAdb = FakeAdbRunner { args ->
            val cmd = args.joinToString(" ")
            when {
                cmd.contains("logcat -d") -> AdbResult(
                    0,
                    "01-01 00:00:01.050 E/ActivityManager: Input dispatching timed out (5000ms)\n" +
                        "01-01 00:00:01.051 E/ActivityManager: Reason: com.example.app/.MainActivity is not responding\n"
                )
                else -> AdbResult(0, "")
            }
        }
        val inputTimeoutAnr = CrawlFailureDetector.detectAndroidFailure(inputTimeoutAdb, "com.example.app", "01-01 00:00:00.000", "h2", false)
        assertNotNull(inputTimeoutAnr)
        assertEquals(ReproducerReason.Anr, inputTimeoutAnr.reason)
        assertTrue(inputTimeoutAnr.logsExcerpt.contains("Input dispatching timed out"))

        // Touch violation AndroidRuntime inclusion vs unrelated noise exclusion
        val touchAdb = FakeAdbRunner { args ->
            if (args.joinToString(" ").contains("logcat -d")) {
                AdbResult(0, "unrelated line\nE/AndroidRuntime: touch warning\nI/App: com.example.app ready")
            } else {
                AdbResult(0, "")
            }
        }
        val touchLogs = CrawlFailureDetector.buildTouchViolationLogsExcerpt(
            adb = touchAdb,
            startLogcatCursor = null,
            pkg = "com.example.app",
            activity = "MainActivity",
            stateHash = "h3",
            violationsCount = 2
        )
        assertTrue(touchLogs.contains("E/AndroidRuntime: touch warning"))
        assertTrue(touchLogs.contains("com.example.app ready"))
        assertFalse(touchLogs.contains("unrelated line"))

        // truncateLogs boundary: exact 150 lines vs 151 lines, and exact 16384 bytes vs 16385 bytes
        val emptyProbe = CrawlFailureDetector.detectDevServerFailure(
            runner = StubRunner(LoopbackHttpReply(500, "{}"), """{"activeScreen":"S","lastError":""}"""),
            initialLastError = null,
            pkg = "devserver.app",
            stateHash = "h0",
            duringAction = false,
            allowTransientHttp500 = false
        )!!
        val baseLineCount = emptyProbe.logsExcerpt.lines().size
        val neededFor150 = 150 - baseLineCount
        val exact150Reply = LoopbackHttpReply(500, """{"stack_trace":"${(1 until neededFor150).joinToString("\\n") { "l$it" }}"}""")
        val exact150Logs = CrawlFailureDetector.detectDevServerFailure(
            runner = StubRunner(exact150Reply, """{"activeScreen":"S"}"""),
            initialLastError = null,
            pkg = "devserver.app",
            stateHash = "h0",
            duringAction = false,
            allowTransientHttp500 = false
        )!!.logsExcerpt
        // Verify exact truncation threshold across line counts 149..152
        fun logsWithExtraLines(extra: Int): String {
            val trace = (1..extra).joinToString("\\n") { "L$it" }
            return CrawlFailureDetector.detectDevServerFailure(
                runner = StubRunner(LoopbackHttpReply(500, """{"stack_trace":"$trace"}"""), null),
                initialLastError = null,
                pkg = "devserver.app",
                stateHash = "h0",
                duringAction = false,
                allowTransientHttp500 = false
            )!!.logsExcerpt
        }
        val base1 = logsWithExtraLines(1).lines().size
        val at150 = logsWithExtraLines(1 + (150 - base1))
        val at151 = logsWithExtraLines(1 + (151 - base1))
        assertFalse(at150.contains("... [truncated]"), "expected 150 lines not truncated:\n${at150.lines().size}")
        assertTrue(at151.contains("... [truncated]"), "expected 151 lines truncated")
        assertNotNull(exact150Logs)

        val oneCharBase = CrawlFailureDetector.detectDevServerFailure(
            runner = StubRunner(LoopbackHttpReply(500, """{"stack_trace":"x"}"""), null),
            initialLastError = null,
            pkg = "devserver.app",
            stateHash = "h0",
            duringAction = false,
            allowTransientHttp500 = false
        )!!.logsExcerpt.length
        val at16384 = CrawlFailureDetector.detectDevServerFailure(
            runner = StubRunner(LoopbackHttpReply(500, """{"stack_trace":"${"x".repeat(1 + (16384 - oneCharBase))}"}"""), null),
            initialLastError = null,
            pkg = "devserver.app",
            stateHash = "h0",
            duringAction = false,
            allowTransientHttp500 = false
        )!!.logsExcerpt
        val at16385 = CrawlFailureDetector.detectDevServerFailure(
            runner = StubRunner(LoopbackHttpReply(500, """{"stack_trace":"${"x".repeat(1 + (16385 - oneCharBase))}"}"""), null),
            initialLastError = null,
            pkg = "devserver.app",
            stateHash = "h0",
            duringAction = false,
            allowTransientHttp500 = false
        )!!.logsExcerpt
        assertEquals(16384, at16384.length)
        assertFalse(at16384.contains("... [truncated]"))
        assertTrue(at16385.endsWith("... [truncated]"))
    }
}
