package com.jefferyforbes.flowdebugger.cli

/**
 * Translates CLI flags and positional inputs into `adb shell am broadcast` extra arguments
 * for `STATE_TOGGLE`, `SCENARIO`, and `DISPATCH_STEP`.
 */
internal object BroadcastArgBuilders {

    private val RAW_ADB_EXTRA_FLAGS = setOf("--es", "--ez", "--ei")

    fun buildStateToggleArgs(commandArgs: List<String>): List<String>? {
        if (commandArgs.isEmpty()) return null
        if (commandArgs.any { it in RAW_ADB_EXTRA_FLAGS }) {
            return parseValidatedRawExtraTriples(commandArgs)
        }
        var key: String? = null
        var value: String? = null
        val reset = commandArgs.contains("--reset")
        val positional = mutableListOf<String>()

        var i = 0
        while (i < commandArgs.size) {
            val arg = commandArgs[i]
            when (arg) {
                "--reset" -> i++
                "--key", "-k" -> {
                    val v = CliPlatformUtils.readNextFlagValue(commandArgs, i) ?: return null
                    key = v
                    i += 2
                }
                "--value", "-v" -> {
                    val v = CliPlatformUtils.readNextFlagValue(commandArgs, i) ?: return null
                    value = v
                    i += 2
                }
                else -> {
                    if (!arg.startsWith("-")) positional.add(arg)
                    i++
                }
            }
        }

        if (key == null && positional.isNotEmpty()) {
            val resolved = resolvePositionalToggle(positional)
            key = resolved.first
            if (value == null) value = resolved.second
        }
        if (key.isNullOrBlank()) return null

        return encodeStateToggleExtras(key, value, reset)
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

    private fun parseValidatedRawExtraTriples(commandArgs: List<String>): List<String>? {
        val out = mutableListOf<String>()
        var i = 0
        while (i < commandArgs.size) {
            val flag = commandArgs[i]
            when (flag) {
                "--reset" -> {
                    out.addAll(listOf("--ez", "reset_existing", "true"))
                    i++
                }
                in RAW_ADB_EXTRA_FLAGS -> {
                    if (i + 2 >= commandArgs.size) return null
                    val key = commandArgs[i + 1]
                    val value = commandArgs[i + 2]
                    if (key.isBlank() || key.startsWith("-")) return null
                    if (flag == "--ez" && value.toBooleanStrictOrNull() == null) return null
                    if (flag == "--ei" && value.toIntOrNull() == null) return null
                    out.addAll(listOf(flag, key, value))
                    i += 3
                }
                else -> return null
            }
        }
        return out.takeIf { it.isNotEmpty() }
    }

    private fun parseDispatchStepFlags(commandArgs: List<String>): List<String>? {
        val out = mutableListOf<String>()
        var i = 0
        while (i < commandArgs.size) {
            val arg = commandArgs[i]
            when {
                arg in RAW_ADB_EXTRA_FLAGS -> {
                    if (i + 2 >= commandArgs.size) return null
                    val key = commandArgs[i + 1]
                    val value = commandArgs[i + 2]
                    if (key.isBlank() || key.startsWith("-")) return null
                    if (arg == "--ez" && value.toBooleanStrictOrNull() == null) return null
                    if (arg == "--ei" && value.toIntOrNull() == null) return null
                    out.addAll(listOf(arg, key, value))
                    i += 3
                }
                arg == "--type" || arg == "--step_type" -> {
                    val value = CliPlatformUtils.readNextFlagValue(commandArgs, i) ?: return null
                    out.addAll(listOf("--es", "step_type", value))
                    i += 2
                }
                arg == "--target" -> {
                    val value = CliPlatformUtils.readNextFlagValue(commandArgs, i) ?: return null
                    out.addAll(listOf("--es", "target", value))
                    i += 2
                }
                arg == "--name" -> {
                    val value = CliPlatformUtils.readNextFlagValue(commandArgs, i) ?: return null
                    out.addAll(listOf("--es", "name", value))
                    i += 2
                }
                else -> {
                    out.add(arg)
                    i++
                }
            }
        }
        return out.takeIf { it.isNotEmpty() }
    }
}
