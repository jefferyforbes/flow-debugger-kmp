package com.jefferyforbes.flowdebugger.cli.compare.record

import com.jefferyforbes.flowdebugger.cli.CliPlatformUtils
import com.jefferyforbes.flowdebugger.cli.CliRuntime
import com.jefferyforbes.flowdebugger.cli.ProcessExecutor
import com.jefferyforbes.flowdebugger.cli.SafeJson
import com.jefferyforbes.flowdebugger.cli.compare.CompareSpec

/** Brings the device to a given step: flow-debugger driver, step_commands, or am start fallback. */
internal class StepDriver(
    private val spec: CompareSpec,
    private val adb: Adb,
    private val mode: String,
    private val processExecutor: ProcessExecutor = CliRuntime.processExecutorOverride ?: CliRuntime.defaultProcessExecutor
) {
    private val action = "com.jefferyforbes.flowdebugger."
    private val remoteFlows = "/data/local/tmp/flows.json"
    private var atPreparedStepZero: Boolean = false

    fun prepare() {
        atPreparedStepZero = false
        val flow = spec.flow ?: return
        val pkg = spec.packageName ?: return
        launchActivity(pkg, 0)
        val packageSpecificFlows = "/data/local/tmp/flows_${pkg}.json"
        if (adb.run("push", flow.flowsJson, packageSpecificFlows) != 0) error("Failed to push ${flow.flowsJson}")
        adb.run("push", flow.flowsJson, remoteFlows)
        adb.run("shell", "am", "broadcast", "-a", action + "HOT_RELOAD", "-p", pkg, "--es", "file", packageSpecificFlows)
        CliRuntime.sleepMs(500)
        adb.run("shell", "am", "broadcast", "-a", action + "ACTION", "-p", pkg, "--es", "preset", flow.id, "--es", "action", "load")
        if (!waitForStep(pkg, 0)) println("Warning: step-ready signal not observed for step 0")
        atPreparedStepZero = true
    }

    internal fun rewindToStart() {
        atPreparedStepZero = false
        val pkg = spec.packageName
        val flow = spec.flow
        if (flow != null && pkg != null) {
            adb.run("shell", "am", "broadcast", "-a", action + "STOP", "-p", pkg)
            adb.run("shell", "am", "broadcast", "-a", action + "ACTION", "-p", pkg, "--es", "preset", flow.id, "--es", "action", "load")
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
            if (atPreparedStepZero) {
                atPreparedStepZero = false
                return
            }
            rewindToStart()
            return
        }
        atPreparedStepZero = false
        val pkg = spec.packageName
        if (spec.flow != null && pkg != null) {
            adb.run("shell", "am", "broadcast", "-a", action + "STEP_NEXT", "-p", pkg)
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
        val act = spec.activity ?: return
        check(adb.run("shell", "am", "start", "-S", "-n", "$pkg/$act", "--es", "EXTRA_MODE", mode, "--ei", "EXTRA_STEP", step.toString()) == 0) { "am start failed" }
    }

    /** Polls the STATUS broadcast (logcat) until activePreset.currentStep == step. */
    internal fun waitForStep(pkg: String, step: Int, maxAttempts: Int = 40): Boolean {
        repeat(maxAttempts) {
            adb.run("logcat", "-c")
            adb.run("shell", "am", "broadcast", "-a", action + "STATUS", "-p", pkg)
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
