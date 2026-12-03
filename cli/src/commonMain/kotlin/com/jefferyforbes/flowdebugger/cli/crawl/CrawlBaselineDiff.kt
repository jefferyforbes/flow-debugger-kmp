package com.jefferyforbes.flowdebugger.cli.crawl

import com.jefferyforbes.flowdebugger.cli.SafeJson
import com.jefferyforbes.flowdebugger.cli.platform.CompareFiles
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

/**
 * Loads, validates, and diffs a baseline [CrawlResult] state graph against a current crawl run
 * to detect newly unreachable screens, dead-end transitions, and accessibility/layout regressions.
 */
internal object CrawlBaselineDiff {

    private val lenientJson = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    private val NON_NAVIGABLE_ACTIONS = setOf("tap_failed", "scroll_failed", "input_skipped")
    private val FAILED_ACTIONS = setOf("tap_failed", "scroll_failed")

    private data class StructuralKey(
        val structuralHash: String,
        val activity: String,
        val canonicalEnv: String
    )

    private data class ScreenMatching(
        val baseToCurr: Map<String, String>,
        val currToBase: Map<String, String>
    )

    private class DiffContext(
        val baseGraph: CrawlStateGraph,
        val currGraph: CrawlStateGraph,
        val matching: ScreenMatching,
        val minTouchTargetDp: Int
    ) {
        val reachableBase: Set<String> = computeReachable(baseGraph)
        val reachableCurr: Set<String> = computeReachable(currGraph)
        val currOutByFrom: Map<String, List<CrawlTransition>> = currGraph.transitions.groupBy { it.fromHash }
        val unreachableScreens = mutableListOf<ScreenDiffEntry>()
        val newScreens = mutableListOf<ScreenDiffEntry>()
        val deadEndTransitions = mutableListOf<TransitionDiffEntry>()
        val newViolations = mutableListOf<ViolationDiffEntry>()
        val fixedViolations = mutableListOf<ViolationDiffEntry>()
        val seenTransitionKeys = HashSet<String>()
        val handledFailedKeys = HashSet<String>()
        val statesWithDeadEnds = HashSet<String>()
        var unchangedScreensCount: Int = 0
        var structurallyMatchedScreensCount: Int = 0

        fun recordTransition(entry: TransitionDiffEntry) {
            val dedupKey = "${entry.fromHash}|${entry.actionType}|${entry.targetElementId}|${entry.reason}"
            if (seenTransitionKeys.add(dedupKey)) {
                deadEndTransitions.add(entry)
                statesWithDeadEnds.add(entry.fromHash)
            }
        }
    }

    fun loadBaseline(path: String): Pair<CrawlResult?, String?> {
        if (path.isBlank()) {
            return null to "Baseline path must not be blank."
        }
        val raw = CompareFiles.read(path)
            ?: return null to "Unable to read baseline crawl JSON at '$path'."
        if (raw.isBlank()) {
            return null to "Baseline crawl JSON at '$path' is empty."
        }
        val (parsed, err) = parseBaseline(raw)
        if (parsed == null) {
            return null to "Invalid baseline crawl JSON at '$path': ${err ?: "unable to parse"}"
        }
        return parsed to null
    }

    fun parseBaseline(rawJson: String): Pair<CrawlResult?, String?> {
        val rootObj = SafeJson.parseObjectOrNull(rawJson)
            ?: return null to "Expected a JSON object representing a CrawlResult or crawl envelope."
        val targetObj = when {
            "graph" in rootObj -> rootObj
            "crawl" in rootObj -> {
                val inner = SafeJson.objOrNull(rootObj["crawl"])
                    ?: return null to "'crawl' field must be a JSON object."
                if ("graph" !in inner) {
                    return null to "'crawl' object is missing required 'graph' field."
                }
                inner
            }
            else -> return null to "Missing required 'graph' field in baseline JSON."
        }
        if (SafeJson.objOrNull(targetObj["graph"]) == null) {
            return null to "'graph' field must be a JSON object."
        }
        return try {
            lenientJson.decodeFromJsonElement(CrawlResult.serializer(), targetObj) to null
        } catch (e: SerializationException) {
            null to (e.message ?: "Malformed CrawlResult JSON.")
        } catch (e: IllegalArgumentException) {
            null to (e.message ?: "Invalid CrawlResult JSON.")
        }
    }

