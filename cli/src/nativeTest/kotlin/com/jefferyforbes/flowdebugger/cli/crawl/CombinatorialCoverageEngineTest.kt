package com.jefferyforbes.flowdebugger.cli.crawl

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CombinatorialCoverageEngineTest {

    @Test
    fun `generateCoveringArray handles empty parameters and empty values`() {
        val emptyResult = CombinatorialCoverageEngine.generateCoveringArray(emptyList(), strength = 3)
        assertTrue(emptyResult.isEmpty())

        val paramsWithEmptyValues = listOf(
            ParameterDefinition("p1", emptyList()),
            ParameterDefinition("p2", listOf("a", "b"))
        )
        val filteredResult = CombinatorialCoverageEngine.generateCoveringArray(paramsWithEmptyValues, strength = 2)
        assertEquals(2, filteredResult.size)
        assertEquals("a", filteredResult[0]["p2"])
        assertEquals("b", filteredResult[1]["p2"])
    }

    @Test
    fun `generateCoveringArray produces exact Cartesian product when parameter count equals strength`() {
        val params = listOf(
            ParameterDefinition("p1", listOf("0", "1")),
            ParameterDefinition("p2", listOf("x", "y")),
            ParameterDefinition("p3", listOf("alpha", "beta"))
        )
        val result = CombinatorialCoverageEngine.generateCoveringArray(params, strength = 3)
        assertEquals(8, result.size)
        assertAllTuplesCovered(params, strength = 3, testCases = result)
    }

    @Test
    fun `generateCoveringArray achieves 100 percent pairwise coverage for four binary parameters`() {
        val params = listOf(
            ParameterDefinition("A", listOf("0", "1")),
            ParameterDefinition("B", listOf("0", "1")),
            ParameterDefinition("C", listOf("0", "1")),
            ParameterDefinition("D", listOf("0", "1"))
        )
        val result = CombinatorialCoverageEngine.generateCoveringArray(params, strength = 2)
        // Full Cartesian is 16; pairwise needs at most ~6-8 tests
        assertTrue(result.size <= 8)
        assertAllTuplesCovered(params, strength = 2, testCases = result)
    }

    @Test
    fun `generateCoveringArray achieves 100 percent 3-way coverage across four parameters`() {
        val params = listOf(
            ParameterDefinition("A", listOf("0", "1")),
            ParameterDefinition("B", listOf("0", "1")),
            ParameterDefinition("C", listOf("0", "1")),
            ParameterDefinition("D", listOf("0", "1"))
        )
        val result = CombinatorialCoverageEngine.generateCoveringArray(params, strength = 3)
        // 4 binary parameters = 32 triples to cover
        assertAllTuplesCovered(params, strength = 3, testCases = result)
    }

    @Test
    fun `generateCoveringArray achieves 100 percent 3-way coverage across realistic app configurations`() {
        val params = listOf(
            ParameterDefinition("font_scale", listOf("1.0", "1.5", "2.0")),
            ParameterDefinition("dark_mode", listOf("true", "false")),
            ParameterDefinition("locale", listOf("en", "ar", "de")),
            ParameterDefinition("network", listOf("online", "offline", "slow_3g")),
            ParameterDefinition("auth_tier", listOf("guest", "vip"))
        )
        val result = CombinatorialCoverageEngine.generateCoveringArray(params, strength = 3)
        // Total Cartesian product = 3 * 2 * 3 * 3 * 2 = 108 combinations
        // Combinatorial 3-way reduces this while guaranteeing 100% triple coverage:
        assertTrue(result.size < 108, "Covering array size ${result.size} should be smaller than full product 108")
        assertAllTuplesCovered(params, strength = 3, testCases = result)
    }

    private fun assertAllTuplesCovered(
        parameters: List<ParameterDefinition>,
        strength: Int,
        testCases: List<Map<String, String>>
    ) {
        val paramSubsets = combinations(parameters, strength)
        for (subset in paramSubsets) {
            val valueProduct = cartesianProduct(subset)
            for (expectedTuple in valueProduct) {
                val found = testCases.any { tc ->
                    expectedTuple.all { (k, v) -> tc[k] == v }
                }
                assertTrue(
                    found,
                    "Expected $strength-way tuple $expectedTuple was not covered in test suite of size ${testCases.size}"
                )
            }
        }
    }

    private fun cartesianProduct(params: List<ParameterDefinition>): List<Map<String, String>> {
        if (params.isEmpty()) return listOf(emptyMap())
        var current = listOf<Map<String, String>>(emptyMap())
        for (param in params) {
            val next = mutableListOf<Map<String, String>>()
            for (acc in current) {
                for (v in param.values) {
                    val extended = acc.toMutableMap()
                    extended[param.name] = v
                    next.add(extended)
                }
            }
            current = next
        }
        return current
    }

    private fun <T> combinations(list: List<T>, k: Int): List<List<T>> {
        if (k == 0) return listOf(emptyList())
        if (list.isEmpty() || k > list.size) return emptyList()
        val head = list.first()
        val tail = list.drop(1)
        val withHead = combinations(tail, k - 1).map { listOf(head) + it }
        val withoutHead = combinations(tail, k)
        return withHead + withoutHead
    }
}
