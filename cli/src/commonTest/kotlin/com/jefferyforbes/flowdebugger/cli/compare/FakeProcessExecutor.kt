package com.jefferyforbes.flowdebugger.cli.compare

import com.jefferyforbes.flowdebugger.cli.ProcessExecutor

/** Reusable process executor test double: records argvs and returns configurable exit/output pairs. */
internal class FakeProcessExecutor(
    private val defaultCapture: Pair<Int, String> = 0 to "",
    private val onRun: ((List<String>, String?, Boolean) -> Int)? = null,
    private val onCapture: ((List<String>, Boolean) -> Pair<Int, String>)? = null
) : ProcessExecutor {
    val calls = mutableListOf<List<String>>()
    val runCalls = mutableListOf<List<String>>()
    val captureCalls = mutableListOf<List<String>>()

    override fun run(argv: List<String>, stdoutFile: String?, mergeStderr: Boolean): Int {
        calls += argv
        runCalls += argv
        return onRun?.invoke(argv, stdoutFile, mergeStderr) ?: defaultCapture.first
    }

    override fun capture(argv: List<String>, mergeStderr: Boolean): Pair<Int, String> {
        calls += argv
        captureCalls += argv
        return onCapture?.invoke(argv, mergeStderr) ?: defaultCapture
    }

    override fun spawn(argv: List<String>, stdoutFile: String?, mergeStderr: Boolean): Int {
        calls += argv
        return 1
    }

    override fun await(handle: Int): Int = defaultCapture.first
}