    fun compare(
        baseline: CrawlResult,
        current: CrawlResult,
        minTouchTargetDp: Int = 48
    ): CrawlBaselineDiffResult {
        val matching = matchScreens(baseline.graph, current.graph)
        val ctx = DiffContext(baseline.graph, current.graph, matching, minTouchTargetDp)

        collectBaselineScreenDiffs(ctx)
        collectNewCurrentScreens(ctx)
        collectLostBaselineTransitions(ctx)
        collectNewFailedTransitions(ctx)
        collectNewlyTerminalStates(ctx)
        collectAllViolations(ctx)

        val hasRegressions = ctx.unreachableScreens.isNotEmpty() ||
            ctx.deadEndTransitions.isNotEmpty() ||
            ctx.newViolations.isNotEmpty()

        return CrawlBaselineDiffResult(
            unreachableScreens = ctx.unreachableScreens,
            deadEndTransitions = ctx.deadEndTransitions,
            newViolations = ctx.newViolations,
            fixedViolations = ctx.fixedViolations,
            newScreens = ctx.newScreens,
            unchangedScreensCount = ctx.unchangedScreensCount,
            structurallyMatchedScreensCount = ctx.structurallyMatchedScreensCount,
            hasRegressions = hasRegressions
        )
    }

    private fun matchScreens(baseGraph: CrawlStateGraph, currGraph: CrawlStateGraph): ScreenMatching {
        val baseToCurr = LinkedHashMap<String, String>()
        val currToBase = LinkedHashMap<String, String>()

        for (currHash in currGraph.nodes.keys) {
            if (currHash in baseGraph.nodes) {
                baseToCurr[currHash] = currHash
                currToBase[currHash] = currHash
            }
        }

        val baseUnmatched = groupUnmatchedByStructure(baseGraph.nodes.values, baseToCurr.keys)
        val currUnmatched = groupUnmatchedByStructure(currGraph.nodes.values, currToBase.keys)
        for ((key, baseList) in baseUnmatched) {
            val currList = currUnmatched[key] ?: continue
            val count = minOf(baseList.size, currList.size)
            for (i in 0 until count) {
                val bHash = baseList[i].hash
                val cHash = currList[i].hash
                baseToCurr[bHash] = cHash
                currToBase[cHash] = bHash
            }
        }
        return ScreenMatching(baseToCurr, currToBase)
    }

    private fun groupUnmatchedByStructure(
        nodes: Collection<CrawlStateNode>,
        matchedHashes: Set<String>
    ): Map<StructuralKey, List<CrawlStateNode>> {
        val grouped = LinkedHashMap<StructuralKey, MutableList<CrawlStateNode>>()
        for (node in nodes) {
            if (node.hash in matchedHashes) continue
            val key = StructuralKey(
                structuralHash = effectiveStructuralHash(node),
                activity = node.activityName,
                canonicalEnv = canonicalEnv(node.environment)
            )
            grouped.getOrPut(key) { mutableListOf() }.add(node)
        }
        for (bucket in grouped.values) {
            bucket.sortBy { it.hash }
        }
        return grouped
    }

    private fun computeReachable(graph: CrawlStateGraph): Set<String> {
        val roots = findRootHashes(graph)
        if (roots.isEmpty()) return emptySet()

        val adj = HashMap<String, MutableList<String>>()
        for (t in graph.transitions) {
            if (isNavigableEdge(t, graph)) {
                adj.getOrPut(t.fromHash) { mutableListOf() }.add(t.toHash)
            }
        }

        val visited = LinkedHashSet<String>()
        val queue = ArrayDeque<String>()
        for (root in roots) {
            if (visited.add(root)) {
                queue.addLast(root)
            }
        }
        while (queue.isNotEmpty()) {
            val curr = queue.removeFirst()
            for (next in adj[curr].orEmpty()) {
                if (visited.add(next)) {
                    queue.addLast(next)
                }
            }
        }
        return visited
    }

    private fun findRootHashes(graph: CrawlStateGraph): List<String> {
        if (graph.nodes.isEmpty()) return emptyList()
        val byEnv = LinkedHashMap<String, MutableList<CrawlStateNode>>()
        for (node in graph.nodes.values) {
            byEnv.getOrPut(canonicalEnv(node.environment)) { mutableListOf() }.add(node)
        }
        return byEnv.values.map { group ->
            group.firstOrNull { it.id == "state_0" }?.hash ?: group.first().hash
        }
    }

