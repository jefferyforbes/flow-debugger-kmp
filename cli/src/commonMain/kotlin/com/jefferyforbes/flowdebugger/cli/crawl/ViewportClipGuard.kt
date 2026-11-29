package com.jefferyforbes.flowdebugger.cli.crawl

/**
 * Viewport clipping & visibility guard prioritizing in-viewport tap targets while filtering out
 * zero-area or negatively scrolled-away elements and clamping positive edge targets safely.
 */
internal object ViewportClipGuard {

    fun filterEligibleElements(
        elements: List<CrawlElement>,
        screenWidthDp: Int,
        screenHeightDp: Int
    ): List<CrawlElement> {
        val measurable = elements.filter { it.widthDp > 0 && it.heightDp > 0 && it.leftDp + it.widthDp > 0 && it.topDp + it.heightDp > 0 }
        if (screenWidthDp <= 0 || screenHeightDp <= 0) return measurable
        val (inside, edge) = measurable.partition { isTapCenterInViewport(it, screenWidthDp, screenHeightDp) }
        return inside + edge
    }

    fun isTapCenterInViewport(
        element: CrawlElement,
        screenWidthDp: Int,
        screenHeightDp: Int
    ): Boolean {
        if (element.widthDp <= 0 || element.heightDp <= 0) return false
        if (screenWidthDp <= 0 || screenHeightDp <= 0) return true
        val cx = element.leftDp + (element.widthDp / 2f)
        val cy = element.topDp + (element.heightDp / 2f)
        return cx >= 0f && cx < screenWidthDp.toFloat() && cy >= 0f && cy < screenHeightDp.toFloat()
    }
}
