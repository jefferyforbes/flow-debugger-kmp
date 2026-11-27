package com.jefferyforbes.flowdebugger.cli.capture

import com.jefferyforbes.flowdebugger.cli.CliPlatformUtils
import com.jefferyforbes.flowdebugger.cli.CliRuntime
import com.jefferyforbes.flowdebugger.cli.HostOs
import com.jefferyforbes.flowdebugger.cli.ProcessExecutor
import com.jefferyforbes.flowdebugger.cli.compare.FakeProcessExecutor
import com.jefferyforbes.flowdebugger.cli.compare.evidence.ArgvProcess
import com.jefferyforbes.flowdebugger.cli.compare.evidence.AtlasResolver
import com.jefferyforbes.flowdebugger.cli.compare.evidence.CompareFiles
import com.jefferyforbes.flowdebugger.cli.compare.evidence.ToolLocator
import com.jefferyforbes.flowdebugger.cli.compare.render.DrawGraph
import com.orion.nativeio.fs.PlatformFileSystem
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
        ToolLocator.ffmpegOverride = null
        ToolLocator.ffprobeOverride = null
        ArgvProcess.executorOverride = null
        AtlasResolver.runnerOverride = null
        DrawGraph.fontResolverOverride = null
        CliRuntime.processExecutorOverride = null
        CliRuntime.sleeperOverride = null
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

    @Test
    fun `buildGraph skips drawing on non-positive dimensions and rejects invalid or off-screen highlights`() {
        // Arrange
        ToolLocator.drawtextOverride = true
        val tmpDir = PlatformFileSystem.createTempDir("cap_cli01_reject_")
        try {
            val degenerateSpecs = listOf(
                CaptureAnnotationRenderer.GraphBuildContext(0, 100, tmpDir, "z1"),
                CaptureAnnotationRenderer.GraphBuildContext(100, 0, tmpDir, "z2"),
                CaptureAnnotationRenderer.GraphBuildContext(-5, 100, tmpDir, "z3"),
                CaptureAnnotationRenderer.GraphBuildContext(100, -5, tmpDir, "z4")
            )
            val fullSpec = CaptureAnnotationSpec(
                banner = CaptureBanner(title = "Should Skip"),
                highlights = listOf(CaptureHighlight(box = listOf(10, 10, 50, 50), label = "Box")),
                callouts = listOf(CaptureCallout(title = "Card", desc = "Desc"))
            )

            // Act & Assert
            for (ctx in degenerateSpecs) {
                val g = CaptureAnnotationRenderer.buildGraph(fullSpec, ctx)
                assertEquals("null", g.build())
                g.cleanup()
            }

            val rejectedBoxes = listOf(
                null,
                listOf(10, 20, 30),
                listOf(50, 10, 40, 40),
                listOf(10, 50, 40, 30),
                listOf(50, 10, 50, 40),
                listOf(10, 50, 40, 50),
                listOf(-10, 10, 0, 40),
                listOf(1080, 10, 1100, 40),
                listOf(10, -10, 40, 0),
                listOf(10, 1920, 40, 1950)
            )
            val rejectedSpec = CaptureAnnotationSpec(
                highlights = rejectedBoxes.map { CaptureHighlight(box = it, label = "Skip") }
            )
            val rejectedGraph = CaptureAnnotationRenderer.buildGraph(
                rejectedSpec,
                CaptureAnnotationRenderer.GraphBuildContext(1080, 1920, tmpDir, "rej")
            )
            assertEquals("null", rejectedGraph.build())
            rejectedGraph.cleanup()
        } finally {
            CliRuntime.removeDir(tmpDir)
        }
    }

    @Test
    fun `buildGraph clamps partial off-screen highlights and tiny 1x1 chips safely`() {
        // Arrange
        ToolLocator.drawtextOverride = true
        val tmpDir = PlatformFileSystem.createTempDir("cap_cli01_clamp_")
        try {
            val partialSpec = CaptureAnnotationSpec(
                highlights = listOf(
                    CaptureHighlight(box = listOf(-50, -20, 100, 80), label = ""),
                    CaptureHighlight(box = listOf(1000, 1850, 1200, 2000), label = ""),
                    CaptureHighlight(box = listOf(1079, 1919, 1080, 1920), label = "")
                )
            )
            val tinySpec = CaptureAnnotationSpec(
                highlights = listOf(
                    CaptureHighlight(box = listOf(-5, -5, 5, 5), label = "A", chipPos = "top"),
                    CaptureHighlight(box = listOf(-5, -5, 5, 5), label = "B", chipPos = "bottom")
                )
            )

            // Act
            val partialGraph = CaptureAnnotationRenderer.buildGraph(
                partialSpec,
                CaptureAnnotationRenderer.GraphBuildContext(1080, 1920, tmpDir, "part")
            )
            val partialFilter = partialGraph.build()
            val tinyGraph = CaptureAnnotationRenderer.buildGraph(
                tinySpec,
                CaptureAnnotationRenderer.GraphBuildContext(1, 1, tmpDir, "tiny")
            )
            val tinyFilter = tinyGraph.build()

            // Assert
            assertTrue(partialFilter.contains("drawbox=x=0:y=0:w=100:h=80:color=0x38BDF8@0.14:t=fill:replace=1"))
            assertTrue(partialFilter.contains("drawbox=x=1000:y=1850:w=80:h=70:color=0x38BDF8@0.14:t=fill:replace=1"))
            assertTrue(partialFilter.contains("drawbox=x=1079:y=1919:w=1:h=1:color=0x38BDF8@0.14:t=fill:replace=1"))
            assertTrue(tinyFilter.contains("drawbox=x=0:y=0:w=1:h=1:color=0x38BDF8@0.14:t=fill:replace=1"))
            assertTrue(tinyFilter.contains("drawbox=x=8:y=8:w=1:h=34:color=0x0F172A@0.94:t=fill:replace=1"))

            partialGraph.cleanup()
            tinyGraph.cleanup()
        } finally {
            CliRuntime.removeDir(tmpDir)
        }
    }

    @Test
    fun `buildGraph emits exact banner highlight and callout coordinates and respects stack overflow bounds`() {
        // Arrange
        ToolLocator.drawtextOverride = true
        val tmpDir = PlatformFileSystem.createTempDir("cap_exact_coords_")
        try {
            val topSpec = CaptureAnnotationSpec(
                banner = CaptureBanner(
                    title = "Checkout",
                    subtitle = "Payment step",
                    tag = "STEP 1",
                    badge = "PASS",
                    position = "top",
                    accentColor = "#003ADC"
                ),
                highlights = listOf(
                    CaptureHighlight(box = listOf(20, 10, 120, 60), label = "Top", color = "#00A859", chipPos = "top"),
                    CaptureHighlight(box = listOf(20, 1890, 120, 1915), label = "Bot", color = "#EE1C2E", chipPos = "bottom")
                ),
                callouts = listOf(
                    CaptureCallout(
                        title = "First",
                        badge = "OK",
                        badgeColor = "#00A859",
                        desc = "This is a deliberately long callout description that wraps across multiple lines in the card."
                    )
                )
            )
            val bottomSpec = CaptureAnnotationSpec(
                banner = CaptureBanner(title = "BottomOnly", subtitle = "   ", tag = null, badge = null, position = "bottom"),
                callouts = listOf(
                    CaptureCallout(title = "Older", desc = "Skipped on short canvas"),
                    CaptureCallout(title = "Latest", desc = "Fits at bottom")
                )
            )

            // Act
            val topGraph = CaptureAnnotationRenderer.buildGraph(
                topSpec,
                CaptureAnnotationRenderer.GraphBuildContext(1080, 1920, tmpDir, "top")
            )
            val topFilter = topGraph.build()
            val bottomGraph = CaptureAnnotationRenderer.buildGraph(
                bottomSpec,
                CaptureAnnotationRenderer.GraphBuildContext(1080, 1920, tmpDir, "bot")
            )
            val bottomFilter = bottomGraph.build()
            val boundaryFitGraph = CaptureAnnotationRenderer.buildGraph(
                CaptureAnnotationSpec(callouts = listOf(CaptureCallout(title = "ExactFit", desc = "Ok"))),
                CaptureAnnotationRenderer.GraphBuildContext(1080, 188, tmpDir, "fit")
            )
            val boundarySkipGraph = CaptureAnnotationRenderer.buildGraph(
                CaptureAnnotationSpec(callouts = listOf(CaptureCallout(title = "TooShort", desc = "No"))),
                CaptureAnnotationRenderer.GraphBuildContext(1080, 187, tmpDir, "skip")
            )
            val shortBottomGraph = CaptureAnnotationRenderer.buildGraph(
                CaptureAnnotationSpec(banner = CaptureBanner(title = "Short", position = "bottom")),
                CaptureAnnotationRenderer.GraphBuildContext(400, 50, tmpDir, "short")
            )

            // Assert
            assertTrue(topFilter.contains("drawbox=x=0:y=0:w=1080:h=108:color=0x0B0F19@0.92:t=fill:replace=1"))
            assertTrue(topFilter.contains("drawbox=x=0:y=104:w=1080:h=4:color=0x003ADC@1.0:t=fill:replace=1"))
            assertTrue(topFilter.contains("drawbox=x=28:y=20:w=84:h=32:color=0x1E293B@1.0:t=fill:replace=1"))
            assertTrue(topFilter.contains("drawbox=x=28:y=20:w=84:h=32:color=0x38BDF8@1.0:t=2:replace=1"))
            assertTrue(topFilter.contains("x=40:y=28:fontsize=15:fontcolor=0x38BDF8@1.0"))
            assertTrue(topFilter.contains("x=130:y=18:fontsize=26:fontcolor=0xFFFFFF@1.0"))
            assertTrue(topFilter.contains("x=130:y=56:fontsize=17:fontcolor=0x94A3B8@1.0"))
            assertTrue(topFilter.contains("drawbox=x=952:y=20:w=100:h=36:color=0x003ADC@1.0:t=fill:replace=1"))
            assertTrue(topFilter.contains("drawbox=x=952:y=20:w=100:h=36:color=0x38BDF8@1.0:t=1:replace=1"))
            assertTrue(topFilter.contains("x=966:y=29:fontsize=15:fontcolor=0xFFFFFF@1.0"))
            assertTrue(topFilter.contains("drawbox=x=18:y=8:w=104:h=54:color=0x00A859@1.0:t=4:replace=1"))
            assertTrue(topFilter.contains("drawbox=x=24:y=8:w=58:h=34:color=0x0F172A@0.94:t=fill:replace=1"))
            assertTrue(topFilter.contains("drawbox=x=24:y=8:w=58:h=34:color=0x00A859@1.0:t=2:replace=1"))
            assertTrue(topFilter.contains("x=36:y=16:fontsize=16:fontcolor=0x00A859@1.0"))
            assertTrue(topFilter.contains("drawbox=x=24:y=1878:w=58:h=34:color=0x0F172A@0.94:t=fill:replace=1"))
            assertTrue(topFilter.contains("drawbox=x=376:y=1756:w=680:h=136:color=0x0F172A@0.92:t=fill:replace=1"))
            assertTrue(topFilter.contains("drawbox=x=376:y=1756:w=680:h=136:color=0x334155@1.0:t=2:replace=1"))
            assertTrue(topFilter.contains("x=396:y=1772:fontsize=19:fontcolor=0xF1F5F9@1.0"))
            assertTrue(topFilter.contains("drawbox=x=974:y=1770:w=64:h=26:color=0x00A859@1.0:t=fill:replace=1"))
            assertTrue(topFilter.contains("x=985:y=1775:fontsize=13:fontcolor=0xFFFFFF@1.0"))
            assertTrue(topFilter.contains("x=396:y=1808:fontsize=15:fontcolor=0xCBD5E1@1.0"))
            assertTrue(topFilter.contains("x=396:y=1832:fontsize=15:fontcolor=0xCBD5E1@1.0"))
            assertEquals("STEP 1", CompareFiles.read("$tmpDir/top_0.txt"))
            assertEquals("Checkout", CompareFiles.read("$tmpDir/top_1.txt"))

            assertTrue(bottomFilter.contains("drawbox=x=0:y=1842:w=1080:h=78:color=0x0B0F19@0.92:t=fill:replace=1"))
            assertTrue(bottomFilter.contains("drawbox=x=0:y=1842:w=1080:h=4:color=0x003ADC@1.0:t=fill:replace=1"))
            assertTrue(bottomFilter.contains("x=28:y=1866:fontsize=26:fontcolor=0xFFFFFF@1.0"))
            assertTrue(bottomFilter.contains("drawbox=x=376:y=1660:w=680:h=136:color=0x0F172A@0.92:t=fill:replace=1"))
            assertTrue(bottomFilter.contains("drawbox=x=376:y=1508:w=680:h=136:color=0x0F172A@0.92:t=fill:replace=1"))

            assertTrue(boundaryFitGraph.build().contains("drawbox=x=376:y=24:w=680:h=136:"))
            assertEquals("null", boundarySkipGraph.build())
            assertTrue(shortBottomGraph.build().contains("drawbox=x=0:y=0:w=400:h=78:"))

            topGraph.cleanup()
            bottomGraph.cleanup()
            boundaryFitGraph.cleanup()
            boundarySkipGraph.cleanup()
            shortBottomGraph.cleanup()
        } finally {
            CliRuntime.removeDir(tmpDir)
        }
    }

    @Test
    fun `resolveParentDir and resolveTempDir preserve root slash and normalize separators across POSIX and Windows`() {
        // Arrange & Act & Assert
        assertEquals("/", CliPlatformUtils.resolveParentDir("/", HostOs.MACOSX))
        assertEquals("/", CliPlatformUtils.resolveParentDir("/foo.png", HostOs.MACOSX))
        assertEquals("/", CliPlatformUtils.resolveParentDir("//foo.png", HostOs.LINUX))
        assertEquals("/a/b", CliPlatformUtils.resolveParentDir("/a/b/foo.png", HostOs.MACOSX))
        assertEquals("a/b", CliPlatformUtils.resolveParentDir("a/b/foo.png", HostOs.MACOSX))
        assertEquals(".", CliPlatformUtils.resolveParentDir("foo.png", HostOs.MACOSX))
        assertEquals(".", CliPlatformUtils.resolveParentDir("", HostOs.MACOSX))
        assertEquals(".", CliPlatformUtils.resolveParentDir("C:\\foo.png", HostOs.MACOSX))
        assertEquals("C:\\", CliPlatformUtils.resolveParentDir("C:\\foo.png", HostOs.WINDOWS))
        assertEquals("C:/", CliPlatformUtils.resolveParentDir("C:/foo.png", HostOs.WINDOWS))
        assertEquals("C:\\", CliPlatformUtils.resolveParentDir("C:\\\\foo.png", HostOs.WINDOWS))
        assertEquals("C:/", CliPlatformUtils.resolveParentDir("C://foo.png", HostOs.WINDOWS))
        assertEquals("C:\\a\\b", CliPlatformUtils.resolveParentDir("C:\\a\\b\\foo.png", HostOs.WINDOWS))

        assertEquals("/var/tmp", CliPlatformUtils.resolveTempDir(HostOs.MACOSX) { key ->
            if (key == "TMPDIR") "/var/tmp/" else null
        })
        assertEquals("/", CliPlatformUtils.resolveTempDir(HostOs.LINUX) { key ->
            if (key == "TMPDIR") "/" else null
        })
        assertEquals("/", CliPlatformUtils.resolveTempDir(HostOs.LINUX) { key ->
            if (key == "TMPDIR") "///" else null
        })
        assertEquals("/custom", CliPlatformUtils.resolveTempDir(HostOs.MACOSX) { key ->
            when (key) {
                "TMPDIR" -> "   "
                "TMP" -> "/custom/"
                else -> null
            }
        })
        assertEquals("/tmp", CliPlatformUtils.resolveTempDir(HostOs.MACOSX) { null })
        assertEquals("C:\\Temp", CliPlatformUtils.resolveTempDir(HostOs.WINDOWS) { key ->
            if (key == "TEMP") "C:\\Temp\\" else null
        })
        assertEquals("C:\\", CliPlatformUtils.resolveTempDir(HostOs.WINDOWS) { key ->
            if (key == "TEMP") "C:\\" else null
        })
        assertEquals(".", CliPlatformUtils.resolveTempDir(HostOs.WINDOWS) { null })
    }

    @Test
    fun `renderOntoImage rejects invalid paths and missing ffmpeg without invoking processes`() {
        // Arrange
        var processCalls = 0
        ArgvProcess.executorOverride = object : ProcessExecutor {
            override fun run(argv: List<String>, stdoutFile: String?, mergeStderr: Boolean): Int = 0
            override fun capture(argv: List<String>, mergeStderr: Boolean): Pair<Int, String> {
                processCalls++
                return 0 to ""
            }
            override fun spawn(argv: List<String>, stdoutFile: String?, mergeStderr: Boolean): Int = 1
            override fun await(handle: Int): Int = 0
        }
        val spec = CaptureAnnotationSpec(banner = CaptureBanner(title = "Banner"))

        // Act & Assert
        ToolLocator.ffmpegOverride = "/fake/ffmpeg"
        for (invalidPath in listOf("", "   ", "/tmp/", "folder\\")) {
            assertFalse(CaptureAnnotationRenderer.renderOntoImage(invalidPath, spec))
        }
        ToolLocator.ffmpegOverride = ""
        assertFalse(CaptureAnnotationRenderer.renderOntoImage("/tmp/valid.png", spec))
        assertEquals(0, processCalls)
    }

    @Test
    fun `renderOntoImage writes textDir under TMPDIR replaces target atomically and cleans up on success failure and null filter`() {
        // Arrange
        val tmpDir = PlatformFileSystem.createTempDir("cap_render_e2e_")
        val imagePath = "$tmpDir/capture.png"
        val expectedTempOut = "$imagePath.annotated.${CliRuntime.processId()}.png"
        val resolvedTmpRoot = CliPlatformUtils.resolveTempDir()
        try {
            ToolLocator.ffmpegOverride = "/fake/ffmpeg"
            ToolLocator.ffprobeOverride = "/fake/ffprobe"
            ToolLocator.drawtextOverride = true

            val spec = CaptureAnnotationSpec(
                banner = CaptureBanner(title = "Annotated"),
                highlights = listOf(CaptureHighlight(box = listOf(10, 20, 100, 120), label = "Target"))
            )
            var capturedTextDir: String? = null
            var capturedTempOutArg: String? = null
            var capturedProbeArgv: List<String>? = null
            var capturedFfmpegArgv: List<String>? = null

            // Act 1: Success path
            assertTrue(CompareFiles.write(imagePath, "original-png"))
            ArgvProcess.executorOverride = object : ProcessExecutor {
                override fun run(argv: List<String>, stdoutFile: String?, mergeStderr: Boolean): Int = 0
                override fun capture(argv: List<String>, mergeStderr: Boolean): Pair<Int, String> {
                    if (argv.firstOrNull() == "/fake/ffprobe") {
                        capturedProbeArgv = argv
                        return 0 to "width=720\nheight=1280"
                    }
                    capturedFfmpegArgv = argv
                    val vf = argv[argv.indexOf("-vf") + 1]
                    val textFile = vf.substringAfter("textfile='").substringBefore("'")
                    capturedTextDir = CliPlatformUtils.resolveParentDir(textFile)
                    capturedTempOutArg = argv.last()
                    CompareFiles.write(argv.last(), "annotated-png")
                    return 0 to ""
                }
                override fun spawn(argv: List<String>, stdoutFile: String?, mergeStderr: Boolean): Int = 1
                override fun await(handle: Int): Int = 0
            }

            assertTrue(CaptureAnnotationRenderer.renderOntoImage(imagePath, spec))

            // Assert 1
            val probeArgv = assertNotNull(capturedProbeArgv)
            assertTrue(probeArgv.contains("stream=width,height"))
            val ffmpegArgv = assertNotNull(capturedFfmpegArgv)
            assertTrue(ffmpegArgv.contains("-vf"))
            assertTrue(ffmpegArgv[ffmpegArgv.indexOf("-vf") + 1].contains("w=720:h=78"))
            assertEquals(expectedTempOut, capturedTempOutArg)
            val textDirUsed = assertNotNull(capturedTextDir)
            assertTrue(textDirUsed.startsWith(resolvedTmpRoot))
            assertFalse(textDirUsed.startsWith(tmpDir))
            assertEquals("annotated-png", CompareFiles.read(imagePath))
            assertFalse(CompareFiles.fileExists(expectedTempOut))
            assertFalse(CompareFiles.fileExists(textDirUsed))

            // Act 2: ffprobe missing/invalid fallback uses 1080x1920, and ffmpeg fails after writing partial tempOut
            ToolLocator.ffprobeOverride = ""
            assertTrue(CompareFiles.write(imagePath, "preserve-on-ffmpeg-fail"))
            var failedTextDir: String? = null
            var failedFilter = ""
            ArgvProcess.executorOverride = object : ProcessExecutor {
                override fun run(argv: List<String>, stdoutFile: String?, mergeStderr: Boolean): Int = 0
                override fun capture(argv: List<String>, mergeStderr: Boolean): Pair<Int, String> {
                    failedFilter = argv[argv.indexOf("-vf") + 1]
                    val textFile = failedFilter.substringAfter("textfile='").substringBefore("'")
                    failedTextDir = CliPlatformUtils.resolveParentDir(textFile)
                    CompareFiles.write(argv.last(), "corrupt-partial")
                    return 1 to "encode error"
                }
                override fun spawn(argv: List<String>, stdoutFile: String?, mergeStderr: Boolean): Int = 1
                override fun await(handle: Int): Int = 0
            }
            assertFalse(CaptureAnnotationRenderer.renderOntoImage(imagePath, spec))
            assertTrue(failedFilter.contains("w=1080:h=78"))
            assertEquals("preserve-on-ffmpeg-fail", CompareFiles.read(imagePath))
            assertFalse(CompareFiles.fileExists(expectedTempOut))
            assertFalse(CompareFiles.fileExists(failedTextDir!!))

            // Act 3: ffprobe returns bad/non-positive output + ffmpeg exits 0 without writing tempOut
            ToolLocator.ffprobeOverride = "/fake/ffprobe"
            var noOutTextDir: String? = null
            ArgvProcess.executorOverride = object : ProcessExecutor {
                override fun run(argv: List<String>, stdoutFile: String?, mergeStderr: Boolean): Int = 0
                override fun capture(argv: List<String>, mergeStderr: Boolean): Pair<Int, String> {
                    if (argv.firstOrNull() == "/fake/ffprobe") {
                        return 0 to "width=0\nheight=-10\nbadline"
                    }
                    val vf = argv[argv.indexOf("-vf") + 1]
                    noOutTextDir = CliPlatformUtils.resolveParentDir(vf.substringAfter("textfile='").substringBefore("'"))
                    return 0 to ""
                }
                override fun spawn(argv: List<String>, stdoutFile: String?, mergeStderr: Boolean): Int = 1
                override fun await(handle: Int): Int = 0
            }
            assertFalse(CaptureAnnotationRenderer.renderOntoImage(imagePath, spec))
            assertEquals("preserve-on-ffmpeg-fail", CompareFiles.read(imagePath))
            assertFalse(CompareFiles.fileExists(noOutTextDir!!))

            // Act 4: filterStr == "null" (off-screen highlight only) returns true without invoking ffmpeg and cleans textDir
            var ffmpegInvokedOnNull = false
            ArgvProcess.executorOverride = object : ProcessExecutor {
                override fun run(argv: List<String>, stdoutFile: String?, mergeStderr: Boolean): Int = 0
                override fun capture(argv: List<String>, mergeStderr: Boolean): Pair<Int, String> {
                    if (argv.firstOrNull() == "/fake/ffprobe") return 1 to "probe failed"
                    ffmpegInvokedOnNull = true
                    return 0 to ""
                }
                override fun spawn(argv: List<String>, stdoutFile: String?, mergeStderr: Boolean): Int = 1
                override fun await(handle: Int): Int = 0
            }
            val offscreenOnly = CaptureAnnotationSpec(
                highlights = listOf(CaptureHighlight(box = listOf(2000, 10, 2100, 50), label = "Off"))
            )
            assertTrue(CaptureAnnotationRenderer.renderOntoImage(imagePath, offscreenOnly))
            assertFalse(ffmpegInvokedOnNull)
            assertFalse(CompareFiles.fileExists("$tmpDir/.flow_debugger_text"))
        } finally {
            CliRuntime.removeFile(expectedTempOut)
            CliRuntime.removeFile(imagePath)
            CliRuntime.removeDir(tmpDir)
        }
    }

    @Test
    fun `CliRuntime renameFile overwrites atomically and replaceFileWithBackup supports Windows swap and rollback`() {
        // Arrange: real filesystem rename
        val tmpDir = PlatformFileSystem.createTempDir("cap_atomic_rename_")
        val src = "$tmpDir/src.png"
        val dst = "$tmpDir/dst.png"
        try {
            assertTrue(CompareFiles.write(src, "new-bytes"))
            assertTrue(CompareFiles.write(dst, "old-bytes"))

            // Act & Assert: real FS overwrite + missing source preservation
            assertTrue(CliRuntime.renameFile(src, dst))
            assertEquals("new-bytes", CompareFiles.read(dst))
            assertFalse(CompareFiles.fileExists(src))
            assertFalse(CliRuntime.renameFile("$tmpDir/missing.png", dst))
            assertEquals("new-bytes", CompareFiles.read(dst))
        } finally {
            CliRuntime.removeFile(src)
            CliRuntime.removeFile(dst)
            CliRuntime.removeDir(tmpDir)
        }

        // Arrange & Act & Assert: replaceFileWithBackup state machine
        val files = mutableMapOf("src" to "new", "dst" to "old")
        var seq = 0L
        assertFalse(
            CliPlatformUtils.replaceFileWithBackup(
                sourcePath = "missing",
                targetPath = "dst",
                exists = { files.containsKey(it) },
                rename = { _, _ -> false },
                remove = { files.remove(it) != null },
                processId = 42,
                nextSeq = { ++seq }
            )
        )
        assertTrue(
            CliPlatformUtils.replaceFileWithBackup(
                sourcePath = "src",
                targetPath = "src",
                exists = { files.containsKey(it) },
                rename = { _, _ -> false },
                remove = { false },
                processId = 42,
                nextSeq = { ++seq }
            )
        )
        assertFalse(
            CliPlatformUtils.replaceFileWithBackup(
                sourcePath = "src",
                targetPath = "no_target",
                exists = { files.containsKey(it) },
                rename = { _, _ -> false },
                remove = { false },
                processId = 42,
                nextSeq = { ++seq }
            )
        )
        assertFalse(
            CliPlatformUtils.replaceFileWithBackup(
                sourcePath = "src",
                targetPath = "dst",
                exists = { files.containsKey(it) },
                rename = { _, _ -> false },
                remove = { false },
                processId = 42,
                nextSeq = { ++seq }
            )
        )
        assertEquals("old", files["dst"])

        // Rollback when final rename(src, dst) fails after target -> backup
        val rollbackOk = CliPlatformUtils.replaceFileWithBackup(
            sourcePath = "src",
            targetPath = "dst",
            exists = { files.containsKey(it) },
            rename = { from, to ->
                if (from == "src" && to == "dst") {
                    false
                } else {
                    val v = files.remove(from) ?: return@replaceFileWithBackup false
                    files[to] = v
                    true
                }
            },
            remove = { files.remove(it) != null },
            processId = 42,
            nextSeq = { ++seq }
        )
        assertFalse(rollbackOk)
        assertEquals("old", files["dst"])
        assertEquals("new", files["src"])

        // Full Windows backup-swap success + backup cleanup
        val swapOk = CliPlatformUtils.replaceFileWithBackup(
            sourcePath = "src",
            targetPath = "dst",
            exists = { files.containsKey(it) },
            rename = { from, to ->
                if (to == "dst" && files.containsKey("dst")) {
                    false // simulate Windows EEXIST when target exists
                } else {
                    val v = files.remove(from) ?: return@replaceFileWithBackup false
                    files[to] = v
                    true
                }
            },
            remove = { files.remove(it) != null },
            processId = 42,
            nextSeq = { ++seq }
        )
        assertTrue(swapOk)
        assertEquals("new", files["dst"])
        assertFalse(files.keys.any { it.contains(".bak.") })
    }

    @Test
    fun `CaptureAnnotationRenderer buildGraph clamps highlight boxes positions bottom banner and callouts and handles render errors`() {
        val tmpDir = PlatformFileSystem.createTempDir("cap_ann_render_edges_")
        try {
            ToolLocator.drawtextOverride = true
            DrawGraph.fontResolverOverride = { null }
            val txtDir = "$tmpDir/txt"
            val spec = CaptureAnnotationSpec(
                banner = CaptureBanner(
                    tag = "QA",
                    title = "Bottom Title",
                    subtitle = null,
                    badge = "PASS",
                    accentColor = "#00A859",
                    position = "bottom"
                ),
                highlights = listOf(
                    CaptureHighlight(box = listOf(-20, -10, 50, 80), label = "Clipped", color = "#EE1C2E", chipPos = "bottom"),
                    CaptureHighlight(box = listOf(90, 80, 140, 130), label = "", color = "#003ADC", chipPos = "top")
                ),
                callouts = listOf(
                    CaptureCallout("C1", "B1", "#003ADC", "Desc one"),
                    CaptureCallout("C2", "B2", "#00A859", "Desc two")
                )
            )
            // Small canvas 400x300: banner bottom topY = 300 - 78 = 222; callout 1 fits, callout 2 topY < 24 breaks!
            val graph = CaptureAnnotationRenderer.buildGraph(
                spec,
                CaptureAnnotationRenderer.GraphBuildContext(width = 400, height = 300, textDir = txtDir, prefix = "edge")
            )
            val vf = graph.build()
            // Clamped highlight box [-20,-10,50,80] -> (0,0,50,80), outline x=0,y=0,w=54,h=84
            assertTrue(vf.contains("drawbox=x=0:y=0:w=50:h=80:color=0xEE1C2E@0.14:t=fill:replace=1"))
            assertTrue(vf.contains("drawbox=x=0:y=0:w=54:h=84:color=0xEE1C2E@1.0:t=4:replace=1"))
            // Bottom chip below box y2=80 -> y=88
            assertTrue(vf.contains("drawbox=x=8:y=88:w=98:h=34:color=0x0F172A@0.94:t=fill:replace=1"))
            // Bottom banner background at topY=222, height=78, accent stripe at y=222
            assertTrue(vf.contains("drawbox=x=0:y=222:w=400:h=78:color=0x0B0F19@0.92:t=fill:replace=1"))
            assertTrue(vf.contains("drawbox=x=0:y=222:w=400:h=4:color=0x00A859@1.0:t=fill:replace=1"))
            // Tag width = max(2*10+24, 84) = 84 -> textX = 28+84+18 = 130; badgeW = 100 -> badgeX = max(400-100-28, 130+120) = 272
            assertTrue(vf.contains("drawbox=x=28:y=242:w=84:h=32:color=0x1E293B@1.0:t=fill:replace=1"))
            assertTrue(vf.contains("drawbox=x=272:y=242:w=100:h=36:color=0x00A859@1.0:t=fill:replace=1"))
            // Only last callout (C2) fits at topY = (300 - 124) - 136 = 40; C1 topY = 40 - 16 - 136 = -112 < 24 -> omitted
            assertTrue(vf.contains("drawbox=x=24:y=40:w=352:h=136:color=0x0F172A@0.92:t=fill:replace=1"))
            assertFalse(vf.contains("x=24:y=-112"))
            graph.cleanup()

            // Zero-size canvas returns empty ("null") graph
            val emptyGraph = CaptureAnnotationRenderer.buildGraph(
                spec,
                CaptureAnnotationRenderer.GraphBuildContext(width = 0, height = 300, textDir = txtDir)
            )
            assertEquals("null", emptyGraph.build())

            // Wide canvas with long badge & top-edge highlight chip exercises badgeW > 100, chipY clamp, wrapCols = 64
            val wideSpec = CaptureAnnotationSpec(
                banner = CaptureBanner(tag = "LONG_TAG_123", title = "Wide", subtitle = "Sub", badge = "LONGER_BADGE_12345", accentColor = "#003ADC", position = "top"),
                highlights = listOf(CaptureHighlight(box = listOf(980, 10, 1080, 50), label = "RightEdge", color = "#38BDF8", chipPos = "top")),
                callouts = listOf(CaptureCallout("Wide Card", "WIDE_BADGE", "#00A859", "Word1 word2 word3 word4 word5 word6 word7 word8 word9 word10"))
            )
            val wideGraph = CaptureAnnotationRenderer.buildGraph(
                wideSpec,
                CaptureAnnotationRenderer.GraphBuildContext(width = 1080, height = 1920, textDir = txtDir, prefix = "wide")
            )
            val wideVf = wideGraph.build()
            // tagW = 12*10+24 = 144 -> textX = 28+144+18 = 190
            assertTrue(wideVf.contains("drawbox=x=28:y=20:w=144:h=32"))
            assertTrue(wideVf.contains("x=190:y=18:fontsize=26"))
            assertTrue(wideVf.contains("x=190:y=56:fontsize=17"))
            // badgeW = 18*10+28 = 208; badgeX = 1080 - 208 - 28 = 844
            assertTrue(wideVf.contains("drawbox=x=844:y=20:w=208:h=36"))
            // chipW = 9*10+28 = 118; chipX = min(984, 1080-118-8) = 954; chipY = max(10-34-6, 8) = 8
            assertTrue(wideVf.contains("drawbox=x=954:y=8:w=118:h=34"))
            // badgeW = 10*9+22 = 112; cardX = 1080 - 680 - 24 = 376; badgeX = 376 + 680 - 112 - 18 = 926
            assertTrue(wideVf.contains("drawbox=x=926:y=1770:w=112:h=26"))
            // Callout description wraps at col 64 (1 line, y=1808)
            assertTrue(wideVf.contains("x=396:y=1808:fontsize=15"))
            assertFalse(wideVf.contains("x=396:y=1832:fontsize=15"))
            wideGraph.cleanup()

            // Probe partial 0 dimensions fall back independently
            ToolLocator.ffmpegOverride = "/fake/ffmpeg"
            ToolLocator.ffprobeOverride = "/fake/ffprobe"
            val dummyImg = "$tmpDir/partial_dim.png"
            CompareFiles.write(dummyImg, "png")
            ArgvProcess.executorOverride = object : ProcessExecutor {
                override fun run(argv: List<String>, stdoutFile: String?, mergeStderr: Boolean): Int = 0
                override fun capture(argv: List<String>, mergeStderr: Boolean): Pair<Int, String> {
                    if (argv.firstOrNull() == "/fake/ffprobe") return 0 to "width=0\nheight=500"
                    // Verify ffmpeg filter uses DEFAULT_WIDTH=1080 and probed height=500 -> topY bottom banner = 500-78 = 422
                    val vfArg = argv[argv.indexOf("-vf") + 1]
                    assertTrue(vfArg.contains("w=1080:h=78"))
                    assertTrue(vfArg.contains("y=422"))
                    return 1 to ""
                }
                override fun spawn(argv: List<String>, stdoutFile: String?, mergeStderr: Boolean): Int = 1
                override fun await(handle: Int): Int = 0
            }
            assertFalse(CaptureAnnotationRenderer.renderOntoImage(dummyImg, CaptureAnnotationSpec(banner = CaptureBanner(title = "B", position = "bottom"))))

            // renderOntoImage error paths: blank path, directory-trailing path, missing ffmpeg, ffprobe fallback 0x0, ffmpeg fail
            assertTrue(CaptureAnnotationRenderer.renderOntoImage("$tmpDir/any.png", CaptureAnnotationSpec()))
            assertFalse(CaptureAnnotationRenderer.renderOntoImage("   ", spec))
            assertFalse(CaptureAnnotationRenderer.renderOntoImage("$tmpDir/", spec))
            ToolLocator.ffmpegOverride = ""
            assertFalse(CaptureAnnotationRenderer.renderOntoImage("$tmpDir/in.png", spec))

            val imgPath = "$tmpDir/in.png"
            CompareFiles.write(imgPath, "png-bytes")
            ToolLocator.ffmpegOverride = "/fake/ffmpeg"
            ToolLocator.ffprobeOverride = "/fake/ffprobe"
            var ffmpegExit = 1
            var ffprobeOut = "width=0\nheight=0"
            ArgvProcess.executorOverride = object : ProcessExecutor {
                override fun run(argv: List<String>, stdoutFile: String?, mergeStderr: Boolean): Int = 0
                override fun capture(argv: List<String>, mergeStderr: Boolean): Pair<Int, String> {
                    if (argv.firstOrNull() == "/fake/ffprobe") return 0 to ffprobeOut
                    if (ffmpegExit == 0) {
                        CompareFiles.write(argv.last(), "annotated")
                    }
                    return ffmpegExit to ""
                }
                override fun spawn(argv: List<String>, stdoutFile: String?, mergeStderr: Boolean): Int = 1
                override fun await(handle: Int): Int = 0
            }
            assertFalse(CaptureAnnotationRenderer.renderOntoImage(imgPath, spec))

            ffmpegExit = 0
            ffprobeOut = "width=600\nheight=800"
            assertTrue(CaptureAnnotationRenderer.renderOntoImage(imgPath, spec))
            assertEquals("annotated", PlatformFileSystem.readText(imgPath))

            // Named highlight color and narrow screen callout clamping
            val namedColorSpec = CaptureAnnotationSpec(
                highlights = listOf(
                    CaptureHighlight(box = listOf(10, 10, 80, 50), color = "red", label = "Bad")
                ),
                callouts = listOf(CaptureCallout(title = "Narrow", badge = "FAIL", desc = "Fits"))
            )
            var capturedVf = ""
            val executor = FakeProcessExecutor(
                onCapture = { argv, _ ->
                    if (argv.firstOrNull() == "/fake/ffprobe") {
                        0 to "width=200\nheight=400"
                    } else {
                        capturedVf = argv[argv.indexOf("-vf") + 1]
                        CompareFiles.write(argv.last(), "narrow-annotated")
                        0 to ""
                    }
                }
            )
            ArgvProcess.executorOverride = executor
            assertTrue(CaptureAnnotationRenderer.renderOntoImage(imgPath, namedColorSpec))
            assertTrue(capturedVf.contains("color=0xFF0000@0.14"))
            assertTrue(capturedVf.contains("w=152:h=136"))
        } finally {
            PlatformFileSystem.deleteRecursively(tmpDir)
        }
    }
}