    private fun collectBaselineScreenDiffs(ctx: DiffContext) {
        for (bNode in ctx.baseGraph.nodes.values) {
            val matchedCurrHash = ctx.matching.baseToCurr[bNode.hash]
            if (matchedCurrHash == null) {
                ctx.unreachableScreens.add(toScreenEntry(bNode, reason = "missing_from_current", matchedHash = null))
                continue
            }
            val cNode = ctx.currGraph.nodes[matchedCurrHash] ?: continue
            if (matchedCurrHash !in ctx.reachableCurr && bNode.hash in ctx.reachableBase) {
                ctx.unreachableScreens.add(
                    ScreenDiffEntry(
                        hash = bNode.hash,
                        structuralHash = effectiveStructuralHash(bNode),
                        activity = bNode.activityName,
                        environment = bNode.environment,
                        reason = "unreachable_from_root",
                        matchedHash = matchedCurrHash,
                        touchTargetViolationsCount = cNode.touchTargetViolationsCount,
                        layoutDefectsCount = cNode.layoutDefectsCount
                    )
                )
            } else if (bNode.hash == matchedCurrHash) {
                ctx.unchangedScreensCount++
            } else {
                ctx.structurallyMatchedScreensCount++
            }
        }
    }

    private fun collectNewCurrentScreens(ctx: DiffContext) {
        for (cNode in ctx.currGraph.nodes.values) {
            if (cNode.hash in ctx.matching.currToBase) continue
            val reason = if (cNode.hash in ctx.reachableCurr) "new_screen" else "unreachable_from_root"
            val entry = toScreenEntry(cNode, reason = reason, matchedHash = null)
            if (reason == "new_screen") {
                ctx.newScreens.add(entry)
            } else {
                ctx.unreachableScreens.add(entry)
            }
        }
    }

    private fun collectLostBaselineTransitions(ctx: DiffContext) {
        for (bt in ctx.baseGraph.transitions) {
            if (!isForwardAction(bt.actionType)) continue
            val currFromHash = ctx.matching.baseToCurr[bt.fromHash] ?: continue
            val currOut = ctx.currOutByFrom[currFromHash].orEmpty()
            val fromActivity = ctx.currGraph.getNode(currFromHash)?.activityName.orEmpty()

            if (bt.fromHash != bt.toHash) {
                evaluateNonSelfLoopBaselineTransition(bt, currFromHash, fromActivity, ctx)
            } else {
                val failedEdge = findMatchingFailedEdge(currOut, bt.actionType, bt.targetElementId)
                if (failedEdge != null) {
                    recordFailedTransition(failedEdge, fromActivity, bt.targetElementKey, ctx)
                }
            }
        }
    }

    private fun evaluateNonSelfLoopBaselineTransition(
        bt: CrawlTransition,
        currFromHash: String,
        fromActivity: String,
        ctx: DiffContext
    ) {
        val currOut = ctx.currOutByFrom[currFromHash].orEmpty()
        val sameAction = currOut.filter {
            it.actionType.equals(bt.actionType, ignoreCase = true) && it.targetElementId == bt.targetElementId
        }
        val hasProgress = sameAction.any { it.toHash != it.fromHash && ctx.currGraph.hasNode(it.toHash) }
        if (hasProgress) return

        val failedEdge = findMatchingFailedEdge(currOut, bt.actionType, bt.targetElementId)
        if (failedEdge != null) {
            recordFailedTransition(failedEdge, fromActivity, bt.targetElementKey, ctx)
            return
        }
        val isNoop = sameAction.any { it.toHash == it.fromHash }
        ctx.recordTransition(
            TransitionDiffEntry(
                fromHash = currFromHash,
                toHash = if (isNoop) currFromHash else null,
                fromActivity = fromActivity,
                actionType = bt.actionType,
                targetElementId = bt.targetElementId,
                targetElementKey = bt.targetElementKey,
                reason = if (isNoop) "transition_became_noop" else "missing_transition"
            )
        )
    }

    private fun findMatchingFailedEdge(
        currOut: List<CrawlTransition>,
        baseActionType: String,
        targetElementId: String
    ): CrawlTransition? {
        val expectedFail = when (baseActionType.lowercase()) {
            "tap" -> "tap_failed"
            "scroll" -> "scroll_failed"
            else -> null
        }
        return currOut.firstOrNull { ct ->
            val ctLower = ct.actionType.lowercase()
            ct.targetElementId == targetElementId &&
                ctLower in FAILED_ACTIONS &&
                (expectedFail == null || ctLower == expectedFail)
        }
    }

