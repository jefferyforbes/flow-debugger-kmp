package com.jefferyforbes.flowdebugger.cli

/**
 * Splits a POSIX-style shell command line into tokens, respecting single quotes,
 * double quotes, and backslash escapes without invoking a subshell.
 */
internal object ShellCommandTokenizer {

    private enum class QuoteState {
        Unquoted,
        SingleQuoted,
        DoubleQuoted
    }

    fun tokenize(command: String): List<String> {
        val tokens = mutableListOf<String>()
        val current = StringBuilder()
        var inToken = false
        var mode = QuoteState.Unquoted
        var i = 0
        while (i < command.length) {
            when (mode) {
                QuoteState.Unquoted -> {
                    val (nextIdx, nextMode, tokenActive) = handleUnquotedChar(command, i, current, tokens, inToken)
                    i = nextIdx
                    mode = nextMode
                    inToken = tokenActive
                }
                QuoteState.SingleQuoted -> {
                    if (command[i] == '\'') {
                        mode = QuoteState.Unquoted
                    } else {
                        current.append(command[i])
                    }
                    i++
                }
                QuoteState.DoubleQuoted -> {
                    val (nextIdx, nextMode) = handleDoubleQuotedChar(command, i, current)
                    i = nextIdx
                    mode = nextMode
                }
            }
        }
        return finalizeTokens(mode, inToken, current, tokens)
    }

    private fun handleUnquotedChar(
        command: String,
        idx: Int,
        current: StringBuilder,
        tokens: MutableList<String>,
        inToken: Boolean
    ): Triple<Int, QuoteState, Boolean> {
        val c = command[idx]
        return when {
            c.isWhitespace() -> {
                if (inToken) {
                    tokens.add(current.toString())
                    current.clear()
                }
                Triple(idx + 1, QuoteState.Unquoted, false)
            }
            c == '\\' -> {
                if (idx + 1 >= command.length) throw IllegalArgumentException("Trailing backslash escape in command")
                current.append(command[idx + 1])
                Triple(idx + 2, QuoteState.Unquoted, true)
            }
            c == '\'' -> Triple(idx + 1, QuoteState.SingleQuoted, true)
            c == '"' -> Triple(idx + 1, QuoteState.DoubleQuoted, true)
            else -> {
                current.append(c)
                Triple(idx + 1, QuoteState.Unquoted, true)
            }
        }
    }

    private fun handleDoubleQuotedChar(
        command: String,
        idx: Int,
        current: StringBuilder
    ): Pair<Int, QuoteState> {
        val c = command[idx]
        if (c == '"') return (idx + 1) to QuoteState.Unquoted
        if (c != '\\') {
            current.append(c)
            return (idx + 1) to QuoteState.DoubleQuoted
        }
        if (idx + 1 >= command.length) throw IllegalArgumentException("Trailing backslash escape in command")
        val next = command[idx + 1]
        if (next == '"' || next == '\\' || next == '$' || next == '`') {
            current.append(next)
        } else {
            current.append('\\').append(next)
        }
        return (idx + 2) to QuoteState.DoubleQuoted
    }

    private fun finalizeTokens(
        mode: QuoteState,
        inToken: Boolean,
        current: StringBuilder,
        tokens: MutableList<String>
    ): List<String> {
        when (mode) {
            QuoteState.SingleQuoted -> throw IllegalArgumentException("Unclosed single quote in command")
            QuoteState.DoubleQuoted -> throw IllegalArgumentException("Unclosed double quote in command")
            QuoteState.Unquoted -> if (inToken) tokens.add(current.toString())
        }
        return tokens
    }
}
