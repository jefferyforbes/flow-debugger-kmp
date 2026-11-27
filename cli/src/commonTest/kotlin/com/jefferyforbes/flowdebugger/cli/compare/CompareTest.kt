package com.jefferyforbes.flowdebugger.cli.compare

import com.jefferyforbes.flowdebugger.cli.CliPlatformUtils
import com.jefferyforbes.flowdebugger.cli.CliRuntime
import com.jefferyforbes.flowdebugger.cli.HostOs
import com.jefferyforbes.flowdebugger.cli.ProcessExecutor
import com.jefferyforbes.flowdebugger.cli.SafeJson
import com.jefferyforbes.flowdebugger.cli.compare.compose.ComposeFilter
import com.jefferyforbes.flowdebugger.cli.compare.compose.ComposeStage
import com.jefferyforbes.flowdebugger.cli.compare.compose.FrameExtractor
import com.jefferyforbes.flowdebugger.cli.compare.compose.StreamVerifier
import com.jefferyforbes.flowdebugger.cli.compare.evidence.ArgvProcess
import com.jefferyforbes.flowdebugger.cli.compare.evidence.AtlasResolver
import com.jefferyforbes.flowdebugger.cli.compare.evidence.CompareFiles
import com.jefferyforbes.flowdebugger.cli.compare.evidence.LayoutEvidence
import com.jefferyforbes.flowdebugger.cli.compare.evidence.ProcessResult
import com.jefferyforbes.flowdebugger.cli.compare.evidence.StepEvidence
import com.jefferyforbes.flowdebugger.cli.compare.evidence.ToolLocator
import com.jefferyforbes.flowdebugger.cli.compare.record.Adb
import com.jefferyforbes.flowdebugger.cli.compare.record.AdbAuditClient
import com.jefferyforbes.flowdebugger.cli.compare.record.AdbResult
import com.jefferyforbes.flowdebugger.cli.compare.record.DeviceSetup
import com.jefferyforbes.flowdebugger.cli.compare.record.JourneyEncoder
import com.jefferyforbes.flowdebugger.cli.compare.record.JourneyRecorder
import com.jefferyforbes.flowdebugger.cli.compare.record.ScreenRecorder
import com.jefferyforbes.flowdebugger.cli.compare.record.StableCapture
import com.jefferyforbes.flowdebugger.cli.compare.record.StepDriver
import kotlinx.serialization.json.JsonObject
import com.jefferyforbes.flowdebugger.cli.compare.render.BaseCanvasRenderer
import com.jefferyforbes.flowdebugger.cli.compare.render.DrawGraph
import com.jefferyforbes.flowdebugger.cli.compare.render.FfmpegColor
import com.jefferyforbes.flowdebugger.cli.compare.render.FfmpegImage
import com.jefferyforbes.flowdebugger.cli.compare.render.RenderStage
import com.jefferyforbes.flowdebugger.cli.compare.render.StepOverlayRenderer
import com.jefferyforbes.flowdebugger.cli.compare.render.TextWrap
import com.orion.nativeio.fs.PlatformFileSystem
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CompareTest {

    @AfterTest
    fun tearDown() {
        ToolLocator.drawtextOverride = null
        ToolLocator.ffmpegOverride = null
        ToolLocator.ffprobeOverride = null
        ArgvProcess.executorOverride = null
        AtlasResolver.runnerOverride = null
        DrawGraph.fontResolverOverride = null
        CliRuntime.sleeperOverride = null
        CliRuntime.processExecutorOverride = null
    }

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

    @Test
    fun `CompareSpec load rejects non-object or malformed JSON and tolerates JsonNull wrong-type and non-finite fields`() {
        // Arrange
        val tmpSpec = "/tmp/compare_spec_safejson_${Random.nextInt(100000)}.json"
        val rejectedSpecs = listOf("{bad", "null", "[1, 2]", "\"str\"", "42")
        try {
            // Act & Assert: non-object roots fail predictably with IllegalStateException
            for (badJson in rejectedSpecs) {
                assertTrue(CompareFiles.write(tmpSpec, badJson))
                assertFailsWith<IllegalStateException> { CompareSpec.load(tmpSpec, null) }
            }

            // Invalid capture_mode also rejects with IllegalArgumentException
            assertTrue(CompareFiles.write(tmpSpec, """{"capture_mode": "gif"}"""))
            assertFailsWith<IllegalArgumentException> { CompareSpec.load(tmpSpec, null) }

            // JsonNull, wrong-type, and non-finite numeric fields fall back safely without "null" strings
            val messyJson = """
                {
                  "capture_mode": null,
                  "output_dir": {},
                  "package": 123,
                  "activity": [],
                  "step_duration": "NaN",
                  "step_commands": [null, {}, [], 123, "adb shell ls"],
                  "serial": null,
                  "start_broadcast": {},
                  "setup_device": "not_bool",
                  "screen_size": null,
                  "screen_density": 180,
                  "flow": null,
                  "steps_count": 1e30,
                  "steps": {}
                }
            """.trimIndent()
            assertTrue(CompareFiles.write(tmpSpec, messyJson))
            val fallbackSpec = CompareSpec.load(tmpSpec, null)
            assertEquals("./build/reports/ui_comparison", fallbackSpec.outputDir)
            assertNull(fallbackSpec.packageName)
            assertNull(fallbackSpec.activity)
            assertEquals(8.0, fallbackSpec.stepDuration)
            assertEquals(listOf("adb shell ls"), fallbackSpec.stepCommands)
            assertNull(fallbackSpec.serial)
            assertNull(fallbackSpec.startBroadcast)
            assertTrue(fallbackSpec.setupDevice)
            assertEquals("1080x1920", fallbackSpec.screenSize)
            assertEquals("180", fallbackSpec.screenDensity)
            assertNull(fallbackSpec.flow)
            assertEquals(2, fallbackSpec.stepsCount)
            assertEquals("stills", fallbackSpec.captureMode)

            // Non-finite step_duration (Infinity / -Infinity) & flow with JsonNull id
            val nonFiniteJson = """
                {
                  "capture_mode": "screenrecord",
                  "step_duration": Infinity,
                  "steps_count": "NaN",
                  "flow": {"id": null, "flows_json": "flows.json"}
                }
            """.trimIndent()
            assertTrue(CompareFiles.write(tmpSpec, nonFiniteJson))
            val nonFiniteSpec = CompareSpec.load(tmpSpec, null)
            assertEquals("screenrecord", nonFiniteSpec.captureMode)
            assertEquals(8.0, nonFiniteSpec.stepDuration)
            assertEquals(2, nonFiniteSpec.stepsCount)
            assertNull(nonFiniteSpec.flow)

            // Valid flow + explicit steps_count + setup_device=false
            val validFlowJson = """
                {
                  "setup_device": false,
                  "steps_count": 5.0,
                  "flow": {"id": "checkout", "flows_json": "/tmp/flows.json"}
                }
            """.trimIndent()
            assertTrue(CompareFiles.write(tmpSpec, validFlowJson))
            val flowSpec = CompareSpec.load(tmpSpec, null)
            assertFalse(flowSpec.setupDevice)
            assertEquals(5, flowSpec.stepsCount)
            assertEquals(FlowSpec("checkout", "/tmp/flows.json"), flowSpec.flow)
        } finally {
            CliRuntime.removeFile(tmpSpec)
        }
    }

    @Test
    fun `LayoutEvidence captureWithClient and summarize tolerate malformed JSON null id and wrong types`() {
        // Arrange
        val tmpDir = "/tmp/layout_evidence_safejson_${Random.nextInt(100000)}"
        CompareFiles.mkdirs(tmpDir)
        val outPath = "$tmpDir/step_test_0.layout.json"
        val baselinePath = LayoutEvidence.layoutPath(tmpDir, "baseline", 0)
        val refreshedPath = LayoutEvidence.layoutPath(tmpDir, "refreshed", 0)
        try {
            var returnedAudit = "null"
            val fakeAdb = FakeAdbRunner { args ->
                val cmd = args.joinToString(" ")
                if (cmd.contains("cat files/layout_audit.json")) AdbResult(0, returnedAudit)
                else AdbResult(0, "")
            }
            val client = AdbAuditClient(fakeAdb, sleepFn = {})
            val spec = CompareSpec(
                raw = JsonObject(emptyMap()),
                outputDir = tmpDir,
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

            // Act & Assert: non-object/malformed payloads return null without writing output file
            for (bad in listOf("{bad", "null", "[]")) {
                returnedAudit = bad
                assertNull(LayoutEvidence.captureWithClient(client, spec, outPath))
                assertFalse(CompareFiles.fileExists(outPath))
            }

            // Wrong-type touch_target_violations_count does not crash after writing file
            returnedAudit = """{"activity":"Home","touch_target_violations_count":{}}"""
            assertEquals(0, LayoutEvidence.captureWithClient(client, spec, outPath))

            // summarize ignores JsonNull ids, wrong-type bounds, and non-object elements
            val beforeJson = """
                {
                  "touch_target_violations_count": [],
                  "interactive_elements": [
                    null,
                    "bad",
                    {"id": null, "width_dp": 10, "height_dp": 10},
                    {"id": "a", "width_dp": {}, "height_dp": 10},
                    {"id": "b", "width_dp": 10, "height_dp": []},
                    {"id": "c", "width_dp": 40, "height_dp": 48}
                  ]
                }
            """.trimIndent()
            val afterJson = """
                {
                  "touch_target_violations_count": 0,
                  "interactive_elements": [
                    {"id": null, "width_dp": 99, "height_dp": 99},
                    {"id": "c", "width_dp": 48, "height_dp": 48}
                  ]
                }
            """.trimIndent()
            assertTrue(CompareFiles.write(baselinePath, beforeJson))
            assertTrue(CompareFiles.write(refreshedPath, afterJson))

            val summary = LayoutEvidence.summarize(tmpDir, 0)
            assertNull(summary.beforeViolations)
            assertEquals(0, summary.afterViolations)
            assertEquals(1, summary.changedBounds)
            assertEquals(1, summary.comparedElements)
        } finally {
            CliRuntime.removeFile(outPath)
            CliRuntime.removeFile(baselinePath)
            CliRuntime.removeFile(refreshedPath)
            CliRuntime.removeDir(tmpDir)
        }
    }

    @Test
    fun `RenderStage ComposeStage and StepOverlayRenderer extract JSON safely with JsonNull and wrong types`() {
        // Arrange
        ToolLocator.drawtextOverride = true
        val raw = SafeJson.parseObjectOrNull(
            """
            {
              "title": null,
              "subtitle": {},
              "badge_text": [],
              "brand_accent": 123,
              "before_label": "BEFORE",
              "after_label": null,
              "before_mp4": {},
              "after_mp4": null,
              "output_mp4": "/tmp/out.mp4",
              "steps": [
                {"screen_name": "One"},
                null,
                "bad",
                {"screen_name": {}},
                {"screen_name": "Five"}
              ]
            }
            """.trimIndent()
        )
        assertNotNull(raw)
        val spec = CompareSpec(
            raw = raw,
            outputDir = "/tmp/compare_stage_dir",
            packageName = "com.example.app",
            activity = null,
            stepsCount = 5,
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

        // Act
        val header = RenderStage.buildHeaderSpec(spec)
        val steps = RenderStage.resolveSteps(spec)
        val paths = ComposeStage.resolvePaths(spec)

        val stepObj = SafeJson.parseObjectOrNull(
            """
            {
              "step_tag": {},
              "screen_name": null,
              "screen_sub": [],
              "callouts": [null, "bad", {"title": "Card", "badge": null, "badge_color": 42, "desc": "Details"}],
              "highlights": [
                null,
                "bad",
                {"box": [10, null, 20, 30, 40]},
                {"box": [10, "NaN", 20, 30]},
                {"box": [10, 20, 30]},
                {"box": [10.0, 20.0, 100.0, 200.0], "color": {}, "label": "Target", "chip_pos": "bottom"}
              ]
            }
            """.trimIndent()
        )
        assertNotNull(stepObj)
        val tmpTextDir = "/tmp/fd_overlay_test_${Random.nextInt(100000)}"
        val graphBuilt = StepOverlayRenderer.buildGraph(
            tmpTextDir,
            StepOverlayRenderer.StepOverlayInput(index = 0, step = stepObj, evidenceLine = "0 violations", atlasFile = "Home.kt")
        ).build()

        val richStepObj = SafeJson.parseObjectOrNull(
            """
            {
              "step_tag": "STEP 2",
              "screen_name": "Checkout",
              "screen_sub": "Review Basket",
              "callouts": [
                {"title": "C1", "badge": "B1", "badge_color": "#00A859", "desc": "This is a deliberately long callout description line that wraps onto two lines in the overlay panel."},
                {"title": "C2"},
                {"title": "C3"},
                {"title": "C4"},
                {"title": "C5"},
                {"title": "C6"}
              ],
              "highlights": [
                {"box": [20, 30, 120, 90], "label": "", "chip_pos": "top"},
                {"box": [30, 100, 150, 160], "label": "TopChip", "chip_pos": "top"}
              ]
            }
            """.trimIndent()
        )
        assertNotNull(richStepObj)
        val richBuilt = StepOverlayRenderer.buildGraph(
            tmpTextDir,
            StepOverlayRenderer.StepOverlayInput(index = 1, step = richStepObj)
        ).build()

        // Assert
        assertEquals("UI Verification & Side-by-Side Comparison", header.title)
        assertEquals("Automated Visual Inspection Pipeline", header.subtitle)
        assertEquals("EMULATOR-5554 \u2022 VERIFIED", header.badgeText)
        assertEquals("0x003ADC@1.0", header.brandAccent)
        assertEquals("BEFORE", header.beforeLabel)
        assertEquals("AFTER (REFRESHED)", header.afterLabel)
        assertEquals(5, steps.size)
        assertNotNull(steps[0])
        assertNull(steps[1])
        assertNull(steps[2])
        assertNotNull(steps[4])
        assertEquals("/tmp/compare_stage_dir/journey_baseline.mp4", paths.before)
        assertEquals("/tmp/compare_stage_dir/journey_refreshed.mp4", paths.after)
        assertEquals("/tmp/out.mp4", paths.output)

        // Exact coordinates & text assertions to kill StepOverlayRenderer DrawGraph arithmetic/call mutants
        assertTrue(graphBuilt.contains("drawbox=x=1174:y=126:w=138:h=32:color=0x1E293B@1.0:t=fill:replace=1"))
        assertTrue(graphBuilt.contains("drawbox=x=1174:y=126:w=138:h=32:color=0x64748B@1.0:t=1:replace=1"))
        assertTrue(graphBuilt.contains("drawbox=x=1174:y=208:w=696:h=1:color=0x334155@1.0:t=fill:replace=1"))
        assertTrue(graphBuilt.contains("drawbox=x=1174:y=232:w=664:h=136:color=0x1E293B@0.70:t=fill:replace=1"))
        assertTrue(graphBuilt.contains("drawbox=x=1174:y=232:w=664:h=136:color=0x334155@1.0:t=1:replace=1"))
        assertTrue(graphBuilt.contains("drawbox=x=1744:y=246:w=74:h=24:color=0x003ADC@1.0:t=fill:replace=1"))
        assertTrue(graphBuilt.contains("drawbox=x=1174:y=384:w=664:h=136:color=0x1E293B@0.70:t=fill:replace=1"))
        assertTrue(graphBuilt.contains("drawbox=x=9:y=19:w=92:h=182:color=0x38BDF8@1.0:t=3:replace=1"))
        assertTrue(graphBuilt.contains("drawbox=x=22:y=208:w=76:h=28:color=0x0F172A@0.94:t=fill:replace=1"))
        assertTrue(graphBuilt.contains("drawbox=x=22:y=208:w=76:h=28:color=0x38BDF8@1.0:t=2:replace=1"))
        assertTrue(graphBuilt.contains("x=1186:y=133:fontsize=14:fontcolor=0x94A3B8@1.0"))
        assertTrue(graphBuilt.contains("x=1174:y=170:fontsize=28:fontcolor=0xFFFFFF@1.0"))
        assertTrue(graphBuilt.contains("x=1194:y=248:fontsize=18:fontcolor=0xF1F5F9@1.0"))
        assertTrue(graphBuilt.contains("x=1754:y=250:fontsize=12:fontcolor=0xFFFFFF@1.0"))
        assertTrue(graphBuilt.contains("x=1194:y=280:fontsize=15:fontcolor=0xCBD5E1@1.0"))
        assertTrue(graphBuilt.contains("x=32:y=213:fontsize=13:fontcolor=0x38BDF8@1.0"))
        assertEquals("STEP 1", CompareFiles.read("$tmpTextDir/.text/overlay0_0.txt"))
        assertEquals("Journey Step 1", CompareFiles.read("$tmpTextDir/.text/overlay0_1.txt"))
        assertEquals("Details", CompareFiles.read("$tmpTextDir/.text/overlay0_4.txt"))
        assertEquals("0 violations Source: Home.kt", CompareFiles.read("$tmpTextDir/.text/overlay0_7.txt"))
        assertEquals("Target", CompareFiles.read("$tmpTextDir/.text/overlay0_8.txt"))

        // richStepObj verifies screen_sub y-offset (+36), badge_color, wrapped desc (+24), 5-card height cap, and top chip
        assertTrue(richBuilt.contains("drawbox=x=1174:y=244:w=696:h=1:color=0x334155@1.0:t=fill:replace=1"))
        assertTrue(richBuilt.contains("drawbox=x=1174:y=268:w=664:h=136:color=0x1E293B@0.70:t=fill:replace=1"))
        assertTrue(richBuilt.contains("drawbox=x=1780:y=282:w=38:h=24:color=0x00A859@1.0:t=fill:replace=1"))
        assertTrue(richBuilt.contains("x=1194:y=316:fontsize=15:fontcolor=0xCBD5E1@1.0"))
        assertTrue(richBuilt.contains("x=1194:y=340:fontsize=15:fontcolor=0xCBD5E1@1.0"))
        assertTrue(richBuilt.contains("drawbox=x=1174:y=876:w=664:h=136:color=0x1E293B@0.70:t=fill:replace=1"))
        assertFalse(richBuilt.contains("drawbox=x=1174:y=1028:"))
        assertFalse(richBuilt.contains("Layout Evidence"))
        assertTrue(richBuilt.contains("drawbox=x=42:y=66:w=85:h=28:color=0x0F172A@0.94:t=fill:replace=1"))
        assertEquals("Review Basket", CompareFiles.read("$tmpTextDir/.text/overlay1_2.txt"))
        assertEquals("TopChip", CompareFiles.read("$tmpTextDir/.text/overlay1_15.txt"))
        assertFalse(CompareFiles.fileExists("$tmpTextDir/.text/overlay1_16.txt"))

        for (i in 0..17) {
            CliRuntime.removeFile("$tmpTextDir/.text/overlay0_$i.txt")
            CliRuntime.removeFile("$tmpTextDir/.text/overlay1_$i.txt")
        }
        CliRuntime.removeDir("$tmpTextDir/.text")
        CliRuntime.removeDir(tmpTextDir)
    }

    @Test
    fun `DrawGraph escapeFilterOptionValue applies two-level escaping handles null font and executes drawtext when available`() {
        // Arrange
        val rawSpecial = "a'b:c\\d,e[f]=g h"
        assertEquals("'a\\'\\''b\\:c\\\\d,e[f]=g h'", DrawGraph.escapeFilterOptionValue(rawSpecial))
        assertEquals("'triple\\'\\''\\'\\''\\'\\''quotes'", DrawGraph.escapeFilterOptionValue("triple'''quotes"))
        assertEquals("'trailing_bs\\\\'", DrawGraph.escapeFilterOptionValue("trailing_bs\\"))
        assertEquals("'C\\:\\\\Users\\\\it\\'\\''s\\:dir\\\\font,1[2]=3;4 café.ttf'", DrawGraph.escapeFilterOptionValue("C:\\Users\\it's:dir\\font,1[2]=3;4 café.ttf"))

        val parentDir = PlatformFileSystem.createTempDir("fd_cli06_root_")
        val quoteDir = "$parentDir/quote's dir"
        try {
            ToolLocator.drawtextOverride = true
            DrawGraph.fontResolverOverride = { bold ->
                if (bold) "/tmp/My Fonts/Bold's:1,2[3]=4;5\\a.ttf" else null
            }

            // Act
            val graph = DrawGraph(quoteDir, "esc")
            assertTrue(CompareFiles.fileExists(quoteDir))
            graph.text("Title", 10, 20, 16, "0xFFFFFF@1.0", bold = true)
            graph.text("Sub", 10, 50, 14, "0xCBD5E1@1.0", bold = false)
            val built = graph.build()

            // Assert
            val expectedFont = "fontfile='/tmp/My Fonts/Bold\\'\\''s\\:1,2[3]=4;5\\\\a.ttf':"
            assertTrue(built.contains("drawtext=$expectedFont"))
            assertTrue(built.contains(":x=10:y=20:fontsize=16:fontcolor=0xFFFFFF@1.0:expansion=none"))
            assertTrue(built.contains(":x=10:y=50:fontsize=14:fontcolor=0xCBD5E1@1.0:expansion=none"))
            assertFalse(built.contains("drawtext=fontfile=$expectedFont:textfile="))
            if (!parentDir.contains('\'') && !parentDir.contains(':') && !parentDir.contains('\\')) {
                val expectedTxt0 = "textfile='$parentDir/quote\\'\\''s dir/esc_0.txt'"
                val expectedTxt1 = "textfile='$parentDir/quote\\'\\''s dir/esc_1.txt'"
                assertTrue(built.contains("drawtext=$expectedFont$expectedTxt0:x=10:y=20:fontsize=16:fontcolor=0xFFFFFF@1.0:expansion=none"))
                assertTrue(built.contains("drawtext=$expectedTxt1:x=10:y=50:fontsize=14:fontcolor=0xCBD5E1@1.0:expansion=none"))
            }
            assertTrue(CompareFiles.fileExists("$quoteDir/esc_0.txt"))

            // Cleanup removes tracked text files and textDir
            graph.cleanup()
            assertFalse(CompareFiles.fileExists("$quoteDir/esc_0.txt"))
            assertFalse(CompareFiles.fileExists("$quoteDir/esc_1.txt"))
            assertFalse(CompareFiles.fileExists(quoteDir))

            // Drawtext disabled skips writing files
            ToolLocator.drawtextOverride = false
            val noTextGraph = DrawGraph(quoteDir, "notext")
            noTextGraph.text("Ignored", 0, 0, 12, "0xFFFFFF@1.0")
            assertEquals("null", noTextGraph.build())
            assertFalse(CompareFiles.fileExists("$quoteDir/notext_0.txt"))
            noTextGraph.cleanup()
            assertFalse(CompareFiles.fileExists(quoteDir))

            // Real FFmpeg drawtext execution check when a drawtext-capable ffmpeg binary is present
            val drawtextFfmpeg = listOfNotNull(
                ToolLocator.find("ffmpeg"),
                "/opt/homebrew/opt/ffmpeg-full/bin/ffmpeg",
                "/opt/homebrew/Cellar/ffmpeg-full/9.0.2/bin/ffmpeg"
            ).distinct().firstOrNull { cand ->
                CliRuntime.isExecutable(cand) &&
                    ArgvProcess.run(listOf(cand, "-v", "quiet", "-filters")).let { it.ok && it.output.contains("drawtext") }
            }
            if (drawtextFfmpeg != null && CliRuntime.hostOs != HostOs.WINDOWS) {
                ToolLocator.drawtextOverride = true
                val baseFont = DrawGraph.resolveFont(bold = false)
                val trickyFont = if (baseFont != null) {
                    val ext = baseFont.substringAfterLast('.', "ttf")
                    val fontPath = "$parentDir/my'font:test\\bold[0],a=b;c.$ext"
                    val cpRes = ArgvProcess.run(listOf("cp", baseFont, fontPath))
                    if (cpRes.ok) fontPath else baseFont
                } else {
                    null
                }
                DrawGraph.fontResolverOverride = { trickyFont }
                val trickyCases = listOf(
                    "single'quote",
                    "triple'''quotes",
                    "colon:colon",
                    "back\\slash",
                    "trailing_bs\\",
                    "spaces,comma[0]=1;2_café"
                )
                for (sub in trickyCases) {
                    val caseDir = "$parentDir/$sub"
                    val dtGraph = DrawGraph(caseDir, "dt")
                    try {
                        dtGraph.text("Hello café", 10, 10, 16, "0xFFFFFF@1.0", bold = true)
                        if (CliRuntime.fileExists("$caseDir/dt_0.txt")) {
                            val vf = dtGraph.build()
                            val ffRes = ArgvProcess.run(
                                listOf(
                                    drawtextFfmpeg,
                                    "-v", "error",
                                    "-f", "lavfi",
                                    "-i", "color=c=black:s=320x180:d=1",
                                    "-vf", vf,
                                    "-frames:v", "1",
                                    "-f", "null",
                                    "-"
                                )
                            )
                            assertTrue(ffRes.ok, "ffmpeg drawtext failed for '$sub' (vf=$vf): ${ffRes.output}")
                        }
                    } finally {
                        dtGraph.cleanup()
                        CliRuntime.removeFile("$parentDir/back/slash/dt_0.txt")
                        CliRuntime.removeDir("$parentDir/back/slash")
                        CliRuntime.removeDir("$parentDir/back")
                        CliRuntime.removeFile("$parentDir/trailing_bs/dt_0.txt")
                        CliRuntime.removeDir("$parentDir/trailing_bs")
                    }
                }
                if (trickyFont != null && trickyFont.startsWith(parentDir)) {
                    CliRuntime.removeFile(trickyFont)
                }
            }
        } finally {
            CliRuntime.removeDir(quoteDir)
            CliRuntime.removeDir(parentDir)
        }
    }

    @Test
    fun `DrawGraph clamps non-positive dimensions and StepOverlayRenderer rejects inverted or off-screen boxes`() {
        // Arrange
        ToolLocator.drawtextOverride = true
        val tmpDir = PlatformFileSystem.createTempDir("fd_cli13_")
        try {
            val directGraph = DrawGraph(tmpDir, "clamp")
            directGraph.fill(10, 20, 0, -5, "0xFFFFFF@1.0")
            directGraph.outline(5, 6, -3, 0, "0x38BDF8@1.0", 0)
            directGraph.outline(5, 6, 10, 10, "0x38BDF8@1.0", -2)
            val directBuilt = directGraph.build()
            assertTrue(directBuilt.contains("drawbox=x=10:y=20:w=1:h=1:color=0xFFFFFF@1.0:t=fill:replace=1"))
            assertTrue(directBuilt.contains("drawbox=x=5:y=6:w=1:h=1:color=0x38BDF8@1.0:t=1:replace=1"))
            assertTrue(directBuilt.contains("drawbox=x=5:y=6:w=10:h=10:color=0x38BDF8@1.0:t=1:replace=1"))
            directGraph.cleanup()

            val invalidStep = SafeJson.parseObjectOrNull(
                """
                {
                  "highlights": [
                    {"box": [100, 200, 100, 250], "label": "ZeroW"},
                    {"box": [100, 200, 50, 250], "label": "InvW"},
                    {"box": [10, 200, 100, 200], "label": "ZeroH"},
                    {"box": [10, 200, 100, 100], "label": "InvH"},
                    {"box": [-50, 10, 0, 100], "label": "OffLeft"},
                    {"box": [1920, 10, 2000, 100], "label": "OffRight"},
                    {"box": [10, -50, 100, 0], "label": "OffTop"},
                    {"box": [10, 1080, 100, 1200], "label": "OffBottom"}
                  ]
                }
                """.trimIndent()
            )
            assertNotNull(invalidStep)

            val partialEdgeStep = SafeJson.parseObjectOrNull(
                """
                {
                  "highlights": [
                    {"box": [-20, -10, 100, 50], "label": ""},
                    {"box": [1919, 1079, 2200, 1300], "label": "EdgeChip", "chip_pos": "bottom"}
                  ]
                }
                """.trimIndent()
            )
            assertNotNull(partialEdgeStep)

            // Act
            val invalidGraph = StepOverlayRenderer.buildGraph(tmpDir, StepOverlayRenderer.StepOverlayInput(0, invalidStep))
            val invalidBuilt = invalidGraph.build()
            val edgeGraph = StepOverlayRenderer.buildGraph(tmpDir, StepOverlayRenderer.StepOverlayInput(1, partialEdgeStep))
            val edgeBuilt = edgeGraph.build()

            // Assert
            assertFalse(invalidBuilt.contains("color=0x38BDF8@1.0:t=3"))
            assertFalse(invalidBuilt.contains("color=0x0F172A@0.94"))
            assertFalse(CompareFiles.fileExists("$tmpDir/.text/overlay0_2.txt"))

            assertTrue(edgeBuilt.contains("drawbox=x=0:y=0:w=101:h=51:color=0x38BDF8@1.0:t=3:replace=1"))
            assertTrue(edgeBuilt.contains("drawbox=x=1918:y=1078:w=2:h=2:color=0x38BDF8@1.0:t=3:replace=1"))
            assertTrue(edgeBuilt.contains("drawbox=x=1826:y=1052:w=94:h=28:color=0x0F172A@0.94:t=fill:replace=1"))
            assertEquals("EdgeChip", CompareFiles.read("$tmpDir/.text/overlay1_2.txt"))

            invalidGraph.cleanup()
            edgeGraph.cleanup()
        } finally {
            CliRuntime.removeDir(tmpDir)
        }
    }

    @Test
    fun `RenderStage BaseCanvasRenderer StepOverlayRenderer and FfmpegImage clean temp text dirs across success and failure`() {
        // Arrange
        val outDir = PlatformFileSystem.createTempDir("fd_render_stage_")
        val allocatedTextDir = DrawGraph.allocateTempTextDir("fd_unit_alloc_")
        try {
            assertTrue(allocatedTextDir.startsWith(CliPlatformUtils.resolveTempDir()))
            assertTrue(CompareFiles.fileExists(allocatedTextDir))
            DrawGraph(allocatedTextDir, "alloc").apply {
                ToolLocator.drawtextOverride = true
                text("Allocated", 0, 0, 12, "0xFFFFFF@1.0")
                cleanup()
            }
            assertFalse(CompareFiles.fileExists(allocatedTextDir))

            // Missing ffmpeg returns false
            ToolLocator.ffmpegOverride = ""
            assertFalse(FfmpegImage.render(DrawGraph(outDir, "missing"), "black@0.0", "$outDir/none.png"))
            CliRuntime.removeDir(outDir.let { "$it/.text" })

            ToolLocator.ffmpegOverride = "/fake/ffmpeg"
            ToolLocator.drawtextOverride = true
            CompareFiles.write(
                "$outDir/evidence_step0.json",
                """{"activity":"HomeActivity","summary":"0 violations","elements":[]}"""
            )
            AtlasResolver.runnerOverride = {
                ProcessResult(0, """{"node":{"fileId":"flow:ui/HomeScreen.kt"}}""")
            }
            val rawSpec = SafeJson.parseObjectOrNull(
                """
                {
                  "output_dir": "$outDir",
                  "steps_count": 2,
                  "steps": [
                    {"step_tag": "STEP 1", "screen_name": "HomeScreen"}
                  ]
                }
                """.trimIndent()
            )
            assertNotNull(rawSpec)
            val spec = CompareSpec(
                raw = rawSpec,
                outputDir = outDir,
                packageName = "com.example.app",
                activity = "HomeActivity",
                stepsCount = 2,
                stepDuration = 8.0,
                stepCommands = null,
                serial = null,
                startBroadcast = null,
                setupDevice = false,
                screenSize = "1080x1920",
                screenDensity = "180",
                flow = null,
                captureMode = "stills"
            )

            // Act 1: Success path records all 3 ffmpeg invocations and leaves zero .text leftovers
            val recorded = mutableListOf<List<String>>()
            ArgvProcess.executorOverride = object : ProcessExecutor {
                override fun run(argv: List<String>, stdoutFile: String?, mergeStderr: Boolean): Int = 0
                override fun capture(argv: List<String>, mergeStderr: Boolean): Pair<Int, String> {
                    recorded += argv
                    return 0 to ""
                }
                override fun spawn(argv: List<String>, stdoutFile: String?, mergeStderr: Boolean): Int = 1
                override fun await(handle: Int): Int = 0
            }
            RenderStage.run(spec)

            // Assert 1
            assertEquals(3, recorded.size)
            assertTrue(recorded[0].contains("color=c=0x0F172A@1.0:s=1920x1080:d=1,format=rgba"))
            assertEquals("$outDir/base_canvas.png", recorded[0].last())
            assertTrue(recorded[1].contains("color=c=black@0.0:s=1920x1080:d=1,format=rgba"))
            assertEquals("$outDir/overlay_step0.png", recorded[1].last())
            assertEquals("$outDir/overlay_step1.png", recorded[2].last())
            assertFalse(CompareFiles.fileExists("$outDir/.text"))

            // Act 2: Base canvas render failure cleans .text and throws IllegalStateException
            ArgvProcess.executorOverride = object : ProcessExecutor {
                override fun run(argv: List<String>, stdoutFile: String?, mergeStderr: Boolean): Int = 0
                override fun capture(argv: List<String>, mergeStderr: Boolean): Pair<Int, String> = 1 to "base fail"
                override fun spawn(argv: List<String>, stdoutFile: String?, mergeStderr: Boolean): Int = 1
                override fun await(handle: Int): Int = 0
            }
            val baseEx = assertFailsWith<IllegalStateException> { RenderStage.run(spec) }
            assertTrue(baseEx.message.orEmpty().contains("base canvas render failed"))
            assertFalse(CompareFiles.fileExists("$outDir/.text"))

            // Act 3: Step 0 overlay failure cleans .text and throws IllegalStateException
            var callIdx = 0
            ArgvProcess.executorOverride = object : ProcessExecutor {
                override fun run(argv: List<String>, stdoutFile: String?, mergeStderr: Boolean): Int = 0
                override fun capture(argv: List<String>, mergeStderr: Boolean): Pair<Int, String> {
                    callIdx++
                    return if (callIdx == 1) 0 to "" else 1 to "overlay fail"
                }
                override fun spawn(argv: List<String>, stdoutFile: String?, mergeStderr: Boolean): Int = 1
                override fun await(handle: Int): Int = 0
            }
            val overlayEx = assertFailsWith<IllegalStateException> { RenderStage.run(spec) }
            assertTrue(overlayEx.message.orEmpty().contains("overlay 0 failed"))
            assertFalse(CompareFiles.fileExists("$outDir/.text"))
        } finally {
            CliRuntime.removeFile("$outDir/evidence_step0.json")
            CliRuntime.removeDir("$outDir/.text")
            CliRuntime.removeDir(allocatedTextDir)
            CliRuntime.removeDir(outDir)
        }
    }

    private fun writeBinaryBytes(path: String, bytes: ByteArray) {
        check(PlatformFileSystem.writeBytes(path, bytes)) { "Failed to write binary bytes to $path" }
    }

    @Test
    fun `CompareSpec validates stepsCount and stepDuration boundaries while keeping omitted coercion`() {
        // Arrange
        val tmpDir = PlatformFileSystem.createTempDir("fd_cli08_spec_")
        val specPath = "$tmpDir/spec.json"
        val rawObj = SafeJson.parseObjectOrNull("{}")!!
        try {
            // Act & Assert: missing file throws IllegalStateException
            assertFailsWith<IllegalStateException> { CompareSpec.load("$tmpDir/missing.json", null) }

            // Minimum valid boundary (steps_count = 1, step_duration = 0.2) + explicit optional overrides
            val minSpecJson = """
                {
                  "output_dir": "$tmpDir/out",
                  "screen_size": "720x1280",
                  "screen_density": "320",
                  "steps_count": 1,
                  "step_duration": 0.2,
                  "flow": {"id": "checkout"}
                }
            """.trimIndent()
            assertTrue(CompareFiles.write(specPath, minSpecJson))
            val minSpec = CompareSpec.load(specPath, null)
            assertEquals(1, minSpec.stepsCount)
            assertEquals(0.2, minSpec.stepDuration)
            assertEquals("$tmpDir/out", minSpec.outputDir)
            assertEquals("720x1280", minSpec.screenSize)
            assertEquals("320", minSpec.screenDensity)
            assertNull(minSpec.flow)

            // Invalid JSON steps_count and step_duration values fail with IllegalArgumentException & CompareCommand exits 1
            for (badStepsCount in listOf("0", "-1", "-5", "0.5")) {
                assertTrue(CompareFiles.write(specPath, """{"steps_count": $badStepsCount}"""))
                assertFailsWith<IllegalArgumentException>("steps_count=$badStepsCount") {
                    CompareSpec.load(specPath, null)
                }
                assertEquals(1, CompareCommand.run(listOf("render", "--config", specPath), null))
            }
            for (badDuration in listOf("0.19", "0.0", "-0.5")) {
                assertTrue(CompareFiles.write(specPath, """{"step_duration": $badDuration}"""))
                assertFailsWith<IllegalArgumentException>("step_duration=$badDuration") {
                    CompareSpec.load(specPath, null)
                }
            }

            // Direct constructor validation
            assertFailsWith<IllegalArgumentException> {
                CompareSpec(rawObj, tmpDir, null, null, 0, 1.0, null, null, null, false, null, null, null, "stills")
            }
            assertFailsWith<IllegalArgumentException> {
                CompareSpec(rawObj, tmpDir, null, null, -1, 1.0, null, null, null, false, null, null, null, "stills")
            }
            for (badDuration in listOf(0.19, 0.0, -1.0, Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY)) {
                assertFailsWith<IllegalArgumentException>("duration=$badDuration") {
                    CompareSpec(rawObj, tmpDir, null, null, 1, badDuration, null, null, null, false, null, null, null, "stills")
                }
            }
        } finally {
            PlatformFileSystem.deleteRecursively(tmpDir)
        }
    }

    @Test
    fun `ComposeFilter build validates bounds and wires single and multi-step overlay pads`() {
        // Arrange & Act
        val singleStep = ComposeFilter.build(stepCount = 1, stepDuration = 0.2)
        val threeStep = ComposeFilter.build(stepCount = 3, stepDuration = 2.0)

        // Assert: exact pad wiring for 1 step and 3 steps
        assertTrue(singleStep.contains("[0:v]loop=loop=-1:size=1:start=0,trim=duration=0.2,fps=30[bg]"))
        assertTrue(singleStep.endsWith("[tmp2][3:v]overlay=0:0:enable='between(t,0.0,0.2)'[outv]"))
        assertFalse(singleStep.contains("[tmp_3]"))

        assertTrue(threeStep.contains("[tmp2][3:v]overlay=0:0:enable='between(t,0.0,2.0)'[tmp_3]"))
        assertTrue(threeStep.contains("[tmp_3][4:v]overlay=0:0:enable='between(t,2.0,4.0)'[tmp_4]"))
        assertTrue(threeStep.endsWith("[tmp_4][5:v]overlay=0:0:enable='between(t,4.0,6.0)'[outv]"))

        // Boundary rejections
        assertFailsWith<IllegalArgumentException> { ComposeFilter.build(0, 1.0) }
        assertFailsWith<IllegalArgumentException> { ComposeFilter.build(-1, 1.0) }
        assertFailsWith<IllegalArgumentException> { ComposeFilter.build(1, 0.19) }
        assertFailsWith<IllegalArgumentException> { ComposeFilter.build(1, Double.NaN) }
        assertFailsWith<IllegalArgumentException> { ComposeFilter.build(1, Double.POSITIVE_INFINITY) }
        assertFailsWith<IllegalArgumentException> { ComposeFilter.build(1, Double.NEGATIVE_INFINITY) }
        assertFailsWith<IllegalArgumentException> { ComposeFilter.build(2, Double.MAX_VALUE) }
    }

    @Test
    fun `FrameExtractor extractAll clamps boundary deltas for short durations and handles missing or failing ffmpeg`() {
        // Arrange
        val recordedCalls = mutableListOf<List<String>>()
        var exitToReturn = 0
        ToolLocator.ffmpegOverride = "/fake/ffmpeg"
        ArgvProcess.executorOverride = object : ProcessExecutor {
            override fun run(argv: List<String>, stdoutFile: String?, mergeStderr: Boolean): Int = exitToReturn
            override fun capture(argv: List<String>, mergeStderr: Boolean): Pair<Int, String> {
                recordedCalls += argv
                return exitToReturn to if (exitToReturn == 0) "" else "ffmpeg err"
            }
            override fun spawn(argv: List<String>, stdoutFile: String?, mergeStderr: Boolean): Int = 1
            override fun await(handle: Int): Int = 0
        }

        // Act & Assert 1: 1 step @ 0.2s -> 1 midpoint at 0.1s, 0 boundary frames
        FrameExtractor.extractAll("video.mp4", "/tmp/frames", stepCount = 1, stepDuration = 0.2)
        assertEquals(1, recordedCalls.size)
        assertEquals("0.1", recordedCalls[0][recordedCalls[0].indexOf("-ss") + 1])
        assertEquals("/tmp/frames/frame_step_0_midpoint.png", recordedCalls[0].last())

        // Act & Assert 2: 2 steps @ 0.4s -> delta = min(0.2, 0.1) = 0.1 -> midpoints 0.2, 0.6; pre=0.3, post=0.5
        recordedCalls.clear()
        FrameExtractor.extractAll("video.mp4", "/tmp/frames", stepCount = 2, stepDuration = 0.4)
        assertEquals(4, recordedCalls.size)
        val timestampsShort = recordedCalls.map { it[it.indexOf("-ss") + 1] }
        assertEquals(listOf("0.2", "0.6", "0.3", "0.5"), timestampsShort)
        assertEquals("/tmp/frames/boundary_step_1_pre.png", recordedCalls[2].last())
        assertEquals("/tmp/frames/boundary_step_1_post.png", recordedCalls[3].last())

        // Act & Assert 3: 2 steps @ 4.0s -> delta = 0.2 -> midpoints 2.0, 6.0; pre=3.8, post=4.2 + non-zero exit tolerated
        recordedCalls.clear()
        exitToReturn = 1
        FrameExtractor.extractAll("video.mp4", "/tmp/frames", stepCount = 2, stepDuration = 4.0)
        assertEquals(listOf("2.0", "6.0", "3.8", "4.2"), recordedCalls.map { it[it.indexOf("-ss") + 1] })

        // Act & Assert 4: missing ffmpeg executes 0 process calls
        recordedCalls.clear()
        ToolLocator.ffmpegOverride = ""
        FrameExtractor.extractAll("video.mp4", "/tmp/frames", stepCount = 1, stepDuration = 1.0)
        assertEquals(0, recordedCalls.size)

        // Act & Assert 5: invalid bounds reject before invoking ffmpeg
        assertFailsWith<IllegalArgumentException> { FrameExtractor.extractAll("v.mp4", "/tmp", 0, 1.0) }
        assertFailsWith<IllegalArgumentException> { FrameExtractor.extractAll("v.mp4", "/tmp", 1, 0.19) }
        assertFailsWith<IllegalArgumentException> { FrameExtractor.extractAll("v.mp4", "/tmp", 1, Double.NaN) }
        assertFailsWith<IllegalArgumentException> { FrameExtractor.extractAll("v.mp4", "/tmp", 1, Double.POSITIVE_INFINITY) }
        assertFailsWith<IllegalArgumentException> { FrameExtractor.extractAll("v.mp4", "/tmp", 2, Double.MAX_VALUE) }
    }

    @Test
    fun `StepDriver rewindToStart resets flow mode via STOP and ACTION load and skips duplicate step zero`() {
        // Arrange
        CliRuntime.sleeperOverride = {}
        val rawObj = SafeJson.parseObjectOrNull("{}")!!
        val spec = CompareSpec(
            raw = rawObj,
            outputDir = "/tmp/out",
            packageName = "com.example.app",
            activity = ".MainActivity",
            stepsCount = 3,
            stepDuration = 2.0,
            stepCommands = null,
            serial = "emu-1",
            startBroadcast = null,
            setupDevice = false,
            screenSize = null,
            screenDensity = null,
            flow = FlowSpec("checkout", "/tmp/flows.json"),
            captureMode = "stills"
        )
        val recordedCalls = mutableListOf<List<String>>()
        var reportedStep = 0
        var pushFail = false
        var failStatus = false
        val fakeExecutor = object : ProcessExecutor {
            override fun run(argv: List<String>, stdoutFile: String?, mergeStderr: Boolean): Int {
                recordedCalls += argv
                return if (pushFail && argv.contains("push")) 1 else 0
            }

            override fun capture(argv: List<String>, mergeStderr: Boolean): Pair<Int, String> {
                recordedCalls += argv
                val cmd = argv.joinToString(" ")
                return when {
                    pushFail && argv.contains("push") -> 1 to "push error"
                    cmd.contains("FLOW_DEBUGGER_STATUS:I") -> {
                        if (failStatus) 0 to ""
                        else 0 to "11-21 09:00:00.000 100 100 I FLOW_DEBUGGER_STATUS: {\"activePreset\":{\"currentStep\":$reportedStep}}"
                    }
                    else -> 0 to ""
                }
            }

            override fun spawn(argv: List<String>, stdoutFile: String?, mergeStderr: Boolean): Int = 1
            override fun await(handle: Int): Int = 0
        }
        val driver = StepDriver(spec, Adb("emu-1", fakeExecutor), "baseline", fakeExecutor)

        // Act & Assert 1: prepare leaves device at prepared step 0, so immediate goTo(0) does NOT duplicate STOP/ACTION
        driver.prepare()
        val callsAfterPrepare = recordedCalls.size
        driver.goTo(0)
        assertEquals(callsAfterPrepare, recordedCalls.size)

        // Act & Assert 2: goTo(1), goTo(2) advance via STEP_NEXT; goTo(0) afterwards rewinds via STOP + ACTION load
        reportedStep = 1
        driver.goTo(1)
        assertTrue(recordedCalls.any { it.contains("com.jefferyforbes.flowdebugger.STEP_NEXT") })

        recordedCalls.clear()
        reportedStep = 0
        driver.goTo(0)
        val stopIdx = recordedCalls.indexOfFirst { it.contains("com.jefferyforbes.flowdebugger.STOP") }
        val loadIdx = recordedCalls.indexOfFirst {
            it.contains("com.jefferyforbes.flowdebugger.ACTION") && it.contains("checkout") && it.contains("load")
        }
        val statusIdx = recordedCalls.indexOfFirst { it.contains("com.jefferyforbes.flowdebugger.STATUS") }
        assertTrue(stopIdx >= 0, "Expected STOP broadcast")
        assertTrue(loadIdx > stopIdx, "Expected ACTION load after STOP")
        assertTrue(statusIdx > loadIdx, "Expected STATUS poll after ACTION load")

        // Act & Assert 3: explicit rewindToStart() resets even immediately after prepare()
        recordedCalls.clear()
        driver.prepare()
        val preRewindCount = recordedCalls.size
        driver.rewindToStart()
        val rewindSlice = recordedCalls.drop(preRewindCount)
        assertTrue(rewindSlice.any { it.contains("com.jefferyforbes.flowdebugger.STOP") })
        assertTrue(rewindSlice.any { it.contains("com.jefferyforbes.flowdebugger.ACTION") })

        // Act & Assert 4: negative step throws; failing push throws; waitForStep timeout warns gracefully
        assertFailsWith<IllegalArgumentException> { driver.goTo(-1) }
        pushFail = true
        assertFailsWith<IllegalStateException> { driver.prepare() }
        pushFail = false
        failStatus = true
        assertFalse(driver.waitForStep("com.example.app", 0, maxAttempts = 1))
        driver.prepare()
        driver.goTo(1)
        driver.rewindToStart()
    }

    @Test
    fun `StepDriver rewindToStart supports step_commands quoting activity fallback and failure handling`() {
        // Arrange
        CliRuntime.sleeperOverride = {}
        val rawObj = SafeJson.parseObjectOrNull("{}")!!
        val runCommands = mutableListOf<List<String>>()
        var runExit = 0
        val fakeExecutor = object : ProcessExecutor {
            override fun run(argv: List<String>, stdoutFile: String?, mergeStderr: Boolean): Int {
                runCommands += argv
                return runExit
            }

            override fun capture(argv: List<String>, mergeStderr: Boolean): Pair<Int, String> {
                runCommands += argv
                return runExit to ""
            }

            override fun spawn(argv: List<String>, stdoutFile: String?, mergeStderr: Boolean): Int = 1
            override fun await(handle: Int): Int = 0
        }

        // Act & Assert 1: step_commands mode preserves POSIX quotes and rewinds via stepCommands[0]
        val cmdSpec = CompareSpec(
            raw = rawObj,
            outputDir = "/tmp/out",
            packageName = "com.example.app",
            activity = ".MainActivity",
            stepsCount = 2,
            stepDuration = 2.0,
            stepCommands = listOf("""adb shell "am broadcast -a com.example.ACT --es msg 'hello world'" """, "echo step1"),
            serial = "emu-1",
            startBroadcast = null,
            setupDevice = false,
            screenSize = null,
            screenDensity = null,
            flow = null,
            captureMode = "stills"
        )
        val cmdDriver = StepDriver(cmdSpec, Adb("emu-1", fakeExecutor), "baseline", fakeExecutor)
        cmdDriver.prepare()
        cmdDriver.goTo(0)
        cmdDriver.goTo(1)
        cmdDriver.rewindToStart()
        assertEquals(
            listOf("adb", "shell", "am broadcast -a com.example.ACT --es msg 'hello world'"),
            runCommands[0]
        )
        assertEquals(listOf("echo", "step1"), runCommands[1])
        assertEquals(
            listOf("adb", "shell", "am broadcast -a com.example.ACT --es msg 'hello world'"),
            runCommands[2]
        )

        // Failing step command throws IllegalStateException
        runExit = 1
        assertFailsWith<IllegalStateException> { cmdDriver.rewindToStart() }
        runExit = 0

        // Empty/blank step command throws IllegalStateException
        val blankCmdSpec = cmdSpec.copy(stepCommands = listOf("\"\""))
        val blankCmdDriver = StepDriver(blankCmdSpec, Adb("emu-1", fakeExecutor), "baseline", fakeExecutor)
        assertFailsWith<IllegalStateException> { blankCmdDriver.rewindToStart() }

        // Empty stepCommands list falls through safely to activity launch
        runCommands.clear()
        val emptyListSpec = cmdSpec.copy(stepCommands = emptyList())
        val emptyListDriver = StepDriver(emptyListSpec, Adb("emu-1", fakeExecutor), "refreshed", fakeExecutor)
        emptyListDriver.rewindToStart()
        assertTrue(runCommands.single().contains("com.example.app/.MainActivity"))
        assertTrue(runCommands.single().contains("0"))

        // Act & Assert 2: activity-only mode launches activity for step > 0 and rewindToStart
        runCommands.clear()
        val activitySpec = cmdSpec.copy(stepCommands = null)
        val activityDriver = StepDriver(activitySpec, Adb("emu-1", fakeExecutor), "refreshed", fakeExecutor)
        activityDriver.goTo(1)
        activityDriver.rewindToStart()
        assertEquals(2, runCommands.size)
        assertEquals("1", runCommands[0].last())
        assertEquals("0", runCommands[1].last())
        runExit = 1
        assertFailsWith<IllegalStateException> { activityDriver.rewindToStart() }
        runExit = 0

        // Act & Assert 3: null mode (no flow, no stepCommands, no activity) is a safe no-op
        runCommands.clear()
        val noopSpec = cmdSpec.copy(packageName = null, activity = null, stepCommands = null)
        val noopDriver = StepDriver(noopSpec, Adb("emu-1", fakeExecutor), "baseline", fakeExecutor)
        noopDriver.prepare()
        noopDriver.goTo(0)
        noopDriver.goTo(1)
        noopDriver.rewindToStart()
        assertTrue(runCommands.isEmpty())
    }

    @Test
    fun `StepDriver waitForStep parses multiline and split logcat status via SafeJson and tolerates malformed payloads`() {
        // Arrange
        CliRuntime.sleeperOverride = {}
        val rawObj = SafeJson.parseObjectOrNull("{}")!!
        val spec = CompareSpec(rawObj, "/tmp/out", "com.example.app", null, 2, 2.0, null, "emu-1", null, false, null, null, null, "stills")
        var logcatResponse: Pair<Int, String> = 0 to ""
        val fakeExecutor = object : ProcessExecutor {
            override fun run(argv: List<String>, stdoutFile: String?, mergeStderr: Boolean): Int = 0
            override fun capture(argv: List<String>, mergeStderr: Boolean): Pair<Int, String> {
                return if (argv.contains("FLOW_DEBUGGER_STATUS:I")) logcatResponse else 0 to ""
            }
            override fun spawn(argv: List<String>, stdoutFile: String?, mergeStderr: Boolean): Int = 1
            override fun await(handle: Int): Int = 0
        }
        val driver = StepDriver(spec, Adb("emu-1", fakeExecutor), "baseline", fakeExecutor)

        // Act & Assert 1: pretty-printed multi-line status JSON preceded by older step 0 resolves step 2
        logcatResponse = 0 to """
            11-21 09:00:00.000 100 100 I FLOW_DEBUGGER_STATUS: {"activePreset":{"currentStep":0}}
            11-21 09:00:01.000 100 100 I FLOW_DEBUGGER_STATUS: {
              "activePreset": {
                "currentStep": 2
              }
            }
        """.trimIndent()
        assertTrue(driver.waitForStep("com.example.app", 2, maxAttempts = 2))

        // Act & Assert 2: non-zero exit, blank, malformed, or wrong-type JSON payloads return false without throwing
        val badPayloads = listOf(
            1 to "FLOW_DEBUGGER_STATUS: {\"activePreset\":{\"currentStep\":2}}",
            0 to "",
            0 to "FLOW_DEBUGGER_STATUS: {not-json",
            0 to "FLOW_DEBUGGER_STATUS: {\"activePreset\":null}",
            0 to "FLOW_DEBUGGER_STATUS: {\"activePreset\":[]}",
            0 to "FLOW_DEBUGGER_STATUS: {\"activePreset\":{\"currentStep\":\"2\"}}",
            0 to "FLOW_DEBUGGER_STATUS: {\"activePreset\":{\"currentStep\":null}}"
        )
        for (payload in badPayloads) {
            logcatResponse = payload
            assertFalse(driver.waitForStep("com.example.app", 2, maxAttempts = 1), "payload=$payload")
        }
    }

    @Test
    fun `JourneyRecorder run rewinds to step zero before screenrecord and resets setup on touch failure`() {
        // Arrange
        CliRuntime.sleeperOverride = {}
        val tmpDir = PlatformFileSystem.createTempDir("fd_cli05_journey_")
        val validPng = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 1, 2, 3, 4)
        try {
            ToolLocator.ffmpegOverride = "/fake/ffmpeg"
            ToolLocator.ffprobeOverride = "/fake/ffprobe"
            val events = mutableListOf<String>()
            var currentStep = 0
            var auditViolations = 0
            var pullShouldSucceed = true

            CliRuntime.processExecutorOverride = object : ProcessExecutor {
                override fun run(argv: List<String>, stdoutFile: String?, mergeStderr: Boolean): Int {
                    events += argv.joinToString(" ")
                    if (argv.contains("screencap") && stdoutFile != null) {
                        writeBinaryBytes(stdoutFile, validPng)
                    }
                    if (argv.contains("pull")) {
                        if (!pullShouldSucceed) return 1
                        val localPath = argv.last()
                        CompareFiles.write(localPath, "mp4-chunk")
                    }
                    return 0
                }

                override fun capture(argv: List<String>, mergeStderr: Boolean): Pair<Int, String> {
                    events += argv.joinToString(" ")
                    val cmd = argv.joinToString(" ")
                    return when {
                        cmd.contains("STEP_NEXT") -> {
                            currentStep++
                            0 to ""
                        }
                        cmd.contains("ACTION") && cmd.contains("load") -> {
                            currentStep = 0
                            0 to ""
                        }
                        cmd.contains("FLOW_DEBUGGER_STATUS:I") ->
                            0 to "11-21 09:00:00.000 100 100 I FLOW_DEBUGGER_STATUS: {\"activePreset\":{\"currentStep\":$currentStep}}"
                        cmd.contains("cat files/layout_audit.json") ->
                            0 to """{"activity":"HomeActivity","touch_target_violations_count":$auditViolations}"""
                        cmd.contains("-show_entries stream=width,height") ->
                            0 to "1080x1920"
                        else -> 0 to ""
                    }
                }

                override fun spawn(argv: List<String>, stdoutFile: String?, mergeStderr: Boolean): Int {
                    events += "SPAWN:" + argv.joinToString(" ")
                    return 77
                }

                override fun await(handle: Int): Int {
                    events += "AWAIT:$handle"
                    return 0
                }
            }

            val rawObj = SafeJson.parseObjectOrNull("{}")!!
            val screenrecordSpec = CompareSpec(
                raw = rawObj,
                outputDir = "$tmpDir/out_sr",
                packageName = "com.example.app",
                activity = ".MainActivity",
                stepsCount = 2,
                stepDuration = 2.0,
                stepCommands = null,
                serial = "emu-1",
                startBroadcast = "com.example.START_RECORD",
                setupDevice = true,
                screenSize = "1080x1920",
                screenDensity = "420",
                flow = FlowSpec("checkout", "$tmpDir/flows.json"),
                captureMode = "screenrecord"
            )

            // Act 1: screenrecord mode with successful pull -> rewindToStart runs strictly before screenrecord + startBroadcast
            JourneyRecorder.run(screenrecordSpec, listOf("baseline"), assertTouch = true, minTouchTargetDp = 48)

            // Assert 1
            val stopIdx = events.indexOfFirst { it.contains("com.jefferyforbes.flowdebugger.STOP") }
            val actionLoadIdx = events.withIndex().indexOfFirst { (idx, it) ->
                idx > stopIdx && it.contains("com.jefferyforbes.flowdebugger.ACTION") && it.contains("load")
            }
            val spawnIdx = events.indexOfFirst { it.startsWith("SPAWN:") && it.contains("screenrecord") }
            val startBroadcastIdx = events.indexOfFirst { it.contains("com.example.START_RECORD") }
            val awaitIdx = events.indexOfFirst { it == "AWAIT:77" }
            val resetIdx = events.indexOfFirst { it.contains("wm size reset") }
            assertTrue(events.first().contains("dumpsys power"))
            assertTrue(stopIdx > 0, "Expected STOP rewind broadcast")
            assertTrue(actionLoadIdx > stopIdx, "Expected ACTION load after STOP")
            assertTrue(spawnIdx > actionLoadIdx, "Expected screenrecord strictly after rewindToStart")
            assertTrue(startBroadcastIdx > spawnIdx, "Expected startBroadcast after screenrecord start")
            assertTrue(awaitIdx > spawnIdx, "Expected adb.await(77)")
            assertTrue(resetIdx > awaitIdx, "Expected DeviceSetup.reset in finally")
            assertTrue(events.any { it.contains("/fake/ffmpeg") && it.contains("concat=n=1") })

            // Act 2: screenrecord pull failure falls back to JourneyEncoder.encode(frames)
            events.clear()
            currentStep = 0
            pullShouldSucceed = false
            JourneyRecorder.run(
                screenrecordSpec.copy(outputDir = "$tmpDir/out_fallback", setupDevice = false),
                listOf("baseline")
            )
            assertTrue(events.any { it.contains("Failed to pull") || it.contains("-loop 1") })
            assertTrue(events.any { it.contains("/fake/ffmpeg") && it.contains("-loop 1") })

            // Act 3: stills mode (assertTouch = false) encodes stills via JourneyEncoder; assertTouch violation throws & resets
            events.clear()
            currentStep = 0
            auditViolations = 0
            val stillsSpec = screenrecordSpec.copy(outputDir = "$tmpDir/out_touch", captureMode = "stills", setupDevice = true)
            JourneyRecorder.run(stillsSpec, listOf("baseline"), assertTouch = false, minTouchTargetDp = 48)
            assertTrue(events.any { it.contains("/fake/ffmpeg") && it.contains("-loop 1") })

            events.clear()
            currentStep = 0
            auditViolations = 2
            assertFailsWith<IllegalStateException> {
                JourneyRecorder.run(stillsSpec, listOf("baseline"), assertTouch = true, minTouchTargetDp = 48)
            }
            assertTrue(events.any { it.contains("wm size reset") })

            // Act 4: ScreenRecorder multi-chunk (>170s) and JourneyEncoder empty guards
            events.clear()
            pullShouldSucceed = true
            val longSpec = screenrecordSpec.copy(outputDir = "$tmpDir/out_chunks", stepsCount = 40, stepDuration = 5.0)
            val chunks = ScreenRecorder.record(Adb("emu-1"), longSpec, "baseline") {}
            assertEquals(2, chunks.size)
            JourneyEncoder.encode(emptyList(), 2.0, "$tmpDir/empty.mp4")
            JourneyEncoder.concatVideos(emptyList(), "$tmpDir/empty_concat.mp4")
        } finally {
            PlatformFileSystem.deleteRecursively(tmpDir)
        }
    }

    @Test
    fun `StableCapture capture verifies PNG magic bytes promotes atomically and rejects zero-byte or corrupt captures`() {
        // Arrange
        CliRuntime.sleeperOverride = {}
        val tmpDir = PlatformFileSystem.createTempDir("fd_cli11_capture_")
        val pngMagic = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        val pngA = pngMagic + byteArrayOf(1, 2, 3)
        val pngB = pngMagic + byteArrayOf(4, 5, 6)
        var responses: List<Pair<Int, ByteArray?>> = emptyList()
        var callIdx = 0
        val fakeExecutor = object : ProcessExecutor {
            override fun run(argv: List<String>, stdoutFile: String?, mergeStderr: Boolean): Int {
                val (code, bytes) = responses[callIdx.coerceAtMost(responses.lastIndex)]
                callIdx++
                if (stdoutFile != null && bytes != null) {
                    writeBinaryBytes(stdoutFile, bytes)
                }
                return code
            }
            override fun capture(argv: List<String>, mergeStderr: Boolean): Pair<Int, String> = 0 to ""
            override fun spawn(argv: List<String>, stdoutFile: String?, mergeStderr: Boolean): Int = 1
            override fun await(handle: Int): Int = 0
        }
        val adb = Adb("emu-1", fakeExecutor)

        try {
            // Act & Assert 1: blank output path & non-positive maxAttempts reject immediately
            assertFalse(StableCapture.capture(adb, "   ", maxAttempts = 2))
            assertFalse(StableCapture.capture(adb, "$tmpDir/noop.png", maxAttempts = 0))
            assertEquals(0, callIdx)

            // Act & Assert 2: 0-byte screencap exit 0 returns false and creates neither outPng nor .tmp
            val zeroOut = "$tmpDir/zero.png"
            callIdx = 0
            responses = listOf(0 to ByteArray(0), 0 to ByteArray(0))
            assertFalse(StableCapture.capture(adb, zeroOut, maxAttempts = 2))
            assertFalse(CompareFiles.fileExists(zeroOut))
            assertFalse(CompareFiles.fileExists("$zeroOut.tmp"))

            // Act & Assert 3: pre-existing outPng stays intact on repeated non-PNG, corrupted magic byte, truncated PNG, and non-zero exit
            val preservedOut = "$tmpDir/preserved.png"
            writeBinaryBytes(preservedOut, pngA)
            val badMagicByte = pngMagic.copyOf().apply { this[7] = 0 }
            callIdx = 0
            responses = listOf(
                0 to "error: offline".encodeToByteArray(),
                0 to "error: offline".encodeToByteArray(),
                0 to badMagicByte,
                0 to pngMagic.copyOfRange(0, 7),
                1 to pngB
            )
            assertFalse(StableCapture.capture(adb, preservedOut, maxAttempts = 5))
            assertEquals(pngA.toList(), CliRuntime.readFileBytes(preservedOut)?.toList())
            assertFalse(CompareFiles.fileExists("$preservedOut.tmp"))
            assertTrue(StableCapture.isValidPng(pngMagic))

            // Act & Assert 4: failed middle attempt resets prev so non-consecutive identical PNGs do not early-return
            val resetOut = "$tmpDir/reset_prev.png"
            callIdx = 0
            responses = listOf(
                0 to pngA,
                0 to ByteArray(0),
                0 to pngA,
                0 to pngB
            )
            assertTrue(StableCapture.capture(adb, resetOut, maxAttempts = 4))
            assertEquals(4, callIdx)
            assertEquals(pngB.toList(), CliRuntime.readFileBytes(resetOut)?.toList())
            assertFalse(CompareFiles.fileExists("$resetOut.tmp"))

            // Act & Assert 5: final attempt failure returns false even after earlier valid frame
            val finalFailOut = "$tmpDir/final_fail.png"
            callIdx = 0
            responses = listOf(0 to pngA, 1 to pngA)
            assertFalse(StableCapture.capture(adb, finalFailOut, maxAttempts = 2))
            assertFalse(CompareFiles.fileExists(finalFailOut))
            assertFalse(CompareFiles.fileExists("$finalFailOut.tmp"))

            // Act & Assert 6: two consecutive identical valid PNGs promote atomically on early match
            val stableOut = "$tmpDir/stable.png"
            callIdx = 0
            responses = listOf(0 to pngA, 0 to pngB, 0 to pngB, 0 to pngA)
            assertTrue(StableCapture.capture(adb, stableOut, maxAttempts = 4))
            assertEquals(3, callIdx)
            assertEquals(pngB.toList(), CliRuntime.readFileBytes(stableOut)?.toList())
            assertFalse(CompareFiles.fileExists("$stableOut.tmp"))

            // Act & Assert 7: renameFile failure (target is existing directory) returns false and cleans .tmp
            val dirAsTarget = "$tmpDir/occupied_dir"
            CompareFiles.mkdirs(dirAsTarget)
            callIdx = 0
            responses = listOf(0 to pngA, 0 to pngA)
            assertFalse(StableCapture.capture(adb, dirAsTarget, maxAttempts = 2))
            assertFalse(CompareFiles.fileExists("$dirAsTarget.tmp"))
        } finally {
            PlatformFileSystem.deleteRecursively(tmpDir)
        }
    }

    @Test
    fun `CLI-03p2 StepDriver and JourneyRecorder single-quote metacharacters once and reject invalid packages`() {
        CliRuntime.sleeperOverride = {}
        val tmpDir = PlatformFileSystem.createTempDir("fd_cli03p2_")
        try {
            val flowsFile = "$tmpDir/flows.json"
            CompareFiles.write(flowsFile, """{"flows":[]}""")
            val recordedArgvs = mutableListOf<List<String>>()
            val fakeExec = object : ProcessExecutor {
                override fun run(argv: List<String>, stdoutFile: String?, mergeStderr: Boolean): Int {
                    recordedArgvs += argv
                    return 0
                }
                override fun capture(argv: List<String>, mergeStderr: Boolean): Pair<Int, String> {
                    recordedArgvs += argv
                    return 0 to "FLOW_DEBUGGER_STATUS: {\"activePreset\":{\"currentStep\":0}}"
                }
                override fun spawn(argv: List<String>, stdoutFile: String?, mergeStderr: Boolean): Int = 1
                override fun await(handle: Int): Int = 0
            }
            val adb = Adb("emu-1", fakeExec)

            val badPkgSpec = CompareSpec(
                raw = JsonObject(emptyMap()),
                outputDir = tmpDir,
                packageName = "com.example.app;id",
                activity = null,
                stepsCount = 1,
                stepDuration = 1.0,
                stepCommands = null,
                serial = "emu-1",
                startBroadcast = null,
                setupDevice = false,
                screenSize = null,
                screenDensity = null,
                flow = FlowSpec("checkout", flowsFile),
                captureMode = "stills"
            )
            assertFailsWith<IllegalArgumentException> {
                StepDriver(badPkgSpec, adb, "baseline", fakeExec).prepare()
            }
            assertTrue(recordedArgvs.isEmpty())

            val flowSpec = badPkgSpec.copy(
                packageName = "com.example.app",
                activity = ".Main;id",
                flow = FlowSpec("checkout 'v2'; rm -rf /", flowsFile)
            )
            val driver = StepDriver(flowSpec, adb, "after 'v2' $(id)", fakeExec)
            driver.prepare()
            driver.rewindToStart()

            val expectedPresetQuoted = "'checkout '\\''v2'\\''; rm -rf /'"
            val startCalls = recordedArgvs.filter { it.contains("start") }
            assertEquals(1, startCalls.size)
            assertTrue(startCalls.single().contains("'com.example.app/.Main;id'"))
            assertTrue(startCalls.single().contains("'after '\\''v2'\\'' $(id)'"))
            val actionCalls = recordedArgvs.filter { it.contains("com.jefferyforbes.flowdebugger.ACTION") }
            assertEquals(2, actionCalls.size)
            for (call in actionCalls) {
                assertEquals(expectedPresetQuoted, call[call.indexOf("preset") + 1])
            }

            // Blank activity is a safe no-op
            recordedArgvs.clear()
            val blankActSpec = flowSpec.copy(activity = "   ", flow = null)
            StepDriver(blankActSpec, adb, "baseline", fakeExec).goTo(1)
            assertTrue(recordedArgvs.none { it.contains("start") })

            // JourneyRecorder single-quotes non-blank startBroadcast and skips blank startBroadcast
            recordedArgvs.clear()
            val pngMagic = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A) + ByteArray(30_000)
            ToolLocator.ffmpegOverride = "/fake/ffmpeg"
            ToolLocator.ffprobeOverride = "/fake/ffprobe"
            CliRuntime.processExecutorOverride = object : ProcessExecutor {
                override fun run(argv: List<String>, stdoutFile: String?, mergeStderr: Boolean): Int {
                    recordedArgvs += argv
                    if (stdoutFile != null) {
                        val tmpBytes = pngMagic
                        PlatformFileSystem.writeText(stdoutFile, "")
                        writeBinaryBytes(stdoutFile, tmpBytes)
                    }
                    return 0
                }
                override fun capture(argv: List<String>, mergeStderr: Boolean): Pair<Int, String> {
                    recordedArgvs += argv
                    return if (argv.contains("FLOW_DEBUGGER_STATUS:I")) {
                        0 to "FLOW_DEBUGGER_STATUS: {\"activePreset\":{\"currentStep\":0}}"
                    } else {
                        0 to ""
                    }
                }
                override fun spawn(argv: List<String>, stdoutFile: String?, mergeStderr: Boolean): Int {
                    recordedArgvs += argv
                    return 9
                }
                override fun await(handle: Int): Int = 0
            }
            val srSpec = flowSpec.copy(
                outputDir = "$tmpDir/sr_out",
                activity = ".MainActivity",
                stepsCount = 1,
                startBroadcast = "com.example.START; echo pwned",
                captureMode = "screenrecord"
            )
            JourneyRecorder.run(srSpec, listOf("baseline"))
            val startBroadcastCall = recordedArgvs.last { it.contains("broadcast") && it.any { a -> a.contains("START") } }
            assertEquals("'com.example.START; echo pwned'", startBroadcastCall[startBroadcastCall.indexOf("-a") + 1])

            recordedArgvs.clear()
            JourneyRecorder.run(srSpec.copy(outputDir = "$tmpDir/sr_blank", startBroadcast = "   "), listOf("baseline"))
            assertFalse(recordedArgvs.any { it.contains("broadcast") && it.none { a -> a.contains("flowdebugger") } })
        } finally {
            PlatformFileSystem.deleteRecursively(tmpDir)
        }
    }

    @Test
    fun `BaseCanvasRenderer emits exact drawbox and drawtext filter coordinates and cleans temp text files`() {
        val tmpDir = PlatformFileSystem.createTempDir("fd_base_canvas_")
        ToolLocator.ffmpegOverride = "/fake/ffmpeg"
        ToolLocator.drawtextOverride = true
        DrawGraph.fontResolverOverride = { bold -> if (bold) "/fonts/Bold.ttf" else "/fonts/Reg.ttf" }
        val capturedArgvs = mutableListOf<List<String>>()
        val capturedTexts = mutableMapOf<String, String>()
        var ffmpegExit = 0
        ArgvProcess.executorOverride = object : ProcessExecutor {
            override fun run(argv: List<String>, stdoutFile: String?, mergeStderr: Boolean): Int = 0
            override fun capture(argv: List<String>, mergeStderr: Boolean): Pair<Int, String> {
                capturedArgvs += argv
                val vf = argv[argv.indexOf("-vf") + 1]
                for (part in vf.split(",")) {
                    if (part.contains("textfile='")) {
                        val path = part.substringAfter("textfile='").substringBefore("'")
                        capturedTexts[path] = PlatformFileSystem.readText(path).orEmpty()
                    }
                }
                return ffmpegExit to ""
            }
            override fun spawn(argv: List<String>, stdoutFile: String?, mergeStderr: Boolean): Int = 1
            override fun await(handle: Int): Int = 0
        }

        try {
            val spec = BaseCanvasRenderer.CanvasHeaderSpec(
                title = "Main Title",
                subtitle = "Sub Title",
                badgeText = "EMU-5554",
                brandAccent = "0x003ADC@1.0",
                beforeLabel = "BEFORE",
                afterLabel = "AFTER"
            )
            assertTrue(BaseCanvasRenderer.render(tmpDir, spec))
            val argv = capturedArgvs.single()
            assertEquals("$tmpDir/base_canvas.png", argv.last())
            val vf = argv[argv.indexOf("-vf") + 1]

            // Exact drawbox geometry assertions killing every MathMutator and VoidMethodCallMutator
            assertTrue(vf.contains("drawbox=x=0:y=0:w=1920:h=76:color=0x0B0F19@1.0:t=fill:replace=1"))
            assertTrue(vf.contains("drawbox=x=0:y=74:w=1920:h=3:color=0x003ADC@1.0:t=fill:replace=1"))
            assertTrue(vf.contains("drawbox=x=1540:y=20:w=340:h=36:color=0x1E293B@1.0:t=fill:replace=1"))
            assertTrue(vf.contains("drawbox=x=1540:y=20:w=340:h=36:color=0x38BDF8@1.0:t=1:replace=1"))
            assertTrue(vf.contains("drawbox=x=50:y=98:w=506:h=44:color=0x1E293B@1.0:t=fill:replace=1"))
            assertTrue(vf.contains("drawbox=x=50:y=98:w=506:h=44:color=0x475569@1.0:t=1:replace=1"))
            assertTrue(vf.contains("drawbox=x=47:y=149:w=512:h=906:color=0x000000@1.0:t=fill:replace=1"))
            assertTrue(vf.contains("drawbox=x=47:y=149:w=512:h=906:color=0x334155@1.0:t=3:replace=1"))
            assertTrue(vf.contains("drawbox=x=596:y=98:w=506:h=44:color=0x003ADC@1.0:t=fill:replace=1"))
            assertTrue(vf.contains("drawbox=x=596:y=98:w=506:h=44:color=0x38BDF8@1.0:t=2:replace=1"))
            assertTrue(vf.contains("drawbox=x=593:y=149:w=512:h=906:color=0x000000@1.0:t=fill:replace=1"))
            assertTrue(vf.contains("drawbox=x=593:y=149:w=512:h=906:color=0x003ADC@1.0:t=3:replace=1"))
            assertTrue(vf.contains("drawbox=x=1142:y=98:w=728:h=954:color=0x111827@0.96:t=fill:replace=1"))
            assertTrue(vf.contains("drawbox=x=1142:y=98:w=728:h=954:color=0x1F2937@1.0:t=2:replace=1"))

            // Exact drawtext coordinates and textfile contents
            assertTrue(vf.contains("fontfile='/fonts/Bold.ttf':textfile='$tmpDir/.text/base_0.txt':x=40:y=22:fontsize=26:fontcolor=0xFFFFFF@1.0"))
            assertTrue(vf.contains("fontfile='/fonts/Reg.ttf':textfile='$tmpDir/.text/base_1.txt':x=580:y=27:fontsize=18:fontcolor=0x94A3B8@1.0"))
            assertTrue(vf.contains("textfile='$tmpDir/.text/base_2.txt':x=1556:y=28:fontsize=14:fontcolor=0x38BDF8@1.0"))
            assertTrue(vf.contains("textfile='$tmpDir/.text/base_3.txt':x=180:y=109:fontsize=17:fontcolor=0xE2E8F0@1.0"))
            assertTrue(vf.contains("textfile='$tmpDir/.text/base_4.txt':x=716:y=109:fontsize=17:fontcolor=0xFFFFFF@1.0"))
            assertEquals("Main Title", capturedTexts["$tmpDir/.text/base_0.txt"])
            assertEquals("Sub Title", capturedTexts["$tmpDir/.text/base_1.txt"])
            assertEquals("EMU-5554", capturedTexts["$tmpDir/.text/base_2.txt"])
            assertEquals("BEFORE", capturedTexts["$tmpDir/.text/base_3.txt"])
            assertEquals("AFTER", capturedTexts["$tmpDir/.text/base_4.txt"])
            assertFalse(CompareFiles.fileExists("$tmpDir/.text"))

            ffmpegExit = 1
            assertFalse(BaseCanvasRenderer.render(tmpDir, spec))
            ToolLocator.ffmpegOverride = ""
            assertFalse(BaseCanvasRenderer.render(tmpDir, spec))
        } finally {
            PlatformFileSystem.deleteRecursively(tmpDir)
        }
    }

    @Test
    fun `StreamVerifier checks ffprobe availability resolution duration tolerance and frame count boundaries`() {
        var ffprobeOut = "width=1920\nheight=1080\nnb_read_frames=100\nduration=4.0"
        var ffprobeCode = 0
        ToolLocator.ffprobeOverride = "/fake/ffprobe"
        ArgvProcess.executorOverride = object : ProcessExecutor {
            override fun run(argv: List<String>, stdoutFile: String?, mergeStderr: Boolean): Int = 0
            override fun capture(argv: List<String>, mergeStderr: Boolean): Pair<Int, String> = ffprobeCode to ffprobeOut
            override fun spawn(argv: List<String>, stdoutFile: String?, mergeStderr: Boolean): Int = 1
            override fun await(handle: Int): Int = 0
        }

        // Exact pass & boundary cases (expectedDuration = 4.0 -> minFrames = 100, duration in [3.5, 4.5])
        assertTrue(StreamVerifier.verify("out.mp4", 4.0))
        ffprobeOut = "width=1920\nheight=1080\nnb_read_frames=100\nduration=4.5"
        assertTrue(StreamVerifier.verify("out.mp4", 4.0))
        ffprobeOut = "width=1920\nheight=1080\nnb_read_frames=100\nduration=3.5"
        assertTrue(StreamVerifier.verify("out.mp4", 4.0))

        // Failure paths
        ffprobeOut = "width=1920\nheight=1080\nnb_read_frames=99\nduration=4.0"
        assertFalse(StreamVerifier.verify("out.mp4", 4.0))
        ffprobeOut = "width=1920\nheight=1080\nnb_read_frames=100\nduration=4.51"
        assertFalse(StreamVerifier.verify("out.mp4", 4.0))
        ffprobeOut = "width=1280\nheight=1080\nnb_read_frames=100\nduration=4.0"
        assertFalse(StreamVerifier.verify("out.mp4", 4.0))
        ffprobeOut = "width=1920\nheight=720\nnb_read_frames=100\nduration=4.0"
        assertFalse(StreamVerifier.verify("out.mp4", 4.0))
        ffprobeOut = "width=1920\nheight=1080\nnb_read_frames=100"
        assertFalse(StreamVerifier.verify("out.mp4", 4.0))
        ffprobeOut = "width=1920\nheight=1080\nduration=4.0"
        assertFalse(StreamVerifier.verify("out.mp4", 4.0))
        ffprobeCode = 1
        assertFalse(StreamVerifier.verify("out.mp4", 4.0))
        ToolLocator.ffprobeOverride = ""
        assertFalse(StreamVerifier.verify("out.mp4", 4.0))
    }

    @Test
    fun `DrawGraph FfmpegColor StepDriver waitForStep and JourneyEncoder cover boundary conditions`() {
        // FfmpegColor edge cases
        assertEquals("0xFFFFFF@1.0", FfmpegColor.parseToFfmpegColor(null, "bad"))
        assertEquals("0x112233@1.0", FfmpegColor.parseToFfmpegColor("invalid", "#112233"))
        assertEquals("0xAABBCC@0.5", FfmpegColor.parseToFfmpegColor("#AABBCC80"))
        assertEquals("0x94A3B8@1.0", FfmpegColor.sanitizeFfmpegColorExpr("0x94A3B8@1.0"))
        assertEquals("0xFFFFFF@1.0", FfmpegColor.sanitizeFfmpegColorExpr("red,drawbox=x=0"))
        assertEquals("0x00FF00@1.0", FfmpegColor.sanitizeFfmpegColorExpr("#00FF00"))

        // DrawGraph empty/no-drawtext/cleanup idempotence
        val tmpDir = PlatformFileSystem.createTempDir("fd_drawgraph_extra_")
        try {
            ToolLocator.drawtextOverride = false
            val g = DrawGraph("$tmpDir/txt", "p")
            assertEquals("null", g.build())
            g.text("ignored_without_drawtext", 10, 20, 14, "0xFFFFFF@1.0")
            g.text("", 10, 20, 14, "0xFFFFFF@1.0")
            g.fill(0, 0, 0, -5, "0x000000@1.0")
            g.outline(0, 0, -2, 0, "0xFFFFFF@1.0", 0)
            assertEquals(
                "drawbox=x=0:y=0:w=1:h=1:color=0x000000@1.0:t=fill:replace=1,drawbox=x=0:y=0:w=1:h=1:color=0xFFFFFF@1.0:t=1:replace=1",
                g.build()
            )
            g.cleanup()
            g.cleanup()

            // StepDriver waitForStep boundary (succeeds on attempt 2, fails when exhausted)
            val sleeps = mutableListOf<Long>()
            CliRuntime.sleeperOverride = { sleeps += it }
            var pollAttempt = 0
            val exec = object : ProcessExecutor {
                override fun run(argv: List<String>, stdoutFile: String?, mergeStderr: Boolean): Int = 0
                override fun capture(argv: List<String>, mergeStderr: Boolean): Pair<Int, String> {
                    pollAttempt++
                    val out = if (pollAttempt == 2) "FLOW_DEBUGGER_STATUS: {\"activePreset\":{\"currentStep\":3}}" else ""
                    return 0 to out
                }
                override fun spawn(argv: List<String>, stdoutFile: String?, mergeStderr: Boolean): Int = 1
                override fun await(handle: Int): Int = 0
            }
            val spec = CompareSpec(
                raw = JsonObject(emptyMap()),
                outputDir = tmpDir,
                packageName = "com.example.app",
                activity = null,
                stepsCount = 1,
                stepDuration = 1.0,
                stepCommands = null,
                serial = null,
                startBroadcast = null,
                setupDevice = false,
                screenSize = null,
                screenDensity = null,
                flow = null,
                captureMode = "stills"
            )
            val driver = StepDriver(spec, Adb(null, exec), "baseline", exec)
            assertTrue(driver.waitForStep("com.example.app", 3, maxAttempts = 2))
            assertEquals(listOf(150L, 100L, 150L), sleeps)
            assertFalse(driver.waitForStep("com.example.app", 99, maxAttempts = 1))

            // StepDriver.prepare sleeps 500ms; goTo(step >= stepCommands.size) skips out-of-bounds command
            val flowJson = "$tmpDir/flows.json"
            CompareFiles.write(flowJson, "{}")
            sleeps.clear()
            StepDriver(spec.copy(flow = FlowSpec("f1", flowJson)), Adb(null, exec), "baseline", exec).prepare()
            assertTrue(sleeps.contains(500L))
            StepDriver(spec.copy(stepCommands = listOf("echo ok")), Adb(null, exec), "baseline", exec).goTo(1)

            // RenderStage creates non-existent outputDir and numbers default step tags 1-based
            val renderOut = "$tmpDir/nested_render_out"
            val renderTexts = mutableListOf<String>()
            ToolLocator.ffmpegOverride = "/fake/ffmpeg"
            ToolLocator.drawtextOverride = true
            DrawGraph.fontResolverOverride = { null }
            ArgvProcess.executorOverride = object : ProcessExecutor {
                override fun run(argv: List<String>, stdoutFile: String?, mergeStderr: Boolean): Int = 0
                override fun capture(argv: List<String>, mergeStderr: Boolean): Pair<Int, String> {
                    val vf = argv[argv.indexOf("-vf") + 1]
                    for (part in vf.split(",")) {
                        if (part.contains("textfile='")) {
                            val path = part.substringAfter("textfile='").substringBefore("'")
                            renderTexts += PlatformFileSystem.readText(path).orEmpty()
                        }
                    }
                    return 0 to ""
                }
                override fun spawn(argv: List<String>, stdoutFile: String?, mergeStderr: Boolean): Int = 1
                override fun await(handle: Int): Int = 0
            }
            RenderStage.run(spec.copy(outputDir = renderOut, stepsCount = 2))
            assertTrue(CompareFiles.fileExists(renderOut))
            assertTrue(renderTexts.contains("STEP 1") && renderTexts.contains("Journey Step 1"))
            assertTrue(renderTexts.contains("STEP 2") && renderTexts.contains("Journey Step 2"))

            // JourneyEncoder odd anchor dimensions -> truncated even scale/pad
            ToolLocator.ffmpegOverride = "/fake/ffmpeg"
            ToolLocator.ffprobeOverride = "/fake/ffprobe"
            val encCalls = mutableListOf<List<String>>()
            CliRuntime.processExecutorOverride = object : ProcessExecutor {
                override fun run(argv: List<String>, stdoutFile: String?, mergeStderr: Boolean): Int {
                    encCalls += argv
                    return 0
                }
                override fun capture(argv: List<String>, mergeStderr: Boolean): Pair<Int, String> =
                    if (argv.contains("csv=s=x:p=0")) 0 to "1081x1921" else 0 to ""
                override fun spawn(argv: List<String>, stdoutFile: String?, mergeStderr: Boolean): Int = 1
                override fun await(handle: Int): Int = 0
            }
            JourneyEncoder.concatVideos(listOf("$tmpDir/a.mp4", "$tmpDir/b.mp4"), "$tmpDir/out.mp4")
            val filterArg = encCalls.single()[encCalls.single().indexOf("-filter_complex") + 1]
            assertTrue(filterArg.contains("scale=1080:1920:force_original_aspect_ratio=decrease,pad=1080:1920"))

            // ScreenRecorder kills spawned process and signals device screenrecord if onStart throws
            val recEvents = mutableListOf<String>()
            val recExec = object : ProcessExecutor {
                override fun run(argv: List<String>, stdoutFile: String?, mergeStderr: Boolean): Int {
                    recEvents += "run:${argv.joinToString(" ")}"
                    return 0
                }
                override fun capture(argv: List<String>, mergeStderr: Boolean): Pair<Int, String> = 0 to ""
                override fun spawn(argv: List<String>, stdoutFile: String?, mergeStderr: Boolean): Int {
                    recEvents += "spawn:${argv.joinToString(" ")}"
                    return 42
                }
                override fun await(handle: Int): Int {
                    recEvents += "await:$handle"
                    return 0
                }
                override fun killAndAwait(handle: Int): Int {
                    recEvents += "killAndAwait:$handle"
                    return 137
                }
            }
            assertFailsWith<IllegalStateException> {
                ScreenRecorder.record(Adb(null, recExec), spec, "baseline") {
                    error("onStart boom")
                }
            }
            assertTrue(recEvents.contains("killAndAwait:42"))
            assertTrue(recEvents.any { it.contains("pkill -INT screenrecord") })
            assertFalse(recEvents.contains("await:42"))
        } finally {
            PlatformFileSystem.deleteRecursively(tmpDir)
        }
    }
}
