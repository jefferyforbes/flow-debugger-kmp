package com.jefferyforbes.flowdebugger.cli.crawl

import com.jefferyforbes.flowdebugger.cli.CliPlatformUtils
import com.jefferyforbes.flowdebugger.cli.CliRuntime
import com.jefferyforbes.flowdebugger.cli.FlowDebuggerCli
import com.jefferyforbes.flowdebugger.cli.SafeJson
import com.jefferyforbes.flowdebugger.cli.platform.CliArtifactPaths
import com.jefferyforbes.flowdebugger.cli.platform.CompareFiles
import com.jefferyforbes.flowdebugger.cli.adb.AdbAuditClient
import com.jefferyforbes.flowdebugger.cli.adb.AdbRunner
import com.jefferyforbes.flowdebugger.cli.transport.DevServerAdbRunner
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlin.math.roundToInt

/**
 * Autonomous UI Semantics Crawler driving state exploration, 3-way combinatorial test permutations,
 * input mutation fuzzing, and continuous 48dp touch target auditing via ADB.
 */
internal object AutonomousCrawlerEngine {

    private val VALID_NIGHT_MODES = setOf("yes", "no", "auto", "custom_schedule", "custom_bedtime")
    private const val MAX_STEPS_MULTIPLIER = 4
    private const val MAX_BACKTRACK_NO_OPS = 2
    internal const val MAX_RECOVERY_ATTEMPTS = 3
    private const val DEFAULT_ELEMENT_SIZE_DP = 48
    private const val DEFAULT_SCREEN_WIDTH_DP = 412
    private const val DEFAULT_SCREEN_HEIGHT_DP = 892
    private const val ENVIRONMENT_SETTLE_DELAY_MS = 150L
    private const val INPUT_FOCUS_DELAY_MS = 50L
    private const val FAST_AUDIT_MAX_ATTEMPTS = 3
    private const val DEVICE_AUDIT_MAX_ATTEMPTS = 10
    private const val DEVICE_AUDIT_INTERVAL_MS = 200L
    private const val DEFAULT_RETRY_SETTLE_MS = 250L
    private const val MAX_CACHED_RAW_SNAPSHOTS = 64
    private const val MAX_CACHED_RAW_BYTES = 8 * 1024 * 1024

    private val INPUT_PARTITION_ROTATION = listOf(
        InputPartition.Standard, InputPartition.Empty, InputPartition.MaxBoundary,
        InputPartition.RtlArabic, InputPartition.EmojiUnicode,
        InputPartition.Whitespace, InputPartition.SpecialChars
    )

    internal data class ParsedAuditSnapshot(
        val activity: String,
        val density: Float,
        val screenWidthDp: Int,
        val screenHeightDp: Int,
        val violationsCount: Int,
        val elements: List<CrawlElement>,
        val layoutDefectsCount: Int = 0
    )

    private data class CapturedAudit(
        val rawJson: String,
        val snapshot: ParsedAuditSnapshot
    )

    private data class ViewBoundsEntry(
        val id: String,
        val className: String?,
        val left: Int,
        val top: Int,
        val width: Int?,
        val height: Int?
    )

    private data class ElementBounds(val left: Int, val top: Int, val width: Int, val height: Int)

    private data class ExplorationContext(
        val pkg: String,
        val config: CrawlCommandConfig,
        val adb: AdbRunner,
        val adbClient: AdbAuditClient,
        val environment: Map<String, String> = emptyMap(),
        val sleepFn: (Long) -> Unit = {},
        val startLogcatCursor: String? = null,
        val initialLastError: String? = null
    )

    private data class PendingAction(
        val fromHash: String,
        val targetStateHash: String?,
        val actionType: String,
        val elementId: String,
        val inputValue: String? = null,
        val elementKey: String? = null
    ) {
        val isBacktrack: Boolean get() = actionType == ACTION_BACKTRACK
        fun toTransition(toHash: String) = CrawlTransition(
            fromHash = fromHash,
            toHash = toHash,
            actionType = actionType,
            targetElementId = elementId,
            inputValue = inputValue,
            timestampMs = 0L,
            targetElementKey = elementKey
        )
    }

    private data class RetryActionOptions(
        val fixedSampleInput: String? = null,
        val countScrollAttempt: Boolean = true,
        val initialFailureReason: String = ""
    )

    private data class DispatchAttempt(
        val pending: PendingAction,
        val sampleInput: String? = null,
        val isFailure: Boolean = false,
        val initialFailureReason: String = "",
        val inputSent: Boolean = false,
        val previousText: String? = null
    )

    private class CrawlSessionState(
        var graph: CrawlStateGraph,
        var stepCount: Int,
        var inputAttemptIndex: Int,
        initialBundleSeq: Int = 0
    ) {
        val exploredKeys = mutableSetOf<String>()
        val historyStack = mutableListOf<String>()
        val deadBacktrackStates = mutableSetOf<String>()
        val backtrackNoOpCounts = mutableMapOf<String, Int>()
        val backtrackEdgeCounts = mutableMapOf<Pair<String, String>, Int>()
        val scrollAttemptsPerState = mutableMapOf<String, Int>()
        val scrollNoOpStates = mutableSetOf<String>()
        var pendingTransition: PendingAction? = null
        var currentStateHash: String = ""
        var rootStateHash: String? = null
        val rawSnapshotsByHash = LinkedHashMap<String, String>()
        private var rawSnapshotsBytesApprox: Int = 0
        var lastPreStepStateHash: String? = null
        var lastPreStepRawJson: String? = null
        var lastPreStepCapturePng: ByteArray? = null
        var lastCapturedPngStateHash: String? = null
        val reproducerBundles = mutableListOf<ReproducerBundleInfo>()
        val emittedTouchBundleHashes = mutableSetOf<String>()
        var bundleSequence: Int = initialBundleSeq
        var fatalFailure: CrawlFailureDetector.DetectedFailure? = null
        val quarantinedFlakes = mutableListOf<CrawlFlakeRecord>()
        var retriedTransitionsCount: Int = 0
        var pendingFlakeIndex: Int? = null
        var pendingTransitionRetriesUsed: Int = 0
        var pendingActionUnsettled: Boolean = false

        fun retainRawSnapshot(stateHash: String, rawJson: String) {
            rawSnapshotsByHash.remove(stateHash)?.let { prev ->
                rawSnapshotsBytesApprox = (rawSnapshotsBytesApprox - prev.length).coerceAtLeast(0)
            }
            rawSnapshotsByHash[stateHash] = rawJson
            rawSnapshotsBytesApprox += rawJson.length
            while (rawSnapshotsByHash.size > MAX_CACHED_RAW_SNAPSHOTS || rawSnapshotsBytesApprox > MAX_CACHED_RAW_BYTES) {
                val evictKey = rawSnapshotsByHash.keys.firstOrNull { key ->
                    key != rootStateHash && key != currentStateHash && key != stateHash
                } ?: break
                val removed = rawSnapshotsByHash.remove(evictKey)
                if (removed != null) {
                    rawSnapshotsBytesApprox = (rawSnapshotsBytesApprox - removed.length).coerceAtLeast(0)
                }
            }
        }

        fun nextBundleId(reason: ReproducerReason, stateHash: String): String {
            val shortHash = stateHash.take(8).ifEmpty { "root" }
            return "${reason.wireName()}_${shortHash}_${++bundleSequence}"
        }
    }

    private sealed interface StepAction {
        data class Forward(val element: CrawlElement) : StepAction
        data class Backtrack(val targetStateHash: String) : StepAction
        data object Terminate : StepAction
    }

    /** Executes autonomous crawling for the target application [pkg] under [config]. */
    fun crawl(
        pkg: String,
        config: CrawlCommandConfig,
        adb: AdbRunner,
        sleepFn: (Long) -> Unit = { ms -> if (ms > 0L) CliRuntime.sleepMs(ms) }
    ): CrawlResult {
        require(CliPlatformUtils.isValidPackageName(pkg)) { "Invalid Android package name: '$pkg'" }
        val guardedSleep: (Long) -> Unit = { ms -> if (config.delayMs > 0L) sleepFn(ms) }
        val adbClient = AdbAuditClient(
            adb = adb,
            sleepFn = guardedSleep,
            driverMode = FlowDebuggerCli.driverModeOverride,
            allowLogcatFallback = FlowDebuggerCli.allowLogcatFallbackOverride
        )
        val startLogcatCursor = if (adb !is SemanticCrawlActionRunner) adbClient.captureLogcatCursor() else null
        val initialLastError = (adb as? SemanticCrawlActionRunner)
            ?.fetchStatusJson()
            ?.let(CrawlFailureDetector::extractStatusLastError)
        val baseContext = ExplorationContext(
            pkg = pkg,
            config = config,
            adb = adb,
            adbClient = adbClient,
            sleepFn = guardedSleep,
            startLogcatCursor = startLogcatCursor,
            initialLastError = initialLastError
        )
        val testEnvironments = resolveTestEnvironments(config)
        return if (testEnvironments.any { it.isNotEmpty() }) {
            runMatrixCrawl(baseContext, testEnvironments)
        } else {
            exploreStateSpace(baseContext, CrawlSessionState(CrawlStateGraph(), stepCount = 0, inputAttemptIndex = 0))
        }
    }

    /** Deterministically selects the input mutation partition for [attemptIndex]. */
    internal fun selectInputPartition(attemptIndex: Int): InputPartition {
        val size = INPUT_PARTITION_ROTATION.size
        return INPUT_PARTITION_ROTATION[((attemptIndex % size) + size) % size]
    }

    private class MatrixCrawlAccumulator {
        var currentGraph: CrawlStateGraph = CrawlStateGraph()
        var totalSteps: Int = 0
        var inputAttemptIndex: Int = 0
        val allBundles: MutableList<ReproducerBundleInfo> = mutableListOf()
        val allFlakes: MutableList<CrawlFlakeRecord> = mutableListOf()
        var totalRetriedTransitions: Int = 0
        var anyFailed: Boolean = false
        var firstError: String? = null

        fun toResult(): CrawlResult = CrawlResult(
            graph = currentGraph,
            totalStepsExecuted = totalSteps,
            totalStatesDiscovered = currentGraph.totalStates(),
            totalViolationsCount = currentGraph.totalViolations(),
            isSuccess = !anyFailed,
            errorMessage = firstError,
            reproducerBundles = allBundles,
            quarantinedFlakes = allFlakes,
            retriedTransitionsCount = totalRetriedTransitions
        )
    }

