package com.jefferyforbes.flowdebugger.cli.compare.record

import com.jefferyforbes.flowdebugger.cli.adb.Adb
import com.jefferyforbes.flowdebugger.cli.adb.AdbAuditClient
import com.jefferyforbes.flowdebugger.cli.CliPlatformUtils
import com.jefferyforbes.flowdebugger.cli.CliRuntime
import com.jefferyforbes.flowdebugger.cli.ProcessExecutor
import com.jefferyforbes.flowdebugger.cli.SafeJson
import com.jefferyforbes.flowdebugger.cli.compare.model.CompareSpec

/** Brings the device to a given step: flow-debugger driver, step_commands, or am start fallback. */
internal class StepDriver(
    private val spec: CompareSpec,
    private val adb: Adb,
    private val mode: String,
    private val processExecutor: ProcessExecutor = CliRuntime.processExecutorOverride ?: CliRuntime.defaultProcessExecutor
) {
    private val action = "com.jefferyforbes.flowdebugger."
    private var atPreparedStepZero: Boolean = false

    fun prepare() {
        atPreparedStepZero = false
        val flow = spec.flow ?: return
        val pkg = spec.packageName ?: return
        require(CliPlatformUtils.isValidPackageName(pkg)) { "Invalid Android package name: '$pkg'" }
        launchActivity(pkg, 0)
        val packageSpecificFlows = "/data/local/tmp/flows_${pkg}.json"
        if (adb.run("push", flow.flowsJson, packageSpecificFlows) != 0) error("Failed to push ${flow.flowsJson}")
        adb.broadcast(action + "HOT_RELOAD", pkg, listOf("--es", "file", packageSpecificFlows))
        CliRuntime.sleepMs(500)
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

    /** Polls the STATUS broadcast (logcat) until activePreset.currentStep == step. */
    internal fun waitForStep(pkg: String, step: Int, maxAttempts: Int = 40): Boolean {
        repeat(maxAttempts) {
            adb.run("logcat", "-c")
            adb.broadcast(action + "STATUS", pkg)
            CliRuntime.sleepMs(150)
            val (exitCode, out) = adb.capture("logcat", "-d", "-s", "FLOW_DEBUGGER_STATUS:I")
            val statusJson = if (exitCode == 0 && out.isNotBlank()) {
                AdbAuditClient.parseStatusJsonFromLogcat(out)
            } else {
                null
            }
            val root = statusJson?.let { SafeJson.parseObjectOrNull(it) }
            val activePreset = SafeJson.objOrNull(root?.get("activePreset"))
            val currentStep = SafeJson.intOrNull(activePreset?.get("currentStep"))
            if (currentStep == step) return true
            CliRuntime.sleepMs(100)
        }
        return false
    }
}
