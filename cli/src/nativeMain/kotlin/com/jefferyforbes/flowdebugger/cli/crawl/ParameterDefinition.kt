package com.jefferyforbes.flowdebugger.cli.crawl

/**
 * Specification for a parameter and its discrete domain of possible values.
 */
data class ParameterDefinition(
    val name: String,
    val values: List<String>
)
