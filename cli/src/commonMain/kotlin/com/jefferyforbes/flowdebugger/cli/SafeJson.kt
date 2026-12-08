package com.jefferyforbes.flowdebugger.cli

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull

/** Null-safe and type-safe JSON extraction helpers (`0` public top-level declarations for BOOST-003). */
internal object SafeJson {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    fun objOrNull(element: JsonElement?): JsonObject? = element as? JsonObject

    fun arrayOrNull(element: JsonElement?): JsonArray? = element as? JsonArray

    fun strOrNull(element: JsonElement?): String? {
        val primitive = element as? JsonPrimitive ?: return null
        if (!primitive.isString) return null
        return primitive.content
    }

    fun intOrNull(element: JsonElement?): Int? {
        val primitive = element as? JsonPrimitive ?: return null
        if (primitive.isString) return null
        return primitive.intOrNull
    }

    fun longOrNull(element: JsonElement?): Long? {
        val primitive = element as? JsonPrimitive ?: return null
        if (primitive.isString) return null
        return primitive.longOrNull
    }

    fun doubleOrNull(element: JsonElement?): Double? {
        val primitive = element as? JsonPrimitive ?: return null
        if (primitive.isString) return null
        return primitive.doubleOrNull?.takeIf { it.isFinite() }
    }

    fun boolOrNull(element: JsonElement?): Boolean? {
        val primitive = element as? JsonPrimitive ?: return null
        if (primitive.isString) return null
        return primitive.booleanOrNull
    }

    fun parseObjectOrNull(raw: String): JsonObject? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        return try {
            objOrNull(json.parseToJsonElement(trimmed))
        } catch (_: SerializationException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    fun parseArrayOrNull(raw: String): JsonArray? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        return try {
            arrayOrNull(json.parseToJsonElement(trimmed))
        } catch (_: SerializationException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    internal fun numberToIntOrNull(element: JsonElement?): Int? {
        intOrNull(element)?.let { return it }
        val value = doubleOrNull(element) ?: return null
        if (value < Int.MIN_VALUE.toDouble() || value > Int.MAX_VALUE.toDouble()) return null
        return value.toInt()
    }

    internal fun primitiveTextOrNull(element: JsonElement?): String? {
        val primitive = element as? JsonPrimitive ?: return null
        return primitive.contentOrNull
    }
}