    private fun runMatrixCrawl(baseContext: ExplorationContext, testEnvironments: List<Map<String, String>>): CrawlResult {
        val acc = MatrixCrawlAccumulator()
        val baseline = baseContext.adbClient.captureDisplayBaseline()
        try {
            for ((envIndex, env) in testEnvironments.withIndex()) {
                val shouldContinue = runMatrixRow(baseContext, acc, envIndex, env, testEnvironments.size, baseline)
                if (!shouldContinue) break
            }
        } finally {
            if (!baseContext.adbClient.restoreDisplayBaseline(baseContext.pkg, baseline)) logWarn("Failed restoring final display baseline")
        }
        return acc.toResult()
    }

    private fun runMatrixRow(
        baseContext: ExplorationContext,
        acc: MatrixCrawlAccumulator,
        envIndex: Int,
        env: Map<String, String>,
        totalEnvs: Int,
        baseline: AdbAuditClient.DisplayBaseline
    ): Boolean {
        if (envIndex > 0) resetAppBeforeMatrixRow(baseContext, envIndex, baseline)
        applyEnvironment(baseContext, env)
        val envContext = buildMatrixEnvContext(baseContext, env, totalEnvs - envIndex, acc.currentGraph.totalStates())
        val session = CrawlSessionState(
            graph = acc.currentGraph,
            stepCount = acc.totalSteps,
            inputAttemptIndex = acc.inputAttemptIndex,
            initialBundleSeq = acc.allBundles.size
        )
        val subResult = exploreStateSpace(envContext, session)
        acc.currentGraph = subResult.graph
        acc.totalSteps = subResult.totalStepsExecuted
        acc.inputAttemptIndex = session.inputAttemptIndex
        acc.allBundles.addAll(subResult.reproducerBundles)
        acc.allFlakes.addAll(subResult.quarantinedFlakes)
        acc.totalRetriedTransitions += subResult.retriedTransitionsCount
        if (!subResult.isSuccess) {
            acc.anyFailed = true
            acc.firstError = acc.firstError ?: subResult.errorMessage
            return false
        }
        return acc.currentGraph.totalStates() < baseContext.config.maxStates
    }

    private fun resetAppBeforeMatrixRow(
        baseContext: ExplorationContext,
        envIndex: Int,
        baseline: AdbAuditClient.DisplayBaseline
    ) {
        if (!baseContext.adbClient.restoreDisplayBaseline(baseContext.pkg, baseline)) {
            logWarn("Failed restoring display baseline before row $envIndex")
        }
        baseContext.adbClient.invalidateDisplayCache()
        val launch = baseContext.adb.run(
            listOf("shell", "monkey", "-p", baseContext.pkg, "-c", "android.intent.category.LAUNCHER", "1")
        )
        if (launch.exitCode != 0) logWarn("Failed resetting app activity before matrix row $envIndex")
    }

    private fun buildMatrixEnvContext(
        baseContext: ExplorationContext,
        env: Map<String, String>,
        remainingEnvs: Int,
        currentStates: Int
    ): ExplorationContext {
        val maxStates = baseContext.config.maxStates
        val remainingBudget = (maxStates - currentStates).coerceAtLeast(0)
        val envQuota = if (maxStates <= 0) 0 else ((remainingBudget + remainingEnvs - 1) / remainingEnvs).coerceAtLeast(1)
        val envMaxStates = (currentStates + envQuota).coerceAtMost(maxStates)
        return baseContext.copy(config = baseContext.config.copy(maxStates = envMaxStates), environment = env)
    }

    private fun resolveTestEnvironments(config: CrawlCommandConfig): List<Map<String, String>> {
        val matrixPath = config.matrixPath?.takeIf { it.isNotBlank() } ?: return listOf(emptyMap())
        val content = CompareFiles.read(matrixPath)
            ?: throw IllegalArgumentException("Matrix file not found or unreadable: '$matrixPath'")
        val parsedParams = parseParameterMatrixJson(content)
        require(parsedParams.isNotEmpty()) { "Matrix file '$matrixPath' contains no valid parameters" }
        return CombinatorialCoverageEngine.generateCoveringArray(parsedParams, strength = config.strength)
    }

    internal fun parseParameterMatrixJson(rawJson: String): List<ParameterDefinition> {
        val element = parseJsonObjectOrNull(rawJson) ?: return emptyList()
        val paramsArray = SafeJson.arrayOrNull(element["parameters"]) ?: return emptyList()
        return paramsArray.mapNotNull { item ->
            val obj = SafeJson.objOrNull(item) ?: return@mapNotNull null
            val name = obj.str("name") ?: return@mapNotNull null
            val values = SafeJson.arrayOrNull(obj["values"])?.mapNotNull { SafeJson.primitiveTextOrNull(it) }.orEmpty()
            if (values.isNotEmpty()) ParameterDefinition(name, values) else null
        }
    }

    private fun applyEnvironment(ctx: ExplorationContext, env: Map<String, String>) {
        if (env.isEmpty()) return
        env.forEach { (key, value) -> applyEnvironmentEntry(ctx, key, value) }
        ctx.adbClient.invalidateDisplayCache()
        ctx.sleepFn(ENVIRONMENT_SETTLE_DELAY_MS)
    }

    private fun applyEnvironmentEntry(ctx: ExplorationContext, key: String, value: String) {
        when (key.lowercase()) {
            "font_scale" -> applyFontScaleEntry(ctx, value)
            "night_mode", "ui_mode", "dark_mode", "theme" -> applyNightModeEntry(ctx, value)
            "scenario", "active_scenario" -> sendEnvironmentBroadcast(
                ctx,
                action = "SCENARIO",
                extras = listOf("--es", "scenario", value),
                failureMessage = "Scenario broadcast failed ($value)"
            )
            else -> sendEnvironmentBroadcast(
                ctx,
                action = "ACTION",
                extras = listOf("--es", "action", "state_toggle", "--es", "scenario", "$key=$value"),
                failureMessage = "State toggle broadcast failed ($key=$value)"
            )
        }
    }

    private fun applyFontScaleEntry(ctx: ExplorationContext, value: String) {
        val scale = value.trim().toFloatOrNull()?.takeIf { it.isFinite() && it in 0.5f..2.0f }
        if (scale == null || !ctx.adbClient.applyFontScale(scale)) {
            logWarn("Invalid/failed font_scale=$value")
        }
    }

    private fun applyNightModeEntry(ctx: ExplorationContext, value: String) {
        val night = normalizeNightModeValue(value).takeIf { it in VALID_NIGHT_MODES }
        if (night == null || !ctx.adbClient.applyNightMode(night)) {
            logWarn("Invalid/failed night_mode=$value")
        }
    }

    private fun sendEnvironmentBroadcast(
        ctx: ExplorationContext,
        action: String,
        extras: List<String>,
        failureMessage: String
    ) {
        if (ctx.adbClient.sendActionBroadcast(ctx.pkg, action, extras).exitCode != 0) {
            logWarn(failureMessage)
        }
    }

    private fun normalizeNightModeValue(raw: String): String = when (raw.trim().lowercase()) {
        "dark", "yes", "true" -> "yes"
        "light", "no", "false" -> "no"
        else -> raw.trim().lowercase()
    }

    private fun exploreStateSpace(ctx: ExplorationContext, session: CrawlSessionState): CrawlResult {
        if (ctx.config.maxDepth <= 0 || ctx.config.maxStates <= 0) {
            return handleZeroBudgetCrawl(ctx, session)
        }

        val explorationLimit = (ctx.config.maxStates * MAX_STEPS_MULTIPLIER).coerceAtLeast(1)
        val totalIterationLimit = explorationLimit + (MAX_RECOVERY_ATTEMPTS * ctx.config.maxStates.coerceAtLeast(1))
        var explorationSteps = 0
        var totalIterations = 0
        var consecutiveRecoveryAttempts = 0
        while (explorationSteps < explorationLimit && totalIterations < totalIterationLimit && session.graph.totalStates() < ctx.config.maxStates) {
            totalIterations++
            val outcome = stepExplorationIteration(ctx, session, consecutiveRecoveryAttempts, explorationSteps)
            consecutiveRecoveryAttempts = outcome.nextRecoveryAttempts
            if (outcome.recoveredStep) continue
            if (outcome.shouldBreak) break
            explorationSteps++
        }
        if (session.fatalFailure == null) {
            resolveFinalPendingTransition(ctx, session)
        }
        return buildCrawlResult(session)
    }

    private fun handleZeroBudgetCrawl(ctx: ExplorationContext, session: CrawlSessionState): CrawlResult {
        val captured = captureAuditWithRaw(ctx)
        if (captured == null) {
            detectAndHandleFatalFailure(ctx, session, isExternal = false, snapshotNull = true)
            return buildCrawlResult(session)
        }
        val hash = computeSnapshotHash(captured.snapshot, ctx.environment)
        if (session.rootStateHash == null) session.rootStateHash = hash
        session.currentStateHash = hash
        session.retainRawSnapshot(hash, captured.rawJson)
        val wasNew = !session.graph.hasNode(hash)
        session.graph = recordStateNodeIfNeeded(session.graph, captured.snapshot, hash, ctx.environment)
        cachePreStepDesktopFrame(ctx, session, captured.rawJson, hash)
        if (wasNew) maybeEmitTouchViolationBundle(ctx, session, captured, hash)
        return buildCrawlResult(session)
    }

    private data class IterationOutcome(
        val nextRecoveryAttempts: Int,
        val recoveredStep: Boolean = false,
        val shouldBreak: Boolean = false
    )

    private fun stepExplorationIteration(
        ctx: ExplorationContext,
        session: CrawlSessionState,
        consecutiveRecoveryAttempts: Int,
        explorationSteps: Int
    ): IterationOutcome {
        val canSkipActivePkgQuery = session.currentStateHash.isNotEmpty() &&
            session.pendingTransition != null &&
            !session.pendingTransition!!.isBacktrack &&
            ctx.adbClient.lastAuditSource == "flow-debugger-sdk"
        val activePkg = if (canSkipActivePkgQuery) ctx.pkg else ctx.adbClient.resolveActivePackage()
        val isExternal = activePkg != null && activePkg != ctx.pkg
        val captured = if (!isExternal) captureAuditWithRaw(ctx) else null
        if (isExternal || captured == null) {
            return handleMissingSnapshotIteration(
                ctx = ctx,
                session = session,
                isExternal = isExternal,
                canSkipActivePkgQuery = canSkipActivePkgQuery,
                consecutiveRecoveryAttempts = consecutiveRecoveryAttempts,
                explorationSteps = explorationSteps
            )
        }
        return exploreCapturedSnapshot(ctx, session, captured, consecutiveRecoveryAttempts > 0, explorationSteps)
    }

