package com.jefferyforbes.flowdebugger.cli.crawl

import com.jefferyforbes.flowdebugger.cli.CliRuntime
import com.jefferyforbes.flowdebugger.cli.compare.FakeAdbRunner
import com.jefferyforbes.flowdebugger.cli.compare.record.AdbResult
import com.orion.nativeio.fs.PlatformFileSystem
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CrawlCommandTest {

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
                "--matrix", "matrix.json"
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
                matrixPath = "matrix.json"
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
            "-P", "--platform", "-o", "--output", "--matrix"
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
        assertEquals(
            1,
            CrawlCommand.runWithRunner(
                listOf("--max-depth", "0", "--max-states", "1", "--delay", "0", "--assert-touch"),
                device = null,
                targetPackage = "com.example.app",
                adb = violatingAdb
            )
        )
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

            // Output path pointing to an existing directory triggers write failure warning cleanly
            val dirOut = "$tmpDir/occupied_dir"
            PlatformFileSystem.mkdirs(dirOut)
            assertEquals(
                0,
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
            CliRuntime.processExecutorOverride = object : com.jefferyforbes.flowdebugger.cli.ProcessExecutor {
                override fun run(argv: List<String>, stdoutFile: String?, mergeStderr: Boolean): Int = 0
                override fun capture(argv: List<String>, mergeStderr: Boolean): Pair<Int, String> =
                    if (argv.joinToString(" ").contains("cat files/layout_audit.json")) 0 to sampleAuditJson(0) else 0 to ""
                override fun spawn(argv: List<String>, stdoutFile: String?, mergeStderr: Boolean): Int = 1
                override fun await(handle: Int): Int = 0
            }
            assertEquals(0, CrawlCommand.run(listOf("--max-depth", "0", "--max-states", "1", "--delay", "0"), "emu-1", "com.example.app"))
            CliRuntime.processExecutorOverride = null
        } finally {
            CliRuntime.processExecutorOverride = null
            PlatformFileSystem.deleteRecursively(tmpDir)
        }
    }
}
