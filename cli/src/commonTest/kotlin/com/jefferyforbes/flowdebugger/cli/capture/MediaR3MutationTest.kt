package com.jefferyforbes.flowdebugger.cli.capture

import com.jefferyforbes.flowdebugger.cli.CliRuntime
import com.jefferyforbes.flowdebugger.cli.SafeJson
import com.jefferyforbes.flowdebugger.cli.ffmpeg.FfmpegColor
import com.jefferyforbes.flowdebugger.cli.ffmpeg.TextWrap
import com.jefferyforbes.flowdebugger.cli.fixtures.FakeProcessExecutor
import com.jefferyforbes.flowdebugger.cli.platform.ToolLocator
import com.orion.nativeio.fs.PlatformFileSystem
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class MediaR3MutationTest {

    @AfterTest
    fun tearDown() {
        ToolLocator.ffmpegOverride = null
        ToolLocator.drawtextOverride = null
        CliRuntime.processExecutorOverride = null
    }

    @Test
    fun `FfmpegColor and TextWrap cover boundaries alpha clamping invalid fallbacks and exact wrap widths`() {
        assertEquals("0xABCDEF@0.5", FfmpegColor.parseToFfmpegColor("#ABCDEF80"))
        assertEquals("0x0000FF@1.0", FfmpegColor.parseToFfmpegColor("BLUE"))
        assertEquals("0x123456@1.0", FfmpegColor.parseToFfmpegColor("bad", "#123456"))
        assertEquals("0xFFFFFF@1.0", FfmpegColor.parseToFfmpegColor("bad", "bad"))
        assertEquals("0xFFFFFF@1.0", FfmpegColor.parseToFfmpegColor("#12345")) // length 5 invalid
        assertEquals("0xFFFFFF@1.0", FfmpegColor.parseToFfmpegColor("#12345G")) // non-hex invalid
        assertEquals("0x112233@1.0", FfmpegColor.withAlpha("#112233", 2.0))
        assertEquals("0x112233@0.0", FfmpegColor.withAlpha("#112233", -1.0))

        assertEquals("red@0.5", FfmpegColor.sanitizeFfmpegColorExpr("red@0.5"))
        assertEquals("0x000000@1.0", FfmpegColor.sanitizeFfmpegColorExpr("notcolor@0.5", "0x000000@1.0"))
        assertEquals("0xFFFFFF@1.0", FfmpegColor.sanitizeFfmpegColorExpr("@0.5", "bad_default"))
        assertEquals("0x008000@1.0", FfmpegColor.sanitizeFfmpegColorExpr("green"))

        assertEquals(listOf("abc", "def"), TextWrap.wrap("abc def", width = 3, maxLines = 3))
        assertEquals(listOf("ab cd", "ef"), TextWrap.wrap("ab cd ef", width = 5, maxLines = 3))
        assertEquals(listOf("one two"), TextWrap.wrap("one  two  three", width = 8, maxLines = 1))
        assertTrue(TextWrap.wrap("   ", width = 5, maxLines = 3).isEmpty())
    }

    @Test
    fun `CaptureAnnotationResolver CaptureCommandOptions and CaptureAnnotationRenderer cover resolver fallbacks and error returns`() {
        val audit = SafeJson.parseObjectOrNull(
            """
            {
              "density": 2.0,
              "views": [
                {"id": "com.app:id/ExactBtn", "class": "Button", "bounds_dp": {"left": 10, "top": 20, "right": 60, "bottom": 45}},
                {"id": "", "class": "EmptyIdWidget", "bounds_dp": {"left": 5, "top": 5, "right": 25, "bottom": 25}}
              ]
            }
            """.trimIndent()
        )!!
        val resolved = CaptureAnnotationResolver.resolveHighlights(
            listOf(
                CaptureHighlight(target = "   ", box = listOf(1, 2, 3)), // invalid 3-element box + blank target -> dropped
                CaptureHighlight(target = "exactbtn", box = null, label = ""), // case-insensitive id match
                CaptureHighlight(target = "EmptyIdWidget", box = null, label = "") // substring class match -> uses targetQuery label
            ),
            audit
        )
        assertEquals(2, resolved.size)
        assertEquals("com.app:id/ExactBtn", resolved[0].label)
        assertEquals(listOf(20, 40, 120, 90), resolved[0].box)
        assertEquals("EmptyIdWidget", resolved[1].label)

        val (defaultOpts, err1) = CaptureCommandOptions.fromCliArgs(emptyList())
        assertNotNull(defaultOpts)
        assertEquals(null, err1)
        assertFalse(defaultOpts.keepPullTab)

        val (pullOpts, err2) = CaptureCommandOptions.fromCliArgs(listOf("--keep-pull-tab", "-P", "ios"))
        assertNotNull(pullOpts)
        assertEquals(null, err2)
        assertTrue(pullOpts.keepPullTab)
        assertEquals(44, pullOpts.minTouchTargetDp)

        val tmpDir = PlatformFileSystem.createTempDir("media_r3_")
        try {
            val img = "$tmpDir/shot.png"
            PlatformFileSystem.writeText(img, "png")
            ToolLocator.ffmpegOverride = "/usr/bin/ffmpeg"
            ToolLocator.drawtextOverride = true
            CliRuntime.processExecutorOverride = FakeProcessExecutor(
                onRun = { _, _, _ -> 1 },
                onCapture = { _, _ -> 1 to "ffmpeg error" }
            )
            val ok = CaptureAnnotationRenderer.renderOntoImage(
                img,
                CaptureAnnotationSpec(banner = CaptureBanner(title = "Check"))
            )
            assertFalse(ok)
        } finally {
            PlatformFileSystem.deleteRecursively(tmpDir)
        }
    }
}
