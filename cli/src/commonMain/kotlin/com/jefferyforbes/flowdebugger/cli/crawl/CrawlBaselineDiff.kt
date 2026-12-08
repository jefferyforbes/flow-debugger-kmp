package com.jefferyforbes.flowdebugger.cli.crawl

import com.jefferyforbes.flowdebugger.cli.SafeJson
import com.jefferyforbes.flowdebugger.cli.platform.CompareFiles
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/**
 * Loads, validates, and diffs a baseline [CrawlResult] state graph against a current crawl run
 * to detect newly unreachable screens, dead-end transitions, and accessibility/layout regressions.
 */
internal object CrawlBaselineDiff {

    private val lenientJson = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
    }

    private val NON_NAVIGABLE_ACTIONS = setOf("tap_failed", "scroll_failed", "input_skipped")
    private val FAILED_ACTIONS = setOf("tap_failed", "scroll_failed")

    private data class StructuralKey(
        val structuralHash: String,
        val activity: String,
        val canonicalEnv: String
    )

    private data class ActivityEnvKey(
        val activity: String,
        val canonicalEnv: String
    )

    private data class Phase3Candidate(
        val bHash: String,
        val cHash: String,
        val intersection: Int,
        val union: Int,
        val sameViewport: Boolean
    )

    private data class ScreenMatching(
        val baseToCurr: Map<String, String>,
        val currToBase: Map<String, String>
    )

    private class BaseFailedIndex(
        val exact: Set<String>,
        val quantized: Set<String>,
        val unkeyed: Set<String>,
        val byId: Set<String>
    )

    private class ElementBucketPairing(
        private val baseList: List<CrawlElement>,
        private val currList: List<CrawlElement>
    ) {
        private val matchedBaseForCurr = IntArray(currList.size) { -1 }
        private val usedBase = BooleanArray(baseList.size)

        fun runPass(predicate: (CrawlElement, CrawlElement) -> Boolean) {
            for (cIdx in currList.indices) {
                if (matchedBaseForCurr[cIdx] >= 0) continue
                val bIdx = findFirstUnusedMatch(currList[cIdx], predicate)
                if (bIdx >= 0) {
                    matchedBaseForCurr[cIdx] = bIdx
                    usedBase[bIdx] = true
                }
            }
        }

        private fun findFirstUnusedMatch(
            currElement: CrawlElement,
            predicate: (CrawlElement, CrawlElement) -> Boolean
        ): Int {
            for (bIdx in baseList.indices) {
                if (!usedBase[bIdx] && predicate(baseList[bIdx], currElement)) return bIdx
            }
            return -1
        }

        fun toPairs(): List<Pair<CrawlElement?, CrawlElement?>> {
            val pairs = ArrayList<Pair<CrawlElement?, CrawlElement?>>(currList.size + baseList.size)
            for (cIdx in currList.indices) {
                val bIdx = matchedBaseForCurr[cIdx]
                val bElem = if (bIdx >= 0) baseList[bIdx] else null
                pairs.add(bElem to currList[cIdx])
            }
            for (bIdx in baseList.indices) {
                if (!usedBase[bIdx]) {
                    pairs.add(baseList[bIdx] to null)
                }
            }
            return pairs
        }
    }

    private class DiffContext(
        val baseGraph: CrawlStateGraph,
        val currGraph: CrawlStateGraph,
        val matching: ScreenMatching,
        val minTouchTargetDp: Int
    ) {
        val reachableBase: Set<String> = computeReachable(baseGraph)
        val reachableCurr: Set<String> = computeReachable(currGraph)
        val currOutByFrom: Map<String, List<CrawlTransition>> = currGraph.transitions.groupBy { it.fromHash }
        val baseForwardCounts: Map<String, Int> = buildBaseForwardCounts(baseGraph)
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
            val targetKey = transitionTargetKey(entry.targetElementId, entry.targetElementKey)
            val dedupKey = "${entry.fromHash}|${entry.actionType.lowercase()}|$targetKey|${entry.reason}"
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
        val (targetObj, targetErr) = resolveBaselineTargetObject(rootObj)
        if (targetObj == null) return null to targetErr
        if (SafeJson.objOrNull(targetObj["graph"]) == null) {
            return null to "'graph' field must be a JSON object."
        }
        return decodeCrawlResult(targetObj)
    }

    private fun resolveBaselineTargetObject(rootObj: JsonObject): Pair<JsonObject?, String?> {
        if ("graph" in rootObj) return rootObj to null
        if ("crawl" !in rootObj) return null to "Missing required 'graph' field in baseline JSON."
        val inner = SafeJson.objOrNull(rootObj["crawl"])
            ?: return null to "'crawl' field must be a JSON object."
        if ("graph" !in inner) return null to "'crawl' object is missing required 'graph' field."
        return inner to null
    }

    private fun decodeCrawlResult(targetObj: JsonObject): Pair<CrawlResult?, String?> = try {
        lenientJson.decodeFromJsonElement(CrawlResult.serializer(), targetObj) to null
    } catch (e: SerializationException) {
        null to (e.message ?: "Malformed CrawlResult JSON.")
    } catch (e: IllegalArgumentException) {
        null to (e.message ?: "Invalid CrawlResult JSON.")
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
        matchUnmatchedByElementSimilarity(baseGraph, currGraph, baseToCurr, currToBase)
        return ScreenMatching(baseToCurr, currToBase)
    }

    private fun matchUnmatchedByElementSimilarity(
        baseGraph: CrawlStateGraph,
        currGraph: CrawlStateGraph,
        baseToCurr: MutableMap<String, String>,
        currToBase: MutableMap<String, String>
    ) {
        val baseByAct = groupUnmatchedByActivityEnv(baseGraph.nodes.values, baseToCurr.keys)
        val currByAct = groupUnmatchedByActivityEnv(currGraph.nodes.values, currToBase.keys)
        for ((key, baseList) in baseByAct) {
            val currList = currByAct[key] ?: continue
            val candidates = collectPhase3Candidates(baseList, currList)
            for (cand in candidates) {
                if (cand.bHash in baseToCurr || cand.cHash in currToBase) continue
                baseToCurr[cand.bHash] = cand.cHash
                currToBase[cand.cHash] = cand.bHash
            }
        }
    }

    private fun collectPhase3Candidates(
        baseList: List<CrawlStateNode>,
        currList: List<CrawlStateNode>
    ): List<Phase3Candidate> {
        val baseSigs = baseList.associate { it.hash to elementMultiset(it) }
        val currSigs = currList.associate { it.hash to elementMultiset(it) }
        val candidates = ArrayList<Phase3Candidate>()
        for (bNode in baseList) {
            if (bNode.interactiveElements.isEmpty()) continue
            val bMap = baseSigs.getValue(bNode.hash)
            for (cNode in currList) {
                scorePhase3Candidate(bNode, cNode, bMap, currSigs)?.let(candidates::add)
            }
        }
        candidates.sortWith(::comparePhase3Candidates)
        return candidates
    }

    private fun scorePhase3Candidate(
        bNode: CrawlStateNode,
        cNode: CrawlStateNode,
        bMap: Map<String, Int>,
        currSigs: Map<String, Map<String, Int>>
    ): Phase3Candidate? {
        val cSize = cNode.interactiveElements.size
        if (cSize == 0) return null
        val intersection = multisetIntersection(bMap, currSigs.getValue(cNode.hash))
        val union = bNode.interactiveElements.size + cSize - intersection
        if (intersection <= 0 || intersection * 2 < union) return null
        val sameVp = bNode.screenWidthDp == cNode.screenWidthDp &&
            bNode.screenHeightDp == cNode.screenHeightDp
        return Phase3Candidate(bNode.hash, cNode.hash, intersection, union, sameVp)
    }

    private fun comparePhase3Candidates(a: Phase3Candidate, b: Phase3Candidate): Int {
        val simCmp = (b.intersection.toLong() * a.union.toLong()).compareTo(
            a.intersection.toLong() * b.union.toLong()
        )
        if (simCmp != 0) return simCmp
        if (a.sameViewport != b.sameViewport) return if (a.sameViewport) -1 else 1
        val bCmp = a.bHash.compareTo(b.bHash)
        return if (bCmp != 0) bCmp else a.cHash.compareTo(b.cHash)
    }

    private fun groupUnmatchedByActivityEnv(
        nodes: Collection<CrawlStateNode>,
        matchedHashes: Set<String>
    ): Map<ActivityEnvKey, List<CrawlStateNode>> {
        val grouped = LinkedHashMap<ActivityEnvKey, MutableList<CrawlStateNode>>()
        for (node in nodes) {
            if (node.hash in matchedHashes || node.activityName.isBlank()) continue
            val key = ActivityEnvKey(
                activity = node.activityName,
                canonicalEnv = canonicalEnv(node.environment)
            )
            grouped.getOrPut(key) { mutableListOf() }.add(node)
        }
        return grouped
    }

    private fun elementMultiset(node: CrawlStateNode): Map<String, Int> {
        val counts = LinkedHashMap<String, Int>()
        for (elem in node.interactiveElements) {
            val sig = "${elem.id}|${elem.className}"
            counts[sig] = (counts[sig] ?: 0) + 1
        }
        return counts
    }

    private fun multisetIntersection(a: Map<String, Int>, b: Map<String, Int>): Int {
        var total = 0
        for ((sig, countA) in a) {
            val countB = b[sig] ?: continue
            total += minOf(countA, countB)
        }
        return total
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
        val adj = buildNavigableAdjacency(graph)
        val visited = LinkedHashSet<String>()
        val queue = ArrayDeque<String>()
        enqueueUnvisited(roots, visited, queue)
        while (queue.isNotEmpty()) {
            val curr = queue.removeFirst()
            enqueueUnvisited(adj[curr].orEmpty(), visited, queue)
        }
        return visited
    }

    private fun buildNavigableAdjacency(graph: CrawlStateGraph): Map<String, List<String>> {
        val adj = HashMap<String, MutableList<String>>()
        for (t in graph.transitions) {
            if (isNavigableEdge(t, graph)) {
                adj.getOrPut(t.fromHash) { mutableListOf() }.add(t.toHash)
            }
        }
        return adj
    }

    private fun enqueueUnvisited(
        hashes: Iterable<String>,
        visited: MutableSet<String>,
        queue: ArrayDeque<String>
    ) {
        for (hash in hashes) {
            if (visited.add(hash)) queue.addLast(hash)
        }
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
            val matchedCurr = filterMatchedTransitions(bt, currOut, ctx)
            val fromActivity = ctx.currGraph.getNode(currFromHash)?.activityName.orEmpty()

            if (bt.fromHash != bt.toHash) {
                evaluateNonSelfLoopBaselineTransition(bt, matchedCurr, currFromHash, ctx)
            } else {
                val failedEdge = matchedCurr.firstOrNull { it.actionType.lowercase() in FAILED_ACTIONS }
                if (failedEdge != null) {
                    recordFailedTransition(failedEdge, fromActivity, bt.targetElementKey, ctx)
                }
            }
        }
    }

    private fun evaluateNonSelfLoopBaselineTransition(
        bt: CrawlTransition,
        matchedCurr: List<CrawlTransition>,
        currFromHash: String,
        ctx: DiffContext
    ) {
        val fromActivity = ctx.currGraph.getNode(currFromHash)?.activityName.orEmpty()
        val sameAction = matchedCurr.filter { it.actionType.equals(bt.actionType, ignoreCase = true) }
        val hasProgress = sameAction.any { it.toHash != it.fromHash && ctx.currGraph.hasNode(it.toHash) }
        if (hasProgress) return

        val failedEdge = matchedCurr.firstOrNull { it.actionType.lowercase() in FAILED_ACTIONS }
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

    private fun filterMatchedTransitions(
        bt: CrawlTransition,
        currOut: List<CrawlTransition>,
        ctx: DiffContext
    ): List<CrawlTransition> {
        val actionLower = bt.actionType.lowercase()
        val expectedFail = expectedFailedAction(actionLower)
        val allCandidates = currOut.filter { ct ->
            ct.targetElementId == bt.targetElementId && isMatchingOrFailedAction(ct, bt.actionType, expectedFail)
        }
        val btKey = bt.targetElementKey?.takeIf { it.isNotBlank() } ?: return allCandidates
        matchTransitionsByElementKey(btKey, allCandidates)?.let { return it }
        val baseCount = ctx.baseForwardCounts["${bt.fromHash}|$actionLower|${bt.targetElementId}"] ?: 0
        return if (baseCount <= 1 && allCandidates.size == 1) allCandidates else emptyList()
    }

    private fun matchTransitionsByElementKey(
        btKey: String,
        allCandidates: List<CrawlTransition>
    ): List<CrawlTransition>? {
        val exact = allCandidates.filter { it.targetElementKey == btKey }
        if (exact.isNotEmpty()) return exact
        val btQuantized = quantizeElementKey(btKey)
        if (btQuantized != null) {
            val quantized = allCandidates.filter { candidate ->
                val key = candidate.targetElementKey
                !key.isNullOrBlank() && quantizeElementKey(key) == btQuantized
            }
            if (quantized.isNotEmpty()) return quantized
        }
        return allCandidates.filter { it.targetElementKey.isNullOrBlank() }.takeIf { it.isNotEmpty() }
    }

    private fun expectedFailedAction(actionLower: String): String? = when (actionLower) {
        "tap" -> "tap_failed"
        "scroll" -> "scroll_failed"
        else -> null
    }

    private fun isMatchingOrFailedAction(
        ct: CrawlTransition,
        baseActionType: String,
        expectedFail: String?
    ): Boolean {
        if (ct.actionType.equals(baseActionType, ignoreCase = true)) return true
        val ctLower = ct.actionType.lowercase()
        return ctLower in FAILED_ACTIONS && (expectedFail == null || ctLower == expectedFail)
    }

    private fun recordFailedTransition(
        failedEdge: CrawlTransition,
        fromActivity: String,
        fallbackKey: String?,
        ctx: DiffContext
    ) {
        val targetKey = transitionTargetKey(failedEdge.targetElementId, failedEdge.targetElementKey)
        val failKey = "${failedEdge.fromHash}|${failedEdge.actionType.lowercase()}|$targetKey"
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
        val baseFailed = buildBaseFailedIndex(ctx.baseGraph)

        for (ct in ctx.currGraph.transitions) {
            val actionLower = ct.actionType.lowercase()
            if (actionLower !in FAILED_ACTIONS) continue
            val targetKey = transitionTargetKey(ct.targetElementId, ct.targetElementKey)
            val handledKey = "${ct.fromHash}|$actionLower|$targetKey"
            if (handledKey in ctx.handledFailedKeys) continue

            val baseFrom = ctx.matching.currToBase[ct.fromHash]
            if (isBaselineFailedTransition(ct, baseFrom, baseFailed)) {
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

    private fun buildBaseFailedIndex(baseGraph: CrawlStateGraph): BaseFailedIndex {
        val exact = HashSet<String>()
        val quantized = HashSet<String>()
        val unkeyed = HashSet<String>()
        val byId = HashSet<String>()
        for (t in baseGraph.transitions) {
            val actionLower = t.actionType.lowercase()
            if (actionLower !in FAILED_ACTIONS) continue
            byId.add("${t.fromHash}|$actionLower|${t.targetElementId}")
            val key = t.targetElementKey?.takeIf { it.isNotBlank() }
            if (key == null) {
                unkeyed.add("${t.fromHash}|$actionLower|${t.targetElementId}")
            } else {
                exact.add("${t.fromHash}|$actionLower|$key")
                quantizeElementKey(key)?.let { quantized.add("${t.fromHash}|$actionLower|$it") }
            }
        }
        return BaseFailedIndex(exact, quantized, unkeyed, byId)
    }

    private fun isBaselineFailedTransition(
        ct: CrawlTransition,
        baseFrom: String?,
        baseFailed: BaseFailedIndex
    ): Boolean {
        if (baseFrom == null) return false
        val actionLower = ct.actionType.lowercase()
        val ctKey = ct.targetElementKey?.takeIf { it.isNotBlank() }
        if (ctKey == null) {
            return "$baseFrom|$actionLower|${ct.targetElementId}" in baseFailed.byId
        }
        if ("$baseFrom|$actionLower|$ctKey" in baseFailed.exact) return true
        val qKey = quantizeElementKey(ctKey)
        if (qKey != null && "$baseFrom|$actionLower|$qKey" in baseFailed.quantized) return true
        return "$baseFrom|$actionLower|${ct.targetElementId}" in baseFailed.unkeyed
    }

    private fun buildBaseForwardCounts(graph: CrawlStateGraph): Map<String, Int> {
        val counts = HashMap<String, Int>()
        for (t in graph.transitions) {
            if (!isForwardAction(t.actionType)) continue
            val key = "${t.fromHash}|${t.actionType.lowercase()}|${t.targetElementId}"
            counts[key] = (counts[key] ?: 0) + 1
        }
        return counts
    }

    private fun transitionTargetKey(targetElementId: String, targetElementKey: String?): String =
        targetElementKey?.takeIf { it.isNotBlank() } ?: targetElementId

    private fun quantizeElementKey(key: String): String? {
        val atIdx = key.lastIndexOf('@')
        if (atIdx <= 0 || atIdx >= key.length - 1) return null
        val prefix = key.substring(0, atIdx)
        val commaParts = key.substring(atIdx + 1).split(',')
        if (commaParts.size != 3) return null
        val left = commaParts[0].toIntOrNull() ?: return null
        val top = commaParts[1].toIntOrNull() ?: return null
        val sizeParts = commaParts[2].split('x')
        if (sizeParts.size != 2) return null
        val width = sizeParts[0].toIntOrNull() ?: return null
        val height = sizeParts[1].toIntOrNull() ?: return null
        val ql = StateFingerprintEngine.quantizeDp(left)
        val qt = StateFingerprintEngine.quantizeDp(top)
        val qw = StateFingerprintEngine.quantizeDp(width)
        val qh = StateFingerprintEngine.quantizeDp(height)
        return "$prefix@$ql,$qt,${qw}x$qh"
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

    private class TouchDeltaCounter(
        var newCount: Int = 0,
        var fixedCount: Int = 0
    )

    private fun diffMatchedNodeViolations(
        bNode: CrawlStateNode,
        cNode: CrawlStateNode,
        ctx: DiffContext
    ) {
        val cStruct = effectiveStructuralHash(cNode)
        val baseBuckets = bNode.interactiveElements.groupBy { "${it.id}|${it.className}" }
        val currBuckets = cNode.interactiveElements.groupBy { "${it.id}|${it.className}" }
        val allBucketKeys = LinkedHashSet<String>().apply {
            addAll(currBuckets.keys)
            addAll(baseBuckets.keys)
        }
        val counts = TouchDeltaCounter()

        for (bucketKey in allBucketKeys) {
            val pairs = pairBucketElements(baseBuckets[bucketKey].orEmpty(), currBuckets[bucketKey].orEmpty())
            for (pair in pairs) {
                evaluatePairedElementViolation(cNode, pair, counts, ctx)
            }
        }

        appendTouchCountDeltas(bNode, cNode, counts.newCount to counts.fixedCount, ctx)
        appendLayoutDefectCountDeltas(bNode, cNode, cStruct, ctx)
    }

    private fun evaluatePairedElementViolation(
        cNode: CrawlStateNode,
        pair: Pair<CrawlElement?, CrawlElement?>,
        counts: TouchDeltaCounter,
        ctx: DiffContext
    ) {
        val (bElem, cElem) = pair
        if (cElem != null && !cElem.passes48dp) {
            if (bElem == null || bElem.passes48dp) {
                counts.newCount++
                val detail = "New touch target violation ${cElem.widthDp}x${cElem.heightDp}dp (< ${ctx.minTouchTargetDp}dp)"
                ctx.newViolations.add(touchViolationEntry("touch_target", cNode, cElem, detail))
            } else if (isTouchDeficitWorsened(bElem, cElem, ctx.minTouchTargetDp)) {
                val detail = "Touch target shrank from ${bElem.widthDp}x${bElem.heightDp}dp to ${cElem.widthDp}x${cElem.heightDp}dp"
                ctx.newViolations.add(touchViolationEntry("touch_target_worsened", cNode, cElem, detail))
            }
        } else if (bElem != null && !bElem.passes48dp) {
            counts.fixedCount++
            ctx.fixedViolations.add(
                touchViolationEntry("touch_target", cNode, bElem, "Touch target violation fixed (${bElem.widthDp}x${bElem.heightDp}dp)")
            )
        }
    }

    private fun isTouchDeficitWorsened(bElem: CrawlElement, cElem: CrawlElement, minTouchTargetDp: Int): Boolean =
        minTouchTargetDp > 0 && touchDeficit(cElem, minTouchTargetDp) > touchDeficit(bElem, minTouchTargetDp)

    private fun pairBucketElements(
        baseList: List<CrawlElement>,
        currList: List<CrawlElement>
    ): List<Pair<CrawlElement?, CrawlElement?>> {
        if (baseList.isEmpty()) return currList.map { null to it }
        if (currList.isEmpty()) return baseList.map { it to null }
        if (baseList.size == 1 && currList.size == 1 && tagsCompatible(baseList[0], currList[0])) {
            return listOf(baseList[0] to currList[0])
        }
        val pairing = ElementBucketPairing(baseList, currList)
        pairing.runPass { b, c -> !b.testTag.isNullOrBlank() && b.testTag == c.testTag && sameQuantizedOrigin(b, c) }
        pairing.runPass { b, c -> !b.testTag.isNullOrBlank() && b.testTag == c.testTag }
        pairing.runPass { b, c -> tagsCompatible(b, c) && sameQuantizedOrigin(b, c) }
        pairing.runPass { b, c -> tagsCompatible(b, c) }
        return pairing.toPairs()
    }

    private fun tagsCompatible(b: CrawlElement, c: CrawlElement): Boolean =
        b.testTag.isNullOrBlank() || c.testTag.isNullOrBlank() || b.testTag == c.testTag

    private fun sameQuantizedOrigin(b: CrawlElement, c: CrawlElement): Boolean =
        StateFingerprintEngine.quantizeDp(b.leftDp) == StateFingerprintEngine.quantizeDp(c.leftDp) &&
            StateFingerprintEngine.quantizeDp(b.topDp) == StateFingerprintEngine.quantizeDp(c.topDp)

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
        val currViolations = cNode.interactiveElements.filter { !it.passes48dp }
        for (cElem in currViolations) {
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
