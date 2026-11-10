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
}
