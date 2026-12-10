package com.jefferyforbes.flowdebugger.cli.crawl

import kotlin.math.roundToInt

/**
 * Element action dispatch (ADB tap/input/swipe, semantic DevServer actions, and backtrack)
 * extracted from [AutonomousCrawlerEngine].
 */
internal object CrawlActionDispatcher {

    private const val INPUT_FOCUS_DELAY_MS = 50L

    private data class ScrollSwipeEndpoints(val cx: Int, val startY: Int, val endY: Int)

    fun findMatchingElement(elements: List<CrawlElement>, target: CrawlElement): CrawlElement? {
        val key = target.uniqueKey()
        return elements.firstOrNull { it.uniqueKey() == key }
            ?: elements.firstOrNull {
                it.id == target.id && it.className == target.className && it.testTag == target.testTag
            }
            ?: elements.firstOrNull { it.id == target.id && it.className == target.className }
    }

    fun executeBacktrackAttempt(
        ctx: AutonomousCrawlerEngine.ExplorationContext,
        stateHash: String,
        targetStateHash: String,
        logWarn: (String) -> Unit
    ): AutonomousCrawlerEngine.DispatchAttempt {
        val backRes = if (ctx.adb is SemanticCrawlActionRunner) {
            ctx.adb.executeCrawlBacktrack()
        } else {
            ctx.adb.run(listOf("shell", "input", "keyevent", "4"))
        }
        if (backRes.exitCode != 0) logWarn("KEYCODE_BACK failed (exit=${backRes.exitCode}) from ${stateHash.take(8)}")
        return AutonomousCrawlerEngine.DispatchAttempt(
            pending = AutonomousCrawlerEngine.PendingAction(
                stateHash,
                targetStateHash,
                AutonomousCrawlerEngine.ACTION_BACKTRACK,
                AutonomousCrawlerEngine.KEYCODE_BACK_ID
            ),
            isFailure = backRes.exitCode != 0,
            initialFailureReason = AutonomousCrawlerEngine.ACTION_BACKTRACK_FAILED
        )
    }

    fun executeElementActionWithMeta(
        ctx: AutonomousCrawlerEngine.ExplorationContext,
        session: AutonomousCrawlerEngine.CrawlSessionState,
        snapshot: AutonomousCrawlerEngine.ParsedAuditSnapshot,
        element: CrawlElement,
        options: AutonomousCrawlerEngine.RetryActionOptions,
        logWarn: (String) -> Unit
    ): AutonomousCrawlerEngine.DispatchAttempt {
        if (ctx.adb is SemanticCrawlActionRunner) {
            return executeSemanticElementAction(ctx, session, element, options)
        }
        if (element.hasScrollBy) {
            return executeScrollAction(ctx, session, snapshot, element, options, logWarn)
        }
        return executeAdbTapOrInput(ctx, session, snapshot, element, options, logWarn)
    }

    private fun executeAdbTapOrInput(
        ctx: AutonomousCrawlerEngine.ExplorationContext,
        session: AutonomousCrawlerEngine.CrawlSessionState,
        snapshot: AutonomousCrawlerEngine.ParsedAuditSnapshot,
        element: CrawlElement,
        options: AutonomousCrawlerEngine.RetryActionOptions,
        logWarn: (String) -> Unit
    ): AutonomousCrawlerEngine.DispatchAttempt {
        val sampleInput = resolveEditableSampleInput(session, element, options.fixedSampleInput)
        val safeDensity = CrawlSnapshotParser.normalizeDensity(snapshot.density)
        val cx = element.centerX(safeDensity, screenPx(snapshot.screenWidthDp, safeDensity))
        val cy = element.centerY(safeDensity, screenPx(snapshot.screenHeightDp, safeDensity))
        val tapRes = ctx.adb.run(listOf("shell", "input", "tap", cx.toString(), cy.toString()))
        if (tapRes.exitCode != 0) {
            logWarn("Tap failed (exit=${tapRes.exitCode}) on '${element.id}' at ($cx,$cy)")
            return AutonomousCrawlerEngine.DispatchAttempt(
                pending = AutonomousCrawlerEngine.PendingAction(
                    session.currentStateHash,
                    null,
                    AutonomousCrawlerEngine.ACTION_TAP_FAILED,
                    element.id,
                    elementKey = element.uniqueKey()
                ),
                sampleInput = sampleInput,
                isFailure = true,
                initialFailureReason = options.initialFailureReason.ifEmpty { AutonomousCrawlerEngine.ACTION_TAP_FAILED }
            )
        }
        if (sampleInput != null) {
            return executeAdbInputAfterTap(ctx, session, element, sampleInput, options.initialFailureReason)
        }
        return AutonomousCrawlerEngine.DispatchAttempt(
            pending = AutonomousCrawlerEngine.PendingAction(
                session.currentStateHash,
                null,
                AutonomousCrawlerEngine.ACTION_TAP,
                element.id,
                elementKey = element.uniqueKey()
            ),
            isFailure = false,
            initialFailureReason = options.initialFailureReason
        )
    }

