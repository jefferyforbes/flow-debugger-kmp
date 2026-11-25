package com.jefferyforbes.flowdebugger.cli.capture

import com.jefferyforbes.flowdebugger.cli.ProcessExecutor
import com.jefferyforbes.flowdebugger.cli.compare.evidence.ArgvProcess
import com.jefferyforbes.flowdebugger.cli.compare.evidence.ToolLocator
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CaptureAnnotationTest {

    companion object {
        private const val EXPECTED_BADGE_TEXT = "PASS 48DP"
    }

    @AfterTest
    fun tearDown() {
        ToolLocator.drawtextOverride = null
        ArgvProcess.executorOverride = null
    }

    @Test
    fun testParseInlineBannerVariants() {
        val single = CaptureAnnotationParser.parseInlineBanner("Checkout Screen")
        assertNotNull(single)
        assertEquals("Checkout Screen", single.title)
        assertNull(single.subtitle)
        assertNull(single.tag)

        val twoPart = CaptureAnnotationParser.parseInlineBanner("Checkout Screen|Payment Verification")
        assertNotNull(twoPart)
        assertEquals("Checkout Screen", twoPart.title)
        assertEquals("Payment Verification", twoPart.subtitle)

        val fourPart = CaptureAnnotationParser.parseInlineBanner("STEP 2|Checkout Screen|Payment Verification|VERIFIED")
        assertNotNull(fourPart)
        assertEquals("STEP 2", fourPart.tag)
        assertEquals("Checkout Screen", fourPart.title)
        assertEquals("Payment Verification", fourPart.subtitle)
        assertEquals("VERIFIED", fourPart.badge)
    }

    @Test
    fun testParseInlineHighlightCoordinatesAndElementId() {
        val coordHl = CaptureAnnotationParser.parseInlineHighlight("100,200,450,320:Primary CTA:#00A859:bottom")
        assertNotNull(coordHl)
        assertEquals(listOf(100, 200, 450, 320), coordHl.box)
        assertNull(coordHl.target)
        assertEquals("Primary CTA", coordHl.label)
        assertEquals("#00A859", coordHl.color)
        assertEquals("bottom", coordHl.chipPos)

        val idHl = CaptureAnnotationParser.parseInlineHighlight("btn_submit:Submit Order:#EE1C2E")
        assertNotNull(idHl)
        assertNull(idHl.box)
        assertEquals("btn_submit", idHl.target)
        assertEquals("Submit Order", idHl.label)
        assertEquals("#EE1C2E", idHl.color)
        assertEquals("top", idHl.chipPos)
    }

    @Test
    fun testParseInlineCalloutVariants() {
        val twoPart = CaptureAnnotationParser.parseInlineCallout("Touch Target Fixed|Expanded button height to 48dp")
        assertNotNull(twoPart)
        assertEquals("Touch Target Fixed", twoPart.title)
        assertEquals("NOTE", twoPart.badge)
        assertEquals("Expanded button height to 48dp", twoPart.desc)

        val fourPart = CaptureAnnotationParser.parseInlineCallout("Touch Target Fixed|A11Y|#00A859|Expanded button height to 48dp")
        assertNotNull(fourPart)
        assertEquals("Touch Target Fixed", fourPart.title)
        assertEquals("A11Y", fourPart.badge)
        assertEquals("#00A859", fourPart.badgeColor)
        assertEquals("Expanded button height to 48dp", fourPart.desc)
    }

    @Test
    fun testParseJsonAnnotationSpecSupportsCompareAndBannerSchema() {
        val raw = """
            {
              "step_tag": "STEP 1",
              "screen_name": "Basket Summary",
              "screen_sub": "Masterbrand Token Refresh",
              "badge_text": "$EXPECTED_BADGE_TEXT",
              "highlights": [
                {"box": [40, 120, 500, 220], "label": "Header Bar", "color": "#38BDF8", "chip_pos": "bottom"},
                {"target": "btn_checkout", "label": "Checkout Button", "color": "#00A859"}
              ],
              "callouts": [
                {"title": "Primary CTA", "badge": "TOKENS", "badge_color": "#003ADC", "desc": "Updated corner radius and touch target."}
              ]
            }
        """.trimIndent()

        val spec = CaptureAnnotationParser.parseJsonSpec(raw)
        assertNotNull(spec)
        assertTrue(spec.hasAnnotations())
        assertEquals("STEP 1", spec.banner?.tag)
        assertEquals("Basket Summary", spec.banner?.title)
        assertEquals("Masterbrand Token Refresh", spec.banner?.subtitle)
        assertEquals(EXPECTED_BADGE_TEXT, spec.banner?.badge)
        assertEquals(2, spec.highlights.size)
        assertEquals(listOf(40, 120, 500, 220), spec.highlights[0].box)
        assertEquals("btn_checkout", spec.highlights[1].target)
        assertEquals(1, spec.callouts.size)
        assertEquals("Primary CTA", spec.callouts[0].title)
    }

    @Test
    fun testResolveHighlightsFromAuditJsonScalesDpToPixels() {
        val auditRaw = """
            {
              "activity": "BasketActivity",
              "density": 2.5,
              "views": [
                {
                  "id": "btn_checkout",
                  "class": "MaterialButton",
                  "bounds_dp": {"left": 16, "top": 600, "right": 344, "bottom": 648, "width": 328, "height": 48}
                }
              ]
            }
        """.trimIndent()
        val auditObj = Json.parseToJsonElement(auditRaw).jsonObject

        val unresolved = listOf(
            CaptureHighlight(target = "@id/btn_checkout", label = "Checkout 48dp", color = "#00A859"),
            CaptureHighlight(box = listOf(10, 20, 100, 80), label = "Explicit Box")
        )
        val resolved = CaptureAnnotationResolver.resolveHighlights(unresolved, auditObj)
        assertEquals(2, resolved.size)
        assertEquals(listOf(40, 1500, 860, 1620), resolved[0].box)
        assertEquals("Checkout 48dp", resolved[0].label)
        assertEquals(listOf(10, 20, 100, 80), resolved[1].box)
    }

    @Test
    fun testCaptureCommandOptionsParsing() {
        val args = listOf(
            "-o", "custom_out.png",
            "--no-bounds",
            "--no-touch",
            "--banner", "STEP 1|Login|Subtitle|READY",
            "--highlight", "btn_login:Sign In:#003ADC",
            "--callout", "Auth Flow|SECURITY|#0F766E|Verified token exchange"
        )
        val (opts, err) = CaptureCommandOptions.fromCliArgs(args)
        assertNull(err)
        assertNotNull(opts)
        assertEquals("custom_out.png", opts.outputPath)
        assertFalse(opts.enableBoundsOverlay)
        assertFalse(opts.enableTouchOverlay)
        assertEquals(48, opts.minTouchTargetDp)
        assertTrue(opts.annotationSpec.hasAnnotations())
        assertEquals("Login", opts.annotationSpec.banner?.title)
        assertEquals(1, opts.annotationSpec.highlights.size)
        assertEquals(1, opts.annotationSpec.callouts.size)

        val (iosOpts, iosErr) = CaptureCommandOptions.fromCliArgs(listOf("-P", "ios"))
        assertNull(iosErr)
        assertEquals(44, iosOpts?.minTouchTargetDp)

        val (customTargetOpts, customTargetErr) = CaptureCommandOptions.fromCliArgs(listOf("--min-touch-target", "40"))
        assertNull(customTargetErr)
        assertEquals(40, customTargetOpts?.minTouchTargetDp)

        val (_, invalidPlatformErr) = CaptureCommandOptions.fromCliArgs(listOf("-P", "watchos"))
        assertNotNull(invalidPlatformErr)
    }

    @Test
    fun testBuildDrawGraphProducesDrawboxAndDrawtextFilters() {
        ToolLocator.drawtextOverride = true
        val spec = CaptureAnnotationSpec(
            banner = CaptureBanner(title = "Home Screen", subtitle = "Sub", tag = "STEP 1", badge = "OK"),
            highlights = listOf(CaptureHighlight(box = listOf(50, 200, 400, 300), label = "CTA", color = "#00A859")),
            callouts = listOf(CaptureCallout(title = "Card Title", badge = "POLISH", desc = "Card description text"))
        )
        val graph = CaptureAnnotationRenderer.buildGraph(
            spec,
            CaptureAnnotationRenderer.GraphBuildContext(1080, 1920, "/tmp/fd_test_text", "unit")
        )
        val built = graph.build()
        assertTrue(built.contains("drawbox="))
        assertTrue(built.contains("drawtext="))
    }

    @Test
    fun `parseJsonSpec returns null on non-object or malformed JSON and tolerates JsonNull and wrong-type fields`() {
        // Arrange
        val rejectedRoots = listOf("", "   ", "null", "[]", "123", "\"str\"", "{bad")

        // Act & Assert
        for (raw in rejectedRoots) {
            assertNull(CaptureAnnotationParser.parseJsonSpec(raw))
        }

        val messy = """
            {
              "banner": null,
              "title": "Checkout",
              "subtitle": {},
              "step_tag": 42,
              "highlights": [
                null,
                "bad",
                {"box": [10, null, 20, 30, 40]},
                {"box": [10, "NaN", 20, 30]},
                {"box": [10.0, 20.0, 30.0, 40.0], "label": 123, "color": [], "chip_pos": null}
              ],
              "callouts": [
                null,
                42,
                {"title": null},
                {"title": "Valid Callout", "badge": null, "badge_color": 123, "desc": {}}
              ]
            }
        """.trimIndent()

        val spec = CaptureAnnotationParser.parseJsonSpec(messy)
        assertNotNull(spec)
        assertEquals("Checkout", spec.banner?.title)
        assertNull(spec.banner?.subtitle)
        assertNull(spec.banner?.tag)
        assertEquals(1, spec.highlights.size)
        assertEquals(listOf(10, 20, 30, 40), spec.highlights[0].box)
        assertEquals("", spec.highlights[0].label)
        assertEquals("#38BDF8", spec.highlights[0].color)
        assertEquals("top", spec.highlights[0].chipPos)
        assertEquals(1, spec.callouts.size)
        assertEquals("Valid Callout", spec.callouts[0].title)
        assertEquals("NOTE", spec.callouts[0].badge)
        assertEquals("#003ADC", spec.callouts[0].badgeColor)
        assertEquals("", spec.callouts[0].desc)
    }

    @Test
    fun `resolveHighlights handles non-finite or non-positive density and wrong-type view entries without crashing`() {
        // Arrange
        val auditRaw = """
            {
              "density": -2.0,
              "views": [
                null,
                "str",
                {"id": 123, "bounds_dp": {"left": 0, "top": 0, "right": 50, "bottom": 50}},
                {"id": "btn_null_bounds", "bounds_dp": null},
                {"id": "btn_bad_coord", "bounds_dp": {"left": "10", "top": 0, "right": 50, "bottom": 50}},
                {"id": "btn_valid", "class": {}, "bounds_dp": {"left": 10, "top": 20, "right": 50, "bottom": 60}}
              ]
            }
        """.trimIndent()
        val auditObj = Json.parseToJsonElement(auditRaw).jsonObject
        val badDensityObj = Json.parseToJsonElement("""{"density": {}, "views": null}""").jsonObject

        // Act
        val resolved = CaptureAnnotationResolver.resolveHighlights(
            listOf(
                CaptureHighlight(target = "btn_valid"),
                CaptureHighlight(target = "btn_bad_coord"),
                CaptureHighlight(target = "missing")
            ),
            auditObj
        )
        val noViews = CaptureAnnotationResolver.resolveHighlights(listOf(CaptureHighlight(target = "btn_valid")), badDensityObj)

        // Assert
        assertEquals(1, resolved.size)
        assertEquals(listOf(10, 20, 50, 60), resolved[0].box)
        assertEquals("btn_valid", resolved[0].label)
        assertTrue(noViews.isEmpty())
    }

    @Test
    fun `resolveHighlights exercises zero density case-insensitive substring and zero-area bounds rejection`() {
        // Arrange
        val auditObj = Json.parseToJsonElement(
            """
            {
              "density": 0.0,
              "views": [
                {"id": "com.app:id/btn_case", "class": "CustomWidget", "bounds_dp": {"left": 10, "top": 20, "right": 60, "bottom": 70}},
                {"id": "flat_w", "class": "View", "bounds_dp": {"left": 10, "top": 20, "right": 10, "bottom": 70}},
                {"id": "flat_h", "class": "View", "bounds_dp": {"left": 10, "top": 20, "right": 60, "bottom": 20}},
                {"id": "widget_sub", "class": "MaterialCard", "bounds_dp": {"left": 5, "top": 10, "right": 45, "bottom": 50}}
              ]
            }
            """.trimIndent()
        ).jsonObject

        // Act
        val resolved = CaptureAnnotationResolver.resolveHighlights(
            listOf(
                CaptureHighlight(target = "@+id/BTN_CASE"),
                CaptureHighlight(target = "MaterialCard"),
                CaptureHighlight(target = "flat_w"),
                CaptureHighlight(target = "flat_h")
            ),
            auditObj
        )

        // Assert
        assertEquals(2, resolved.size)
        assertEquals(listOf(10, 20, 60, 70), resolved[0].box)
        assertEquals("com.app:id/btn_case", resolved[0].label)
        assertEquals(listOf(5, 10, 45, 50), resolved[1].box)
        assertEquals("widget_sub", resolved[1].label)
    }

    @Test
    fun `renderOntoImage returns true without invoking ffmpeg when spec has no annotations`() {
        // Arrange
        var callCount = 0
        ArgvProcess.executorOverride = object : ProcessExecutor {
            override fun run(argv: List<String>, stdoutFile: String?, mergeStderr: Boolean): Int = 0
            override fun capture(argv: List<String>, mergeStderr: Boolean): Pair<Int, String> {
                callCount++
                return 0 to ""
            }
            override fun spawn(argv: List<String>, stdoutFile: String?, mergeStderr: Boolean): Int = 1
            override fun await(handle: Int): Int = 0
        }
        val boundaryCases = listOf(
            CaptureAnnotationSpec(),
            CaptureAnnotationSpec(highlights = emptyList(), callouts = emptyList())
        )

        // Act & Assert
        for (spec in boundaryCases) {
            assertTrue(CaptureAnnotationRenderer.renderOntoImage("/tmp/unused_capture.png", spec))
        }
        assertEquals(0, callCount)
    }
}
