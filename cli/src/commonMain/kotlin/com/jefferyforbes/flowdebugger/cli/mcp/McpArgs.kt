package com.jefferyforbes.flowdebugger.cli.mcp

import com.jefferyforbes.flowdebugger.cli.SafeJson
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * Uniform MCP JSON argument coercion helper supporting both typed JSON primitives
 * (integers, floats, booleans) and stringified CLI equivalents.
 */
internal object McpArgs {

    fun str(args: JsonObject, key: String): String? =
        SafeJson.strOrNull(args[key])?.takeIf { it.isNotBlank() }

    fun int(args: JsonObject, key: String): Int? =
        SafeJson.intOrNull(args[key]) ?: SafeJson.strOrNull(args[key])?.trim()?.toIntOrNull()

    fun long(args: JsonObject, key: String): Long? =
        SafeJson.longOrNull(args[key]) ?: SafeJson.strOrNull(args[key])?.trim()?.toLongOrNull()

    fun float(args: JsonObject, key: String): Float? =
        SafeJson.doubleOrNull(args[key])?.toFloat() ?: SafeJson.strOrNull(args[key])?.trim()?.toFloatOrNull()

    fun double(args: JsonObject, key: String): Double? =
        SafeJson.doubleOrNull(args[key]) ?: SafeJson.strOrNull(args[key])?.trim()?.toDoubleOrNull()

    fun bool(args: JsonObject, key: String): Boolean? =
        SafeJson.boolOrNull(args[key])
            ?: SafeJson.strOrNull(args[key])?.trim()?.lowercase()?.toBooleanStrictOrNull()

    fun isTruthy(element: JsonElement?): Boolean =
        SafeJson.boolOrNull(element) == true || SafeJson.strOrNull(element)?.trim()?.lowercase() == "true"
}
