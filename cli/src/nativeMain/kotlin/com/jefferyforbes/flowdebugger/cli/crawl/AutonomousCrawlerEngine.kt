package com.jefferyforbes.flowdebugger.cli.crawl

import com.jefferyforbes.flowdebugger.cli.CliPlatformUtils
import com.jefferyforbes.flowdebugger.cli.compare.evidence.CompareFiles
import com.jefferyforbes.flowdebugger.cli.compare.record.AdbRunner
import com.jefferyforbes.flowdebugger.cli.compare.record.Proc
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Autonomous UI Semantics Crawler driving state exploration, 3-way combinatorial test permutations,
 * input mutation fuzzing, and continuous 48dp touch target auditing via ADB.
 */
internal object AutonomousCrawlerEngine {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private const val AUDIT_ACTION = "com.jefferyforbes.flowdebugger.AUDIT_LAYOUT"

    internal data class ParsedAuditSnapshot(
        val activity: String,
        val density: Float,
        val screenWidthDp: Int,
        val screenHeightDp: Int,
        val violationsCount: Int,
        val elements: List<CrawlElement>
    )

    private data class ExplorationContext(
        val pkg: String,
        val config: CrawlCommandConfig,
        val adb: AdbRunner,
        val initialGraph: CrawlStateGraph,
        val stepOffset: Int
    )

    /**
     * Executes autonomous crawling for the target application [pkg] under [config].
     */
    fun crawl(
        pkg: String,
        config: CrawlCommandConfig,
        adb: AdbRunner
    ): CrawlResult {
        val testEnvironments = resolveTestEnvironments(config)
        var currentGraph = CrawlStateGraph()
        var totalSteps = 0

        for (env in testEnvironments) {
            applyEnvironment(adb, pkg, env)
            val subResult = exploreStateSpace(
                ExplorationContext(
                    pkg = pkg,
                    config = config,
                    adb = adb,
                    initialGraph = currentGraph,
                    stepOffset = totalSteps
                )
            )
            currentGraph = subResult.graph
            totalSteps = subResult.totalStepsExecuted
            if (currentGraph.totalStates() >= config.maxStates) break
        }

        return CrawlResult(
            graph = currentGraph,
            totalStepsExecuted = totalSteps,
            totalStatesDiscovered = currentGraph.totalStates(),
            totalViolationsCount = currentGraph.totalViolations(),
            isSuccess = true
        )
    }

    private fun resolveTestEnvironments(config: CrawlCommandConfig): List<Map<String, String>> {
        val matrixPath = config.matrixPath
        if (matrixPath.isNullOrBlank()) {
            return listOf(emptyMap())
        }
        val fileContent = CompareFiles.read(matrixPath) ?: return listOf(emptyMap())
        val parsedParams = parseParameterMatrixJson(fileContent)
        if (parsedParams.isEmpty()) return listOf(emptyMap())

        return CombinatorialCoverageEngine.generateCoveringArray(
            parameters = parsedParams,
            strength = config.strength
        )
    }

    internal fun parseParameterMatrixJson(rawJson: String): List<ParameterDefinition> {
        val element = runCatching { json.parseToJsonElement(rawJson).jsonObject }.getOrNull() ?: return emptyList()
        val paramsArray = element["parameters"]?.jsonArray ?: return emptyList()
        val result = mutableListOf<ParameterDefinition>()
        for (item in paramsArray) {
            val obj = item.jsonObject
            val name = obj["name"]?.jsonPrimitive?.content ?: continue
            val values = obj["values"]?.jsonArray?.mapNotNull { it.jsonPrimitive.content } ?: continue
            if (values.isNotEmpty()) {
                result.add(ParameterDefinition(name, values))
            }
        }
        return result
    }

    private fun applyEnvironment(adb: AdbRunner, pkg: String, env: Map<String, String>) {
        if (env.isEmpty()) return
        for ((key, value) in env) {
            when (key.lowercase()) {
                "font_scale" -> adb.run(listOf("shell", "settings", "put", "system", "font_scale", value))
                "dark_mode" -> {
                    val mode = if (value.toBooleanStrictOrNull() == true) "yes" else "no"
                    adb.run(listOf("shell", "cmd", "uimode", "night", mode))
                }
                else -> {
                    adb.run(listOf(
                        "shell", "am", "broadcast",
                        "-a", "com.jefferyforbes.flowdebugger.ACTION",
                        "--es", "action", "state_toggle",
                        "--es", "scenario", "$key=$value",
                        "-p", pkg
                    ))
                }
            }
        }
        Proc.sleepMs(150)
    }

    private sealed interface StepAction {
        data class Forward(val element: CrawlElement) : StepAction
        data class Backtrack(val targetStateHash: String) : StepAction
        data object Terminate : StepAction
    }

    private fun selectStepAction(
        elements: List<CrawlElement>,
        stateHash: String,
        exploredKeys: Set<String>,
        historyStack: List<String>
    ): StepAction {
        val nextElement = elements.firstOrNull { elem ->
            !exploredKeys.contains("$stateHash|${elem.id}")
        }
        if (nextElement != null) return StepAction.Forward(nextElement)
        if (historyStack.isNotEmpty()) return StepAction.Backtrack(historyStack.last())
        return StepAction.Terminate
    }