    private fun recordFailedTransition(
        failedEdge: CrawlTransition,
        fromActivity: String,
        fallbackKey: String?,
        ctx: DiffContext
    ) {
        val failKey = "${failedEdge.fromHash}|${failedEdge.actionType.lowercase()}|${failedEdge.targetElementId}"
        ctx.handledFailedKeys.add(failKey)
        ctx.recordTransition(
            TransitionDiffEntry(
                fromHash = failedEdge.fromHash,
                toHash = failedEdge.toHash,
                fromActivity = fromActivity,
                actionType = failedEdge.actionType,
                targetElementId = failedEdge.targetElementId,
                targetElementKey = failedEdge.targetElementKey ?: fallbackKey,
                reason = "failed_transition"
            )
        )
    }

    private fun collectNewFailedTransitions(ctx: DiffContext) {
        val baseFailedSet = ctx.baseGraph.transitions
            .filter { it.actionType.lowercase() in FAILED_ACTIONS }
            .mapTo(HashSet()) { "${it.fromHash}|${it.actionType.lowercase()}|${it.targetElementId}" }

        for (ct in ctx.currGraph.transitions) {
            val actionLower = ct.actionType.lowercase()
            if (actionLower !in FAILED_ACTIONS) continue
            val handledKey = "${ct.fromHash}|$actionLower|${ct.targetElementId}"
            if (handledKey in ctx.handledFailedKeys) continue

            val baseFrom = ctx.matching.currToBase[ct.fromHash]
            if (baseFrom != null && "$baseFrom|$actionLower|${ct.targetElementId}" in baseFailedSet) {
                continue
            }
            val fromActivity = ctx.currGraph.getNode(ct.fromHash)?.activityName.orEmpty()
            ctx.recordTransition(
                TransitionDiffEntry(
                    fromHash = ct.fromHash,
                    toHash = ct.toHash,
                    fromActivity = fromActivity,
                    actionType = ct.actionType,
                    targetElementId = ct.targetElementId,
                    targetElementKey = ct.targetElementKey,
                    reason = "failed_transition"
                )
            )
        }
    }

    private fun collectNewlyTerminalStates(ctx: DiffContext) {
        val baseForwardFrom = ctx.baseGraph.transitions
            .filter { isForwardAction(it.actionType) }
            .mapTo(HashSet()) { it.fromHash }
        val currForwardFrom = ctx.currGraph.transitions
            .filter { isForwardAction(it.actionType) }
            .mapTo(HashSet()) { it.fromHash }

        for ((baseHash, currHash) in ctx.matching.baseToCurr) {
            if (currHash in ctx.statesWithDeadEnds) continue
            val bNode = ctx.baseGraph.nodes[baseHash] ?: continue
            val cNode = ctx.currGraph.nodes[currHash] ?: continue
            val lostAllForward = baseHash in baseForwardFrom && currHash !in currForwardFrom
            val terminalFlagFlipped = cNode.isTerminal && !bNode.isTerminal
            if (lostAllForward || terminalFlagFlipped) {
                ctx.recordTransition(
                    TransitionDiffEntry(
                        fromHash = currHash,
                        toHash = null,
                        fromActivity = cNode.activityName,
                        actionType = "terminal_state",
                        targetElementId = "*",
                        targetElementKey = null,
                        reason = "became_terminal"
                    )
                )
            }
        }
    }

    private fun collectAllViolations(ctx: DiffContext) {
        for ((baseHash, currHash) in ctx.matching.baseToCurr) {
            val bNode = ctx.baseGraph.nodes[baseHash] ?: continue
            val cNode = ctx.currGraph.nodes[currHash] ?: continue
            diffMatchedNodeViolations(bNode, cNode, ctx)
        }
        for (cNode in ctx.currGraph.nodes.values) {
            if (cNode.hash !in ctx.matching.currToBase) {
                collectUnmatchedCurrentViolations(cNode, ctx)
            }
        }
    }

