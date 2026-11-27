package com.jefferyforbes.flowdebugger.cli.platform

/** Exit code and merged stdout/stderr of an argv-spawned child process. */
data class ProcessResult(val exitCode: Int, val output: String) {
    val ok: Boolean get() = exitCode == 0
}
