package io.modelcontextprotocol.kotlin.sdk.types

import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test

class JsonUtilsTest {

    private enum class Color { RED }

    private class Custom {
        override fun toString(): String = "custom"
    }

    private fun convert(value: Any?): JsonElement = mapOf("key" to value).toJson().getValue("key")

    private fun numbers(vararg values: Number): JsonArray = JsonArray(values.map { JsonPrimitive(it) })

    @Test
    fun `should convert scalar values`() {
        convert(null) shouldBe JsonNull
        convert("text") shouldBe JsonPrimitive("text")
        convert(42) shouldBe JsonPrimitive(42)
        convert(1.5) shouldBe JsonPrimitive(1.5)
        convert(true) shouldBe JsonPrimitive(true)
        convert('x') shouldBe JsonPrimitive("x")
        convert(Color.RED) shouldBe JsonPrimitive("RED")
    }

    @Test
    fun `should keep a JsonElement as it is`() {
        val element = JsonObject(mapOf("a" to JsonPrimitive(1)))

        convert(element) shouldBe element
    }

    @Test
    fun `should convert nested maps and collections`() {
        val value = mapOf("list" to listOf(1, "two", null), 3 to setOf(true))

        convert(value) shouldBe JsonObject(
            mapOf(
                "list" to JsonArray(listOf(JsonPrimitive(1), JsonPrimitive("two"), JsonNull)),
                "3" to JsonArray(listOf(JsonPrimitive(true))),
            ),
        )
        convert(arrayOf<Any>("a", 1)) shouldBe JsonArray(listOf(JsonPrimitive("a"), JsonPrimitive(1)))
    }

    @Test
    fun `should convert primitive arrays`() {
        convert(intArrayOf(1, 2)) shouldBe numbers(1, 2)
        convert(longArrayOf(1L, 2L)) shouldBe numbers(1L, 2L)
        convert(floatArrayOf(1.5f)) shouldBe numbers(1.5f)
        convert(doubleArrayOf(2.5)) shouldBe numbers(2.5)
        convert(shortArrayOf(3)) shouldBe numbers(3.toShort())
        convert(byteArrayOf(4)) shouldBe numbers(4.toByte())
        convert(booleanArrayOf(true, false)) shouldBe JsonArray(listOf(JsonPrimitive(true), JsonPrimitive(false)))
        convert(charArrayOf('a', 'b')) shouldBe JsonArray(listOf(JsonPrimitive("a"), JsonPrimitive("b")))
    }

    @Test
    fun `should fall back to toString for other values`() {
        convert(Custom()) shouldBe JsonPrimitive("custom")
    }

    @Test
    fun `should convert every entry of the map`() {
        val result = mapOf("a" to 1, "b" to null).toJson()

        result shouldBe mapOf("a" to JsonPrimitive(1), "b" to JsonNull)
    }
}