    private fun handleMissingSnapshotIteration(
        ctx: ExplorationContext,
        session: CrawlSessionState,
        isExternal: Boolean,
        canSkipActivePkgQuery: Boolean,
        consecutiveRecoveryAttempts: Int,
        explorationSteps: Int
    ): IterationOutcome {
        val pending = session.pendingTransition
        val canRetryTransient = !isExternal && pending != null &&
            session.pendingTransitionRetriesUsed < ctx.config.transitionRetries
        if (detectAndHandleFatalFailure(ctx, session, isExternal = isExternal, snapshotNull = !isExternal, allowTransientHttp500 = canRetryTransient)) {
            return IterationOutcome(nextRecoveryAttempts = 0, shouldBreak = true)
        }
        if (!canRetryTransient || pending == null) {
            return recoveryIterationOutcome(ctx, session, isExternal, consecutiveRecoveryAttempts)
        }
        return retryMissingSnapshotLoop(ctx, session, pending, canSkipActivePkgQuery, consecutiveRecoveryAttempts, explorationSteps)
    }

    private fun retryMissingSnapshotLoop(
        ctx: ExplorationContext,
        session: CrawlSessionState,
        pending: PendingAction,
        canSkipActivePkgQuery: Boolean,
        consecutiveRecoveryAttempts: Int,
        explorationSteps: Int
    ): IterationOutcome {
        while (session.pendingTransitionRetriesUsed < ctx.config.transitionRetries) {
            val (retriedCapture, retryExternal) = retryNullSnapshotOnce(ctx, session, pending, canSkipActivePkgQuery)
            if (retriedCapture != null) {
                return exploreCapturedSnapshot(ctx, session, retriedCapture, consecutiveRecoveryAttempts > 0, explorationSteps)
            }
            val hasMoreRetries = !retryExternal && session.pendingTransitionRetriesUsed < ctx.config.transitionRetries
            if (detectAndHandleFatalFailure(ctx, session, isExternal = retryExternal, snapshotNull = !retryExternal, allowTransientHttp500 = hasMoreRetries)) {
                return IterationOutcome(nextRecoveryAttempts = 0, shouldBreak = true)
            }
            if (retryExternal) {
                return recoveryIterationOutcome(ctx, session, isExternal = true, consecutiveRecoveryAttempts = consecutiveRecoveryAttempts)
            }
        }
        return recoveryIterationOutcome(ctx, session, isExternal = false, consecutiveRecoveryAttempts = consecutiveRecoveryAttempts)
    }

    private fun retryNullSnapshotOnce(
        ctx: ExplorationContext,
        session: CrawlSessionState,
        pending: PendingAction,
        canSkipActivePkgQuery: Boolean
    ): Pair<CapturedAudit?, Boolean> {
        session.pendingTransitionRetriesUsed++
        session.retriedTransitionsCount++
        sleepForRetry(ctx)
        val retryPkg = if (canSkipActivePkgQuery) ctx.pkg else ctx.adbClient.resolveActivePackage()
        val retryExternal = retryPkg != null && retryPkg != ctx.pkg
        val retriedCapture = if (!retryExternal) captureAuditWithRaw(ctx) else null
        if (retriedCapture != null) {
            recordTransientSnapshotFlake(
                session = session,
                pending = pending,
                captured = retriedCapture,
                environment = ctx.environment,
                failureReason = FAILURE_TRANSIENT_NULL_SNAPSHOT,
                detail = "Recovered null audit snapshot after settlement retry"
            )
        }
        return retriedCapture to retryExternal
    }

    private fun recordTransientSnapshotFlake(
        session: CrawlSessionState,
        pending: PendingAction,
        captured: CapturedAudit,
        environment: Map<String, String>,
        failureReason: String,
        detail: String
    ) {
        session.quarantinedFlakes.add(
            CrawlFlakeRecord(
                fromHash = pending.fromHash,
                toHash = computeSnapshotHash(captured.snapshot, environment),
                activity = captured.snapshot.activity,
                actionType = pending.actionType,
                targetElementId = pending.elementId,
                targetElementKey = pending.elementKey,
                failureReason = failureReason,
                attemptCount = session.pendingTransitionRetriesUsed.coerceAtLeast(1),
                recovered = true,
                detail = detail
            )
        )
    }

    private fun exploreCapturedSnapshot(
        ctx: ExplorationContext,
        session: CrawlSessionState,
        captured: CapturedAudit,
        wasRecovering: Boolean,
        explorationSteps: Int
    ): IterationOutcome {
        val (activeCaptured, aborted) = maybeReauditUnsettledDevServer(ctx, session, captured)
        if (aborted) return IterationOutcome(nextRecoveryAttempts = 0, shouldBreak = true)
        val stateHash = recordCapturedSnapshotState(ctx, session, activeCaptured, wasRecovering)
        val reachedLimit = hasReachedStateLimit(ctx, session, explorationSteps)
        if (reachedLimit || !dispatchStepAction(ctx, session, activeCaptured.snapshot)) {
            return IterationOutcome(nextRecoveryAttempts = 0, shouldBreak = true)
        }
        val postFailed = checkPostStepDevServerFailure(ctx, session, stateHash)
        return IterationOutcome(nextRecoveryAttempts = 0, shouldBreak = postFailed)
    }

    private fun recordCapturedSnapshotState(
        ctx: ExplorationContext,
        session: CrawlSessionState,
        activeCaptured: CapturedAudit,
        wasRecovering: Boolean
    ): String {
        val snapshot = activeCaptured.snapshot
        val stateHash = computeSnapshotHash(snapshot, ctx.environment)
        val wasNewState = !session.graph.hasNode(stateHash)
        session.rootStateHash = session.rootStateHash ?: stateHash
        resolvePendingTransition(session, stateHash)
        session.graph = recordStateNodeIfNeeded(session.graph, snapshot, stateHash, ctx.environment)
        session.currentStateHash = stateHash
        session.retainRawSnapshot(stateHash, activeCaptured.rawJson)
        cachePreStepDesktopFrame(ctx, session, activeCaptured.rawJson, stateHash)
        if (wasNewState) maybeEmitTouchViolationBundle(ctx, session, activeCaptured, stateHash)
        if (wasRecovering) unwindHistoryStackTo(session.historyStack, session.currentStateHash)
        return stateHash
    }

    private fun hasReachedStateLimit(
        ctx: ExplorationContext,
        session: CrawlSessionState,
        explorationSteps: Int
    ): Boolean = session.graph.totalStates() >= ctx.config.maxStates &&
        (ctx.config.maxStates > 1 || explorationSteps > 0)

    private fun checkPostStepDevServerFailure(
        ctx: ExplorationContext,
        session: CrawlSessionState,
        stateHash: String
    ): Boolean {
        val runner = ctx.adb as? SemanticCrawlActionRunner ?: return false
        val postStepFailure = CrawlFailureDetector.detectDevServerFailure(
            runner = runner,
            initialLastError = ctx.initialLastError,
            pkg = ctx.pkg,
            stateHash = stateHash,
            duringAction = true
        ) ?: return false
        recordFatalFailureAndEmitBundle(ctx, session, postStepFailure)
        return true
    }

    private fun recoveryIterationOutcome(
        ctx: ExplorationContext,
        session: CrawlSessionState,
        isExternal: Boolean,
        consecutiveRecoveryAttempts: Int
    ): IterationOutcome =
        if (recoverToTargetPackage(ctx, session, isExternal, consecutiveRecoveryAttempts)) {
            IterationOutcome(nextRecoveryAttempts = consecutiveRecoveryAttempts + 1, recoveredStep = true)
        } else {
            IterationOutcome(nextRecoveryAttempts = consecutiveRecoveryAttempts, shouldBreak = true)
        }

    private fun recoverToTargetPackage(
        ctx: ExplorationContext,
        session: CrawlSessionState,
        isExternal: Boolean,
        consecutiveRecoveryAttempts: Int
    ): Boolean {
        session.pendingTransition = null
        session.pendingFlakeIndex = null
        session.pendingTransitionRetriesUsed = 0
        session.pendingActionUnsettled = false
        val decision = DeviceRecoveryPolicy.decide(
            isExternalPackage = isExternal,
            hasHistory = session.historyStack.isNotEmpty(),
            consecutiveAttempts = consecutiveRecoveryAttempts,
            maxAttempts = MAX_RECOVERY_ATTEMPTS
        )
        return when (decision) {
            DeviceRecoveryPolicy.RecoveryAction.ABORT -> {
                logWarn("Exhausted $MAX_RECOVERY_ATTEMPTS recovery attempts; aborting crawl.")
                false
            }
            DeviceRecoveryPolicy.RecoveryAction.WAIT_ONLY -> {
                ctx.sleepFn(ctx.config.delayMs)
                true
            }
            DeviceRecoveryPolicy.RecoveryAction.KEYCODE_BACK -> {
                session.stepCount++
                sendBackForRecovery(ctx)
                ctx.sleepFn(ctx.config.delayMs)
                true
            }
            DeviceRecoveryPolicy.RecoveryAction.RELAUNCH_APP -> {
                session.stepCount++
                sendBackForRecovery(ctx)
                relaunchTargetIfStillExternal(ctx)
                ctx.sleepFn(ctx.config.delayMs)
                true
            }
        }
    }

    private fun sendBackForRecovery(ctx: ExplorationContext) {
        val backResult = ctx.adb.run(listOf("shell", "input", "keyevent", "4"))
        if (backResult.exitCode != 0) logWarn("Recovery KEYCODE_BACK failed (exit=${backResult.exitCode})")
    }

    private fun relaunchTargetIfStillExternal(ctx: ExplorationContext) {
        val postBackPkg = ctx.adbClient.resolveActivePackage() ?: return
        if (postBackPkg == ctx.pkg) return
        val launch = ctx.adb.run(
            listOf("shell", "monkey", "-p", ctx.pkg, "-c", "android.intent.category.LAUNCHER", "1")
        )
        if (launch.exitCode != 0) {
            logWarn("Recovery foreground relaunch failed for ${ctx.pkg} (exit=${launch.exitCode})")
        }
    }

    private fun computeSnapshotHash(snapshot: ParsedAuditSnapshot, environment: Map<String, String>): String =
        CrawlStateNode.computeStateHash(
            CrawlStateNode.ScreenSignature(snapshot.activity, snapshot.screenWidthDp, snapshot.screenHeightDp, snapshot.elements),
            environment
        )

