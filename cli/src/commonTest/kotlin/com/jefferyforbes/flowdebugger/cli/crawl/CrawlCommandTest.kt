package com.jefferyforbes.flowdebugger.cli.crawl

import com.jefferyforbes.flowdebugger.cli.CliRuntime
import com.jefferyforbes.flowdebugger.cli.FlowDebuggerCli
import com.jefferyforbes.flowdebugger.cli.SafeJson
import com.jefferyforbes.flowdebugger.cli.fixtures.FakeAdbRunner
import com.jefferyforbes.flowdebugger.cli.fixtures.FakeProcessExecutor
import com.jefferyforbes.flowdebugger.cli.adb.AdbResult
import com.jefferyforbes.flowdebugger.cli.platform.CliArtifactPaths
import com.jefferyforbes.flowdebugger.cli.platform.CompareFiles
import com.orion.nativeio.fs.PlatformFileSystem
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CrawlCommandTest {

    private var testArtifactDir: String? = null

    @BeforeTest
    fun setUpArtifactDir() {
        val dir = PlatformFileSystem.createTempDir("crawl_cmd_artifacts_")
        testArtifactDir = dir
        CliArtifactPaths.baseDirOverrideForTesting = dir
    }

    @AfterTest
    fun tearDownArtifactDir() {
        CliArtifactPaths.baseDirOverrideForTesting = null
        testArtifactDir?.let { PlatformFileSystem.deleteRecursively(it) }
        testArtifactDir = null
    }

    private fun sampleAuditJson(violations: Int): String = """
        {
          "activity": "MainActivity",
          "density": 2.0,
          "screen_width_dp": 412,
          "screen_height_dp": 892,
          "touch_target_violations_count": $violations,
          "total_interactive_elements": 1,
          "total_views_inspected": 1,
          "interactive_elements": [
            {"id": "btn_primary", "class": "Button", "width_dp": 120, "height_dp": ${if (violations > 0) 32 else 48}, "passes_48dp": ${violations == 0}}
          ],
          "views": [
            {"id": "btn_primary", "class": "Button", "bounds_dp": {"left": 0, "top": 0, "right": 120, "bottom": ${if (violations > 0) 32 else 48}, "width": 120, "height": ${if (violations > 0) 32 else 48}}, "padding_dp": {"left": 0, "top": 0, "right": 0, "bottom": 0}}
          ]
        }
    """.trimIndent()

    @Test
    fun `parseCrawlArgs resolves defaults aliases platforms and boundary values`() {
        val (defaults, defaultErr) = CrawlCommand.parseCrawlArgs(emptyList())
        assertNull(defaultErr)
        assertEquals(CrawlCommandConfig(), defaults)

        val (aliased, aliasedErr) = CrawlCommand.parseCrawlArgs(
            listOf(
                "--max-depth", "0",
                "--max-states", "1",
                "--strength", "1",
                "--delay-ms", "0",
                "--assert-touch",
                "-P", "iOS",
                "-o", "out/crawl.json",
                "--matrix", "matrix.json",
                "--bundle-dir", "out/bundles"
            )
        )
        assertNull(aliasedErr)
        assertEquals(
            CrawlCommandConfig(
                maxDepth = 0,
                maxStates = 1,
                strength = 1,
                delayMs = 0L,
                assertTouch = true,
                minTouchTargetDp = 44,
                outputPath = "out/crawl.json",
                matrixPath = "matrix.json",
                bundleDir = "out/bundles"
            ),
            aliased
        )

        val (explicitWinsAfter, afterErr) = CrawlCommand.parseCrawlArgs(listOf("-P", "ios", "--target-dp", "60"))
        assertNull(afterErr)
        assertEquals(60, explicitWinsAfter?.minTouchTargetDp)

        val (explicitWinsBefore, beforeErr) = CrawlCommand.parseCrawlArgs(listOf("--min-touch-target", "52", "--platform", "web"))
        assertNull(beforeErr)
        assertEquals(52, explicitWinsBefore?.minTouchTargetDp)

        for ((platform, expectedDp) in listOf("android" to 48, "ios" to 44, "desktop" to 24, "macos" to 24, "web" to 24)) {
            val (cfg, err) = CrawlCommand.parseCrawlArgs(listOf("-P", platform))
            assertNull(err)
            assertEquals(expectedDp, cfg?.minTouchTargetDp)
        }
    }

    @Test
    fun `parseCrawlArgs rejects missing values out-of-range numbers invalid platforms and stray flags`() {
        val missingValueFlags = listOf(
            "--max-depth", "--max-states", "--t-way", "--strength",
            "--delay", "--delay-ms", "--min-touch-target", "--target-dp",
            "-P", "--platform", "-o", "--output", "--matrix", "--bundle-dir"
        )
        for (flag in missingValueFlags) {
            val (eofCfg, eofErr) = CrawlCommand.parseCrawlArgs(listOf(flag))
            assertNull(eofCfg, "Expected null config for EOF $flag")
            assertNotNull(eofErr, "Expected error for EOF $flag")
            assertTrue(eofErr.contains("Missing value"), "Expected Missing value message for EOF $flag, got $eofErr")

            val (nextFlagCfg, nextFlagErr) = CrawlCommand.parseCrawlArgs(listOf(flag, "--assert-touch"))
            assertNull(nextFlagCfg, "Expected null config for $flag before another flag")
            assertNotNull(nextFlagErr, "Expected error for $flag before another flag")
            assertTrue(nextFlagErr.contains("Missing value"), "Expected Missing value message for $flag, got $nextFlagErr")
        }

        val invalidCases = listOf(
            listOf("--t-way", "0") to "Invalid --t-way",
            listOf("--t-way", "4") to "Invalid --t-way",
            listOf("--t-way", "abc") to "Invalid --t-way",
            listOf("--min-touch-target", "0") to "Invalid --min-touch-target",
            listOf("--min-touch-target", "-5") to "Invalid --min-touch-target",
            listOf("--min-touch-target", "abc") to "Invalid --min-touch-target",
            listOf("-P", "windows") to "Unknown platform",
            listOf("--platform", "bogus") to "Unknown platform",
            listOf("--max-depth", "-1") to "Invalid --max-depth",
            listOf("--max-depth", "abc") to "Invalid --max-depth",
            listOf("--max-states", "0") to "Invalid --max-states",
            listOf("--max-states", "-3") to "Invalid --max-states",
            listOf("--max-states", "abc") to "Invalid --max-states",
            listOf("--delay", "-1") to "Invalid --delay",
            listOf("--delay-ms", "abc") to "Invalid --delay-ms",
            listOf("-o", "") to "must not be blank",
            listOf("-o", "   ") to "must not be blank",
            listOf("--matrix", "") to "must not be blank",
            listOf("--matrix", "  ") to "must not be blank",
            listOf("--bundle-dir", "") to "must not be blank",
            listOf("--bundle-dir", "  ") to "must not be blank",
            listOf("--bundle-dir", "/") to "must not be blank",
            listOf("--bundle-dir", "///") to "must not be blank",
            listOf("--bundle-dir", " \\ ") to "must not be blank",
            listOf("--bogus") to "Unknown option",
            listOf("-x") to "Unknown option",
            listOf("unexpected_positional") to "Unexpected argument",
            listOf("-s", "emu-1") to "before 'crawl'",
            listOf("-p", "com.example.app") to "before 'crawl'",
            listOf("--device", "emu-1") to "before 'crawl'",
            listOf("--package", "com.example.app") to "before 'crawl'"
        )
        for ((badArgs, expectedFragment) in invalidCases) {
            val (cfg, err) = CrawlCommand.parseCrawlArgs(badArgs)
            assertNull(cfg, "Expected rejection for $badArgs")
            assertNotNull(err, "Expected error message for $badArgs")
            assertTrue(err.contains(expectedFragment), "Expected '$expectedFragment' in '$err' for $badArgs")
        }
    }

    @Test
    fun `runWithRunner validates arguments package and assert-touch using FakeAdbRunner`() {
        val fakeAdb = FakeAdbRunner(
            responses = mapOf("files/layout_audit.json" to AdbResult(0, sampleAuditJson(violations = 0)))
        )

        assertEquals(1, CrawlCommand.runWithRunner(listOf("--t-way", "9"), null, "com.example.app", fakeAdb))
        assertEquals(1, CrawlCommand.runWithRunner(listOf("--bundle-dir", "/"), null, "com.example.app", fakeAdb))
        assertEquals(1, CrawlCommand.runWithRunner(emptyList(), null, null, fakeAdb))
        assertEquals(1, CrawlCommand.runWithRunner(emptyList(), null, "   ", fakeAdb))
        assertEquals(0, fakeAdb.callCount)

        val tempDir = PlatformFileSystem.createTempDir("crawl_command_test_")
        val outFile = "$tempDir/nested/crawl_graph.json"
        try {
            val exitOk = CrawlCommand.runWithRunner(
                listOf("--max-depth", "0", "--max-states", "1", "--delay", "0", "-o", outFile),
                device = null,
                targetPackage = "com.example.app",
                adb = fakeAdb
            )
            assertEquals(0, exitOk)
            assertTrue(fakeAdb.callCount > 0)
            assertTrue(CliRuntime.fileExists(outFile))
            val savedJson = CliRuntime.readFileBytes(outFile)?.decodeToString().orEmpty()
            assertTrue(savedJson.contains("\"total_states_discovered\""))
            assertTrue(savedJson.contains("\"MainActivity\""))
            assertFalse(savedJson.isBlank())

            val exitMissingMatrix = CrawlCommand.runWithRunner(
                listOf("--matrix", "$tempDir/does_not_exist.json"),
                device = null,
                targetPackage = "com.example.app",
                adb = fakeAdb
            )
            assertEquals(1, exitMissingMatrix)
        } finally {
            PlatformFileSystem.deleteRecursively(tempDir)
        }

        assertEquals(
            0,
            CrawlCommand.runWithRunner(
                listOf("--max-depth", "0", "--max-states", "1", "--delay", "0", "--assert-touch"),
                device = null,
                targetPackage = "com.example.app",
                adb = fakeAdb
            )
        )

        val violatingAdb = FakeAdbRunner(
            responses = mapOf("files/layout_audit.json" to AdbResult(0, sampleAuditJson(violations = 1)))
        )
        val tmpBundleDir = PlatformFileSystem.createTempDir("crawl_cmd_bundle_")
        try {
            assertEquals(
                1,
                CrawlCommand.runWithRunner(
                    listOf("--max-depth", "0", "--max-states", "1", "--delay", "0", "--assert-touch", "--bundle-dir", tmpBundleDir),
                    device = null,
                    targetPackage = "com.example.app",
                    adb = violatingAdb
                )
            )
            assertTrue(CliRuntime.fileExists("$tmpBundleDir/touch_violation_${CrawlStateNode.computeStateHash("MainActivity", 412, 892, listOf(CrawlElement("btn_primary", "Button", 0, 0, 120, 32, false))).take(8)}_1/bundle.json"))

            // Crash during crawl returns exit code 1 even without --assert-touch and saves -o JSON + prints summary
            val stdoutLines = mutableListOf<String>()
            val prevStdout = CliRuntime.stdoutWriterOverride
            CliRuntime.stdoutWriterOverride = { stdoutLines += it }
            val crashOut = "$tmpBundleDir/crash_report.json"
            val crashAdb = FakeAdbRunner { args ->
                if (args.joinToString(" ").contains("dumpsys window")) {
                    AdbResult(0, "Window{1 u0 Application Error: com.example.app}")
                } else {
                    AdbResult(0, "")
                }
            }
            try {
                assertEquals(
                    1,
                    CrawlCommand.runWithRunner(
                        listOf("--max-depth", "1", "--max-states", "2", "--delay", "0", "--bundle-dir", "$tmpBundleDir/crash_bundles", "-o", crashOut),
                        device = null,
                        targetPackage = "com.example.app",
                        adb = crashAdb
                    )
                )
            } finally {
                CliRuntime.stdoutWriterOverride = prevStdout
            }
            assertTrue(CliRuntime.fileExists(crashOut))
            val savedCrash = CompareFiles.read(crashOut).orEmpty()
            assertTrue(savedCrash.contains("\"is_success\": false"))
            assertTrue(savedCrash.contains("\"reproducer_bundles\""))
            assertTrue(stdoutLines.any { it.contains("Bundle Dir: $tmpBundleDir/crash_bundles") })
            assertTrue(stdoutLines.any { it.contains("Exploration halted due to failure") })
            assertTrue(stdoutLines.any { it.contains("Reproducer Bundles:") })
            assertTrue(stdoutLines.any { it.contains("Crawl state graph saved to: $crashOut") })
        } finally {
            PlatformFileSystem.deleteRecursively(tmpBundleDir)
        }
    }

    @Test
    fun `CrawlCommand run creates nested output directories and handles invalid package and unwritable output paths`() {
        val tmpDir = PlatformFileSystem.createTempDir("crawl_cmd_nested_")
        try {
            val nestedOut = "$tmpDir/nested/sub/graph.json"
            val fakeAdb = FakeAdbRunner(
                responses = mapOf("files/layout_audit.json" to AdbResult(0, sampleAuditJson(violations = 0)))
            )
            assertEquals(
                0,
                CrawlCommand.runWithRunner(
                    listOf("--max-depth", "0", "--max-states", "1", "--delay", "0", "-o", nestedOut),
                    device = null,
                    targetPackage = "com.example.app",
                    adb = fakeAdb
                )
            )
            assertTrue(CliRuntime.fileExists(nestedOut))

            // Output path pointing to an existing directory triggers write failure and returns 1
            val dirOut = "$tmpDir/occupied_dir"
            PlatformFileSystem.mkdirs(dirOut)
            assertEquals(
                1,
                CrawlCommand.runWithRunner(
                    listOf("--max-depth", "0", "--max-states", "1", "--delay", "0", "-o", dirOut),
                    device = null,
                    targetPackage = "com.example.app",
                    adb = fakeAdb
                )
            )

            // Invalid package triggers IllegalArgumentException catch and returns 1
            assertEquals(
                1,
                CrawlCommand.runWithRunner(
                    listOf("--max-depth", "0", "--max-states", "1", "--delay", "0"),
                    device = null,
                    targetPackage = "bad;pkg",
                    adb = fakeAdb
                )
            )

            // Null/blank package returns 1 without calling ADB
            assertEquals(
                1,
                CrawlCommand.runWithRunner(
                    listOf("--max-depth", "0"),
                    device = null,
                    targetPackage = "   ",
                    adb = fakeAdb
                )
            )

            // Top-level CrawlCommand.run entry point exercises Adb(device)
            CliRuntime.processExecutorOverride = FakeProcessExecutor(
                onCapture = { argv, _ ->
                    if (argv.joinToString(" ").contains("cat files/layout_audit.json")) 0 to sampleAuditJson(0) else 0 to ""
                }
            )
            assertEquals(0, CrawlCommand.run(listOf("--max-depth", "0", "--max-states", "1", "--delay", "0"), "emu-1", "com.example.app"))
            CliRuntime.processExecutorOverride = null
        } finally {
            CliRuntime.processExecutorOverride = null
            PlatformFileSystem.deleteRecursively(tmpDir)
        }
    }

    @Test
    fun `parseCrawlArgs resolves baseline format json and assert-regressions and rejects invalid combinations`() {
        val (jsonCfg, jsonErr) = CrawlCommand.parseCrawlArgs(listOf("--baseline", "prev.json", "--json"))
        assertNull(jsonErr)
        assertEquals("prev.json", jsonCfg?.baselinePath)
        assertEquals("json", jsonCfg?.format)
        assertFalse(jsonCfg?.assertRegressions ?: true)

        val (sarifCfg, sarifErr) = CrawlCommand.parseCrawlArgs(
            listOf("--baseline", "prev.json", "--json", "--format", "SARIF", "--assert-regressions")
        )
        assertNull(sarifErr)
        assertEquals("sarif", sarifCfg?.format)
        assertTrue(sarifCfg?.assertRegressions == true)

        val (noBaseCfg, noBaseErr) = CrawlCommand.parseCrawlArgs(listOf("--assert-regressions"))
        assertNull(noBaseCfg)
        assertNotNull(noBaseErr)
        assertTrue(noBaseErr.contains("--baseline"))

        val invalidCases = listOf(
            listOf("--baseline") to "Missing value",
            listOf("--baseline", "--assert-touch") to "Missing value",
            listOf("--baseline", "   ") to "must not be blank",
            listOf("--format") to "Missing value",
            listOf("--format", "--json") to "Missing value",
            listOf("--format", "") to "Invalid --format",
            listOf("--format", "xml") to "Invalid --format"
        )
        for ((badArgs, frag) in invalidCases) {
            val (cfg, err) = CrawlCommand.parseCrawlArgs(badArgs)
            assertNull(cfg)
            assertNotNull(err)
            assertTrue(err.contains(frag), "Expected '$frag' in '$err'")
        }
    }

    @Test
    fun `runWithRunner and dispatchCrawlCommand validate baseline upfront emit clean formats and enforce regression exit codes`() {
        val tmpDir = PlatformFileSystem.createTempDir("crawl_cmd_baseline_")
        val prevExec = CliRuntime.processExecutorOverride
        val prevStdout = CliRuntime.stdoutWriterOverride
        try {
            var execCalls = 0
            CliRuntime.processExecutorOverride = FakeProcessExecutor(
                onCapture = { _, _ ->
                    execCalls++
                    0 to ""
                }
            )
            // FlowDebuggerCli.dispatchCommand fails fast on missing baseline without invoking ADB/package resolution
            assertEquals(1, FlowDebuggerCli.dispatchCommand("crawl", null, null, listOf("--baseline", "$tmpDir/missing.json")))
            assertEquals(0, execCalls)
            CliRuntime.processExecutorOverride = prevExec

            val fakeAdb = FakeAdbRunner(
                responses = mapOf("files/layout_audit.json" to AdbResult(0, sampleAuditJson(violations = 1)))
            )
            assertEquals(1, CrawlCommand.runWithRunner(listOf("--baseline", "$tmpDir/missing.json"), null, "com.example.app", fakeAdb))
            val auditOnlyPath = "$tmpDir/audit_only.json"
            assertTrue(CompareFiles.write(auditOnlyPath, sampleAuditJson(violations = 1)))
            assertEquals(1, CrawlCommand.runWithRunner(listOf("--baseline", auditOnlyPath), null, "com.example.app", fakeAdb))
            assertEquals(0, fakeAdb.callCount)

            // Generate baseline with 1 legacy violation
            val basePath = "$tmpDir/baseline.json"
            assertEquals(
                0,
                CrawlCommand.runWithRunner(
                    listOf("--max-depth", "0", "--max-states", "1", "--delay", "0", "-o", basePath),
                    null,
                    "com.example.app",
                    fakeAdb
                )
            )
            assertTrue(CliRuntime.fileExists(basePath))

            // Same screen with --baseline + --assert-touch + --assert-regressions -> exit 0 (legacy violation is NOT new!)
            // Also verify --format json emits pure JSON envelope on stdout without banner/mermaid/saved-to noise
            val stdoutJsonChunks = mutableListOf<String>()
            CliRuntime.stdoutWriterOverride = { stdoutJsonChunks += it }
            val envOutPath = "$tmpDir/envelope.json"
            val rcCleanJson = CrawlCommand.runWithRunner(
                listOf(
                    "--max-depth", "0", "--max-states", "1", "--delay", "0",
                    "--baseline", basePath, "--format", "json", "--assert-touch", "--assert-regressions",
                    "-o", envOutPath
                ),
                null,
                "com.example.app",
                fakeAdb
            )
            CliRuntime.stdoutWriterOverride = prevStdout
            assertEquals(0, rcCleanJson)
            val jsonStdout = stdoutJsonChunks.joinToString("\n")
            assertFalse(jsonStdout.contains("AUTONOMOUS UI SEMANTICS CRAWLER"))
            assertFalse(jsonStdout.contains("Crawl state graph saved to:"))
            val parsedEnv = SafeJson.parseObjectOrNull(jsonStdout)
            assertNotNull(parsedEnv)
            assertTrue("crawl" in parsedEnv)
            assertTrue("baseline_diff" in parsedEnv)
            assertEquals(jsonStdout.trim(), CompareFiles.read(envOutPath)?.trim())

            // Chained envelope baseline works with --format text + -o (writes envelope JSON and prints delta lines)
            val textStdout = mutableListOf<String>()
            CliRuntime.stdoutWriterOverride = { textStdout += it }
            val textEnvPath = "$tmpDir/text_env.json"
            val rcText = CrawlCommand.runWithRunner(
                listOf("--max-depth", "0", "--max-states", "1", "--delay", "0", "--baseline", envOutPath, "-o", textEnvPath),
                null,
                "com.example.app",
                fakeAdb
            )
            CliRuntime.stdoutWriterOverride = prevStdout
            assertEquals(0, rcText)
            val joinedText = textStdout.joinToString("\n")
            assertTrue(joinedText.contains("BASELINE STATE-GRAPH DIFF:"))
            assertTrue(joinedText.contains("Crawl state graph saved to: $textEnvPath"))
            assertTrue(CompareFiles.read(textEnvPath)?.contains("\"baseline_diff\"") == true)

            // Introduce a new violation (2nd small button) -> fails both --assert-touch and --assert-regressions
            val twoViolJson = """
                {
                  "activity": "MainActivity",
                  "density": 2.0,
                  "screen_width_dp": 412,
                  "screen_height_dp": 892,
                  "touch_target_violations_count": 2,
                  "total_interactive_elements": 2,
                  "total_views_inspected": 2,
                  "interactive_elements": [
                    {"id": "btn_primary", "class": "Button", "width_dp": 120, "height_dp": 32, "passes_48dp": false},
                    {"id": "btn_extra", "class": "Button", "width_dp": 20, "height_dp": 20, "passes_48dp": false}
                  ],
                  "views": []
                }
            """.trimIndent()
            val regAdb = FakeAdbRunner(responses = mapOf("files/layout_audit.json" to AdbResult(0, twoViolJson)))

            val sarifChunks = mutableListOf<String>()
            CliRuntime.stdoutWriterOverride = { sarifChunks += it }
            val rcTouchFail = CrawlCommand.runWithRunner(
                listOf("--max-depth", "0", "--max-states", "1", "--delay", "0", "--baseline", basePath, "--format", "sarif", "--assert-touch"),
                null,
                "com.example.app",
                regAdb
            )
            CliRuntime.stdoutWriterOverride = prevStdout
            assertEquals(1, rcTouchFail)
            assertTrue(sarifChunks.joinToString("\n").contains("FD-TOUCH-TARGET"))

            assertEquals(
                1,
                CrawlCommand.runWithRunner(
                    listOf("--max-depth", "0", "--max-states", "1", "--delay", "0", "--baseline", basePath, "--format", "markdown", "--assert-regressions"),
                    null,
                    "com.example.app",
                    regAdb
                )
            )
        } finally {
            CliRuntime.stdoutWriterOverride = prevStdout
            CliRuntime.processExecutorOverride = prevExec
            PlatformFileSystem.deleteRecursively(tmpDir)
        }
    }

    @Test
    fun `crawl baseline detects isolated layout_issues_count increase without touch violations in sarif and json`() {
        val prevStdout = CliRuntime.stdoutWriterOverride
        val prevExec = CliRuntime.processExecutorOverride
        val tmpDir = PlatformFileSystem.createTempDir("crawl_cmd_layout_only_")
        try {
            CliRuntime.processExecutorOverride = FakeProcessExecutor()
            fun auditWithLayout(layoutIssues: Int): String = """
                {
                  "activity": "MainActivity",
                  "density": 2.0,
                  "screen_width_dp": 412,
                  "screen_height_dp": 892,
                  "touch_target_violations_count": 0,
                  "layout_issues_count": $layoutIssues,
                  "total_interactive_elements": 1,
                  "total_views_inspected": 1,
                  "interactive_elements": [
                    {"id": "btn_primary", "class": "Button", "width_dp": 120, "height_dp": 48, "passes_48dp": true}
                  ],
                  "views": []
                }
            """.trimIndent()

            val baseAdb = FakeAdbRunner(responses = mapOf("files/layout_audit.json" to AdbResult(0, auditWithLayout(0))))
            val basePath = "$tmpDir/baseline_layout0.json"
            assertEquals(
                0,
                CrawlCommand.runWithRunner(
                    listOf("--max-depth", "0", "--max-states", "1", "--delay", "0", "--format", "json", "-o", basePath),
                    null,
                    "com.example.app",
                    baseAdb
                )
            )

            val regAdb = FakeAdbRunner(responses = mapOf("files/layout_audit.json" to AdbResult(0, auditWithLayout(2))))
            val sarifChunks = mutableListOf<String>()
            CliRuntime.stdoutWriterOverride = { sarifChunks += it }
            val rcSarif = CrawlCommand.runWithRunner(
                listOf("--max-depth", "0", "--max-states", "1", "--delay", "0", "--baseline", basePath, "--format", "sarif", "--assert-regressions"),
                null,
                "com.example.app",
                regAdb
            )
            assertEquals(1, rcSarif)
            val sarifOut = sarifChunks.joinToString("\n")
            assertTrue(sarifOut.contains("FD-CRAWL-LAYOUT-DEFECT"))
            assertFalse(sarifOut.contains("FD-TOUCH-TARGET"))

            val jsonChunks = mutableListOf<String>()
            CliRuntime.stdoutWriterOverride = { jsonChunks += it }
            val rcJson = CrawlCommand.runWithRunner(
                listOf("--max-depth", "0", "--max-states", "1", "--delay", "0", "--baseline", basePath, "--format", "json", "--assert-regressions"),
                null,
                "com.example.app",
                regAdb
            )
            assertEquals(1, rcJson)
            val jsonOut = jsonChunks.joinToString("\n")
            assertTrue(jsonOut.contains("layout_defect_count_increase"))
            assertFalse(jsonOut.contains("\"kind\": \"touch_target\""))
        } finally {
            CliRuntime.stdoutWriterOverride = prevStdout
            CliRuntime.processExecutorOverride = prevExec
            PlatformFileSystem.deleteRecursively(tmpDir)
        }
    }

    @Test
    fun `parseCrawlArgs validates transition-retries summary-out sarif-out and emits sidecar CI files with clean exit on quarantined flakes`() {
        val (defaultCfg, defaultErr) = CrawlCommand.parseCrawlArgs(emptyList())
        assertNull(defaultErr)
        assertEquals(1, defaultCfg?.transitionRetries)

        val (customCfg, customErr) = CrawlCommand.parseCrawlArgs(
            listOf("--transition-retries", "2", "--summary-out", "out/summary.md", "--sarif-out", "out/report.sarif")
        )
        assertNull(customErr)
        assertEquals(2, customCfg?.transitionRetries)
        assertEquals("out/summary.md", customCfg?.summaryOutPath)
        assertEquals("out/report.sarif", customCfg?.sarifOutPath)

        val invalidCases = listOf(
            listOf("--transition-retries"),
            listOf("--transition-retries", "-1"),
            listOf("--transition-retries", "abc"),
            listOf("--summary-out"),
            listOf("--summary-out", "   "),
            listOf("--summary-out", "/"),
            listOf("--sarif-out"),
            listOf("--sarif-out", "/")
        )
        for (bad in invalidCases) {
            val (cfg, err) = CrawlCommand.parseCrawlArgs(bad)
            assertNull(cfg, "Expected null config for $bad")
            assertNotNull(err, "Expected error for $bad")
        }

        val prevStdout = CliRuntime.stdoutWriterOverride
        val prevExec = CliRuntime.processExecutorOverride
        val tmpDir = PlatformFileSystem.createTempDir("crawl_cmd_ci_sidecars_")
        try {
            CliRuntime.processExecutorOverride = FakeProcessExecutor()
            CliRuntime.stdoutWriterOverride = {}
            val homeAudit = """
                {
                  "activity": "HomeActivity",
                  "density": 2.0,
                  "screen_width_dp": 412,
                  "screen_height_dp": 892,
                  "touch_target_violations_count": 0,
                  "interactive_elements": [
                    {"id": "btn_next", "class": "Button", "width_dp": 100, "height_dp": 48, "passes_48dp": true, "bounds_dp": {"left": 10, "top": 10, "width": 100, "height": 48}}
                  ],
                  "views": []
                }
            """.trimIndent()
            val detailAudit = """
                {
                  "activity": "DetailActivity",
                  "density": 2.0,
                  "screen_width_dp": 412,
                  "screen_height_dp": 892,
                  "touch_target_violations_count": 0,
                  "interactive_elements": [],
                  "views": []
                }
            """.trimIndent()
            var tapAttempts = 0
            var onDetail = false
            val flakyAdb = FakeAdbRunner { args ->
                val cmd = args.joinToString(" ")
                when {
                    cmd.contains("dumpsys window") -> AdbResult(0, "mCurrentFocus=Window{1 u0 com.example.app/.HomeActivity}")
                    cmd.contains("cat files/layout_audit.json") -> AdbResult(0, if (onDetail) detailAudit else homeAudit)
                    cmd.contains("input tap") -> {
                        tapAttempts++
                        if (tapAttempts == 1) {
                            AdbResult(1, "transient adb hiccup")
                        } else {
                            onDetail = true
                            AdbResult(0, "")
                        }
                    }
                    else -> AdbResult(0, "")
                }
            }
            val jsonOut = "$tmpDir/reports/crawl-report.json"
            val summaryOut = "$tmpDir/reports/crawl-summary.md"
            val sarifOut = "$tmpDir/reports/crawl-report.sarif"
            val rc = CrawlCommand.runWithRunner(
                listOf(
                    "--max-depth", "2", "--max-states", "4", "--delay", "0",
                    "--transition-retries", "1", "--assert-touch",
                    "--bundle-dir", "$tmpDir/bundles",
                    "--format", "text",
                    "-o", jsonOut,
                    "--summary-out", summaryOut,
                    "--sarif-out", sarifOut
                ),
                null,
                "com.example.app",
                flakyAdb
            )
            assertEquals(0, rc)
            val reportJson = CompareFiles.read(jsonOut)!!
            val summaryMd = CompareFiles.read(summaryOut)!!
            val sarifText = CompareFiles.read(sarifOut)!!
            assertTrue(reportJson.contains("\"retried_transitions_count\": 1"))
            assertTrue(reportJson.contains("\"quarantined_flakes\""))
            assertTrue(summaryMd.contains("## Flow Debugger Crawl"))
            assertTrue(summaryMd.contains("### Quarantined Flakes (1)"))
            assertTrue(sarifText.contains("FD-CRAWL-FLAKE-QUARANTINED"))
            assertTrue(sarifText.contains("\"level\": \"note\""))
        } finally {
            CliRuntime.stdoutWriterOverride = prevStdout
            CliRuntime.processExecutorOverride = prevExec
            PlatformFileSystem.deleteRecursively(tmpDir)
        }
    }
}
