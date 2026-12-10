package com.jefferyforbes.flowdebugger.cli.audit

import com.jefferyforbes.flowdebugger.cli.CliRuntime
import com.jefferyforbes.flowdebugger.cli.SafeJson
import com.jefferyforbes.flowdebugger.cli.codegen.AgentSessionRecorder
import com.jefferyforbes.flowdebugger.cli.codegen.JourneyTestExporter
import com.jefferyforbes.flowdebugger.cli.fixtures.FakeProcessExecutor
import com.jefferyforbes.flowdebugger.cli.parity.ParityCommand
import com.jefferyforbes.flowdebugger.cli.platform.ArgvProcess
import com.jefferyforbes.flowdebugger.cli.platform.CliArtifactPaths
import com.jefferyforbes.flowdebugger.cli.platform.ToolLocator
import com.jefferyforbes.flowdebugger.cli.transport.DevServerClient
import com.jefferyforbes.flowdebugger.cli.transport.LoopbackHttpReply
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AuditR3MutationTest {

    @AfterTest
    fun tearDown() {
        ToolLocator.ffmpegOverride = null
        ToolLocator.ffprobeOverride = null
        ToolLocator.drawtextOverride = null
        ArgvProcess.executorOverride = null
        CliRuntime.processExecutorOverride = null
        CliArtifactPaths.baseDirOverrideForTesting = null
        DevServerClient.requestOverride = null
        AgentSessionRecorder.clear()
    }

    @Test
    fun `AuditBaselineDiff indexes duplicate violations and defects with seq and distinguishes equal vs worsened deficit`() {
        val base = SafeJson.parseObjectOrNull(
            """
            {
              "target_threshold_dp": 48,
              "interactive_elements": [
                {"id": "dup_btn", "class": "Button", "width_dp": 40, "height_dp": 40, "passes_48dp": false},
                {"id": "dup_btn", "class": "Button", "width_dp": 38, "height_dp": 38, "passes_48dp": false}
              ],
              "defects": [
                {"type": "overlap", "element_id": "a", "related_element_id": "b", "node_path": "R > a", "severity": "warning"},
                {"type": "overlap", "element_id": "a", "related_element_id": "b", "node_path": "R > a", "severity": "info"}
              ]
            }
            """.trimIndent()
        )!!
        val curr = SafeJson.parseObjectOrNull(
            """
            {
              "target_threshold_dp": 48,
              "interactive_elements": [
                {"id": "dup_btn", "class": "Button", "width_dp": 40, "height_dp": 40, "passes_48dp": false, "deficit_dp": {"width_deficit": 8, "height_deficit": 8}},
                {"id": "dup_btn", "class": "Button", "width_dp": 30, "height_dp": 48, "passes_48dp": false, "deficit_dp": {"width_deficit": 18, "height_deficit": 0}}
              ],
              "defects": [
                {"type": "overlap", "element_id": "a", "related_element_id": "b", "node_path": "R > a", "severity": "warning"},
                {"type": "overlap", "element_id": "a", "related_element_id": "b", "node_path": "R > a", "severity": "error"}
              ]
            }
            """.trimIndent()
        )!!
        val diff = AuditBaselineDiff.compare(base, curr)
        // First dup_btn has equal deficit 8 -> unchanged; second dup_btn worsened 10 -> 18
        assertEquals(0, diff.newTouchViolations.size)
        assertEquals(1, diff.worsenedTouchViolations.size)
        assertEquals("dup_btn", SafeJson.strOrNull(diff.worsenedTouchViolations.single()["id"]))
        assertEquals(1, diff.unchangedTouchViolationCount)
        assertEquals(0, diff.fixedTouchViolationCount)
        assertEquals(0, diff.newDefects.size)
        assertEquals(1, diff.worsenedDefects.size)
        assertEquals(1, diff.unchangedDefectCount)
        assertEquals(0, diff.fixedDefectCount)
        assertTrue(diff.hasTouchRegressions)
        assertTrue(diff.hasDefectRegressions)
        assertTrue(diff.hasAnyRegressions)
        assertFalse(diff.toJsonObject().toString().isEmpty())
    }

    @Test
    fun `ToolLocator handles overrides and fallback missing tool lookup cleanly`() {
        ToolLocator.ffmpegOverride = "/custom/ffmpeg"
        assertEquals("/custom/ffmpeg", ToolLocator.ffmpeg())
        ToolLocator.ffmpegOverride = ""
        assertNull(ToolLocator.ffmpeg())

        ToolLocator.ffprobeOverride = "/custom/ffprobe"
        assertEquals("/custom/ffprobe", ToolLocator.ffprobe())
        ToolLocator.ffprobeOverride = ""
        assertNull(ToolLocator.ffprobe())

        ToolLocator.drawtextOverride = true
        assertTrue(ToolLocator.hasDrawtext())
        ToolLocator.drawtextOverride = false
        assertFalse(ToolLocator.hasDrawtext())

        assertNull(ToolLocator.find("definitely_missing_binary_r3_xyz"))
        assertEquals("./tools/flow_debugger".takeIf { CliRuntime.isExecutable("./tools/flow_debugger") }, ToolLocator.find("definitely_missing_binary_r3_xyz", "./tools/flow_debugger"))
        val shPath = ToolLocator.find("sh")
        assertNotNull(shPath)
        assertTrue(shPath.endsWith("/sh") && !shPath.contains("//"))
        assertTrue(CliRuntime.isExecutable(shPath))
        ToolLocator.ffmpegOverride = "/custom/ffmpeg"
        assertEquals("/custom/ffmpeg", ToolLocator.ffmpegOverride)
        ToolLocator.ffprobeOverride = "/custom/ffprobe"
        assertEquals("/custom/ffprobe", ToolLocator.ffprobeOverride)
        ToolLocator.drawtextOverride = true
        assertEquals(true, ToolLocator.drawtextOverride)
        ToolLocator.drawtextOverride = false
        assertEquals(false, ToolLocator.drawtextOverride)
    }

    @Test
    fun `AuditBaselineDiff handles missing sections defaults distinct keys and deficit fallbacks`() {
        val emptyRoot = SafeJson.parseObjectOrNull("{}")!!
        val emptyDiff = AuditBaselineDiff.compare(emptyRoot, emptyRoot)
        assertEquals(0, emptyDiff.newTouchViolations.size)
        assertEquals(0, emptyDiff.newDefects.size)
        assertFalse(emptyDiff.hasAnyRegressions)

        val base = SafeJson.parseObjectOrNull(
            """
            {
              "interactive_elements": [
                {"passes_48dp": false, "deficit_dp": {"width_deficit": 6}},
                {"passes_48dp": false, "deficit_dp": {"height_deficit": 4}},
                {"id": "missing_cls", "passes_48dp": false, "width_dp": 44, "height_dp": 48},
                {"class": "OnlyCls", "passes_48dp": false, "width_dp": 48, "height_dp": 44}
              ],
              "defects": [
                {"severity": "info"},
                {"type": "clip", "element_id": "x", "related_element_id": "r1", "node_path": "p1", "severity": "warning"},
                {"type": "clip", "element_id": "x", "related_element_id": "r2", "node_path": "p1", "severity": "warning"},
                {"type": "clip", "element_id": "x", "related_element_id": "r1", "node_path": "p2", "severity": "warning"}
              ]
            }
            """.trimIndent()
        )!!
        val curr = SafeJson.parseObjectOrNull(
            """
            {
              "interactive_elements": [
                {"passes_48dp": false, "deficit_dp": {"width_deficit": 6}},
                {"passes_48dp": false, "deficit_dp": {"height_deficit": 9}},
                {"id": "missing_cls", "passes_48dp": false, "width_dp": 44, "height_dp": 48},
                {"class": "OnlyCls", "passes_48dp": false, "width_dp": 48, "height_dp": 40}
              ],
              "defects": [
                {"severity": "info"},
                {"type": "clip", "element_id": "x", "related_element_id": "r1", "node_path": "p1", "severity": "warning"},
                {"type": "clip", "element_id": "x", "related_element_id": "r2", "node_path": "p1", "severity": "error"},
                {"type": "clip", "element_id": "x", "related_element_id": "r1", "node_path": "p2", "severity": "warning"},
                {"type": "clip", "element_id": "x", "related_element_id": "r1", "node_path": "p3", "severity": "warning"}
              ]
            }
            """.trimIndent()
        )!!
        val diff = AuditBaselineDiff.compare(base, curr)
        assertEquals(0, diff.newTouchViolations.size)
        assertEquals(2, diff.worsenedTouchViolations.size)
        assertEquals(2, diff.unchangedTouchViolationCount)
        assertEquals(0, diff.fixedTouchViolationCount)
        assertEquals(1, diff.newDefects.size)
        assertEquals(1, diff.worsenedDefects.size)
        assertEquals(3, diff.unchangedDefectCount)
        assertEquals(0, diff.fixedDefectCount)
    }

    @Test
    fun `AgentSessionRecorder enforces recording state clearExisting ref indexing and clear reset`() {
        assertFalse(AgentSessionRecorder.isRecording())
        AgentSessionRecorder.recordStepJson("""{"type":"tap","selector":{"test_tag":"ignored"}}""")
        AgentSessionRecorder.recordBatchJson("""[{"type":"tap","selector":{"test_tag":"ignored_batch"}}]""")
        assertEquals(0, AgentSessionRecorder.snapshot().size)

        AgentSessionRecorder.indexScreenRefs(
            """
            {
              "elements": [
                {"ref": "e_tag", "test_tag": "tag_only"},
                {"ref": "e_id", "id": "id_only"},
                {"ref": "e_text", "text": "Text Only"},
                {"ref": "e_desc", "content_desc": "Desc Only"},
                {"ref": "e_nested", "selector": {"test_tag": "nested_tag", "text": "Nested Text", "content_desc": "Nested Desc"}},
                {"ref": "e_empty"}
              ]
            }
            """.trimIndent()
        )
        AgentSessionRecorder.start(clearExisting = true)
        assertTrue(AgentSessionRecorder.isRecording())
        AgentSessionRecorder.recordBatchJson(
            """
            {
              "steps": [
                {"type": "tap", "ref": "e_tag"},
                {"type": "tap", "ref": "e_id"},
                {"type": "tap", "ref": "e_text"},
                {"type": "tap", "ref": "e_desc"},
                {"type": "tap", "ref": "e_nested"},
                {"type": "tap", "ref": "e_empty"},
                {"type": "tap", "target": "raw_target"}
              ]
            }
            """.trimIndent()
        )
        assertEquals(7, AgentSessionRecorder.snapshot().size)
        val snap = AgentSessionRecorder.snapshot()
        assertEquals("tag_only", snap[0].targetTag)
        assertEquals("id_only", snap[1].targetTag)
        assertNull(snap[2].targetTag)
        assertEquals("Text Only", snap[2].targetText)
        assertNull(snap[3].targetTag)
        assertEquals("Desc Only", snap[3].targetContentDesc)
        assertEquals("nested_tag", snap[4].targetTag)
        assertEquals("Nested Text", snap[4].targetText)
        assertEquals("Nested Desc", snap[4].targetContentDesc)
        assertNull(snap[5].targetTag)
        assertNull(snap[5].targetText)
        assertNull(snap[5].targetContentDesc)
        assertEquals("raw_target", snap[6].targetTag)

        // start(clearExisting = false) preserves prior steps
        AgentSessionRecorder.start(clearExisting = false)
        assertEquals(7, AgentSessionRecorder.snapshot().size)

        // start(clearExisting = true) clears prior steps
        AgentSessionRecorder.start(clearExisting = true)
        assertEquals(0, AgentSessionRecorder.snapshot().size)

        // clear() wipes steps AND refIndex
        AgentSessionRecorder.recordStepJson("""{"type":"tap","ref":"e_tag"}""")
        assertEquals("tag_only", AgentSessionRecorder.snapshot().single().targetTag)
        AgentSessionRecorder.clear()
        assertFalse(AgentSessionRecorder.isRecording())
        assertEquals(0, AgentSessionRecorder.snapshot().size)
        AgentSessionRecorder.start()
        AgentSessionRecorder.recordStepJson("""{"type":"tap","ref":"e_tag"}""")
        assertNull(AgentSessionRecorder.snapshot().single().targetTag)
    }

    @Test
    fun `JourneyTestExporter preserves selector exclusivity omits empty fields and handles back target`() {
        val manifest = """
            {
              "version": 2,
              "flows": [{
                "id": "f1",
                "steps": [
                  {"type": "tap", "target": "fallback_tag"},
                  {"type": "tap", "target": "__back__"},
                  {"type": "tap", "target": "ignored_when_text", "selector": {"text": "Only Text"}},
                  {"type": "tap", "target": "ignored_when_desc", "selector": {"content_desc": "Only Desc"}},
                  {"type": "swipe", "selector": {"test_tag": "pager"}, "direction": "right"},
                  {"type": "input", "selector": {"test_tag": "field"}, "input_text": "hello"},
                  {"type": "assert", "selector": {"test_tag": "lbl"}, "expected_text": "done"}
                ]
              }]
            }
        """.trimIndent()
        val parsed = JourneyTestExporter.fromManifestJson(manifest)
        assertEquals(7, parsed.size)
        assertEquals("fallback_tag", parsed[0].targetTag)
        assertNull(parsed[1].targetTag)
        assertNull(parsed[2].targetTag)
        assertEquals("Only Text", parsed[2].targetText)
        assertNull(parsed[3].targetTag)
        assertEquals("Only Desc", parsed[3].targetContentDesc)

        val exported = JourneyTestExporter.exportFlowManifest(
            flowId = "m1",
            steps = listOf(
                JourneyTestExporter.RecordedStep(action = "back"),
                JourneyTestExporter.RecordedStep(action = "tap", targetTag = "t1"),
                JourneyTestExporter.RecordedStep(action = "tap", targetText = "Txt"),
                JourneyTestExporter.RecordedStep(action = "tap", targetContentDesc = "Desc"),
                JourneyTestExporter.RecordedStep(action = "input", targetTag = "in1", inputText = "abc"),
                JourneyTestExporter.RecordedStep(action = "swipe", targetTag = "sw1", direction = "down"),
                JourneyTestExporter.RecordedStep(action = "assert", targetTag = "as1", expectedText = "ok")
            )
        )
        val root = SafeJson.parseObjectOrNull(exported)!!
        val stepsArr = SafeJson.arrayOrNull(SafeJson.objOrNull(SafeJson.arrayOrNull(root["flows"])!![0])!!["steps"])!!
        val s0 = SafeJson.objOrNull(stepsArr[0])!!
        assertFalse(s0.containsKey("target"))
        assertFalse(s0.containsKey("selector"))
        assertFalse(s0.containsKey("input_text"))
        assertFalse(s0.containsKey("direction"))
        assertFalse(s0.containsKey("expected_text"))
        val s1 = SafeJson.objOrNull(stepsArr[1])!!
        assertEquals("t1", SafeJson.strOrNull(s1["target"]))
        assertEquals("t1", SafeJson.strOrNull(SafeJson.objOrNull(s1["selector"])!!["test_tag"]))
        assertFalse(SafeJson.objOrNull(s1["selector"])!!.containsKey("text"))
        assertFalse(SafeJson.objOrNull(s1["selector"])!!.containsKey("content_desc"))
        val s2 = SafeJson.objOrNull(stepsArr[2])!!
        assertFalse(s2.containsKey("target"))
        assertEquals("Txt", SafeJson.strOrNull(SafeJson.objOrNull(s2["selector"])!!["text"]))
        val s3 = SafeJson.objOrNull(stepsArr[3])!!
        assertEquals("Desc", SafeJson.strOrNull(SafeJson.objOrNull(s3["selector"])!!["content_desc"]))
        val s4 = SafeJson.objOrNull(stepsArr[4])!!
        assertEquals("abc", SafeJson.strOrNull(s4["input_text"]))
        val s5 = SafeJson.objOrNull(stepsArr[5])!!
        assertEquals("down", SafeJson.strOrNull(s5["direction"]))
        val s6 = SafeJson.objOrNull(stepsArr[6])!!
        assertEquals("ok", SafeJson.strOrNull(s6["expected_text"]))
    }

    @Test
    fun `VisualDiffEngine enforces pixel boundaries signed bytes clustering order and ffmpeg error paths`() {
        // Empty / undersized / zero-dimension guards
        assertEquals(0.0 to emptyList(), VisualDiffEngine.extractChangedRegions(ByteArray(0), 0, 0))
        assertEquals(0.0 to emptyList(), VisualDiffEngine.extractChangedRegions(ByteArray(63), 8, 8))

        // Exact boundary: 11 is below PIXEL_DIFF_THRESHOLD (12), 12 is active, -1 (unsigned 255) is active
        val below = ByteArray(64) { 11.toByte() }
        val (belowRatio, belowRegions) = VisualDiffEngine.extractChangedRegions(below, 8, 8)
        assertEquals(0.0, belowRatio, 1e-9)
        assertTrue(belowRegions.isEmpty())

        val exact = ByteArray(64) { 12.toByte() }
        val (exactRatio, exactRegions) = VisualDiffEngine.extractChangedRegions(exact, 8, 8)
        assertEquals(1.0, exactRatio, 1e-9)
        assertEquals(1, exactRegions.size)
        assertEquals(12.0, exactRegions.single().meanDelta, 0.001)

        // Two separated 8x8 blocks on 24x8 grid: block 0 has unsigned 255 (-1), block 2 has 20
        val twoBlocks = ByteArray(24 * 8) { 0 }
        for (y in 0 until 8) {
            for (x in 0 until 8) twoBlocks[y * 24 + x] = (-1).toByte()
            for (x in 16 until 24) twoBlocks[y * 24 + x] = 20.toByte()
        }
        val (twoRatio, twoRegions) = VisualDiffEngine.extractChangedRegions(twoBlocks, 24, 8)
        assertEquals(128.0 / 192.0, twoRatio, 0.001)
        assertEquals(2, twoRegions.size)
        assertEquals(255.0, twoRegions[0].meanDelta, 0.001)
        assertEquals(20.0, twoRegions[1].meanDelta, 0.001)

        // compareImages error paths and mocked ffmpeg SSIM + diff regions
        val dir = CliRuntime.createTempDir("/tmp", "fd_vdiff_mut_")
        try {
            val imgA = "$dir/a.png"
            val imgB = "$dir/b.png"
            assertTrue(CliRuntime.writeFileBytes(imgA, byteArrayOf(1, 2, 3, 4)))
            assertTrue(CliRuntime.writeFileBytes(imgB, byteArrayOf(5, 6, 7, 8)))

            // Missing baseline
            val missingBase = VisualDiffEngine.compareImages("$dir/no_base.png", imgB)
            assertFalse(missingBase.passed)
            assertTrue(missingBase.error!!.contains("Baseline image not found"))
            assertEquals(1.0, missingBase.changedPixelRatio, 0.001)

            // Missing ffmpeg
            ToolLocator.ffmpegOverride = ""
            val noFfmpeg = VisualDiffEngine.compareImages(imgA, imgB)
            assertFalse(noFfmpeg.passed)
            assertTrue(noFfmpeg.error!!.contains("FFmpeg not found"))

            // Mocked ffmpeg returning exact threshold SSIM and writing gray diff file
            ToolLocator.ffmpegOverride = "/fake/ffmpeg"
            CliRuntime.processExecutorOverride = FakeProcessExecutor(
                onCapture = { _, _ -> 0 to "SSIM All:0.985000 (18.2)" },
                onRun = { argv, _, _ ->
                    val rawOut = argv.last()
                    val diffBytes = ByteArray(64 * 64) { if (it < 64 * 8) 40.toByte() else 0 }
                    CliRuntime.writeFileBytes(rawOut, diffBytes)
                    0
                }
            )
            val passAtBoundary = VisualDiffEngine.compareImages(imgA, imgB, threshold = 0.985)
            assertTrue(passAtBoundary.passed)
            assertEquals(0.985, passAtBoundary.ssim, 0.0001)
            assertEquals(0.125, passAtBoundary.changedPixelRatio, 0.001)
            assertEquals(1, passAtBoundary.changedRegions.size)
            assertNull(passAtBoundary.error)

            val failBelowThreshold = VisualDiffEngine.compareImages(imgA, imgB, threshold = 0.99)
            assertFalse(failBelowThreshold.passed)
        } finally {
            CliRuntime.removeDir(dir)
        }
    }

    @Test
    fun `ParityCommand lockstep validates HTTP status boundaries and error defect counts`() {
        val repliesA = ArrayDeque(
            listOf(
                LoopbackHttpReply(200, """{"screen":{"elements":[{"test_tag":"ok"}],"defects":[{"severity":"ERROR"},{"severity":"warning"},"not-an-obj"]}}"""),
                LoopbackHttpReply(299, """{"screen":{"elements":[{"test_tag":"ok"}],"defects":[{"severity":"error"}]}}"""),
                LoopbackHttpReply(199, """{"screen":{"elements":[{"test_tag":"ok"}],"defects":[]}}"""),
                LoopbackHttpReply(300, """{"screen":{"elements":[{"test_tag":"ok"}],"defects":[]}}""")
            )
        )
        val repliesB = ArrayDeque(
            listOf(
                LoopbackHttpReply(200, """{"screen":{"elements":[{"test_tag":"ok"}],"defects":[{"severity":"error"}]}}"""),
                LoopbackHttpReply(299, """{"screen":{"elements":[{"test_tag":"ok"}],"defects":[]}}"""),
                LoopbackHttpReply(200, """{"screen":{"elements":[{"test_tag":"ok"}],"defects":[]}}"""),
                LoopbackHttpReply(200, """{"screen":{"elements":[{"test_tag":"ok"}],"defects":[]}}""")
            )
        )
        DevServerClient.requestOverride = { port, _, _, _, _ ->
            if (port == 42001) repliesA.removeFirst() else repliesB.removeFirst()
        }
        val epA = DevServerClient.EndpointConfig(42001, "a", "android")
        val epB = DevServerClient.EndpointConfig(42002, "b", "ios")
        val steps = List(4) { """{"type":"tap"}""" }
        val result = ParityCommand.compareJourneyLockstep(epA, epB, steps)
        assertFalse(result.inSync)
        assertEquals(1, result.firstDivergenceStep)
        assertTrue(result.stepReports[0].inSync)
        assertEquals(1, result.stepReports[0].errorDefectsA)
        assertEquals(1, result.stepReports[0].errorDefectsB)
        assertFalse(result.stepReports[1].inSync)
        assertEquals(1, result.stepReports[1].errorDefectsA)
        assertEquals(0, result.stepReports[1].errorDefectsB)
        assertTrue(result.stepReports[1].dispatchedA)
        assertFalse(result.stepReports[2].dispatchedA)
        assertFalse(result.stepReports[3].dispatchedA)
    }

    @Test
    fun `CliArtifactPaths ensureBaseDir creates configured directory on disk`() {
        val dir = CliRuntime.createTempDir("/tmp", "fd_art_mut_")
        try {
            val nested = "$dir/sub/artifacts"
            CliArtifactPaths.baseDirOverrideForTesting = nested
            assertFalse(CliRuntime.fileExists(nested))
            CliArtifactPaths.ensureBaseDir()
            assertTrue(CliRuntime.fileExists(nested))
            assertTrue(ArgvProcess.executorOverride == null)
        } finally {
            CliRuntime.removeDir(dir)
        }
    }
}
