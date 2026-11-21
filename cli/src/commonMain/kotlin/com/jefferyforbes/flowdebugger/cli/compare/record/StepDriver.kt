package com.jefferyforbes.flowdebugger.cli.compare.record

import com.jefferyforbes.flowdebugger.cli.CliRuntime
import com.jefferyforbes.flowdebugger.cli.compare.CompareSpec
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Brings the device to a given step: flow-debugger driver, step_commands, or am start fallback. */
internal class StepDriver(private val spec: CompareSpec, private val adb: Adb, private val mode: String) {
    private val action = "com.jefferyforbes.flowdebugger."
    private val remoteFlows = "/data/local/tmp/flows.json"

    fun prepare() {
        val flow = spec.flow ?: return
        val pkg = spec.packageName ?: return
        launchActivity(pkg, 0)
        val packageSpecificFlows = "/data/local/tmp/flows_${pkg}.json"
        if (adb.run("push", flow.flowsJson, packageSpecificFlows) != 0) error("Failed to push ${flow.flowsJson}")
        adb.run("push", flow.flowsJson, remoteFlows)
        adb.run("shell", "am", "broadcast", "-a", action + "HOT_RELOAD", "-p", pkg, "--es", "file", packageSpecificFlows)
        CliRuntime.sleepMs(500)
        adb.run("shell", "am", "broadcast", "-a", action + "ACTION", "-p", pkg, "--es", "preset", flow.id, "--es", "action", "load")
        waitForStep(pkg, 0)
    }

    fun goTo(step: Int) {
        val pkg = spec.packageName
        if (spec.flow != null && pkg != null) {
            if (step > 0) {
                adb.run("shell", "am", "broadcast", "-a", action + "STEP_NEXT", "-p", pkg)
            }
            if (!waitForStep(pkg, step)) println("Warning: step-ready signal not observed for step $step")
            return
        }
        val cmds = spec.stepCommands
        if (cmds != null && step < cmds.size) {
            val argv = cmds[step].trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
            check(argv.isNotEmpty()) { "empty step command" }
            check(CliRuntime.runProcess(argv) == 0) { "step command failed: ${cmds[step]}" }
        } else if (spec.packageName != null && spec.activity != null) {
            launchActivity(spec.packageName, step)
        }
    }

    private fun launchActivity(pkg: String, step: Int) {
        val act = spec.activity ?: return
        check(adb.run("shell", "am", "start", "-S", "-n", "$pkg/$act", "--es", "EXTRA_MODE", mode, "--ei", "EXTRA_STEP", step.toString()) == 0) { "am start failed" }
    }

    /** Polls the STATUS broadcast (logcat) until activePreset.currentStep == step. */
    private fun waitForStep(pkg: String, step: Int, maxAttempts: Int = 40): Boolean {
        repeat(maxAttempts) {
            adb.run("logcat", "-c")
            adb.run("shell", "am", "broadcast", "-a", action + "STATUS", "-p", pkg)
            CliRuntime.sleepMs(150)
            val (_, out) = adb.capture("logcat", "-d", "-s", "FLOW_DEBUGGER_STATUS:I")
            val json = out.lines().lastOrNull { it.contains("FLOW_DEBUGGER_STATUS:") }?.substringAfter("FLOW_DEBUGGER_STATUS:")?.trim()
            val cur = try {
                json?.let { Json.parseToJsonElement(it).jsonObject["activePreset"]?.jsonObject?.get("currentStep")?.jsonPrimitive?.intOrNull }
            } catch (_: Exception) { null }
            if (cur == step) return true
            CliRuntime.sleepMs(100)
        }
        return false
    }
}