    private fun resolvePendingTransition(session: CrawlSessionState, currentHash: String) {
        val pending = session.pendingTransition ?: return
        session.pendingTransition = null
        session.pendingActionUnsettled = false
        backfillPendingFlakeToHash(session, currentHash)
        session.graph = session.graph.withTransition(pending.toTransition(currentHash))
        if (pending.isBacktrack) resolveBacktrackOutcome(session, pending, currentHash)
        else resolveForwardOutcome(session, pending, currentHash)
    }

    private fun backfillPendingFlakeToHash(session: CrawlSessionState, resolvedToHash: String) {
        val flakeIdx = session.pendingFlakeIndex ?: return
        if (flakeIdx in session.quarantinedFlakes.indices) {
            session.quarantinedFlakes[flakeIdx] = session.quarantinedFlakes[flakeIdx].copy(toHash = resolvedToHash)
        }
        session.pendingFlakeIndex = null
    }

    private fun resolveBacktrackOutcome(session: CrawlSessionState, pending: PendingAction, currentHash: String) {
        if (currentHash == pending.fromHash) {
            val count = (session.backtrackNoOpCounts[currentHash] ?: 0) + 1
            session.backtrackNoOpCounts[currentHash] = count
            if (count >= MAX_BACKTRACK_NO_OPS) session.deadBacktrackStates.add(currentHash)
            return
        }
        if (!unwindHistoryStackTo(session.historyStack, currentHash)) {
            val edgeCount = (session.backtrackEdgeCounts[pending.fromHash to currentHash] ?: 0) + 1
            session.backtrackEdgeCounts[pending.fromHash to currentHash] = edgeCount
            if (edgeCount >= MAX_BACKTRACK_NO_OPS) {
                session.deadBacktrackStates.add(pending.fromHash)
                session.deadBacktrackStates.add(currentHash)
            }
        }
    }

    private fun resolveForwardOutcome(session: CrawlSessionState, pending: PendingAction, currentHash: String) {
        if (pending.actionType == ACTION_SCROLL && currentHash == pending.fromHash) {
            session.scrollNoOpStates.add(currentHash)
        }
        if (currentHash != pending.fromHash && !unwindHistoryStackTo(session.historyStack, currentHash)) {
            session.historyStack.add(pending.fromHash)
        }
    }

    private fun unwindHistoryStackTo(historyStack: MutableList<String>, targetHash: String): Boolean {
        val idx = historyStack.indexOf(targetHash)
        if (idx < 0) return false
        while (historyStack.size > idx) historyStack.removeLast()
        return true
    }

    private fun findNextForwardCandidate(snapshot: ParsedAuditSnapshot, session: CrawlSessionState): CrawlElement? {
        val stateHash = session.currentStateHash
        val eligible = ViewportClipGuard.filterEligibleElements(snapshot.elements, snapshot.screenWidthDp, snapshot.screenHeightDp)
        val isUnexplored: (CrawlElement) -> Boolean = { elem -> !session.exploredKeys.contains("$stateHash|${elem.uniqueKey()}") }
        eligible.firstOrNull { !it.hasScrollBy && isUnexplored(it) }?.let { return it }

        val scrollCount = session.scrollAttemptsPerState[stateHash] ?: 0
        val canScrollThisState = scrollCount < MAX_SCROLLS_PER_STATE && stateHash !in session.scrollNoOpStates
        if (!canScrollThisState) return null
        return eligible.firstOrNull { it.hasScrollBy && isUnexplored(it) }
    }

    private fun selectStepAction(snapshot: ParsedAuditSnapshot, session: CrawlSessionState, maxDepth: Int): StepAction {
        if (session.historyStack.size < maxDepth) {
            findNextForwardCandidate(snapshot, session)?.let { return StepAction.Forward(it) }
        }
        if (session.historyStack.isNotEmpty() && session.currentStateHash !in session.deadBacktrackStates) {
            return StepAction.Backtrack(session.historyStack.last())
        }
        return StepAction.Terminate
    }

    private fun dispatchStepAction(ctx: ExplorationContext, session: CrawlSessionState, snapshot: ParsedAuditSnapshot): Boolean {
        val skipBlindSleep = ctx.adb is DevServerAdbRunner ||
            ctx.adbClient.lastAuditSource == "flow-debugger-sdk"
        return when (val action = selectStepAction(snapshot, session, ctx.config.maxDepth)) {
            is StepAction.Forward -> {
                session.exploredKeys.add("${session.currentStateHash}|${action.element.uniqueKey()}")
                session.pendingTransitionRetriesUsed = 0
                session.pendingFlakeIndex = null
                session.pendingActionUnsettled = false
                val attempt = executeForwardWithRetry(ctx, session, snapshot, action.element) ?: return false
                session.pendingTransition = attempt.pending
                session.pendingActionUnsettled = !attempt.isFailure && isDevServerUnsettledReply(ctx.adb)
                if (!skipBlindSleep) ctx.sleepFn(ctx.config.delayMs)
                true
            }
            is StepAction.Backtrack -> {
                session.pendingTransitionRetriesUsed = 0
                session.pendingFlakeIndex = null
                session.pendingActionUnsettled = false
                val attempt = executeBacktrackWithRetry(ctx, session, action.targetStateHash) ?: return false
                session.pendingTransition = attempt.pending
                if (!skipBlindSleep) ctx.sleepFn(ctx.config.delayMs)
                true
            }
            is StepAction.Terminate -> false
        }
    }

    private fun resolveFinalPendingTransition(ctx: ExplorationContext, session: CrawlSessionState) {
        val pending = session.pendingTransition ?: return
        val resolvedCapture = captureFinalAuditWithRetry(ctx, session, pending)
        session.pendingTransition = null
        session.pendingActionUnsettled = false
        if (resolvedCapture == null) {
            session.pendingFlakeIndex = null
            return
        }
        recordFinalCapturedState(ctx, session, pending, resolvedCapture)
    }

    private fun captureFinalAuditWithRetry(
        ctx: ExplorationContext,
        session: CrawlSessionState,
        pending: PendingAction
    ): CapturedAudit? {
        val activePkg = ctx.adbClient.resolveActivePackage()
        val isExternal = activePkg != null && activePkg != ctx.pkg
        val initialCapture = if (!isExternal) captureAuditWithRaw(ctx) else null
        if (!isExternal && initialCapture != null) {
            return resolveUnsettledFinalCapture(ctx, session, initialCapture)
        }
        if (isFatalFinalAudit(ctx, session, isExternal)) return null
        if (isExternal) return null
        return retryFinalAuditLoop(ctx, session, pending)
    }

    private fun resolveUnsettledFinalCapture(
        ctx: ExplorationContext,
        session: CrawlSessionState,
        capture: CapturedAudit
    ): CapturedAudit? {
        val (settledCapture, aborted) = maybeReauditUnsettledDevServer(ctx, session, capture)
        return if (aborted) null else settledCapture
    }

    private fun isFatalFinalAudit(
        ctx: ExplorationContext,
        session: CrawlSessionState,
        isExternal: Boolean
    ): Boolean {
        val canRetry = !isExternal && hasMoreDevServerRetries(ctx, session) && session.pendingTransition != null
        return detectAndHandleFatalFailure(ctx, session, isExternal = isExternal, snapshotNull = !isExternal, allowTransientHttp500 = canRetry)
    }

    private fun retryFinalAuditLoop(
        ctx: ExplorationContext,
        session: CrawlSessionState,
        pending: PendingAction
    ): CapturedAudit? {
        while (session.pendingTransitionRetriesUsed < ctx.config.transitionRetries) {
            val (retriedCapture, retryExternal) = retryNullSnapshotOnce(ctx, session, pending, canSkipActivePkgQuery = false)
            if (retriedCapture != null) {
                return resolveUnsettledFinalCapture(ctx, session, retriedCapture)
            }
            val canRetry = !retryExternal && hasMoreDevServerRetries(ctx, session)
            if (detectAndHandleFatalFailure(ctx, session, isExternal = retryExternal, snapshotNull = !retryExternal, allowTransientHttp500 = canRetry)) {
                return null
            }
            if (retryExternal) return null
        }
        return null
    }

    private fun hasMoreDevServerRetries(ctx: ExplorationContext, session: CrawlSessionState): Boolean =
        ctx.adb is SemanticCrawlActionRunner && session.pendingTransitionRetriesUsed < ctx.config.transitionRetries

    private fun recordFinalCapturedState(
        ctx: ExplorationContext,
        session: CrawlSessionState,
        pending: PendingAction,
        resolvedCapture: CapturedAudit
    ) {
        val finalSnapshot = resolvedCapture.snapshot
        val finalHash = computeSnapshotHash(finalSnapshot, ctx.environment)
        session.retainRawSnapshot(finalHash, resolvedCapture.rawJson)
        val wasNew = !session.graph.hasNode(finalHash)
        if (wasNew && session.graph.totalStates() < ctx.config.maxStates) {
            session.graph = recordStateNodeIfNeeded(session.graph, finalSnapshot, finalHash, ctx.environment)
        }
        if (session.graph.hasNode(finalHash)) {
            backfillPendingFlakeToHash(session, finalHash)
            session.graph = session.graph.withTransition(pending.toTransition(finalHash))
            if (wasNew) {
                session.currentStateHash = finalHash
                cachePreStepDesktopFrame(ctx, session, resolvedCapture.rawJson, finalHash)
                maybeEmitTouchViolationBundle(ctx, session, resolvedCapture, finalHash)
            }
        }
    }

    private fun recordStateNodeIfNeeded(
        graph: CrawlStateGraph,
        snapshot: ParsedAuditSnapshot,
        stateHash: String,
        environment: Map<String, String>
    ): CrawlStateGraph {
        if (graph.hasNode(stateHash)) return graph
        val fp = StateFingerprintEngine.fingerprint(
            snapshot.activity, snapshot.screenWidthDp, snapshot.screenHeightDp, snapshot.elements, environment
        )
        return graph.withNode(
            CrawlStateNode(
                id = "state_${graph.totalStates()}", hash = stateHash, activityName = snapshot.activity,
                screenWidthDp = snapshot.screenWidthDp, screenHeightDp = snapshot.screenHeightDp,
                density = snapshot.density, interactiveElements = snapshot.elements,
                touchTargetViolationsCount = snapshot.violationsCount, environment = environment,
                structuralHash = fp.structuralHash, contentHash = fp.contentHash,
                layoutDefectsCount = snapshot.layoutDefectsCount
            )
        )
    }