    private fun diffMatchedNodeViolations(
        bNode: CrawlStateNode,
        cNode: CrawlStateNode,
        ctx: DiffContext
    ) {
        val cStruct = effectiveStructuralHash(cNode)
        val baseMap = indexStateTouchViolations(bNode)
        val currMap = indexStateTouchViolations(cNode)
        var elementNewCount = 0
        var elementFixedCount = 0

        for ((key, cElem) in currMap) {
            val bElem = baseMap[key]
            if (bElem == null) {
                elementNewCount++
                val detail = "New touch target violation ${cElem.widthDp}x${cElem.heightDp}dp (< ${ctx.minTouchTargetDp}dp)"
                ctx.newViolations.add(touchViolationEntry("touch_target", cNode, cElem, detail))
            } else if (ctx.minTouchTargetDp > 0 && touchDeficit(cElem, ctx.minTouchTargetDp) > touchDeficit(bElem, ctx.minTouchTargetDp)) {
                val detail = "Touch target shrank from ${bElem.widthDp}x${bElem.heightDp}dp to ${cElem.widthDp}x${cElem.heightDp}dp"
                ctx.newViolations.add(touchViolationEntry("touch_target_worsened", cNode, cElem, detail))
            }
        }

        for ((key, bElem) in baseMap) {
            if (key !in currMap) {
                elementFixedCount++
                ctx.fixedViolations.add(
                    touchViolationEntry("touch_target", cNode, bElem, "Touch target violation fixed (${bElem.widthDp}x${bElem.heightDp}dp)")
                )
            }
        }

        appendTouchCountDeltas(bNode, cNode, elementNewCount to elementFixedCount, ctx)
        appendLayoutDefectCountDeltas(bNode, cNode, cStruct, ctx)
    }

    private fun appendTouchCountDeltas(
        bNode: CrawlStateNode,
        cNode: CrawlStateNode,
        enumeratedCounts: Pair<Int, Int>,
        ctx: DiffContext
    ) {
        val (elementNewCount, elementFixedCount) = enumeratedCounts
        val cStruct = effectiveStructuralHash(cNode)
        val touchIncrease = cNode.touchTargetViolationsCount - bNode.touchTargetViolationsCount
        if (touchIncrease > elementNewCount) {
            ctx.newViolations.add(
                ViolationDiffEntry(
                    kind = "touch_target_count_increase",
                    stateHash = cNode.hash,
                    structuralHash = cStruct,
                    activity = cNode.activityName,
                    baselineCount = bNode.touchTargetViolationsCount,
                    currentCount = cNode.touchTargetViolationsCount,
                    detail = "Touch target violations increased from ${bNode.touchTargetViolationsCount} to ${cNode.touchTargetViolationsCount}"
                )
            )
        }
        val touchDecrease = bNode.touchTargetViolationsCount - cNode.touchTargetViolationsCount
        if (touchDecrease > elementFixedCount) {
            ctx.fixedViolations.add(
                ViolationDiffEntry(
                    kind = "touch_target_count_decrease",
                    stateHash = cNode.hash,
                    structuralHash = cStruct,
                    activity = cNode.activityName,
                    baselineCount = bNode.touchTargetViolationsCount,
                    currentCount = cNode.touchTargetViolationsCount,
                    detail = "Touch target violations decreased from ${bNode.touchTargetViolationsCount} to ${cNode.touchTargetViolationsCount}"
                )
            )
        }
    }

    private fun appendLayoutDefectCountDeltas(
        bNode: CrawlStateNode,
        cNode: CrawlStateNode,
        cStruct: String,
        ctx: DiffContext
    ) {
        if (cNode.layoutDefectsCount > bNode.layoutDefectsCount) {
            ctx.newViolations.add(
                ViolationDiffEntry(
                    kind = "layout_defect_count_increase",
                    stateHash = cNode.hash,
                    structuralHash = cStruct,
                    activity = cNode.activityName,
                    baselineCount = bNode.layoutDefectsCount,
                    currentCount = cNode.layoutDefectsCount,
                    detail = "Layout defects increased from ${bNode.layoutDefectsCount} to ${cNode.layoutDefectsCount}"
                )
            )
        } else if (cNode.layoutDefectsCount < bNode.layoutDefectsCount) {
            ctx.fixedViolations.add(
                ViolationDiffEntry(
                    kind = "layout_defect_count_decrease",
                    stateHash = cNode.hash,
                    structuralHash = cStruct,
                    activity = cNode.activityName,
                    baselineCount = bNode.layoutDefectsCount,
                    currentCount = cNode.layoutDefectsCount,
                    detail = "Layout defects decreased from ${bNode.layoutDefectsCount} to ${cNode.layoutDefectsCount}"
                )
            )
        }
    }

