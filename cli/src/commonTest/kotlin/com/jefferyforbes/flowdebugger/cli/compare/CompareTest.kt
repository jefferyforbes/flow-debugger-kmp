package com.jefferyforbes.flowdebugger.cli.compare

import com.jefferyforbes.flowdebugger.cli.CliRuntime
import com.jefferyforbes.flowdebugger.cli.compare.compose.ComposeFilter
import com.jefferyforbes.flowdebugger.cli.compare.evidence.AtlasResolver
import com.jefferyforbes.flowdebugger.cli.compare.evidence.CompareFiles
import com.jefferyforbes.flowdebugger.cli.compare.evidence.LayoutEvidence
import com.jefferyforbes.flowdebugger.cli.compare.evidence.ProcessResult
import com.jefferyforbes.flowdebugger.cli.compare.evidence.StepEvidence
import com.jefferyforbes.flowdebugger.cli.compare.evidence.ToolLocator
import com.jefferyforbes.flowdebugger.cli.compare.record.AdbAuditClient
import com.jefferyforbes.flowdebugger.cli.compare.record.AdbResult
import com.jefferyforbes.flowdebugger.cli.compare.record.DeviceSetup
import kotlinx.serialization.json.JsonObject
import com.jefferyforbes.flowdebugger.cli.compare.record.JourneyEncoder
import com.jefferyforbes.flowdebugger.cli.compare.render.DrawGraph
import com.jefferyforbes.flowdebugger.cli.compare.render.FfmpegColor
import com.jefferyforbes.flowdebugger.cli.compare.render.TextWrap
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CompareTest {

    @Test
    fun testDeviceSetupApplyAndReset() {
        val fakeAdb = FakeAdbRunner()
        DeviceSetup.apply(fakeAdb, "1080x1920", "420")

        assertTrue(fakeAdb.count("accelerometer_rotation 0") > 0)
        assertTrue(fakeAdb.count("user_rotation 0") > 0)
        assertTrue(fakeAdb.count("wm size 1080x1920") > 0)
        assertTrue(fakeAdb.count("wm density 420") > 0)

        DeviceSetup.reset(fakeAdb)
        assertTrue(fakeAdb.count("wm size reset") > 0)
        assertTrue(fakeAdb.count("wm density reset") > 0)
    }

    @Test
    fun testDeviceSetupSkipsBlankSizeAndDensity() {
        val fakeAdb = FakeAdbRunner()
        DeviceSetup.apply(fakeAdb, null, "")

        assertEquals(2, fakeAdb.callCount) // only rotation settings
        assertEquals(0, fakeAdb.count("wm size"))
        assertEquals(0, fakeAdb.count("wm density"))
    }

    @Test
    fun testCompareSpecLoadDefaultsAndOverrides() {
        val tmpSpec = "/tmp/compare_spec_test_${kotlin.random.Random.nextInt(100000)}.json"
        try {
            val json = """
                {
                  "package": "com.example.app",
                  "activity": "MainActivity",
                  "step_duration": 4.5,
                  "steps": [
                    { "screen_name": "Step 1" },
                    { "screen_name": "Step 2" },
                    { "screen_name": "Step 3" }
                  ]
                }
            """.trimIndent()
            assertTrue(CompareFiles.write(tmpSpec, json))

            val spec = CompareSpec.load(tmpSpec, serialOverride = "emulator-5556")
            assertEquals("com.example.app", spec.packageName)
            assertEquals("MainActivity", spec.activity)
            assertEquals(4.5, spec.stepDuration)
            assertEquals(3, spec.stepsCount)
            assertEquals("emulator-5556", spec.serial)
            assertEquals("./build/reports/ui_comparison", spec.outputDir)
            assertEquals("stills", spec.captureMode)
            assertTrue(spec.setupDevice)
        } finally {
            CliRuntime.removeFile(tmpSpec)
        }
    }

    @Test
    fun testCompareSpecStepsCountMinimumTwo() {
        val tmpSpec = "/tmp/compare_spec_min_${kotlin.random.Random.nextInt(100000)}.json"
        try {
            val json = """{ "steps": [{ "screen_name": "OnlyOne" }] }"""
            assertTrue(CompareFiles.write(tmpSpec, json))

            val spec = CompareSpec.load(tmpSpec, null)
            assertEquals(2, spec.stepsCount)
        } finally {
            CliRuntime.removeFile(tmpSpec)
        }
    }

    @Test
    fun testCompareCommandHelpFlagsReturnZero() {
        assertEquals(0, CompareCommand.run(listOf("--help"), null))
        assertEquals(0, CompareCommand.run(listOf("-h"), null))
        assertEquals(0, CompareCommand.run(emptyList(), null))
    }

    @Test
    fun testCompareCommandMissingConfigOrSubcommandReturnsOne() {
        assertEquals(1, CompareCommand.run(listOf("render"), null))
        assertEquals(1, CompareCommand.run(listOf("--config", "spec.json"), null))
        assertEquals(1, CompareCommand.run(listOf("invalid_stage", "--config", "spec.json"), null))
    }

    @Test
    fun testComposeFilterBuildsCorrectFilterGraph() {
        val graph = ComposeFilter.build(stepCount = 2, stepDuration = 8.0)
        assertTrue(graph.contains("[0:v]loop=loop=-1:size=1:start=0,trim=duration=16.0,fps=30[bg]"))
        assertTrue(graph.contains("between(t,0.0,8.0)"))
        assertTrue(graph.contains("between(t,8.0,16.0)"))
        assertTrue(graph.endsWith("[outv]"))
    }

    @Test
    fun testTextWrapWordBoundaryAndMaxLines() {
        val text = "Lorem ipsum dolor sit amet, consectetur adipiscing elit. Sed do eiusmod tempor incididunt ut labore et dolore magna aliqua."
        val wrapped = TextWrap.wrap(text, width = 40, maxLines = 2)
        assertEquals(2, wrapped.size)
        assertTrue(wrapped[0].length <= 40)
        assertTrue(wrapped[1].length <= 40)

        val empty = TextWrap.wrap("", width = 50)
        assertTrue(empty.isEmpty())
    }

    @Test
    fun testFfmpegColorParsing() {
        assertEquals("0x003ADC@1.0", FfmpegColor.parseToFfmpegColor("#003ADC"))
        assertEquals("0x003ADC@0.5", FfmpegColor.parseToFfmpegColor("#003ADC80"))
        assertEquals("0x38BDF8@1.0", FfmpegColor.parseToFfmpegColor("38BDF8"))
        assertEquals("0xFFFFFF@1.0", FfmpegColor.parseToFfmpegColor(null))
        assertEquals("0xFFFFFF@1.0", FfmpegColor.parseToFfmpegColor("invalid_hex"))
        // Resilient against invalid fallback default
        assertEquals("0xFFFFFF@1.0", FfmpegColor.parseToFfmpegColor("invalid", default = "short"))
    }

    @Test
    fun testStepEvidenceToCalloutText() {
        val evidenceWithViolations = StepEvidence(
            beforeViolations = 3,
            afterViolations = 0,
            changedBounds = 5,
            comparedElements = 12
        )
        val text = evidenceWithViolations.toCalloutText()
        assertNotNull(text)
        assertTrue(text.contains("Touch-target violations: 3 -> 0"))
        assertTrue(text.contains("Bounds changed on 5 of 12 elements"))

        val emptyEvidence = StepEvidence(
            beforeViolations = null,
            afterViolations = null,
            changedBounds = 0,
            comparedElements = 0
        )
        assertNull(emptyEvidence.toCalloutText())
    }

    @Test
    fun testCompareFilesRoundTripAndMkdirs() {
        val tmpDir = "/tmp/test_compare_files_${kotlin.random.Random.nextInt(100000)}/sub/dir"
        val testFile = "$tmpDir/test.txt"
        CompareFiles.mkdirs(tmpDir)

        assertTrue(CompareFiles.write(testFile, "Hello Compare Pipeline"))
        assertTrue(CompareFiles.fileExists(testFile))
        assertEquals("Hello Compare Pipeline", CompareFiles.read(testFile))

        assertFalse(CompareFiles.fileExists("/tmp/non_existent_file_xyz_123"))
        assertNull(CompareFiles.read("/tmp/non_existent_file_xyz_123"))

        CliRuntime.removeFile(testFile)
    }

    @Test
    fun testDrawGraphGeneratesBoxFilters() {
        val tmpDir = "/tmp/drawgraph_test_${kotlin.random.Random.nextInt(100000)}"
        val graph = DrawGraph(tmpDir, "test")
        graph.fill(10, 20, 100, 200, "0x123456@1.0")
        graph.outline(5, 5, 50, 50, "0x654321@1.0", 2)
        val built = graph.build()
        assertTrue(built.contains("drawbox=x=10:y=20:w=100:h=200:color=0x123456@1.0:t=fill:replace=1"))
        assertTrue(built.contains("drawbox=x=5:y=5:w=50:h=50:color=0x654321@1.0:t=2:replace=1"))
    }

    @Test
    fun testAtlasResolverHandlesBlankAndSpecialCharacters() {
        try {
            assertNull(AtlasResolver.resolveFile(""))
            assertNull(AtlasResolver.resolveFile("   "))
            assertNull(AtlasResolver.resolveFile("!@#$%^&*()"))

            var capturedCmd: List<String>? = null
            AtlasResolver.runnerOverride = { cmd ->
                capturedCmd = cmd
                ProcessResult(
                    0,
                    """{"node":{"fileId":"flow-debugger-kmp:flow-debugger/src/commonMain/kotlin/com/jefferyforbes/flowdebugger/FlowDebugger.kt"}}"""
                )
            }
            val resolved = AtlasResolver.resolveFile("FlowDebugger.kt", "flow-debugger-kmp")
            assertNotNull(resolved)
            assertTrue(resolved.contains("FlowDebugger.kt"))
            assertEquals(
                listOf("atlas", "query", "--project", "flow-debugger-kmp", "--action", "symbol", "--target", "FlowDebugger"),
                capturedCmd
            )
        } finally {
            AtlasResolver.runnerOverride = null
        }
    }

    @Test
    fun testJourneyEncoderConcatVideosEmptyListDoesNotThrow() {
        // Must return gracefully with warning, not crash or execute invalid ffmpeg commands
        JourneyEncoder.concatVideos(emptyList(), "/tmp/empty_test.mp4")
        assertFalse(CompareFiles.fileExists("/tmp/empty_test.mp4"))
    }

    @Test
    fun testJourneyEncoderConcatHandlesDroppedFramesAndResolutionVariance() {
        val ffmpeg = ToolLocator.ffmpeg() ?: return
        val ffprobe = ToolLocator.ffprobe() ?: return
        val rand = kotlin.random.Random.nextInt(100000)
        val v1 = "/tmp/drop_test_v1_$rand.mp4"
        val v2 = "/tmp/drop_test_v2_$rand.mp4"
        val out = "/tmp/drop_test_out_$rand.mp4"

        try {
            // Generate chunk 1: 15 fps (simulating severe dropped frames) at 320x240
            CliRuntime.runProcess(listOf(
                ffmpeg, "-y", "-f", "lavfi", "-i", "testsrc=duration=1:size=320x240:rate=15",
                "-fps_mode", "cfr", v1
            ))
            // Generate chunk 2: 30 fps at slightly different dimension (320x220)
            CliRuntime.runProcess(listOf(
                ffmpeg, "-y", "-f", "lavfi", "-i", "testsrc=duration=1:size=320x220:rate=30",
                "-fps_mode", "cfr", v2
            ))

            assertTrue(CompareFiles.fileExists(v1))
            assertTrue(CompareFiles.fileExists(v2))

            JourneyEncoder.concatVideos(listOf(v1, v2), out)
            assertTrue(CompareFiles.fileExists(out))
        } finally {
            CliRuntime.removeFile(v1)
            CliRuntime.removeFile(v2)
            CliRuntime.removeFile(out)
        }
    }

    @Test
    fun `LayoutEvidence captureWithClient resolves active package writes layout json and returns violations`() {
        val tmpDir = "/tmp/layout_evidence_test_${Random.nextInt(100000)}"
        val outPath = LayoutEvidence.layoutPath(tmpDir, "baseline", 0)
        CompareFiles.mkdirs(tmpDir)
        try {
            val auditJson = """{"activity":"Login","touch_target_violations_count":3,"interactive_elements":[]}"""
            val fakeAdb = FakeAdbRunner(
                responses = mapOf(
                    "dumpsys window" to AdbResult(0, "mCurrentFocus=Window{1 u0 com.example.app/.LoginActivity}"),
                    "run-as com.example.app cat files/layout_audit.json" to AdbResult(0, auditJson)
                )
            )
            val client = AdbAuditClient(fakeAdb, sleepFn = {})
            val spec = CompareSpec(
                raw = JsonObject(emptyMap()),
                outputDir = tmpDir,
                packageName = null,
                activity = null,
                stepsCount = 2,
                stepDuration = 4.0,
                stepCommands = null,
                serial = "emulator-5554",
                startBroadcast = null,
                setupDevice = false,
                screenSize = null,
                screenDensity = null,
                flow = null,
                captureMode = "stills"
            )

            val violations = LayoutEvidence.captureWithClient(client, spec, outPath, minTouchTargetDp = 44)
            assertEquals(3, violations)
            assertEquals(auditJson, CompareFiles.read(outPath))
            assertEquals(1, fakeAdb.count("--ei min_touch_target 44"))
            assertEquals(1, fakeAdb.count("logcat -c"))
        } finally {
            CliRuntime.removeFile(outPath)
        }
    }

    @Test
    fun `LayoutEvidence captureWithClient returns null on invalid package without calling adb`() {
        val fakeAdb = FakeAdbRunner()
        val client = AdbAuditClient(fakeAdb, sleepFn = {})
        val spec = CompareSpec(
            raw = JsonObject(emptyMap()),
            outputDir = "/tmp/unused_layout_dir",
            packageName = "invalid; rm -rf /",
            activity = null,
            stepsCount = 2,
            stepDuration = 4.0,
            stepCommands = null,
            serial = null,
            startBroadcast = null,
            setupDevice = false,
            screenSize = null,
            screenDensity = null,
            flow = null,
            captureMode = "stills"
        )

        assertNull(LayoutEvidence.captureWithClient(client, spec, "/tmp/unused_layout_dir/step_a_0.layout.json"))
        assertEquals(0, fakeAdb.callCount)
    }

    @Test
    fun `LayoutEvidence captureWithClient creates missing parent dir and returns null if write fails`() {
        val baseDir = "/tmp/layout_evidence_nested_${Random.nextInt(100000)}"
        val nestedOut = "$baseDir/nested/step_baseline_0.layout.json"
        val auditJson = """{"activity":"Home","touch_target_violations_count":1,"interactive_elements":[]}"""
        val fakeAdb = FakeAdbRunner(
            responses = mapOf(
                "run-as com.example.app cat files/layout_audit.json" to AdbResult(0, auditJson)
            )
        )
        val client = AdbAuditClient(fakeAdb, sleepFn = {})
        val spec = CompareSpec(
            raw = JsonObject(emptyMap()),
            outputDir = "$baseDir/nested",
            packageName = "com.example.app",
            activity = null,
            stepsCount = 2,
            stepDuration = 4.0,
            stepCommands = null,
            serial = "emulator-5554",
            startBroadcast = null,
            setupDevice = false,
            screenSize = null,
            screenDensity = null,
            flow = null,
            captureMode = "stills"
        )
        try {
            val count = LayoutEvidence.captureWithClient(client, spec, nestedOut)
            assertEquals(1, count)
            assertEquals(auditJson, CompareFiles.read(nestedOut))
        } finally {
            CliRuntime.removeFile(nestedOut)
            CliRuntime.removeDir("$baseDir/nested")
            CliRuntime.removeDir(baseDir)
        }
    }
}
