package io.modelcontextprotocol.kotlin.sdk.client

import io.modelcontextprotocol.kotlin.sdk.types.McpJson
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.encodeToJsonElement
import kotlin.math.abs

private const val X_MCP_HEADER = "x-mcp-header"

/** The largest integer the specification lets a header carry: 2^53 - 1. */
private const val MAX_SAFE_INTEGER = 9_007_199_254_740_991.0

private val MIRRORED_TYPES = setOf("string", "integer", "boolean")

/** Keywords whose value is a schema or an array of schemas. */
private val SUBSCHEMA_KEYWORDS = setOf(
    "items", "prefixItems", "additionalItems", "unevaluatedItems", "contains",
    "additionalProperties", "unevaluatedProperties", "propertyNames", "contentSchema",
    "allOf", "anyOf", "oneOf", "not", "if", "then", "else",
)

/** Keywords other than `properties` whose value maps names to schemas. */
private val SCHEMA_MAP_KEYWORDS = setOf(
    "patternProperties",
    "dependentSchemas",
    "dependencies",
    "\$defs",
    "definitions",
)

/**
 * A tool argument to repeat as an `Mcp-Param-{name}` header.
 *
 * @property name the `{name}` part of the header, as the tool declares it
 * @property path the property names leading to the argument from the arguments root
 */
internal data class ToolParameterHeader(val name: String, val path: List<String>)

/**
 * The arguments this schema marks with `x-mcp-header`.
 *
 * @throws IllegalArgumentException if any annotation breaks the specification's constraints, which
 * makes the whole tool definition invalid
 */
internal fun ToolSchema.parameterHeaders(): List<ToolParameterHeader> {
    val headers = schemasIn(McpJson.encodeToJsonElement(this), path = emptyList())
        .mapNotNull { (path, schema) -> schema[X_MCP_HEADER]?.let { parameterHeader(it, schema, path) } }
        .toList()
    val duplicated = headers.groupingBy { it.name.lowercase() }.eachCount().filterValues { it > 1 }.keys
    require(duplicated.isEmpty()) { "$X_MCP_HEADER names are not unique: ${duplicated.joinToString()}" }
    return headers
}

/**
 * Every schema in [schema], itself included, with the property names leading to it from the root, or
 * `null` in their place if it is not reached through `properties` alone.
 */
private fun schemasIn(schema: JsonElement, path: List<String>?): Sequence<Pair<List<String>?, JsonObject>> = sequence {
    if (schema !is JsonObject) return@sequence
    yield(path to schema)
    for ((keyword, value) in schema) {
        when (keyword) {
            "properties" -> (value as? JsonObject)?.forEach { (name, property) ->
                yieldAll(schemasIn(property, path?.plus(name)))
            }

            in SUBSCHEMA_KEYWORDS -> (value as? JsonArray ?: listOf(value)).forEach {
                yieldAll(schemasIn(it, path = null))
            }

            in SCHEMA_MAP_KEYWORDS -> (value as? JsonObject)?.values?.forEach {
                yieldAll(schemasIn(it, path = null))
            }
        }
    }
}

private fun parameterHeader(annotation: JsonElement, schema: JsonObject, path: List<String>?): ToolParameterHeader {
    require(!path.isNullOrEmpty()) { "$X_MCP_HEADER $annotation is not reached through 'properties' alone" }
    val property = path.joinToString(".")
    val name = (annotation as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty()
    require(name.isHttpToken()) { "$X_MCP_HEADER $annotation on '$property' is not a valid header name" }
    val type = (schema["type"] as? JsonPrimitive)?.contentOrNull
    require(type in MIRRORED_TYPES) { "$X_MCP_HEADER is on '$property', whose type is not one of $MIRRORED_TYPES" }
    return ToolParameterHeader(name, path)
}

/** Whether this is a `token` as defined by RFC 9110 section 5.6.2. */
private fun String.isHttpToken(): Boolean =
    isNotEmpty() && all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it in "!#$%&'*+-.^_`|~" }

/**
 * The value to send for this header, not yet encoded, or `null` when [arguments] hold none or hold
 * an integer too large for a header.
 */
internal fun ToolParameterHeader.valueIn(arguments: JsonObject): String? {
    val value = path.fold(arguments as JsonElement?) { node, key -> (node as? JsonObject)?.get(key) }
    val primitive = value as? JsonPrimitive ?: return null
    if (primitive.isString) return primitive.content
    // A whole number can arrive as 42.0 or 1.0E10, but the header carries it as a decimal integer.
    val integer = primitive.content.toDoubleOrNull()?.takeIf { it % 1.0 == 0.0 } ?: return primitive.contentOrNull
    return integer.takeIf { abs(it) <= MAX_SAFE_INTEGER }?.toLong()?.toString()
}
