package com.jefferyforbes.flowdebugger.cli.compare.record

import com.jefferyforbes.flowdebugger.cli.adb.Adb
import com.jefferyforbes.flowdebugger.cli.adb.AdbAuditClient
import com.jefferyforbes.flowdebugger.cli.adb.SelectorResolver
import com.jefferyforbes.flowdebugger.cli.CliPlatformUtils
import com.jefferyforbes.flowdebugger.cli.CliRuntime
import com.jefferyforbes.flowdebugger.cli.ProcessExecutor
import com.jefferyforbes.flowdebugger.cli.SafeJson
import com.jefferyforbes.flowdebugger.cli.compare.model.CompareSpec
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource
import kotlinx.serialization.json.JsonObject

/** Brings the device to a given step via SDK actions, ADB interactive selectors, step_commands, or am start. */
internal class StepDriver(
    private val spec: CompareSpec,
    private val adb: Adb,
    private val mode: String,
    private val processExecutor: ProcessExecutor = CliRuntime.processExecutorOverride ?: CliRuntime.defaultProcessExecutor,
    private val auditClient: AdbAuditClient = AdbAuditClient(adb, sleepFn = { CliRuntime.sleepMs(it) })
) {
    private val action = "com.jefferyforbes.flowdebugger."
    private var atPreparedStepZero: Boolean = false
    private val cachedActionSteps: List<JsonObject> by lazy { loadConfiguredActionSteps() }

    fun prepare() {
        atPreparedStepZero = false
        val flow = spec.flow ?: return
        val pkg = spec.packageName ?: return
        require(CliPlatformUtils.isValidPackageName(pkg)) { "Invalid Android package name: '$pkg'" }
        launchActivity(pkg, 0)
        val packageSpecificFlows = "/data/local/tmp/flows_${pkg}.json"
        if (adb.run("push", flow.flowsJson, packageSpecificFlows) != 0) error("Failed to push ${flow.flowsJson}")
        adb.broadcast(action + "HOT_RELOAD", pkg, listOf("--es", "file", packageSpecificFlows))
        SettlementPoller.awaitHotReloadAck(auditClient, pkg)
        adb.broadcast(action + "ACTION", pkg, listOf("--es", "preset", flow.id, "--es", "action", "load"))
        if (!waitForStep(pkg, 0)) println("Warning: step-ready signal not observed for step 0")
        atPreparedStepZero = true
    }

    internal fun rewindToStart() {
        atPreparedStepZero = false
        val pkg = spec.packageName
        val flow = spec.flow
        if (flow != null && pkg != null) {
            adb.broadcast(action + "STOP", pkg)
            adb.broadcast(action + "ACTION", pkg, listOf("--es", "preset", flow.id, "--es", "action", "load"))
            if (!waitForStep(pkg, 0)) println("Warning: step-ready signal not observed for step 0")
            return
        }
        val cmds = spec.stepCommands
        if (cmds != null && cmds.isNotEmpty()) {
            executeStepCommand(cmds[0])
        } else if (pkg != null && spec.activity != null) {
            launchActivity(pkg, 0)
        }
    }

    fun goTo(step: Int) {
        require(step >= 0) { "step must be >= 0, got $step" }
        if (step == 0) {
            advanceToStepZero()
            return
        }
        atPreparedStepZero = false
        advanceToNonZeroStep(step)
    }

    private fun advanceToStepZero() {
        if (atPreparedStepZero) {
            atPreparedStepZero = false
            return
        }
        rewindToStart()
    }

    private fun advanceToNonZeroStep(step: Int) {
        val pkg = spec.packageName
        val actionObj = cachedActionSteps.getOrNull(step)?.takeIf { isInteractiveActionStep(it) }
        if (actionObj != null && pkg != null) {
            executeActionStep(pkg, actionObj, step)
            return
        }
        if (spec.flow != null && pkg != null) {
            adb.broadcast(action + "STEP_NEXT", pkg)
            if (!waitForStep(pkg, step)) println("Warning: step-ready signal not observed for step $step")
            return
        }
        val cmds = spec.stepCommands
        if (cmds != null && step < cmds.size) {
            executeStepCommand(cmds[step])
        } else if (pkg != null && spec.activity != null) {
            launchActivity(pkg, step)
        }
    }

    internal fun executeActionStep(pkg: String, stepObj: JsonObject, stepIndex: Int) {
        val stepName = SafeJson.strOrNull(stepObj["name"]) ?: "step_$stepIndex"
        val stepType = SafeJson.strOrNull(stepObj["type"])?.trim()?.lowercase().orEmpty()
        when (stepType) {
            "tap" -> performTapStep(pkg, stepName, stepIndex, stepObj)
            "input" -> performInputStep(pkg, stepName, stepIndex, stepObj)
            "scroll" -> performScrollStep(pkg, stepName, stepIndex, stepObj)
            "wait_for" -> performWaitForStep(pkg, stepName, stepIndex, stepObj)
            "assert" -> performAssertStep(pkg, stepName, stepIndex, stepObj)
            else -> throw JourneyStepFailure(
                stepName, stepIndex, JourneyStepFailure.FailureKind.ASSERTION_FAILED,
                "Unsupported interactive step type '$stepType'"
            )
        }
    }

    private fun performTapStep(pkg: String, stepName: String, stepIndex: Int, stepObj: JsonObject) {
        val match = awaitUnoccludedStableTarget(pkg, stepName, stepIndex, stepObj)
        if (adb.run(listOf("shell", "input", "tap", match.centerPxX.toString(), match.centerPxY.toString())).exitCode != 0) {
            throw JourneyStepFailure(stepName, stepIndex, JourneyStepFailure.FailureKind.UNSETTLED, "Failed to inject ADB tap at (${match.centerPxX}, ${match.centerPxY})")
        }
    }

    private fun performInputStep(pkg: String, stepName: String, stepIndex: Int, stepObj: JsonObject) {
        val match = awaitUnoccludedStableTarget(pkg, stepName, stepIndex, stepObj)
        if (adb.run(listOf("shell", "input", "tap", match.centerPxX.toString(), match.centerPxY.toString())).exitCode != 0) {
            throw JourneyStepFailure(stepName, stepIndex, JourneyStepFailure.FailureKind.UNSETTLED, "Failed to tap INPUT target at (${match.centerPxX}, ${match.centerPxY})")
        }
        val inputText = SafeJson.strOrNull(stepObj["input_text"])
            ?: SafeJson.strOrNull(SafeJson.objOrNull(stepObj["extras"])?.get("text"))
            ?: ""
        val requireExactUnicode = SafeJson.boolOrNull(stepObj["require_exact_unicode"]) ?: false
        val ok = auditClient.sendInputText(
            text = inputText,
            clearFirst = true,
            autoSwitchIme = true,
            allowAsciiFallback = !requireExactUnicode
        )
        if (!ok) {
            throw JourneyStepFailure(
                stepName, stepIndex, JourneyStepFailure.FailureKind.INPUT_REJECTED,
                "Failed to inject text for step '$stepName' (requireExactUnicode=$requireExactUnicode)"
            )
        }
    }

    private fun performScrollStep(pkg: String, stepName: String, stepIndex: Int, stepObj: JsonObject) {
        val explicitSelector = SafeJson.objOrNull(stepObj["selector"])
        val query = SelectorResolver.parseSelector(stepObj)
        val hasTarget = explicitSelector != null || !(SafeJson.strOrNull(stepObj["target"]).isNullOrBlank())
        val auditJson = if (hasTarget) auditClient.captureAuditJson(pkg, maxAttempts = 2) else null
        val match = auditJson?.let {
            (SelectorResolver.resolve(it, query, explicitSelector == null) as? SelectorResolver.Outcome.Found)?.match
        }
        val (viewportW, viewportH) = resolveViewportCenterPx(auditJson)
        val cx = match?.centerPxX ?: viewportW
        val cy = match?.centerPxY ?: viewportH
        val (dx, dy) = resolveSwipeOffsets(SafeJson.strOrNull(stepObj["direction"]))
        val swipeRes = adb.run(listOf("shell", "input", "swipe", cx.toString(), cy.toString(), (cx + dx).toString(), (cy + dy).toString(), "250"))
        if (swipeRes.exitCode != 0) {
            throw JourneyStepFailure(stepName, stepIndex, JourneyStepFailure.FailureKind.UNSETTLED, "Failed to inject ADB scroll swipe at ($cx, $cy)")
        }
    }

    private fun resolveViewportCenterPx(auditJson: String?): Pair<Int, Int> {
        val obj = auditJson?.let { SafeJson.parseObjectOrNull(it) } ?: return 540 to 960
        val density = (SafeJson.doubleOrNull(obj["density"]) ?: 1.0).takeIf { it > 0.0 } ?: 1.0
        val wDp = SafeJson.intOrNull(obj["screen_width_dp"]) ?: return 540 to 960
        val hDp = SafeJson.intOrNull(obj["screen_height_dp"]) ?: return 540 to 960
        return ((wDp * density) / 2.0).toInt().coerceAtLeast(1) to ((hDp * density) / 2.0).toInt().coerceAtLeast(1)
    }

    private fun resolveSwipeOffsets(direction: String?): Pair<Int, Int> = when (direction?.trim()?.lowercase()) {
        "up" -> 0 to 500
        "left" -> 400 to 0
        "right" -> -400 to 0
        else -> 0 to -500
    }

    private fun performWaitForStep(pkg: String, stepName: String, stepIndex: Int, stepObj: JsonObject) {
        val timeoutMs = (SafeJson.intOrNull(stepObj["timeout_ms"])?.toLong() ?: 5_000L).coerceIn(100L, 15_000L)
        val maxAttempts = (timeoutMs / 100L).toInt().coerceAtLeast(2)
        val deadline = TimeSource.Monotonic.markNow() + timeoutMs.milliseconds
        for (attempt in 0 until maxAttempts) {
            val failure = checkAssertionOnScreen(pkg, stepName, stepIndex, stepObj, JourneyStepFailure.FailureKind.TIMEOUT)
            if (failure == null) return
            if (attempt >= maxAttempts - 1 || deadline.hasPassedNow()) break
            CliRuntime.sleepMs(100L)
        }
        throw JourneyStepFailure(stepName, stepIndex, JourneyStepFailure.FailureKind.TIMEOUT, "WAIT_FOR timed out for step '$stepName' after ${timeoutMs}ms")
    }

    private fun performAssertStep(pkg: String, stepName: String, stepIndex: Int, stepObj: JsonObject) {
        val failure = checkAssertionOnScreen(pkg, stepName, stepIndex, stepObj, JourneyStepFailure.FailureKind.ASSERTION_FAILED)
        if (failure != null) throw failure
    }

    private fun checkAssertionOnScreen(
        pkg: String,
        stepName: String,
        stepIndex: Int,
        stepObj: JsonObject,
        failureKind: JourneyStepFailure.FailureKind
    ): JourneyStepFailure? {
        val auditJson = auditClient.captureAuditJson(pkg, maxAttempts = 1, intervalMs = 0L)
            ?: return JourneyStepFailure(stepName, stepIndex, failureKind, "No layout audit available for '$stepName'")
        val query = SelectorResolver.parseSelector(stepObj)
        val allowAnyFallback = SafeJson.objOrNull(stepObj["selector"]) == null
        val outcome = SelectorResolver.resolve(auditJson, query, allowAnyFallback)
        val expectedVisible = SafeJson.boolOrNull(stepObj["expected_visible"]) ?: true
        if (!expectedVisible) {
            return if (outcome is SelectorResolver.Outcome.NotFound) null
            else JourneyStepFailure(stepName, stepIndex, failureKind, "Expected target for '$stepName' to be hidden")
        }
        return when (outcome) {
            is SelectorResolver.Outcome.Found ->
                verifyExpectedNodeText(outcome.match, stepObj, query.exactText, stepName, stepIndex, failureKind)
            is SelectorResolver.Outcome.Occluded -> JourneyStepFailure(
                stepName, stepIndex, JourneyStepFailure.FailureKind.OCCLUDED,
                "Target '${outcome.match.id}' occluded by '${outcome.blockerId}' (${outcome.blockerLayer})"
            )
            SelectorResolver.Outcome.NotFound ->
                JourneyStepFailure(stepName, stepIndex, failureKind, "Selector not found for '$stepName'")
        }
    }

    private fun verifyExpectedNodeText(
        match: SelectorResolver.ResolvedMatch,
        stepObj: JsonObject,
        exactText: Boolean,
        stepName: String,
        stepIndex: Int,
        failureKind: JourneyStepFailure.FailureKind
    ): JourneyStepFailure? {
        val expectedText = SafeJson.strOrNull(stepObj["expected_text"]) ?: return null
        val actualText = match.text ?: match.contentDesc ?: ""
        val ok = if (exactText) actualText == expectedText else actualText.contains(expectedText)
        return if (ok) null else JourneyStepFailure(stepName, stepIndex, failureKind, "Expected text '$expectedText' for '$stepName', got '$actualText'")
    }

    private fun awaitUnoccludedStableTarget(
        pkg: String,
        stepName: String,
        stepIndex: Int,
        stepObj: JsonObject
    ): SelectorResolver.ResolvedMatch {
        val query = SelectorResolver.parseSelector(stepObj)
        val timeoutMs = (SafeJson.intOrNull(stepObj["timeout_ms"])?.toLong() ?: 4_000L).coerceIn(200L, 15_000L)
        val allowAnyFallback = SafeJson.objOrNull(stepObj["selector"]) == null
        return when (val outcome = SettlementPoller.awaitStableTarget(auditClient, pkg, query, allowAnyFallback, timeoutMs)) {
            is SelectorResolver.Outcome.Found -> outcome.match
            is SelectorResolver.Outcome.Occluded -> throw JourneyStepFailure(
                stepName, stepIndex, JourneyStepFailure.FailureKind.OCCLUDED,
                "Target '${outcome.match.id}' occluded by '${outcome.blockerId}' (${outcome.blockerLayer})"
            )
            SelectorResolver.Outcome.NotFound -> throw JourneyStepFailure(
                stepName, stepIndex, JourneyStepFailure.FailureKind.NOT_FOUND,
                "Target selector for step '$stepName' not found on screen"
            )
        }
    }

    private fun loadConfiguredActionSteps(): List<JsonObject> {
        SafeJson.arrayOrNull(spec.raw["steps"])?.let { rawSteps ->
            return rawSteps.mapNotNull { SafeJson.objOrNull(it) }
        }
        val flow = spec.flow ?: return emptyList()
        val text = runCatching { CliRuntime.readFileBytes(flow.flowsJson)?.decodeToString() }.getOrNull() ?: return emptyList()
        val root = SafeJson.parseObjectOrNull(text) ?: return emptyList()
        val flows = SafeJson.arrayOrNull(root["flows"]) ?: return emptyList()
        val matching = flows.mapNotNull { SafeJson.objOrNull(it) }.firstOrNull { SafeJson.strOrNull(it["id"]) == flow.id }
            ?: return emptyList()
        return SafeJson.arrayOrNull(matching["steps"])?.mapNotNull { SafeJson.objOrNull(it) } ?: emptyList()
    }

    private fun isInteractiveActionStep(stepObj: JsonObject): Boolean {
        val type = SafeJson.strOrNull(stepObj["type"])?.trim()?.lowercase() ?: return false
        return type in ACTION_STEP_TYPES
    }

    private fun executeStepCommand(command: String) {
        val argv = CliPlatformUtils.splitCommandLine(command)
        check(argv.isNotEmpty() && argv[0].isNotBlank()) { "empty step command" }
        check(processExecutor.run(argv) == 0) { "step command failed: $command" }
    }

    private fun launchActivity(pkg: String, step: Int) {
        val act = spec.activity?.takeIf { it.isNotBlank() } ?: return
        check(
            adb.startActivity(
                pkg = pkg,
                activity = act,
                extraArgs = listOf("--es", "EXTRA_MODE", mode, "--ei", "EXTRA_STEP", step.toString())
            ) == 0
        ) { "am start failed" }
    }

    /** Polls the STATUS broadcast (ordered reply -> cursor-bounded logcat, zero `logcat -c`) until activePreset.currentStep == step. */
    internal fun waitForStep(pkg: String, step: Int, maxAttempts: Int = 40): Boolean =
        SettlementPoller.awaitStepReady(auditClient, pkg, step, maxAttempts)

    private companion object {
        val ACTION_STEP_TYPES = setOf("tap", "input", "scroll", "wait_for", "assert")
    }
}
