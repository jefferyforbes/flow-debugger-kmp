package com.jefferyforbes.flowdebugger.cli

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class SafeJsonTest {

    private val lenientJson = Json { ignoreUnknownKeys = true; isLenient = true }

    @Test
    fun `objOrNull and arrayOrNull narrow only matching container types`() {
        // Arrange
        val obj = JsonObject(mapOf("k" to JsonPrimitive(1)))
        val arr = JsonArray(listOf(JsonPrimitive(1)))
        val nonContainers: List<JsonElement?> = listOf(null, JsonNull, JsonPrimitive("x"), JsonPrimitive(1), JsonPrimitive(true))

        // Act & Assert
        assertEquals(obj, SafeJson.objOrNull(obj))
        assertNull(SafeJson.objOrNull(arr))
        assertEquals(arr, SafeJson.arrayOrNull(arr))
        assertNull(SafeJson.arrayOrNull(obj))

        for (element in nonContainers) {
            assertNull(SafeJson.objOrNull(element))
            assertNull(SafeJson.arrayOrNull(element))
        }
    }

    @Test
    fun `strOrNull accepts only quoted string primitives and rejects JsonNull and non-strings`() {
        // Arrange
        val obj = JsonObject(emptyMap())
        val arr = JsonArray(emptyList())
        val rejectedCases: List<JsonElement?> = listOf(
            null,
            JsonNull,
            obj,
            arr,
            JsonPrimitive(123),
            JsonPrimitive(4.5),
            JsonPrimitive(true),
            JsonPrimitive(false)
        )
        val acceptedCases = listOf("", "abc", "true", "42", "null")

        // Act & Assert
        for (element in rejectedCases) {
            assertNull(SafeJson.strOrNull(element))
        }
        for (value in acceptedCases) {
            assertEquals(value, SafeJson.strOrNull(JsonPrimitive(value)))
        }
    }

    @Test
    fun `intOrNull accepts finite integer numbers and rejects strings booleans decimals and overflow`() {
        // Arrange
        val rejectedCases: List<JsonElement?> = listOf(
            null,
            JsonNull,
            JsonObject(emptyMap()),
            JsonArray(emptyList()),
            JsonPrimitive("42"),
            JsonPrimitive("0"),
            JsonPrimitive(true),
            JsonPrimitive(false),
            JsonPrimitive(42.0),
            JsonPrimitive(42.5),
            JsonPrimitive(2147483648L),
            JsonPrimitive(-2147483649L)
        )
        val acceptedCases = listOf(0, -7, 42, Int.MAX_VALUE, Int.MIN_VALUE)

        // Act & Assert
        for (element in rejectedCases) {
            assertNull(SafeJson.intOrNull(element))
        }
        for (value in acceptedCases) {
            assertEquals(value, SafeJson.intOrNull(JsonPrimitive(value)))
        }
    }

    @Test
    fun `doubleOrNull accepts finite numbers and rejects strings booleans JsonNull and non-finite values`() {
        // Arrange
        val nonFiniteLenient = lenientJson.parseToJsonElement("""[NaN, Infinity, -Infinity, 1e400]""") as JsonArray
        val rejectedCases: List<JsonElement?> = listOf(
            null,
            JsonNull,
            JsonObject(emptyMap()),
            JsonArray(emptyList()),
            JsonPrimitive("2.5"),
            JsonPrimitive("NaN"),
            JsonPrimitive(true),
            JsonPrimitive(Double.NaN),
            JsonPrimitive(Double.POSITIVE_INFINITY),
            JsonPrimitive(Double.NEGATIVE_INFINITY)
        ) + nonFiniteLenient
        val acceptedCases = listOf(
            JsonPrimitive(0.0) to 0.0,
            JsonPrimitive(-0.5) to -0.5,
            JsonPrimitive(2.5) to 2.5,
            JsonPrimitive(42) to 42.0,
            JsonPrimitive(Double.MAX_VALUE) to Double.MAX_VALUE,
            JsonPrimitive(-Double.MAX_VALUE) to -Double.MAX_VALUE
        )

        // Act & Assert
        for (element in rejectedCases) {
            assertNull(SafeJson.doubleOrNull(element))
        }
        for ((element, expected) in acceptedCases) {
            assertEquals(expected, SafeJson.doubleOrNull(element))
        }
    }

    @Test
    fun `boolOrNull accepts only JSON booleans and rejects quoted booleans numbers and JsonNull`() {
        // Arrange
        val rejectedCases: List<JsonElement?> = listOf(
            null,
            JsonNull,
            JsonObject(emptyMap()),
            JsonArray(emptyList()),
            JsonPrimitive("true"),
            JsonPrimitive("false"),
            JsonPrimitive(1),
            JsonPrimitive(0)
        )

        // Act & Assert
        for (element in rejectedCases) {
            assertNull(SafeJson.boolOrNull(element))
        }
        assertEquals(true, SafeJson.boolOrNull(JsonPrimitive(true)))
        assertEquals(false, SafeJson.boolOrNull(JsonPrimitive(false)))
    }

    @Test
    fun `parseObjectOrNull rejects blank malformed and non-object JSON while parsing valid objects`() {
        // Arrange
        val rejectedInputs = listOf(
            "",
            "   \n\t ",
            "null",
            "[]",
            "[1, 2]",
            "123",
            "\"str\"",
            "true",
            "{bad",
            "{\"unclosed\": [1, 2"
        )

        // Act & Assert
        for (raw in rejectedInputs) {
            assertNull(SafeJson.parseObjectOrNull(raw), "Expected null for input: $raw")
        }

        val parsed = SafeJson.parseObjectOrNull("  { \"k\": 1, \"nested\": { \"ok\": true } }  ")
        assertNotNull(parsed)
        assertEquals(1, SafeJson.intOrNull(parsed["k"]))
        assertEquals(true, SafeJson.boolOrNull(SafeJson.objOrNull(parsed["nested"])?.get("ok")))
    }

    @Test
    fun `numberToIntOrNull accepts integers and in-range finite floats while rejecting overflow and non-numbers`() {
        // Arrange
        val rejectedCases: List<JsonElement?> = listOf(
            null,
            JsonNull,
            JsonObject(emptyMap()),
            JsonArray(emptyList()),
            JsonPrimitive("42"),
            JsonPrimitive(true),
            JsonPrimitive(Double.NaN),
            JsonPrimitive(Double.POSITIVE_INFINITY),
            JsonPrimitive(Double.NEGATIVE_INFINITY),
            JsonPrimitive(1e20),
            JsonPrimitive(-1e20),
            JsonPrimitive(2147483648.0),
            JsonPrimitive(-2147483649.0)
        )
        val boundaryCases = listOf(
            JsonPrimitive(42) to 42,
            JsonPrimitive(40.0) to 40,
            JsonPrimitive(-3.0) to -3,
            JsonPrimitive(Int.MAX_VALUE.toDouble()) to Int.MAX_VALUE,
            JsonPrimitive(Int.MIN_VALUE.toDouble()) to Int.MIN_VALUE
        )

        // Act & Assert
        for (element in rejectedCases) {
            assertNull(SafeJson.numberToIntOrNull(element))
        }
        for ((element, expected) in boundaryCases) {
            assertEquals(expected, SafeJson.numberToIntOrNull(element))
        }
    }

    @Test
    fun `primitiveTextOrNull converts non-null scalars to string and rejects JsonNull and containers`() {
        // Arrange
        val rejectedCases: List<JsonElement?> = listOf(
            null,
            JsonNull,
            JsonObject(emptyMap()),
            JsonArray(emptyList())
        )
        val scalarCases = listOf(
            JsonPrimitive("") to "",
            JsonPrimitive("gold") to "gold",
            JsonPrimitive(42) to "42",
            JsonPrimitive(true) to "true"
        )

        // Act & Assert
        for (element in rejectedCases) {
            assertNull(SafeJson.primitiveTextOrNull(element))
        }
        for ((element, expected) in scalarCases) {
            assertEquals(expected, SafeJson.primitiveTextOrNull(element))
        }
    }
}