    private fun maybeReauditUnsettledDevServer(
        ctx: ExplorationContext,
        session: CrawlSessionState,
        captured: CapturedAudit
    ): Pair<CapturedAudit, Boolean> {
        val pending = session.pendingTransition ?: return captured to false
        val wasUnsettled = session.pendingActionUnsettled
        session.pendingActionUnsettled = false
        if (!shouldRetryUnsettledDevServer(ctx, session, pending, wasUnsettled, captured)) {
            return captured to false
        }
        return runUnsettledDevServerReauditLoop(ctx, session, pending, captured)
    }

    private fun shouldRetryUnsettledDevServer(
        ctx: ExplorationContext,
        session: CrawlSessionState,
        pending: PendingAction,
        wasUnsettled: Boolean,
        captured: CapturedAudit
    ): Boolean {
        if (!wasUnsettled || pending.isBacktrack || ctx.config.transitionRetries <= 0) return false
        if (session.pendingTransitionRetriesUsed >= ctx.config.transitionRetries) return false
        return computeSnapshotHash(captured.snapshot, ctx.environment) == pending.fromHash
    }

    private fun runUnsettledDevServerReauditLoop(
        ctx: ExplorationContext,
        session: CrawlSessionState,
        pending: PendingAction,
        captured: CapturedAudit
    ): Pair<CapturedAudit, Boolean> {
        while (session.pendingTransitionRetriesUsed < ctx.config.transitionRetries) {
            session.pendingTransitionRetriesUsed++
            session.retriedTransitionsCount++
            sleepForRetry(ctx)
            (ctx.adb as? SemanticCrawlActionRunner)?.consumePostActionSnapshotJson()
            val settledCapture = captureAuditWithRaw(ctx)
            if (settledCapture == null) {
                if (handleNullUnsettledReaudit(ctx, session)) return captured to true
                continue
            }
            return resolveSettledReauditCapture(ctx, session, pending, captured, settledCapture) to false
        }
        return captured to false
    }

    private fun handleNullUnsettledReaudit(ctx: ExplorationContext, session: CrawlSessionState): Boolean {
        val hasMoreRetries = ctx.adb is SemanticCrawlActionRunner &&
            session.pendingTransitionRetriesUsed < ctx.config.transitionRetries
        return detectAndHandleFatalFailure(
            ctx,
            session,
            isExternal = false,
            snapshotNull = true,
            allowTransientHttp500 = hasMoreRetries
        )
    }

    private fun resolveSettledReauditCapture(
        ctx: ExplorationContext,
        session: CrawlSessionState,
        pending: PendingAction,
        original: CapturedAudit,
        settledCapture: CapturedAudit
    ): CapturedAudit {
        val settledHash = computeSnapshotHash(settledCapture.snapshot, ctx.environment)
        if (settledHash == pending.fromHash) return original
        session.quarantinedFlakes.add(
            CrawlFlakeRecord(
                fromHash = pending.fromHash,
                toHash = settledHash,
                activity = settledCapture.snapshot.activity,
                actionType = pending.actionType,
                targetElementId = pending.elementId,
                targetElementKey = pending.elementKey,
                failureReason = FAILURE_TRANSIENT_UNSETTLED,
                attemptCount = session.pendingTransitionRetriesUsed,
                recovered = true,
                detail = "Recovered unsettled DevServer transition on re-audit"
            )
        )
        return settledCapture
    }

    private fun isDevServerUnsettledReply(adb: AdbRunner): Boolean {
        val runner = adb as? SemanticCrawlActionRunner ?: return false
        val body = runner.lastHttpReply()?.body ?: return false
        val obj = SafeJson.parseObjectOrNull(body) ?: return false
        return SafeJson.boolOrNull(obj["settled"]) == false
    }

    private fun sleepForRetry(ctx: ExplorationContext) {
        val settleMs = if (ctx.config.delayMs > 0L) {
            ctx.config.delayMs.coerceAtLeast(DEFAULT_RETRY_SETTLE_MS)
        } else {
            0L
        }
        ctx.sleepFn(settleMs)
    }

    private fun checkActionFatalAndEmit(
        ctx: ExplorationContext,
        session: CrawlSessionState,
        allowTransientHttp500: Boolean = false
    ): Boolean {
        val stateHash = session.pendingTransition?.fromHash ?: session.currentStateHash
        val failure = if (ctx.adb is SemanticCrawlActionRunner) {
            CrawlFailureDetector.detectDevServerFailure(
                runner = ctx.adb,
                initialLastError = ctx.initialLastError,
                pkg = ctx.pkg,
                stateHash = stateHash,
                duringAction = true,
                allowTransientHttp500 = allowTransientHttp500
            )
        } else {
            CrawlFailureDetector.detectAndroidFailure(
                adb = ctx.adb,
                pkg = ctx.pkg,
                startLogcatCursor = ctx.startLogcatCursor,
                stateHash = stateHash,
                hasPriorActivity = session.pendingTransition != null || session.graph.totalStates() > 0
            )
        } ?: return false
        recordFatalFailureAndEmitBundle(ctx, session, failure)
        return true
    }

    private fun executeForwardWithRetry(
        ctx: ExplorationContext,
        session: CrawlSessionState,
        snapshot: ParsedAuditSnapshot,
        element: CrawlElement
    ): DispatchAttempt? {
        var attempt = executeElementActionWithMeta(ctx, session, snapshot, element, RetryActionOptions())
        session.stepCount++
        if (!attempt.isFailure) return attempt
        if (recordFailureAndCheckAbort(ctx, session, attempt)) return null

        while (session.pendingTransitionRetriesUsed < ctx.config.transitionRetries) {
            val outcome = runForwardRetryIteration(ctx, session, element, attempt)
            if (outcome.aborted) return null
            if (outcome.recovered != null) return outcome.recovered
            if (outcome.stopRetrying) break
            attempt = outcome.nextAttempt ?: attempt
        }
        return attempt
    }

    private data class RetryLoopOutcome(
        val aborted: Boolean = false,
        val stopRetrying: Boolean = false,
        val recovered: DispatchAttempt? = null,
        val nextAttempt: DispatchAttempt? = null
    )

    private fun runForwardRetryIteration(
        ctx: ExplorationContext,
        session: CrawlSessionState,
        element: CrawlElement,
        currentAttempt: DispatchAttempt
    ): RetryLoopOutcome {
        val retryIdx = session.pendingTransitionRetriesUsed + 1
        val (reaudit, aborted) = captureReauditSnapshot(ctx, session, currentAttempt.pending)
        if (aborted) return RetryLoopOutcome(aborted = true)
        if (reaudit == null) return RetryLoopOutcome(stopRetrying = !hasMoreDevServerRetries(ctx, session))

        val refreshed = findMatchingElement(reaudit.snapshot.elements, element)
        val reauditHash = computeSnapshotHash(reaudit.snapshot, ctx.environment)
        tryRecoverForwardOnReaudit(session, currentAttempt, refreshed, reaudit, reauditHash, retryIdx)?.let {
            return RetryLoopOutcome(recovered = it)
        }
        val next = dispatchForwardRetryStep(ctx, session, reaudit.snapshot, refreshed ?: element, currentAttempt)
        if (recordFailureAndCheckAbort(ctx, session, next)) return RetryLoopOutcome(aborted = true)
        if (!next.isFailure) {
            recordRecoveredDispatchFlake(session, reaudit.snapshot.activity, next.pending, next.initialFailureReason, retryIdx + 1)
            return RetryLoopOutcome(recovered = next)
        }
        return RetryLoopOutcome(nextAttempt = next)
    }

    private fun recordFailureAndCheckAbort(
        ctx: ExplorationContext,
        session: CrawlSessionState,
        attempt: DispatchAttempt
    ): Boolean {
        session.pendingTransition = attempt.pending
        return checkActionFatalAndEmit(ctx, session, allowTransientHttp500 = hasMoreDevServerRetries(ctx, session))
    }

    private fun dispatchForwardRetryStep(
        ctx: ExplorationContext,
        session: CrawlSessionState,
        snapshot: ParsedAuditSnapshot,
        targetElement: CrawlElement,
        priorAttempt: DispatchAttempt
    ): DispatchAttempt {
        val nextAttempt = executeElementActionWithMeta(
            ctx = ctx,
            session = session,
            snapshot = snapshot,
            element = targetElement,
            options = RetryActionOptions(
                fixedSampleInput = priorAttempt.sampleInput,
                countScrollAttempt = false,
                initialFailureReason = priorAttempt.initialFailureReason
            )
        )
        session.stepCount++
        session.pendingTransitionRetriesUsed++
        session.retriedTransitionsCount++
        return nextAttempt
    }

    private fun captureReauditSnapshot(
        ctx: ExplorationContext,
        session: CrawlSessionState,
        pending: PendingAction
    ): Pair<CapturedAudit?, Boolean> {
        sleepForRetry(ctx)
        val isExternal = isReauditExternalPackage(ctx)
        if (checkNonDevServerPreReauditAbort(ctx, session, pending, isExternal)) {
            return null to true
        }
        val reaudit = captureFreshAuditIfInApp(ctx, isExternal)
        if (reaudit != null) return reaudit to false
        return null to handleMissingReauditSnapshot(ctx, session, pending, isExternal)
    }

    private fun isReauditExternalPackage(ctx: ExplorationContext): Boolean {
        if (ctx.adb is SemanticCrawlActionRunner) return false
        val activePkg = ctx.adbClient.resolveActivePackage()
        return activePkg != null && activePkg != ctx.pkg
    }

    private fun checkNonDevServerPreReauditAbort(
        ctx: ExplorationContext,
        session: CrawlSessionState,
        pending: PendingAction,
        isExternal: Boolean
    ): Boolean {
        if (ctx.adb is SemanticCrawlActionRunner) return false
        session.pendingTransition = pending
        return detectAndHandleFatalFailure(ctx, session, isExternal = isExternal, snapshotNull = true)
    }

    private fun captureFreshAuditIfInApp(ctx: ExplorationContext, isExternal: Boolean): CapturedAudit? {
        if (isExternal) return null
        (ctx.adb as? SemanticCrawlActionRunner)?.consumePostActionSnapshotJson()
        return captureAuditWithRaw(ctx)
    }

