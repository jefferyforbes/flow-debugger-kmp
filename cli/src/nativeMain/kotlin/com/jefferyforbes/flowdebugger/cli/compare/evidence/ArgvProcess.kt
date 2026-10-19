package com.jefferyforbes.flowdebugger.cli.compare.evidence

import com.jefferyforbes.flowdebugger.cli.compare.record.Proc

/** Runs a child from an argv list (fork/execvp, never a shell) and captures merged stdout+stderr. */
object ArgvProcess {
    fun run(argv: List<String>): ProcessResult {
        require(argv.isNotEmpty()) { "argv must not be empty" }
        val (exit, out) = Proc.capture(argv, mergeStderr = true)
        return ProcessResult(exit, out)
    }
}