    private fun resolveEditableSampleInput(
        session: AutonomousCrawlerEngine.CrawlSessionState,
        element: CrawlElement,
        fixedSampleInput: String?
    ): String? {
        if (!element.isEditable && !element.isInputField) return null
        return fixedSampleInput
            ?: InputMutationGenerator.sampleValue(AutonomousCrawlerEngine.selectInputPartition(session.inputAttemptIndex++))
    }

    private fun executeAdbInputAfterTap(
        ctx: AutonomousCrawlerEngine.ExplorationContext,
        session: AutonomousCrawlerEngine.CrawlSessionState,
        element: CrawlElement,
        sampleInput: String,
        initialFailureReason: String
    ): AutonomousCrawlerEngine.DispatchAttempt {
        ctx.sleepFn(INPUT_FOCUS_DELAY_MS)
        val applied = ctx.adbClient.sendInputText(sampleInput, clearFirst = true)
        val retryableSkip = !applied && !ctx.adbClient.lastInputSkippedByCapability
        return AutonomousCrawlerEngine.DispatchAttempt(
            pending = AutonomousCrawlerEngine.PendingAction(
                fromHash = session.currentStateHash,
                targetStateHash = null,
                actionType = if (applied) AutonomousCrawlerEngine.ACTION_INPUT else AutonomousCrawlerEngine.ACTION_INPUT_SKIPPED,
                elementId = element.id,
                inputValue = sampleInput,
                elementKey = element.uniqueKey()
            ),
            sampleInput = sampleInput,
            isFailure = retryableSkip,
            initialFailureReason = initialFailureReason.ifEmpty { AutonomousCrawlerEngine.ACTION_INPUT_SKIPPED },
            inputSent = true,
            previousText = element.text
        )
    }

    private fun executeSemanticElementAction(
        ctx: AutonomousCrawlerEngine.ExplorationContext,
        session: AutonomousCrawlerEngine.CrawlSessionState,
        element: CrawlElement,
        options: AutonomousCrawlerEngine.RetryActionOptions
    ): AutonomousCrawlerEngine.DispatchAttempt = if (element.hasScrollBy) {
        executeSemanticScroll(ctx, session, element, options)
    } else {
        executeSemanticTapOrInput(ctx, session, element, options)
    }

    private fun executeSemanticScroll(
        ctx: AutonomousCrawlerEngine.ExplorationContext,
        session: AutonomousCrawlerEngine.CrawlSessionState,
        element: CrawlElement,
        options: AutonomousCrawlerEngine.RetryActionOptions
    ): AutonomousCrawlerEngine.DispatchAttempt {
        val runner = ctx.adb as SemanticCrawlActionRunner
        if (options.countScrollAttempt) {
            val attempts = (session.scrollAttemptsPerState[session.currentStateHash] ?: 0) + 1
            session.scrollAttemptsPerState[session.currentStateHash] = attempts
        }
        val res = runner.executeCrawlAction(element, minTouchTargetDp = ctx.config.minTouchTargetDp)
        val ok = res.exitCode == 0
        val actionType = if (ok) AutonomousCrawlerEngine.ACTION_SCROLL else AutonomousCrawlerEngine.ACTION_SCROLL_FAILED
        return AutonomousCrawlerEngine.DispatchAttempt(
            pending = AutonomousCrawlerEngine.PendingAction(
                session.currentStateHash,
                null,
                actionType,
                element.id,
                elementKey = element.uniqueKey()
            ),
            isFailure = !ok,
            initialFailureReason = options.initialFailureReason.ifEmpty { AutonomousCrawlerEngine.ACTION_SCROLL_FAILED }
        )
    }

    private fun executeSemanticTapOrInput(
        ctx: AutonomousCrawlerEngine.ExplorationContext,
        session: AutonomousCrawlerEngine.CrawlSessionState,
        element: CrawlElement,
        options: AutonomousCrawlerEngine.RetryActionOptions
    ): AutonomousCrawlerEngine.DispatchAttempt {
        val runner = ctx.adb as SemanticCrawlActionRunner
        val sampleInput = resolveEditableSampleInput(session, element, options.fixedSampleInput)
        val res = runner.executeCrawlAction(element, sampleInput, ctx.config.minTouchTargetDp)
        val ok = res.exitCode == 0
        val actionType = when {
            !ok -> AutonomousCrawlerEngine.ACTION_TAP_FAILED
            sampleInput != null -> AutonomousCrawlerEngine.ACTION_INPUT
            else -> AutonomousCrawlerEngine.ACTION_TAP
        }
        return AutonomousCrawlerEngine.DispatchAttempt(
            pending = AutonomousCrawlerEngine.PendingAction(
                fromHash = session.currentStateHash,
                targetStateHash = null,
                actionType = actionType,
                elementId = element.id,
                inputValue = sampleInput,
                elementKey = element.uniqueKey()
            ),
            sampleInput = sampleInput,
            isFailure = !ok,
            initialFailureReason = options.initialFailureReason.ifEmpty { AutonomousCrawlerEngine.ACTION_TAP_FAILED },
            inputSent = sampleInput != null,
            previousText = element.text
        )
    }

