package com.jefferyforbes.flowdebugger.cli

/**
 * Translates CLI flags and positional inputs into `adb shell am broadcast` extra arguments
 * for `STATE_TOGGLE`, `SCENARIO`, and `DISPATCH_STEP`.
 */
internal object BroadcastArgBuilders {

    private val RAW_ADB_EXTRA_FLAGS = setOf("--es", "--ez", "--ei")
    private val DISPATCH_STEP_STRING_FLAGS = mapOf(
        "--type" to "step_type",
        "--step_type" to "step_type",
        "--target" to "target",
        "--name" to "name"
    )

    private data class ParsedStateToggleFlags(
        val key: String? = null,
        val value: String? = null,
        val reset: Boolean = false,
        val positional: MutableList<String> = mutableListOf()
    )

    fun buildStateToggleArgs(commandArgs: List<String>): List<String>? {
        if (commandArgs.isEmpty()) return null
        if (commandArgs.any { it in RAW_ADB_EXTRA_FLAGS }) {
            return parseValidatedRawExtraTriples(commandArgs)
        }
        val parsed = parseStateToggleFlags(commandArgs) ?: return null
        val (key, value) = resolveToggleKeyAndValue(parsed)
        if (key.isNullOrBlank()) return null
        return encodeStateToggleExtras(key, value, parsed.reset)
    }

    private fun parseStateToggleFlags(commandArgs: List<String>): ParsedStateToggleFlags? {
        var key: String? = null
        var value: String? = null
        val reset = commandArgs.contains("--reset")
        val positional = mutableListOf<String>()
        var i = 0
        while (i < commandArgs.size) {
            when (val arg = commandArgs[i]) {
                "--reset" -> i++
                "--key", "-k" -> {
                    key = CliPlatformUtils.readNextFlagValue(commandArgs, i) ?: return null
                    i += 2
                }
                "--value", "-v" -> {
                    value = CliPlatformUtils.readNextFlagValue(commandArgs, i) ?: return null
                    i += 2
                }
                else -> {
                    if (!arg.startsWith("-")) positional.add(arg)
                    i++
                }
            }
        }
        return ParsedStateToggleFlags(key, value, reset, positional)
    }

    private fun resolveToggleKeyAndValue(parsed: ParsedStateToggleFlags): Pair<String?, String?> {
        var key = parsed.key
        var value = parsed.value
        if (key == null && parsed.positional.isNotEmpty()) {
            val resolved = resolvePositionalToggle(parsed.positional)
            key = resolved.first
            if (value == null) value = resolved.second
        }
        return key to value
    }

    private fun resolvePositionalToggle(positional: List<String>): Pair<String, String?> {
        val first = positional[0]
        return if (first.contains("=")) {
            first.substringBefore("=") to first.substringAfter("=")
        } else {
            first to positional.getOrNull(1)
        }
    }

    private fun encodeStateToggleExtras(key: String, value: String?, reset: Boolean): List<String> {
        val extraArgs = mutableListOf<String>()
        if (value != null) {
            val boolVal = value.toBooleanStrictOrNull()
            if (boolVal != null) {
                extraArgs.addAll(listOf("--es", "toggle_key", key, "--ez", "toggle_value", boolVal.toString()))
            } else {
                extraArgs.addAll(listOf("--es", "state_key", key, "--es", "state_value", value))
            }
        } else {
            extraArgs.addAll(listOf("--es", "toggle_key", key, "--ez", "toggle_value", "true"))
        }
        if (reset) {
            extraArgs.addAll(listOf("--ez", "reset_existing", "true"))
        }
        return extraArgs
    }

    fun buildScenarioArgs(commandArgs: List<String>): List<String>? {
        val flagIdx = commandArgs.indexOfFirst { it == "--scenario" || it == "-s" }
        val scenarioId = if (flagIdx >= 0) {
            CliPlatformUtils.readNextFlagValue(commandArgs, flagIdx) ?: return null
        } else {
            commandArgs.firstOrNull { !it.startsWith("-") }
        }
        if (scenarioId.isNullOrBlank()) return null
        val extraArgs = mutableListOf("--es", "scenario", scenarioId)
        if (commandArgs.contains("--reset")) {
            extraArgs.addAll(listOf("--ez", "reset_existing", "true"))
        }
        return extraArgs
    }

    fun buildDispatchStepArgs(commandArgs: List<String>): List<String>? {
        if (commandArgs.isEmpty()) return null
        val first = commandArgs.firstOrNull { !it.startsWith("-") }
        if (first != null && first.trimStart().startsWith("{")) {
            return listOf("--es", "step", first)
        }
        val stepIdx = commandArgs.indexOf("--step")
        if (stepIdx >= 0 && stepIdx + 1 < commandArgs.size) {
            return listOf("--es", "step", commandArgs[stepIdx + 1])
        }
        return parseDispatchStepFlags(commandArgs)
    }

    private fun readValidatedRawExtraTriple(args: List<String>, index: Int): List<String>? {
        if (index + 2 >= args.size) return null
        val flag = args[index]
        val key = args[index + 1]
        val value = args[index + 2]
        if (key.isBlank() || key.startsWith("-")) return null
        val isValidValue = when (flag) {
            "--ez" -> value.toBooleanStrictOrNull() != null
            "--ei" -> value.toIntOrNull() != null
            else -> true
        }
        return if (isValidValue) listOf(flag, key, value) else null
    }

    private fun parseValidatedRawExtraTriples(commandArgs: List<String>): List<String>? {
        val out = mutableListOf<String>()
        var i = 0
        while (i < commandArgs.size) {
            val flag = commandArgs[i]
            if (flag == "--reset") {
                out.addAll(listOf("--ez", "reset_existing", "true"))
                i++
                continue
            }
            if (flag !in RAW_ADB_EXTRA_FLAGS) return null
            val triple = readValidatedRawExtraTriple(commandArgs, i) ?: return null
            out.addAll(triple)
            i += 3
        }
        return out.takeIf { it.isNotEmpty() }
    }

    private fun parseDispatchStepFlags(commandArgs: List<String>): List<String>? {
        val out = mutableListOf<String>()
        var i = 0
        while (i < commandArgs.size) {
            val advance = appendDispatchStepToken(commandArgs, i, out) ?: return null
            i += advance
        }
        return out.takeIf { it.isNotEmpty() }
    }

    private fun appendDispatchStepToken(
        commandArgs: List<String>,
        index: Int,
        out: MutableList<String>
    ): Int? {
        val arg = commandArgs[index]
        if (arg in RAW_ADB_EXTRA_FLAGS) {
            val triple = readValidatedRawExtraTriple(commandArgs, index) ?: return null
            out.addAll(triple)
            return 3
        }
        val extraKey = DISPATCH_STEP_STRING_FLAGS[arg]
        if (extraKey != null) {
            val value = CliPlatformUtils.readNextFlagValue(commandArgs, index) ?: return null
            out.addAll(listOf("--es", extraKey, value))
            return 2
        }
        out.add(arg)
        return 1
    }
}
