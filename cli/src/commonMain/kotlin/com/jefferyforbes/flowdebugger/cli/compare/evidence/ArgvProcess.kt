package com.jefferyforbes.flowdebugger.cli.compare.evidence

import com.jefferyforbes.flowdebugger.cli.CliRuntime
import com.jefferyforbes.flowdebugger.cli.ProcessExecutor
import kotlin.concurrent.Volatile

/** Runs a child from an argv list (never a shell) and captures merged stdout+stderr. */
object ArgvProcess {
    @Volatile
    internal var executorOverride: ProcessExecutor? = null

    fun run(argv: List<String>): ProcessResult {
        require(argv.isNotEmpty()) { "argv must not be empty" }
        val executor = executorOverride ?: CliRuntime.defaultProcessExecutor
        val (exit, out) = executor.capture(argv, mergeStderr = true)
        return ProcessResult(exit, out)
    }
}