    private fun recordStateNodeIfNeeded(
        graph: CrawlStateGraph,
        snapshot: ParsedAuditSnapshot,
        stateHash: String
    ): CrawlStateGraph {
        if (graph.hasNode(stateHash)) return graph
        val node = CrawlStateNode(
            id = "state_${graph.totalStates()}",
            hash = stateHash,
            activityName = snapshot.activity,
            screenWidthDp = snapshot.screenWidthDp,
            screenHeightDp = snapshot.screenHeightDp,
            density = snapshot.density,
            interactiveElements = snapshot.elements,
            touchTargetViolationsCount = snapshot.violationsCount
        )
        return graph.withNode(node)
    }

    private fun canContinueExploration(
        stepCount: Int,
        totalStates: Int,
        ctx: ExplorationContext
    ): Boolean = stepCount < (ctx.stepOffset + ctx.config.maxStates) && totalStates < ctx.config.maxStates

    private fun resolvePendingTransition(
        graph: CrawlStateGraph,
        pending: CrawlTransition?,
        targetHash: String
    ): CrawlStateGraph {
        return if (pending != null) graph.withTransition(pending.copy(toHash = targetHash)) else graph
    }

    private fun exploreStateSpace(ctx: ExplorationContext): CrawlResult {
        var graph = ctx.initialGraph
        var stepCount = ctx.stepOffset
        val exploredKeys = mutableSetOf<String>()
        val historyStack = mutableListOf<String>()
        var previousStateHash: String? = null
        var pendingTransition: CrawlTransition? = null

        while (canContinueExploration(stepCount, graph.totalStates(), ctx)) {
            val snapshot = captureAuditSnapshot(ctx.adb, ctx.pkg, ctx.config.minTouchTargetDp) ?: break

            val stateHash = CrawlStateNode.computeStateHash(
                activityName = snapshot.activity,
                screenWidthDp = snapshot.screenWidthDp,
                screenHeightDp = snapshot.screenHeightDp,
                elements = snapshot.elements
            )

            graph = resolvePendingTransition(graph, pendingTransition, stateHash)
            pendingTransition = null

            graph = recordStateNodeIfNeeded(graph, snapshot, stateHash)

            if (previousStateHash != null && previousStateHash != stateHash) {
                historyStack.add(previousStateHash)
            }

            when (val action = selectStepAction(snapshot.elements, stateHash, exploredKeys, historyStack)) {
                is StepAction.Forward -> {
                    exploredKeys.add("$stateHash|${action.element.id}")
                    previousStateHash = stateHash
                    pendingTransition = executeElementAction(ctx.adb, snapshot.density, action.element, stateHash)
                    stepCount++
                    Proc.sleepMs(ctx.config.delayMs)
                }
                is StepAction.Backtrack -> {
                    historyStack.removeLast()
                    previousStateHash = stateHash
                    graph = graph.withTransition(executeBacktrackAction(ctx.adb, stateHash, action.targetStateHash))
                    stepCount++
                    Proc.sleepMs(ctx.config.delayMs)
                }
                is StepAction.Terminate -> break
            }
        }

        if (previousStateHash != null) {
            graph = resolvePendingTransition(graph, pendingTransition, previousStateHash)
        }

        return CrawlResult(
            graph = graph,
            totalStepsExecuted = stepCount,
            totalStatesDiscovered = graph.totalStates(),
            totalViolationsCount = graph.totalViolations(),
            isSuccess = true
        )
    }

    private fun executeBacktrackAction(
        adb: AdbRunner,
        stateHash: String,
        targetStateHash: String
    ): CrawlTransition {
        adb.run(listOf("shell", "input", "keyevent", "4"))
        return CrawlTransition(
            fromHash = stateHash,
            toHash = targetStateHash,
            actionType = "back",
            targetElementId = "KEYCODE_BACK",
            timestampMs = 0L
        )
    }

    private fun executeElementAction(
        adb: AdbRunner,
        density: Float,
        element: CrawlElement,
        stateHash: String
    ): CrawlTransition {
        val cx = element.centerX(density)
        val cy = element.centerY(density)

        if (element.isInputField) {
            val sampleInput = InputMutationGenerator.sampleValue(InputPartition.Standard)
            adb.run(listOf("shell", "input", "tap", cx.toString(), cy.toString()))
            Proc.sleepMs(50)
            if (sampleInput.isNotEmpty()) {
                val escapedInput = sampleInput.replace(" ", "%s")
                adb.run(listOf("shell", "input", "text", escapedInput))
            }
            return CrawlTransition(
                fromHash = stateHash,
                toHash = "pending",
                actionType = "input",
                targetElementId = element.id,
                inputValue = sampleInput,
                timestampMs = 0L
            )
        }

        adb.run(listOf("shell", "input", "tap", cx.toString(), cy.toString()))
        return CrawlTransition(
            fromHash = stateHash,
            toHash = "pending",
            actionType = "tap",
            targetElementId = element.id,
            timestampMs = 0L
        )
    }

