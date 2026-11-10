package com.jefferyforbes.flowdebugger.cli.crawl

/**
 * Generates boundary value and equivalence partition strings for automated text input fuzzing.
 */
object InputMutationGenerator {

    private const val MAX_BOUNDARY_LENGTH = 256
    private val maxBoundaryString = "A".repeat(MAX_BOUNDARY_LENGTH)
    // Surrogate pairs representing Rocket (U+1F680), Sparkles (U+2728), Shopping Cart (U+1F6D2)
    private const val UNICODE_SURROGATE_PAYLOAD = "\uD83D\uDE80\u2728\uD83D\uDED2"

    /**
     * Resolves the canonical test string for a given [InputPartition].
     */
    fun sampleValue(partition: InputPartition): String {
        return when (partition) {
            InputPartition.Empty -> ""
            InputPartition.Standard -> "FlowDebuggerTest"
            InputPartition.MaxBoundary -> maxBoundaryString
            InputPartition.RtlArabic -> "\u0645\u0631\u062d\u0628\u0627 \u0628\u0643"
            InputPartition.EmojiUnicode -> UNICODE_SURROGATE_PAYLOAD
            InputPartition.Whitespace -> "   \t"
            InputPartition.SpecialChars -> "<script>test'\"&"
        }
    }

    /**
     * Returns a list of all equivalence partition pairs with their sample payload string.
     */
    fun allPartitions(): List<Pair<InputPartition, String>> {
        return InputPartition.entries.map { it to sampleValue(it) }
    }

    /**
     * Returns default representative test strings for rapid crawler exploration.
     */
    fun defaultQuickVectors(): List<String> {
        return listOf(
            sampleValue(InputPartition.Standard),
            sampleValue(InputPartition.Empty),
            sampleValue(InputPartition.MaxBoundary),
            sampleValue(InputPartition.RtlArabic),
            sampleValue(InputPartition.EmojiUnicode)
        )
    }
}