    private fun collectUnmatchedCurrentViolations(cNode: CrawlStateNode, ctx: DiffContext) {
        val cStruct = effectiveStructuralHash(cNode)
        val currViolations = indexStateTouchViolations(cNode)
        for (cElem in currViolations.values) {
            val detail = "Touch target violation on new screen ${cElem.widthDp}x${cElem.heightDp}dp (< ${ctx.minTouchTargetDp}dp)"
            ctx.newViolations.add(touchViolationEntry("touch_target", cNode, cElem, detail))
        }
        if (cNode.touchTargetViolationsCount > currViolations.size) {
            ctx.newViolations.add(
                ViolationDiffEntry(
                    kind = "touch_target_count_increase",
                    stateHash = cNode.hash,
                    structuralHash = cStruct,
                    activity = cNode.activityName,
                    baselineCount = 0,
                    currentCount = cNode.touchTargetViolationsCount,
                    detail = "Touch target violations on new screen: ${cNode.touchTargetViolationsCount}"
                )
            )
        }
        if (cNode.layoutDefectsCount > 0) {
            ctx.newViolations.add(
                ViolationDiffEntry(
                    kind = "layout_defect",
                    stateHash = cNode.hash,
                    structuralHash = cStruct,
                    activity = cNode.activityName,
                    baselineCount = 0,
                    currentCount = cNode.layoutDefectsCount,
                    detail = "Layout defects on new screen: ${cNode.layoutDefectsCount}"
                )
            )
        }
    }

    private fun touchViolationEntry(
        kind: String,
        node: CrawlStateNode,
        elem: CrawlElement,
        detail: String
    ): ViolationDiffEntry = ViolationDiffEntry(
        kind = kind,
        stateHash = node.hash,
        structuralHash = effectiveStructuralHash(node),
        activity = node.activityName,
        elementId = elem.id,
        elementClass = elem.className,
        widthDp = elem.widthDp,
        heightDp = elem.heightDp,
        detail = detail
    )

    private fun indexStateTouchViolations(node: CrawlStateNode): Map<String, CrawlElement> {
        val indexed = LinkedHashMap<String, CrawlElement>()
        val counts = HashMap<String, Int>()
        for (elem in node.interactiveElements) {
            if (elem.passes48dp) continue
            val baseKey = "${elem.id}|${elem.className}"
            val seq = (counts[baseKey] ?: 0) + 1
            counts[baseKey] = seq
            indexed["$baseKey#$seq"] = elem
        }
        return indexed
    }

    private fun touchDeficit(elem: CrawlElement, minTouchTargetDp: Int): Int {
        if (minTouchTargetDp <= 0) return 0
        val wDef = (minTouchTargetDp - elem.widthDp).coerceAtLeast(0)
        val hDef = (minTouchTargetDp - elem.heightDp).coerceAtLeast(0)
        return maxOf(wDef, hDef)
    }

    private fun toScreenEntry(
        node: CrawlStateNode,
        reason: String,
        matchedHash: String?
    ): ScreenDiffEntry = ScreenDiffEntry(
        hash = node.hash,
        structuralHash = effectiveStructuralHash(node),
        activity = node.activityName,
        environment = node.environment,
        reason = reason,
        matchedHash = matchedHash,
        touchTargetViolationsCount = node.touchTargetViolationsCount,
        layoutDefectsCount = node.layoutDefectsCount
    )

    private fun isNavigableEdge(t: CrawlTransition, graph: CrawlStateGraph): Boolean {
        val actionLower = t.actionType.lowercase()
        return t.actionType.isNotBlank() &&
            actionLower !in NON_NAVIGABLE_ACTIONS &&
            t.fromHash != t.toHash &&
            graph.hasNode(t.fromHash) &&
            graph.hasNode(t.toHash)
    }

    private fun isForwardAction(actionType: String): Boolean {
        val lower = actionType.lowercase()
        return actionType.isNotBlank() && lower !in NON_NAVIGABLE_ACTIONS && lower != "backtrack"
    }

    private fun canonicalEnv(environment: Map<String, String>): String =
        environment.entries.sortedBy { it.key }.joinToString("|") { (k, v) -> "$k=$v" }

    private fun effectiveStructuralHash(node: CrawlStateNode): String =
        node.structuralHash.ifBlank {
            StateFingerprintEngine.computeStructuralHash(
                activityName = node.activityName,
                screenWidthDp = node.screenWidthDp,
                screenHeightDp = node.screenHeightDp,
                elements = node.interactiveElements,
                environment = node.environment
            )
        }
}