    private fun captureAuditSnapshot(
        adb: AdbRunner,
        pkg: String,
        minTouchTargetDp: Int
    ): ParsedAuditSnapshot? {
        adb.run(listOf("shell", "run-as", pkg, "rm", "-f", "files/layout_audit.json"))
        adb.run(listOf("shell", "rm", "-f", "/sdcard/Android/data/$pkg/files/layout_audit.json", "/data/local/tmp/layout_audit.json"))

        adb.run(listOf(
            "shell", "am", "broadcast",
            "-a", AUDIT_ACTION,
            "-p", pkg,
            "--ei", "min_touch_target", minTouchTargetDp.toString()
        ))

        var payload: String? = null
        repeat(15) {
            Proc.sleepMs(40)
            val candidate = pullAuditJson(adb, pkg)
            if (candidate != null) {
                payload = candidate
                return@repeat
            }
        }
        val raw = payload ?: return null
        return parseAuditSnapshotFromJson(raw)
    }

    private fun pullAuditJson(adb: AdbRunner, pkg: String): String? {
        val fileCommands = listOf(
            listOf("shell", "run-as", pkg, "cat", "files/layout_audit.json"),
            listOf("shell", "cat", "/sdcard/Android/data/$pkg/files/layout_audit.json"),
            listOf("shell", "cat", "/data/local/tmp/layout_audit.json")
        )
        for (cmd in fileCommands) {
            val res = adb.run(cmd)
            if (res.exitCode == 0 && isCompleteJson(res.stdout)) return res.stdout
        }

        val logcatRes = adb.run(listOf("logcat", "-d", "-s", "FLOW_DEBUGGER_AUDIT:I"))
        if (logcatRes.exitCode == 0 && logcatRes.stdout.isNotBlank()) {
            val extracted = CliPlatformUtils.parseLogcatAuditOutput(logcatRes.stdout)
            if (extracted != null && isCompleteJson(extracted)) return extracted
        }
        return null
    }

    private fun isCompleteJson(candidate: String): Boolean {
        val trimmed = candidate.trim()
        if (!trimmed.startsWith("{") || !trimmed.endsWith("}")) return false
        return runCatching { json.parseToJsonElement(trimmed) }.isSuccess
    }

    private fun extractViewBoundsMap(root: JsonObject): Map<String, Pair<Int, Int>> {
        val map = mutableMapOf<String, Pair<Int, Int>>()
        root["views"]?.jsonArray?.forEach { v ->
            val vObj = v.jsonObject
            val id = vObj["id"]?.jsonPrimitive?.content ?: return@forEach
            val b = vObj["bounds_dp"]?.jsonObject
            val left = b?.get("left")?.jsonPrimitive?.intOrNull ?: 0
            val top = b?.get("top")?.jsonPrimitive?.intOrNull ?: 0
            map[id] = left to top
        }
        return map
    }

    private fun extractInteractiveElements(
        root: JsonObject,
        viewBounds: Map<String, Pair<Int, Int>>
    ): List<CrawlElement> {
        val elements = mutableListOf<CrawlElement>()
        root["interactive_elements"]?.jsonArray?.forEach { elem ->
            val obj = elem.jsonObject
            val id = obj["id"]?.jsonPrimitive?.content ?: "unknown"
            val className = obj["class"]?.jsonPrimitive?.content ?: "View"
            val width = obj["width_dp"]?.jsonPrimitive?.intOrNull ?: 48
            val height = obj["height_dp"]?.jsonPrimitive?.intOrNull ?: 48
            val passes = obj["passes_48dp"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: true
            val (left, top) = viewBounds[id] ?: (0 to 0)

            val isInput = className.contains("Edit") ||
                className.contains("TextField") ||
                className.contains("Search")

            elements.add(
                CrawlElement(
                    id = id,
                    className = className,
                    leftDp = left,
                    topDp = top,
                    widthDp = width,
                    heightDp = height,
                    passes48dp = passes,
                    isInputField = isInput
                )
            )
        }
        return elements
    }

    internal fun parseAuditSnapshotFromJson(rawJson: String): ParsedAuditSnapshot? {
        val root = runCatching { json.parseToJsonElement(rawJson.trim()).jsonObject }.getOrNull() ?: return null
        val boundsMap = extractViewBoundsMap(root)
        return ParsedAuditSnapshot(
            activity = root["activity"]?.jsonPrimitive?.content ?: "UnknownActivity",
            density = root["density"]?.jsonPrimitive?.doubleOrNull?.toFloat() ?: 1.0f,
            screenWidthDp = root["screen_width_dp"]?.jsonPrimitive?.intOrNull ?: 412,
            screenHeightDp = root["screen_height_dp"]?.jsonPrimitive?.intOrNull ?: 892,
            violationsCount = root["touch_target_violations_count"]?.jsonPrimitive?.intOrNull ?: 0,
            elements = extractInteractiveElements(root, boundsMap)
        )
    }
}
