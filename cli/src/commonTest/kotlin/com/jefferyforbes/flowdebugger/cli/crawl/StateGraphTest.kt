package com.jefferyforbes.flowdebugger.cli.crawl

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class StateGraphTest {

    @Test
    fun `computeStateHash produces deterministic hash regardless of element order`() {
        val elem1 = CrawlElement("btn_1", "Button", 10, 20, 50, 50, true)
        val elem2 = CrawlElement("btn_2", "Button", 100, 200, 48, 48, true)

        val hash1 = CrawlStateNode.computeStateHash("MainActivity", 412, 892, listOf(elem1, elem2))
        val hash2 = CrawlStateNode.computeStateHash("MainActivity", 412, 892, listOf(elem2, elem1))

        assertEquals(hash1, hash2)
        assertEquals(16, hash1.length)
    }

    @Test
    fun `computeStateHash differentiates between distinct activities and layouts`() {
        val elem = CrawlElement("btn_1", "Button", 10, 20, 50, 50, true)
        val hashMain = CrawlStateNode.computeStateHash("MainActivity", 412, 892, listOf(elem))
        val hashBasket = CrawlStateNode.computeStateHash("BasketActivity", 412, 892, listOf(elem))
        val hashDiffDim = CrawlStateNode.computeStateHash("MainActivity", 360, 640, listOf(elem))

        assertTrue(hashMain != hashBasket)
        assertTrue(hashMain != hashDiffDim)
    }

    @Test
    fun `CrawlElement calculates center pixel coordinates with display density`() {
        val elem = CrawlElement("btn", "Button", leftDp = 10, topDp = 20, widthDp = 40, heightDp = 50, passes48dp = true)
        val density = 2.0f

        // centerDp: x = 10 + 20 = 30, y = 20 + 25 = 45
        // px: x = 30 * 2 = 60, y = 45 * 2 = 90
        assertEquals(60, elem.centerX(density))
        assertEquals(90, elem.centerY(density))
    }

    @Test
    fun `CrawlStateGraph tracks nodes and transitions correctly`() {
        var graph = CrawlStateGraph()
        assertEquals(0, graph.totalStates())
        assertEquals(0, graph.totalTransitions())

        val node1 = CrawlStateNode("s0", "hash0", "Main", 400, 800, 2.0f, emptyList(), 1)
        val node2 = CrawlStateNode("s1", "hash1", "Detail", 400, 800, 2.0f, emptyList(), 0)

        graph = graph.withNode(node1).withNode(node2)
        assertEquals(2, graph.totalStates())
        assertTrue(graph.hasNode("hash0"))
        assertFalse(graph.hasNode("hash999"))
        assertNotNull(graph.getNode("hash1"))

        val transition = CrawlTransition("hash0", "hash1", "tap", "btn_detail")
        graph = graph.withTransition(transition)
        assertEquals(1, graph.totalTransitions())
        assertEquals(1, graph.totalViolations())
    }

    @Test
    fun `toMermaidDiagram formats valid stateDiagram-v2 structure`() {
        val node1 = CrawlStateNode("s0", "hash0", "HomeActivity", 400, 800, 2.0f, emptyList(), 0)
        val node2 = CrawlStateNode("s1", "hash1", "CartActivity", 400, 800, 2.0f, emptyList(), 2)
        val transition = CrawlTransition("hash0", "hash1", "tap", "btn_cart")

        val graph = CrawlStateGraph()
            .withNode(node1)
            .withNode(node2)
            .withTransition(transition)

        val mermaid = graph.toMermaidDiagram()
        assertTrue(mermaid.contains("stateDiagram-v2"))
        assertTrue(mermaid.contains("[*] --> State_0"))
        assertTrue(mermaid.contains("State_0: HomeActivity"))
        assertTrue(mermaid.contains("State_1: CartActivity (2 violations)"))
        assertTrue(mermaid.contains("State_0 --> State_1: tap [btn_cart]"))
    }

    @Test
    fun `toMermaidDiagram handles empty graph gracefully`() {
        val graph = CrawlStateGraph()
        val mermaid = graph.toMermaidDiagram()
        assertTrue(mermaid.contains("stateDiagram-v2"))
        assertFalse(mermaid.contains("[*] --> State_0"))
    }

    @Test
    fun `computeStateHash preserves 4-arg hash for empty environment and differentiates non-empty environments`() {
        val elem = CrawlElement("btn_1", "Button", 10, 20, 50, 50, true)
        val sig = CrawlStateNode.ScreenSignature("MainActivity", 412, 892, listOf(elem))
        val hash4Arg = CrawlStateNode.computeStateHash("MainActivity", 412, 892, listOf(elem))
        val hashEmptyMap = CrawlStateNode.computeStateHash(sig, emptyMap())
        assertEquals(hash4Arg, hashEmptyMap)

        val envA = mapOf("font_scale" to "1.5", "dark_mode" to "true")
        val envAReordered = mapOf("dark_mode" to "true", "font_scale" to "1.5")
        val envB = mapOf("font_scale" to "2.0", "dark_mode" to "true")

        val hashEnvA = CrawlStateNode.computeStateHash(sig, envA)
        val hashEnvAReordered = CrawlStateNode.computeStateHash(sig, envAReordered)
        val hashEnvB = CrawlStateNode.computeStateHash(sig, envB)

        assertEquals(hashEnvA, hashEnvAReordered)
        assertTrue(hashEnvA != hash4Arg)
        assertTrue(hashEnvA != hashEnvB)
    }

    @Test
    fun `CrawlElement uniqueKey and constructor compatibility preserve defaults and distinguish bounds`() {
        val elem7 = CrawlElement("no-id", "Button", 16, 100, 120, 48, true)
        val elemSibling = CrawlElement("no-id", "Button", 16, 200, 120, 48, true)
        val elem8 = CrawlElement("et_email", "EditText", 16, 300, 200, 48, true, isInputField = true)
        val elem9 = CrawlElement("compose_email", "ComposeNode", 16, 360, 200, 48, true, isInputField = true, isEditable = true)

        assertFalse(elem7.isInputField)
        assertFalse(elem7.isEditable)
        assertTrue(elem8.isInputField)
        assertFalse(elem8.isEditable)
        assertTrue(elem9.isEditable)

        assertEquals("no-id@16,100,120x48", elem7.uniqueKey())
        assertEquals("no-id@16,200,120x48", elemSibling.uniqueKey())
        assertTrue(elem7.uniqueKey() != elemSibling.uniqueKey())
    }

    @Test
    fun `CrawlElement centerX and centerY guard invalid density and clamp to screen pixels`() {
        val elem = CrawlElement("btn", "Button", leftDp = 10, topDp = 20, widthDp = 40, heightDp = 50, passes48dp = true)
        // centerDp: x = 30, y = 45 -> invalid density falls back to 1.0f
        assertEquals(30, elem.centerX(0f))
        assertEquals(45, elem.centerY(0f))
        assertEquals(30, elem.centerX(-2.0f))
        assertEquals(45, elem.centerY(Float.NaN))
        assertEquals(30, elem.centerX(Float.POSITIVE_INFINITY))

        // Out-of-bounds right/bottom clamped to [0, maxPx - 1]
        val offscreenRight = CrawlElement("off_r", "Button", leftDp = 500, topDp = 1000, widthDp = 40, heightDp = 40, passes48dp = true)
        assertEquals(823, offscreenRight.centerX(2.0f, maxWidthPx = 824))
        assertEquals(1783, offscreenRight.centerY(2.0f, maxHeightPx = 1784))

        // Out-of-bounds left/top clamped to 0 when bounds specified, unclamped for 1-arg callers
        val offscreenLeft = CrawlElement("off_l", "Button", leftDp = -50, topDp = -30, widthDp = 20, heightDp = 10, passes48dp = true)
        assertEquals(-80, offscreenLeft.centerX(2.0f))
        assertEquals(0, offscreenLeft.centerX(2.0f, maxWidthPx = 824))
        assertEquals(0, offscreenLeft.centerY(2.0f, maxHeightPx = 1784))
    }

    @Test
    fun `toMermaidDiagram sanitizes injection characters in activityName and targetElementId`() {
        val node = CrawlStateNode(
            id = "n1",
            hash = "h1",
            activityName = "HomeActivity\n-->Evil:inject",
            screenWidthDp = 412,
            screenHeightDp = 892,
            density = 2f,
            interactiveElements = emptyList(),
            touchTargetViolationsCount = 0
        )
        val transition = CrawlTransition(
            fromHash = "h1",
            toHash = "h1",
            actionType = "CLICK",
            targetElementId = "btn[ok]\n-->State_9"
        )
        val diagram = CrawlStateGraph(nodes = mapOf("h1" to node), transitions = listOf(transition)).toMermaidDiagram()
        assertFalse(diagram.contains("-->Evil"))
        assertFalse(diagram.contains("-->State_9"))
        assertTrue(diagram.contains("State_0: HomeActivity ->Evil inject"))
        assertTrue(diagram.contains("State_0 --> State_0: CLICK [btn(ok) ->State_9]"))
    }
}