    private fun handleMissingReauditSnapshot(
        ctx: ExplorationContext,
        session: CrawlSessionState,
        pending: PendingAction,
        isExternal: Boolean
    ): Boolean {
        session.pendingTransition = pending
        if (ctx.adb is SemanticCrawlActionRunner && !isExternal) {
            session.pendingTransitionRetriesUsed++
            session.retriedTransitionsCount++
        }
        val allowTransient = ctx.adb is SemanticCrawlActionRunner &&
            session.pendingTransitionRetriesUsed < ctx.config.transitionRetries
        return detectAndHandleFatalFailure(
            ctx,
            session,
            isExternal = isExternal,
            snapshotNull = !isExternal,
            allowTransientHttp500 = allowTransient
        )
    }

    private fun tryRecoverForwardOnReaudit(
        session: CrawlSessionState,
        attempt: DispatchAttempt,
        refreshed: CrawlElement?,
        reaudit: CapturedAudit,
        reauditHash: String,
        retryIdx: Int
    ): DispatchAttempt? {
        val transitioned = reauditHash != session.currentStateHash
        val inputAlreadyApplied = attempt.inputSent &&
            attempt.sampleInput != null &&
            refreshed?.text == attempt.sampleInput &&
            (attempt.previousText ?: "") != attempt.sampleInput
        if (!transitioned && !inputAlreadyApplied) return null

        val upgradedType = upgradedActionType(attempt.pending.actionType, inputAttempted = attempt.inputSent)
        val upgradedInput = if (upgradedType == ACTION_INPUT) attempt.sampleInput else attempt.pending.inputValue
        session.pendingTransitionRetriesUsed++
        session.retriedTransitionsCount++
        session.quarantinedFlakes.add(
            CrawlFlakeRecord(
                fromHash = session.currentStateHash,
                toHash = reauditHash,
                activity = reaudit.snapshot.activity,
                actionType = upgradedType,
                targetElementId = attempt.pending.elementId,
                targetElementKey = attempt.pending.elementKey,
                failureReason = attempt.initialFailureReason,
                attemptCount = retryIdx,
                recovered = true,
                detail = "Recovered on re-audit after settlement"
            )
        )
        return attempt.copy(
            pending = attempt.pending.copy(actionType = upgradedType, inputValue = upgradedInput),
            isFailure = false
        )
    }

    private fun recordRecoveredDispatchFlake(
        session: CrawlSessionState,
        activity: String,
        pending: PendingAction,
        failureReason: String,
        attemptCount: Int
    ) {
        session.quarantinedFlakes.add(
            CrawlFlakeRecord(
                fromHash = session.currentStateHash,
                toHash = "",
                activity = activity,
                actionType = pending.actionType,
                targetElementId = pending.elementId,
                targetElementKey = pending.elementKey,
                failureReason = failureReason,
                attemptCount = attemptCount,
                recovered = true,
                detail = "Recovered after retry dispatch"
            )
        )
        session.pendingFlakeIndex = session.quarantinedFlakes.lastIndex
    }

    private fun executeBacktrackWithRetry(
        ctx: ExplorationContext,
        session: CrawlSessionState,
        targetStateHash: String
    ): DispatchAttempt? {
        val initialAttempt = executeBacktrackAttempt(ctx, session.currentStateHash, targetStateHash)
        session.stepCount++
        if (!initialAttempt.isFailure || isBacktrackUnsupportedReply(ctx.adb)) return initialAttempt
        if (recordFailureAndCheckAbort(ctx, session, initialAttempt)) return null
        return retryBacktrackLoop(ctx, session, targetStateHash, initialAttempt)
    }

    private fun isBacktrackUnsupportedReply(adb: AdbRunner): Boolean =
        (adb as? SemanticCrawlActionRunner)?.lastHttpReply()?.statusCode == 501

    private fun retryBacktrackLoop(
        ctx: ExplorationContext,
        session: CrawlSessionState,
        targetStateHash: String,
        initialAttempt: DispatchAttempt
    ): DispatchAttempt? {
        var attempt = initialAttempt
        while (session.pendingTransitionRetriesUsed < ctx.config.transitionRetries) {
            val outcome = runBacktrackRetryIteration(ctx, session, targetStateHash, attempt)
            if (outcome.aborted) return null
            if (outcome.recovered != null) return outcome.recovered
            if (outcome.stopRetrying) break
            attempt = outcome.nextAttempt ?: attempt
        }
        return attempt
    }

    private fun runBacktrackRetryIteration(
        ctx: ExplorationContext,
        session: CrawlSessionState,
        targetStateHash: String,
        currentAttempt: DispatchAttempt
    ): RetryLoopOutcome {
        val retryIdx = session.pendingTransitionRetriesUsed + 1
        val (reaudit, aborted) = captureReauditSnapshot(ctx, session, currentAttempt.pending)
        if (aborted) return RetryLoopOutcome(aborted = true)
        if (reaudit == null) return RetryLoopOutcome(stopRetrying = !hasMoreDevServerRetries(ctx, session))
        tryRecoverBacktrackOnReaudit(ctx.environment, session, currentAttempt, reaudit, retryIdx)?.let {
            return RetryLoopOutcome(recovered = it)
        }
        val next = dispatchBacktrackRetryStep(ctx, session, targetStateHash)
        if (recordFailureAndCheckAbort(ctx, session, next)) return RetryLoopOutcome(aborted = true)
        if (!next.isFailure) {
            recordRecoveredDispatchFlake(session, reaudit.snapshot.activity, next.pending, ACTION_BACKTRACK_FAILED, retryIdx + 1)
            return RetryLoopOutcome(recovered = next)
        }
        return RetryLoopOutcome(nextAttempt = next)
    }

    private fun tryRecoverBacktrackOnReaudit(
        environment: Map<String, String>,
        session: CrawlSessionState,
        attempt: DispatchAttempt,
        reaudit: CapturedAudit,
        retryIdx: Int
    ): DispatchAttempt? {
        val reauditHash = computeSnapshotHash(reaudit.snapshot, environment)
        if (reauditHash == session.currentStateHash) return null
        session.pendingTransitionRetriesUsed++
        session.retriedTransitionsCount++
        session.quarantinedFlakes.add(
            CrawlFlakeRecord(
                fromHash = session.currentStateHash,
                toHash = reauditHash,
                activity = reaudit.snapshot.activity,
                actionType = ACTION_BACKTRACK,
                targetElementId = KEYCODE_BACK_ID,
                failureReason = ACTION_BACKTRACK_FAILED,
                attemptCount = retryIdx,
                recovered = true,
                detail = "Recovered backtrack on re-audit after settlement"
            )
        )
        return attempt.copy(isFailure = false)
    }

    private fun dispatchBacktrackRetryStep(
        ctx: ExplorationContext,
        session: CrawlSessionState,
        targetStateHash: String
    ): DispatchAttempt {
        val nextAttempt = executeBacktrackAttempt(ctx, session.currentStateHash, targetStateHash)
        session.stepCount++
        session.pendingTransitionRetriesUsed++
        session.retriedTransitionsCount++
        return nextAttempt
    }

    private fun upgradedActionType(failureActionType: String, inputAttempted: Boolean = false): String = when (failureActionType) {
        ACTION_TAP_FAILED -> if (inputAttempted) ACTION_INPUT else ACTION_TAP
        ACTION_SCROLL_FAILED -> ACTION_SCROLL
        ACTION_INPUT_SKIPPED -> ACTION_INPUT
        else -> failureActionType
    }

    private fun findMatchingElement(elements: List<CrawlElement>, target: CrawlElement): CrawlElement? {
        val key = target.uniqueKey()
        return elements.firstOrNull { it.uniqueKey() == key }
            ?: elements.firstOrNull {
                it.id == target.id && it.className == target.className && it.testTag == target.testTag
            }
            ?: elements.firstOrNull { it.id == target.id && it.className == target.className }
    }

    private fun executeBacktrackAttempt(
        ctx: ExplorationContext,
        stateHash: String,
        targetStateHash: String
    ): DispatchAttempt {
        val backRes = if (ctx.adb is SemanticCrawlActionRunner) {
            ctx.adb.executeCrawlBacktrack()
        } else {
            ctx.adb.run(listOf("shell", "input", "keyevent", "4"))
        }
        if (backRes.exitCode != 0) logWarn("KEYCODE_BACK failed (exit=${backRes.exitCode}) from ${stateHash.take(8)}")
        return DispatchAttempt(
            pending = PendingAction(stateHash, targetStateHash, ACTION_BACKTRACK, KEYCODE_BACK_ID),
            isFailure = backRes.exitCode != 0,
            initialFailureReason = ACTION_BACKTRACK_FAILED
        )
    }

    private fun executeElementActionWithMeta(
        ctx: ExplorationContext,
        session: CrawlSessionState,
        snapshot: ParsedAuditSnapshot,
        element: CrawlElement,
        options: RetryActionOptions
    ): DispatchAttempt {
        if (ctx.adb is SemanticCrawlActionRunner) {
            return executeSemanticElementAction(ctx, session, element, options)
        }
        if (element.hasScrollBy) {
            return executeScrollAction(ctx, session, snapshot, element, options)
        }
        return executeAdbTapOrInput(ctx, session, snapshot, element, options)
    }

    private fun executeAdbTapOrInput(
        ctx: ExplorationContext,
        session: CrawlSessionState,
        snapshot: ParsedAuditSnapshot,
        element: CrawlElement,
        options: RetryActionOptions
    ): DispatchAttempt {
        val sampleInput = resolveEditableSampleInput(session, element, options.fixedSampleInput)
        val safeDensity = normalizeDensity(snapshot.density)
        val cx = element.centerX(safeDensity, screenPx(snapshot.screenWidthDp, safeDensity))
        val cy = element.centerY(safeDensity, screenPx(snapshot.screenHeightDp, safeDensity))
        val tapRes = ctx.adb.run(listOf("shell", "input", "tap", cx.toString(), cy.toString()))
        if (tapRes.exitCode != 0) {
            logWarn("Tap failed (exit=${tapRes.exitCode}) on '${element.id}' at ($cx,$cy)")
            return DispatchAttempt(
                pending = PendingAction(session.currentStateHash, null, ACTION_TAP_FAILED, element.id, elementKey = element.uniqueKey()),
                sampleInput = sampleInput,
                isFailure = true,
                initialFailureReason = options.initialFailureReason.ifEmpty { ACTION_TAP_FAILED }
            )
        }
        if (sampleInput != null) {
            return executeAdbInputAfterTap(ctx, session, element, sampleInput, options.initialFailureReason)
        }
        return DispatchAttempt(
            pending = PendingAction(session.currentStateHash, null, ACTION_TAP, element.id, elementKey = element.uniqueKey()),
            isFailure = false,
            initialFailureReason = options.initialFailureReason
        )
    }

