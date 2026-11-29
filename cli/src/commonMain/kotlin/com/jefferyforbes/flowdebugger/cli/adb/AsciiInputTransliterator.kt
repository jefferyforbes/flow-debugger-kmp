package com.jefferyforbes.flowdebugger.cli.adb

/**
 * Deterministic ASCII fallback transliterator used when `ADBKeyboard` IME is unavailable on device.
 */
internal object AsciiInputTransliterator {

    private val TRANSLITERATIONS: Map<Char, String> = buildMap {
        mapRange('\u00C0'..'\u00C5', "A")
        mapRange('\u00E0'..'\u00E5', "a")
        put('\u00C7', "C")
        put('\u00E7', "c")
        mapRange('\u00C8'..'\u00CB', "E")
        mapRange('\u00E8'..'\u00EB', "e")
        mapRange('\u00CC'..'\u00CF', "I")
        mapRange('\u00EC'..'\u00EF', "i")
        put('\u00D1', "N")
        put('\u00F1', "n")
        mapRange('\u00D2'..'\u00D6', "O")
        mapRange('\u00F2'..'\u00F6', "o")
        mapRange('\u00D9'..'\u00DC', "U")
        mapRange('\u00F9'..'\u00FC', "u")
        put('\u00A3', "GBP")
        put('\u20AC', "EUR")
        put('\u2019', "'")
        put('\u2018', "'")
        put('\u201C', "\"")
        put('\u201D', "\"")
        put('\u2013', "-")
        put('\u2014', "-")
    }

    private fun MutableMap<Char, String>.mapRange(range: CharRange, ascii: String) {
        for (ch in range) put(ch, ascii)
    }

    fun transliterate(input: String): String {
        if (input.isEmpty()) return ""
        val sb = StringBuilder(input.length)
        for (ch in input) {
            if (isPrintableAsciiOrWhitespace(ch)) {
                sb.append(ch)
            } else {
                TRANSLITERATIONS[ch]?.let(sb::append)
            }
        }
        return sb.toString()
    }

    private fun isPrintableAsciiOrWhitespace(ch: Char): Boolean =
        ch in '\u0020'..'\u007E' || ch == '\n' || ch == '\t'
}
