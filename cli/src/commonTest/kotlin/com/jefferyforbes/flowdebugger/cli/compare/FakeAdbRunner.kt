package com.jefferyforbes.flowdebugger.cli.compare

import com.jefferyforbes.flowdebugger.cli.compare.record.AdbResult
import com.jefferyforbes.flowdebugger.cli.compare.record.AdbRunner

/** Reusable ADB test double: records every call, returns configurable responses. */
internal class FakeAdbRunner(
    private val defaultResult: AdbResult = AdbResult(0, ""),
    private val responses: Map<String, AdbResult> = emptyMap(),
    private val handler: ((List<String>) -> AdbResult?)? = null
) : AdbRunner {
    val calls = mutableListOf<List<String>>()
    val callCount: Int get() = calls.size

    override fun run(args: List<String>): AdbResult {
        calls += args
        handler?.invoke(args)?.let { return it }
        val key = args.joinToString(" ")
        return responses.entries.firstOrNull { key.contains(it.key) }?.value ?: defaultResult
    }

    fun count(fragment: String): Int = calls.count { it.joinToString(" ").contains(fragment) }
}