    private fun resolveEditableSampleInput(
        session: CrawlSessionState,
        element: CrawlElement,
        fixedSampleInput: String?
    ): String? {
        if (!element.isEditable && !element.isInputField) return null
        return fixedSampleInput ?: InputMutationGenerator.sampleValue(selectInputPartition(session.inputAttemptIndex++))
    }

    private fun executeAdbInputAfterTap(
        ctx: ExplorationContext,
        session: CrawlSessionState,
        element: CrawlElement,
        sampleInput: String,
        initialFailureReason: String
    ): DispatchAttempt {
        ctx.sleepFn(INPUT_FOCUS_DELAY_MS)
        val applied = ctx.adbClient.sendInputText(sampleInput, clearFirst = true)
        val retryableSkip = !applied && !ctx.adbClient.lastInputSkippedByCapability
        return DispatchAttempt(
            pending = PendingAction(
                fromHash = session.currentStateHash, targetStateHash = null,
                actionType = if (applied) ACTION_INPUT else ACTION_INPUT_SKIPPED,
                elementId = element.id, inputValue = sampleInput,
                elementKey = element.uniqueKey()
            ),
            sampleInput = sampleInput,
            isFailure = retryableSkip,
            initialFailureReason = initialFailureReason.ifEmpty { ACTION_INPUT_SKIPPED },
            inputSent = true,
            previousText = element.text
        )
    }

    private fun executeSemanticElementAction(
        ctx: ExplorationContext,
        session: CrawlSessionState,
        element: CrawlElement,
        options: RetryActionOptions
    ): DispatchAttempt = if (element.hasScrollBy) {
        executeSemanticScroll(ctx, session, element, options)
    } else {
        executeSemanticTapOrInput(ctx, session, element, options)
    }

    private fun executeSemanticScroll(
        ctx: ExplorationContext,
        session: CrawlSessionState,
        element: CrawlElement,
        options: RetryActionOptions
    ): DispatchAttempt {
        val runner = ctx.adb as SemanticCrawlActionRunner
        if (options.countScrollAttempt) {
            val attempts = (session.scrollAttemptsPerState[session.currentStateHash] ?: 0) + 1
            session.scrollAttemptsPerState[session.currentStateHash] = attempts
        }
        val res = runner.executeCrawlAction(element, minTouchTargetDp = ctx.config.minTouchTargetDp)
        val ok = res.exitCode == 0
        val actionType = if (ok) ACTION_SCROLL else ACTION_SCROLL_FAILED
        return DispatchAttempt(
            pending = PendingAction(session.currentStateHash, null, actionType, element.id, elementKey = element.uniqueKey()),
            isFailure = !ok,
            initialFailureReason = options.initialFailureReason.ifEmpty { ACTION_SCROLL_FAILED }
        )
    }

    private fun executeSemanticTapOrInput(
        ctx: ExplorationContext,
        session: CrawlSessionState,
        element: CrawlElement,
        options: RetryActionOptions
    ): DispatchAttempt {
        val runner = ctx.adb as SemanticCrawlActionRunner
        val sampleInput = resolveEditableSampleInput(session, element, options.fixedSampleInput)
        val res = runner.executeCrawlAction(element, sampleInput, ctx.config.minTouchTargetDp)
        val ok = res.exitCode == 0
        val actionType = when {
            !ok -> ACTION_TAP_FAILED
            sampleInput != null -> ACTION_INPUT
            else -> ACTION_TAP
        }
        return DispatchAttempt(
            pending = PendingAction(
                fromHash = session.currentStateHash,
                targetStateHash = null,
                actionType = actionType,
                elementId = element.id,
                inputValue = sampleInput,
                elementKey = element.uniqueKey()
            ),
            sampleInput = sampleInput,
            isFailure = !ok,
            initialFailureReason = options.initialFailureReason.ifEmpty { ACTION_TAP_FAILED },
            inputSent = sampleInput != null,
            previousText = element.text
        )
    }

    private data class ScrollSwipeEndpoints(val cx: Int, val startY: Int, val endY: Int)