    private fun executeScrollAction(
        ctx: AutonomousCrawlerEngine.ExplorationContext,
        session: AutonomousCrawlerEngine.CrawlSessionState,
        snapshot: AutonomousCrawlerEngine.ParsedAuditSnapshot,
        element: CrawlElement,
        options: AutonomousCrawlerEngine.RetryActionOptions,
        logWarn: (String) -> Unit
    ): AutonomousCrawlerEngine.DispatchAttempt {
        val swipe = computeScrollSwipeEndpoints(snapshot, element)
        if (options.countScrollAttempt) {
            val attempts = (session.scrollAttemptsPerState[session.currentStateHash] ?: 0) + 1
            session.scrollAttemptsPerState[session.currentStateHash] = attempts
        }

        val res = ctx.adb.run(
            listOf("shell", "input", "swipe", swipe.cx.toString(), swipe.startY.toString(), swipe.cx.toString(), swipe.endY.toString(), "300")
        )
        if (res.exitCode != 0) {
            logWarn("Scroll swipe failed (exit=${res.exitCode}) on '${element.id}' at (${swipe.cx},${swipe.startY})->(${swipe.cx},${swipe.endY})")
            return AutonomousCrawlerEngine.DispatchAttempt(
                pending = AutonomousCrawlerEngine.PendingAction(
                    session.currentStateHash,
                    null,
                    AutonomousCrawlerEngine.ACTION_SCROLL_FAILED,
                    element.id,
                    elementKey = element.uniqueKey()
                ),
                isFailure = true,
                initialFailureReason = options.initialFailureReason.ifEmpty { AutonomousCrawlerEngine.ACTION_SCROLL_FAILED }
            )
        }
        return AutonomousCrawlerEngine.DispatchAttempt(
            pending = AutonomousCrawlerEngine.PendingAction(
                session.currentStateHash,
                null,
                AutonomousCrawlerEngine.ACTION_SCROLL,
                element.id,
                elementKey = element.uniqueKey()
            ),
            isFailure = false,
            initialFailureReason = options.initialFailureReason
        )
    }

    private fun computeScrollSwipeEndpoints(
        snapshot: AutonomousCrawlerEngine.ParsedAuditSnapshot,
        element: CrawlElement
    ): ScrollSwipeEndpoints {
        val safeDensity = CrawlSnapshotParser.normalizeDensity(snapshot.density)
        val maxWidthPx = screenPx(snapshot.screenWidthDp, safeDensity)
        val maxHeightPx = screenPx(snapshot.screenHeightDp, safeDensity)
        val cx = element.centerX(safeDensity, maxWidthPx)
        val (containerTopPx, containerBottomPx) = clampVerticalBounds(element, safeDensity, maxHeightPx)
        val containerHeightPx = (containerBottomPx - containerTopPx).coerceAtLeast(1)
        var startY = (containerTopPx + (containerHeightPx * 0.8f)).roundToInt()
        var endY = (containerTopPx + (containerHeightPx * 0.2f)).roundToInt()
        if (startY == endY) {
            startY = if (maxHeightPx != null && maxHeightPx > 0) minOf(containerBottomPx, maxHeightPx - 1) else containerBottomPx
            endY = containerTopPx
        }
        if (maxHeightPx != null && maxHeightPx > 0) {
            startY = startY.coerceIn(0, maxHeightPx - 1)
            endY = endY.coerceIn(0, maxHeightPx - 1)
        }
        return ScrollSwipeEndpoints(cx, startY, endY)
    }

    private fun clampVerticalBounds(element: CrawlElement, safeDensity: Float, maxHeightPx: Int?): Pair<Int, Int> {
        val rawTopPx = (element.topDp * safeDensity).roundToInt()
        val rawBottomPx = ((element.topDp + element.heightDp) * safeDensity).roundToInt()
        val topPx = if (maxHeightPx != null && maxHeightPx > 0) {
            rawTopPx.coerceIn(0, (maxHeightPx - 1).coerceAtLeast(0))
        } else {
            rawTopPx.coerceAtLeast(0)
        }
        val bottomPx = if (maxHeightPx != null && maxHeightPx > 0) {
            rawBottomPx.coerceIn(topPx + 1, maxHeightPx)
        } else {
            rawBottomPx.coerceAtLeast(topPx + 1)
        }
        return topPx to bottomPx
    }

    private fun screenPx(dp: Int, density: Float): Int? =
        if (dp > 0) (dp * density).roundToInt().takeIf { it > 0 } else null
}
