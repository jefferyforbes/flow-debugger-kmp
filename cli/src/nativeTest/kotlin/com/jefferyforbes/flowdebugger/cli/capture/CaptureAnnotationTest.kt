package com.jefferyforbes.flowdebugger.cli.capture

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
}