    private fun executeScrollAction(
        ctx: ExplorationContext,
        session: CrawlSessionState,
        snapshot: ParsedAuditSnapshot,
        element: CrawlElement,
        options: RetryActionOptions
    ): DispatchAttempt {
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
            return DispatchAttempt(
                pending = PendingAction(session.currentStateHash, null, ACTION_SCROLL_FAILED, element.id, elementKey = element.uniqueKey()),
                isFailure = true,
                initialFailureReason = options.initialFailureReason.ifEmpty { ACTION_SCROLL_FAILED }
            )
        }
        return DispatchAttempt(
            pending = PendingAction(session.currentStateHash, null, ACTION_SCROLL, element.id, elementKey = element.uniqueKey()),
            isFailure = false,
            initialFailureReason = options.initialFailureReason
        )
    }

    private fun computeScrollSwipeEndpoints(snapshot: ParsedAuditSnapshot, element: CrawlElement): ScrollSwipeEndpoints {
        val safeDensity = normalizeDensity(snapshot.density)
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

    private fun captureAuditWithRaw(ctx: ExplorationContext): CapturedAudit? {
        val raw = fetchRawAuditJson(ctx) ?: return null
        val parsed = parseAuditSnapshotFromJson(raw) ?: return null
        return CapturedAudit(raw, parsed)
    }

    private fun fetchRawAuditJson(ctx: ExplorationContext): String? {
        val semanticRunner = ctx.adb as? SemanticCrawlActionRunner
        if (semanticRunner != null) {
            val cached = semanticRunner.consumePostActionSnapshotJson()
            if (cached != null && isCachedSnapshotThresholdCompatible(cached, ctx.config.minTouchTargetDp)) {
                return cached
            }
            return semanticRunner.fetchAuditJson(ctx.config.minTouchTargetDp)
        }
        val fast = ctx.config.delayMs == 0L
        return ctx.adbClient.captureAuditJson(
            pkg = ctx.pkg,
            minTouchTargetDp = ctx.config.minTouchTargetDp,
            maxAttempts = if (fast) FAST_AUDIT_MAX_ATTEMPTS else DEVICE_AUDIT_MAX_ATTEMPTS,
            intervalMs = if (fast) 0L else DEVICE_AUDIT_INTERVAL_MS
        )
    }

    private fun isCachedSnapshotThresholdCompatible(rawJson: String, expectedMinTouchTargetDp: Int): Boolean {
        val obj = SafeJson.parseObjectOrNull(rawJson) ?: return false
        val actualThreshold = SafeJson.intOrNull(obj["target_threshold_dp"])
        return if (actualThreshold != null) {
            actualThreshold == expectedMinTouchTargetDp
        } else {
            expectedMinTouchTargetDp == 48
        }
    }

    private fun cachePreStepDesktopFrame(
        ctx: ExplorationContext,
        session: CrawlSessionState,
        rawJson: String,
        stateHash: String
    ) {
        session.lastPreStepStateHash = stateHash
        session.lastPreStepRawJson = rawJson
        if (ctx.adb is SemanticCrawlActionRunner && stateHash != session.lastCapturedPngStateHash) {
            ctx.adb.capturePngBytes()?.let { bytes ->
                session.lastPreStepCapturePng = bytes
                session.lastCapturedPngStateHash = stateHash
            }
        }
    }

    private fun maybeEmitTouchViolationBundle(
        ctx: ExplorationContext,
        session: CrawlSessionState,
        captured: CapturedAudit,
        stateHash: String
    ) {
        if (!ctx.config.assertTouch || captured.snapshot.violationsCount <= 0) return
        if (!session.emittedTouchBundleHashes.add(stateHash)) return
        val failingElem = captured.snapshot.elements.firstOrNull { !it.passes48dp }
        val summary = "Found ${captured.snapshot.violationsCount} touch target violations on ${captured.snapshot.activity}"
        val logs = CrawlFailureDetector.buildTouchViolationLogsExcerpt(
            adb = ctx.adb,
            pkg = ctx.pkg,
            activity = captured.snapshot.activity,
            stateHash = stateHash,
            violationsCount = captured.snapshot.violationsCount,
            startLogcatCursor = ctx.startLogcatCursor
        )
        val fallbackPng = if (ctx.adb is SemanticCrawlActionRunner && session.lastCapturedPngStateHash == stateHash) {
            session.lastPreStepCapturePng
        } else {
            null
        }
        val info = ReproducerBundleWriter.emit(
            ReproducerBundleWriter.EmitRequest(
                bundleRootDir = effectiveBundleDir(ctx.config),
                bundleId = session.nextBundleId(ReproducerReason.TouchViolation, stateHash),
                reason = ReproducerReason.TouchViolation,
                targetPackage = ctx.pkg,
                graph = session.graph,
                failingStateHash = stateHash,
                rootStateHash = session.rootStateHash,
                triggeringTransition = null,
                failingElementId = failingElem?.id,
                rawAuditJson = captured.rawJson,
                fallbackScreenshotPng = fallbackPng,
                logsExcerpt = logs,
                errorSummary = summary,
                adb = ctx.adb,
                driverMode = resolveDriverMode(ctx.adb)
            )
        )
        session.reproducerBundles.add(info)
    }

    private fun detectAndHandleFatalFailure(
        ctx: ExplorationContext,
        session: CrawlSessionState,
        isExternal: Boolean,
        snapshotNull: Boolean,
        allowTransientHttp500: Boolean = false
    ): Boolean {
        val stateHash = session.pendingTransition?.fromHash ?: session.currentStateHash
        val failure = when {
            ctx.adb is SemanticCrawlActionRunner -> CrawlFailureDetector.detectDevServerFailure(
                runner = ctx.adb,
                initialLastError = ctx.initialLastError,
                pkg = ctx.pkg,
                stateHash = stateHash,
                duringAction = false,
                allowTransientHttp500 = allowTransientHttp500
            )
            isExternal || snapshotNull -> CrawlFailureDetector.detectAndroidFailure(
                adb = ctx.adb,
                pkg = ctx.pkg,
                startLogcatCursor = ctx.startLogcatCursor,
                stateHash = stateHash,
                hasPriorActivity = session.pendingTransition != null || session.graph.totalStates() > 0
            )
            else -> null
        } ?: return false
        recordFatalFailureAndEmitBundle(ctx, session, failure)
        return true
    }

    private fun recordFatalFailureAndEmitBundle(
        ctx: ExplorationContext,
        session: CrawlSessionState,
        failure: CrawlFailureDetector.DetectedFailure
    ) {
        session.fatalFailure = failure
        val pending = session.pendingTransition
        session.pendingTransition = null
        val failingHash = pending?.fromHash ?: session.currentStateHash.ifEmpty { session.rootStateHash ?: "root" }
        val rawAudit = session.rawSnapshotsByHash[failingHash] ?: session.lastPreStepRawJson
        val triggerTransition = pending?.toTransition(failingHash)
        val fallbackPng = if (ctx.adb is SemanticCrawlActionRunner) session.lastPreStepCapturePng else null
        val info = ReproducerBundleWriter.emit(
            ReproducerBundleWriter.EmitRequest(
                bundleRootDir = effectiveBundleDir(ctx.config),
                bundleId = session.nextBundleId(failure.reason, failingHash),
                reason = failure.reason,
                targetPackage = ctx.pkg,
                graph = session.graph,
                failingStateHash = failingHash,
                rootStateHash = session.rootStateHash,
                triggeringTransition = triggerTransition,
                failingElementId = pending?.elementId,
                rawAuditJson = rawAudit,
                fallbackScreenshotPng = fallbackPng,
                logsExcerpt = failure.logsExcerpt,
                errorSummary = failure.errorMessage,
                adb = ctx.adb,
                driverMode = resolveDriverMode(ctx.adb)
            )
        )
        session.reproducerBundles.add(info)
        logWarn("${failure.reason.wireName()} detected: ${failure.errorMessage}")
    }

    private fun effectiveBundleDir(config: CrawlCommandConfig): String {
        val explicit = config.bundleDir?.takeIf { it.isNotBlank() }
        return if (explicit == null || explicit == CrawlCommandConfig.DEFAULT_BUNDLE_DIR) {
            CliArtifactPaths.reproducersDir()
        } else {
            explicit
        }
    }

    private fun resolveDriverMode(adb: AdbRunner): String {
        if (adb !is SemanticCrawlActionRunner) return "adb"
        return when (FlowDebuggerCli.driverModeOverride) {
            "simctl" -> "simctl"
            else -> "devserver"
        }
    }

    internal fun parseAuditSnapshotFromJson(rawJson: String): ParsedAuditSnapshot? {
        val root = parseJsonObjectOrNull(rawJson) ?: return null
        if ("error" in root) return null
        val viewPool = extractViewBoundsPool(root)
        val rawDensity = SafeJson.doubleOrNull(root["density"])?.toFloat() ?: 1.0f
        return ParsedAuditSnapshot(
            activity = root.str("activity") ?: "UnknownActivity",
            density = normalizeDensity(rawDensity),
            screenWidthDp = root.intField("screen_width_dp") ?: DEFAULT_SCREEN_WIDTH_DP,
            screenHeightDp = root.intField("screen_height_dp") ?: DEFAULT_SCREEN_HEIGHT_DP,
            violationsCount = root.intField("touch_target_violations_count") ?: 0,
            elements = extractInteractiveElements(root, viewPool),
            layoutDefectsCount = root.intField("layout_issues_count") ?: 0
        )
    }

    private fun parseJsonObjectOrNull(rawJson: String): JsonObject? = SafeJson.parseObjectOrNull(rawJson)

    private fun normalizeDensity(rawDensity: Float): Float = if (rawDensity.isFinite() && rawDensity > 0f) rawDensity else 1.0f
    private fun JsonObject.str(key: String): String? = SafeJson.strOrNull(this[key])
    private fun JsonObject.intField(key: String): Int? = SafeJson.intOrNull(this[key])

    private fun parseDirectBounds(b: JsonObject, fallbackWidth: Int?, fallbackHeight: Int?): ElementBounds {
        val left = b.intField("left") ?: 0
        val top = b.intField("top") ?: 0
        val width = b.intField("width") ?: b.intField("right")?.let { it - left } ?: fallbackWidth ?: DEFAULT_ELEMENT_SIZE_DP
        val height = b.intField("height") ?: b.intField("bottom")?.let { it - top } ?: fallbackHeight ?: DEFAULT_ELEMENT_SIZE_DP
        return ElementBounds(left, top, width, height)
    }

    private fun extractViewBoundsPool(root: JsonObject): MutableList<ViewBoundsEntry> {
        val viewsArray = SafeJson.arrayOrNull(root["views"]) ?: return mutableListOf()
        return viewsArray.mapNotNullTo(mutableListOf()) { v ->
            val vObj = SafeJson.objOrNull(v) ?: return@mapNotNullTo null
            val id = vObj.str("id") ?: return@mapNotNullTo null
            val b = SafeJson.objOrNull(vObj["bounds_dp"]) ?: return@mapNotNullTo null
            val left = b.intField("left") ?: 0
            val top = b.intField("top") ?: 0
            ViewBoundsEntry(
                id = id, className = vObj.str("class"), left = left, top = top,
                width = b.intField("width") ?: b.intField("right")?.let { it - left },
                height = b.intField("height") ?: b.intField("bottom")?.let { it - top }
            )
        }
    }

    private fun extractInteractiveElements(root: JsonObject, viewPool: MutableList<ViewBoundsEntry>): List<CrawlElement> {
        val arr = SafeJson.arrayOrNull(root["interactive_elements"])
            ?: SafeJson.arrayOrNull(root["elements"])
            ?: return emptyList()
        return arr.mapNotNull { SafeJson.objOrNull(it)?.let { obj -> parseElementFromJson(obj, viewPool) } }
    }

    private fun parseElementFromJson(obj: JsonObject, viewPool: MutableList<ViewBoundsEntry>): CrawlElement? {
        val id = obj.str("id") ?: "unknown"
        val className = obj.str("class") ?: "View"
        val bounds = resolveElementBounds(obj, viewPool, id, className)
        if (bounds.width <= 0 || bounds.height <= 0) return null
        val passes = SafeJson.boolOrNull(obj["passes_48dp"]) ?: SafeJson.boolOrNull(obj["passes_touch_target"]) ?: true
        val editable = resolveEditableFlag(obj, id, className)
        val actions = SafeJson.arrayOrNull(obj["actions"])?.mapNotNull { SafeJson.strOrNull(it) } ?: emptyList()
        return CrawlElement(
            id = id,
            className = className,
            leftDp = bounds.left,
            topDp = bounds.top,
            widthDp = bounds.width,
            heightDp = bounds.height,
            passes48dp = passes,
            isInputField = editable,
            isEditable = editable,
            actions = actions,
            text = obj.str("text"),
            contentDesc = obj.str("content_desc"),
            testTag = obj.str("test_tag")
        )
    }

    private fun resolveElementBounds(
        obj: JsonObject,
        viewPool: MutableList<ViewBoundsEntry>,
        id: String,
        className: String
    ): ElementBounds {
        val elemW = obj.intField("width_dp")
        val elemH = obj.intField("height_dp")
        SafeJson.objOrNull(obj["bounds_dp"])?.let { direct ->
            val parsed = parseDirectBounds(direct, elemW, elemH)
            removeMatchedViewEntry(viewPool, id, className, parsed)
            return parsed
        }
        val preferredSize = if (elemW != null && elemH != null) elemW to elemH else null
        val pooled = consumeMatchingViewEntry(viewPool, id, className, preferredSize)
        return ElementBounds(
            left = pooled?.left ?: 0, top = pooled?.top ?: 0,
            width = elemW ?: pooled?.width ?: DEFAULT_ELEMENT_SIZE_DP,
            height = elemH ?: pooled?.height ?: DEFAULT_ELEMENT_SIZE_DP
        )
    }

    private fun removeMatchedViewEntry(
        viewPool: MutableList<ViewBoundsEntry>,
        id: String,
        className: String,
        parsed: ElementBounds
    ) {
        val matchedIdx = viewPool.indexOfFirst {
            it.id == id && (it.className == null || it.className == className) &&
                it.left == parsed.left && it.top == parsed.top
        }
        if (matchedIdx >= 0) viewPool.removeAt(matchedIdx)
    }

    private fun consumeMatchingViewEntry(
        pool: MutableList<ViewBoundsEntry>,
        id: String,
        className: String,
        preferredSize: Pair<Int, Int>?
    ): ViewBoundsEntry? {
        val idx = listOfNotNull(
            preferredSize?.let { (w, h) -> pool.indexOfFirst { it.id == id && it.className == className && it.width == w && it.height == h }.takeIf { it >= 0 } },
            preferredSize?.let { (w, h) -> pool.indexOfFirst { it.id == id && it.width == w && it.height == h }.takeIf { it >= 0 } },
            pool.indexOfFirst { it.id == id && it.className == className }.takeIf { it >= 0 },
            pool.indexOfFirst { it.id == id }.takeIf { it >= 0 }
        ).firstOrNull() ?: return null
        return pool.removeAt(idx)
    }

    private fun resolveEditableFlag(obj: JsonObject, id: String, className: String): Boolean {
        SafeJson.boolOrNull(obj["is_editable"])?.let { return it }
        return className.contains("Edit", ignoreCase = true) ||
            className.contains("TextField", ignoreCase = true) ||
            id.contains("input", ignoreCase = true)
    }

    private fun buildCrawlResult(session: CrawlSessionState) = CrawlResult(
        graph = session.graph,
        totalStepsExecuted = session.stepCount,
        totalStatesDiscovered = session.graph.totalStates(),
        totalViolationsCount = session.graph.totalViolations(),
        isSuccess = session.fatalFailure == null,
        errorMessage = session.fatalFailure?.errorMessage,
        reproducerBundles = session.reproducerBundles.toList(),
        quarantinedFlakes = session.quarantinedFlakes.toList(),
        retriedTransitionsCount = session.retriedTransitionsCount
    )

    private fun logWarn(message: String) {
        CliRuntime.printStderr("[-] Warning: $message")
    }

    internal const val ACTION_TAP = "tap"
    internal const val ACTION_TAP_FAILED = "tap_failed"
    internal const val ACTION_INPUT = "input"
    internal const val ACTION_INPUT_SKIPPED = "input_skipped"
    internal const val ACTION_BACKTRACK = "backtrack"
    internal const val ACTION_BACKTRACK_FAILED = "backtrack_failed"
    internal const val ACTION_SCROLL = "scroll"
    internal const val ACTION_SCROLL_FAILED = "scroll_failed"
    internal const val FAILURE_TRANSIENT_NULL_SNAPSHOT = "transient_null_snapshot"
    internal const val FAILURE_TRANSIENT_UNSETTLED = "transient_settlement_unsettled"
    internal const val MAX_SCROLLS_PER_STATE = 2
    private const val KEYCODE_BACK_ID = "KEYCODE_BACK"
}
