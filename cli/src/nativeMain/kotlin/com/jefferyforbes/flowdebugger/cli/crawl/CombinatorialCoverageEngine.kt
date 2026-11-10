package com.jefferyforbes.flowdebugger.cli.crawl

/**
 * Autonomous Combinatorial Interaction Testing (CIT) engine implementing the In-Parameter-Order-General
 * (IPOG) algorithm for generating minimal covering arrays with guaranteed t-way interaction coverage.
 */
object CombinatorialCoverageEngine {

    private data class ParameterBinding(
        val parameterName: String,
        val value: String
    )

    private data class TargetTuple(
        val bindings: List<ParameterBinding>
    ) {
        fun matches(testCase: Map<String, String>): Boolean {
            for (binding in bindings) {
                val assigned = testCase[binding.parameterName] ?: return false
                if (assigned != binding.value) return false
            }
            return true
        }
    }

    /**
     * Generates a covering array guaranteeing that every combination of [strength] parameters
     * is covered at least once across the generated test cases.
     */
    fun generateCoveringArray(
        parameters: List<ParameterDefinition>,
        strength: Int = 3
    ): List<Map<String, String>> {
        val validParameters = parameters.filter { it.values.isNotEmpty() }
        if (validParameters.isEmpty()) return emptyList()

        val effectiveStrength = strength.coerceIn(1, validParameters.size)
        if (validParameters.size <= effectiveStrength) {
            return generateCartesianProduct(validParameters)
        }

        val baseParameters = validParameters.take(effectiveStrength)
        val testCases = generateCartesianProduct(baseParameters).map { it.toMutableMap() }.toMutableList()

        for (paramIdx in effectiveStrength until validParameters.size) {
            val currentParam = validParameters[paramIdx]
            val previousParams = validParameters.take(paramIdx)

            val uncoveredTuples = generateUncoveredTuplesForParameter(
                currentParam = currentParam,
                previousParams = previousParams,
                strength = effectiveStrength
            )

            extendExistingTestsHorizontally(
                testCases = testCases,
                currentParam = currentParam,
                uncoveredTuples = uncoveredTuples
            )

            extendTestsVertically(
                testCases = testCases,
                currentParam = currentParam,
                previousParams = previousParams,
                uncoveredTuples = uncoveredTuples
            )
        }

        fillUnsetParametersWithDefaults(testCases, validParameters)
        return testCases
    }

    private fun generateCartesianProduct(params: List<ParameterDefinition>): List<Map<String, String>> {
        if (params.isEmpty()) return listOf(emptyMap())
        var product = listOf<Map<String, String>>(emptyMap())
        for (param in params) {
            val next = mutableListOf<Map<String, String>>()
            for (existing in product) {
                for (v in param.values) {
                    val extended = existing.toMutableMap()
                    extended[param.name] = v
                    next.add(extended)
                }
            }
            product = next
        }
        return product
    }

    private fun generateUncoveredTuplesForParameter(
        currentParam: ParameterDefinition,
        previousParams: List<ParameterDefinition>,
        strength: Int
    ): MutableSet<TargetTuple> {
        val result = mutableSetOf<TargetTuple>()
        val subsets = combinations(previousParams, strength - 1)

        for (subset in subsets) {
            val subProduct = generateCartesianProduct(subset)
            for (subAssignment in subProduct) {
                for (v in currentParam.values) {
                    val bindings = mutableListOf<ParameterBinding>()
                    for ((pName, pVal) in subAssignment) {
                        bindings.add(ParameterBinding(pName, pVal))
                    }
                    bindings.add(ParameterBinding(currentParam.name, v))
                    result.add(TargetTuple(bindings))
                }
            }
        }
        return result
    }

    private fun extendExistingTestsHorizontally(
        testCases: MutableList<MutableMap<String, String>>,
        currentParam: ParameterDefinition,
        uncoveredTuples: MutableSet<TargetTuple>
    ) {
        for (testCase in testCases) {
            var bestValue = currentParam.values.first()
            var maxCoverage = -1
            val coveredByBest = mutableListOf<TargetTuple>()

            for (candidateVal in currentParam.values) {
                testCase[currentParam.name] = candidateVal
                val matching = mutableListOf<TargetTuple>()
                for (tuple in uncoveredTuples) {
                    if (tuple.matches(testCase)) {
                        matching.add(tuple)
                    }
                }
                if (matching.size > maxCoverage) {
                    maxCoverage = matching.size
                    bestValue = candidateVal
                    coveredByBest.clear()
                    coveredByBest.addAll(matching)
                }
            }

            testCase[currentParam.name] = bestValue
            uncoveredTuples.removeAll(coveredByBest.toSet())
        }
    }

    private fun extendTestsVertically(
        testCases: MutableList<MutableMap<String, String>>,
        currentParam: ParameterDefinition,
        previousParams: List<ParameterDefinition>,
        uncoveredTuples: MutableSet<TargetTuple>
    ) {
        val allParamsUpToCurrent = previousParams + currentParam

        while (uncoveredTuples.isNotEmpty()) {
            val candidate = mutableMapOf<String, String>()
            val firstTuple = uncoveredTuples.first()
            for (binding in firstTuple.bindings) {
                candidate[binding.parameterName] = binding.value
            }
            uncoveredTuples.remove(firstTuple)

            for (param in allParamsUpToCurrent) {
                if (candidate.containsKey(param.name)) continue

                var bestVal = param.values.first()
                var maxCovered = -1
                val coveredWithVal = mutableListOf<TargetTuple>()

                for (v in param.values) {
                    candidate[param.name] = v
                    val matching = mutableListOf<TargetTuple>()
                    for (tuple in uncoveredTuples) {
                        if (tuple.matches(candidate)) {
                            matching.add(tuple)
                        }
                    }
                    if (matching.size > maxCovered) {
                        maxCovered = matching.size
                        bestVal = v
                        coveredWithVal.clear()
                        coveredWithVal.addAll(matching)
                    }
                }

                candidate[param.name] = bestVal
                uncoveredTuples.removeAll(coveredWithVal.toSet())
            }

            testCases.add(candidate.toMutableMap())
        }
    }

    private fun fillUnsetParametersWithDefaults(
        testCases: List<MutableMap<String, String>>,
        parameters: List<ParameterDefinition>
    ) {
        for (testCase in testCases) {
            for (param in parameters) {
                if (!testCase.containsKey(param.name)) {
                    testCase[param.name] = param.values.first()
                }
            }
        }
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
