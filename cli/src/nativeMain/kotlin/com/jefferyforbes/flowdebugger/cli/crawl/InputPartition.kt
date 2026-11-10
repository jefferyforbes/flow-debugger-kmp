package com.jefferyforbes.flowdebugger.cli.crawl

/**
 * Equivalence partitions and boundary value categories for fuzzing user input fields.
 */
enum class InputPartition {
    Empty,
    Standard,
    MaxBoundary,
    RtlArabic,
    EmojiUnicode,
    Whitespace,
    SpecialChars
}
