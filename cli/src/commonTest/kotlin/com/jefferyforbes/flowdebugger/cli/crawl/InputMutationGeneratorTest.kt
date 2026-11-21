package com.jefferyforbes.flowdebugger.cli.crawl

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class InputMutationGeneratorTest {

    @Test
    fun `sampleValue returns expected values for all input partitions`() {
        assertEquals("", InputMutationGenerator.sampleValue(InputPartition.Empty))
        assertEquals("FlowDebuggerTest", InputMutationGenerator.sampleValue(InputPartition.Standard))
        assertEquals(256, InputMutationGenerator.sampleValue(InputPartition.MaxBoundary).length)
        assertEquals("\u0645\u0631\u062d\u0628\u0627 \u0628\u0643", InputMutationGenerator.sampleValue(InputPartition.RtlArabic))
        assertEquals("\uD83D\uDE80\u2728\uD83D\uDED2", InputMutationGenerator.sampleValue(InputPartition.EmojiUnicode))
        assertEquals("   \t", InputMutationGenerator.sampleValue(InputPartition.Whitespace))
        assertTrue(InputMutationGenerator.sampleValue(InputPartition.SpecialChars).contains("<script>"))
    }

    @Test
    fun `allPartitions returns all enum entries with expected mappings`() {
        val partitions = InputMutationGenerator.allPartitions()
        assertEquals(InputPartition.entries.size, partitions.size)
        assertTrue(partitions.any { it.first == InputPartition.Empty && it.second.isEmpty() })
        assertTrue(partitions.any { it.first == InputPartition.MaxBoundary && it.second.length == 256 })
    }

    @Test
    fun `defaultQuickVectors returns representative non-empty vector list`() {
        val quick = InputMutationGenerator.defaultQuickVectors()
        assertEquals(5, quick.size)
        assertTrue(quick.contains(""))
        assertTrue(quick.contains("FlowDebuggerTest"))
        assertTrue(quick.contains("\u0645\u0631\u062d\u0628\u0627 \u0628\u0643"))
    }
}
