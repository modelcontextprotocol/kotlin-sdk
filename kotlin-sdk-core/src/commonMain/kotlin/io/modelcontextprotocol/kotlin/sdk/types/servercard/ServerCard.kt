@file:OptIn(ExperimentalSerializationApi::class)

package io.modelcontextprotocol.kotlin.sdk.types.servercard

import io.modelcontextprotocol.kotlin.sdk.ExperimentalMcpApi
import io.modelcontextprotocol.kotlin.sdk.types.Icon
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KeepGeneratedSerializer
import kotlinx.serialization.Required
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonTransformingSerializer
import kotlinx.serialization.json.jsonObject

/** Media type for an MCP Server Card. */
@ExperimentalMcpApi
public const val SERVER_CARD_MEDIA_TYPE: String = "application/mcp-server-card+json"

/** Schema identifier for a v1 MCP Server Card. */
@ExperimentalMcpApi
public const val SERVER_CARD_SCHEMA_URL: String =
    "https://static.modelcontextprotocol.io/schemas/v1/server-card.schema.json"

/** Site-wide discovery path for the AI Catalog. */
@ExperimentalMcpApi
public const val AI_CATALOG_PATH: String = "/.well-known/ai-catalog.json"

/** Media type for an AI Catalog. */
@ExperimentalMcpApi
public const val AI_CATALOG_MEDIA_TYPE: String = "application/ai-catalog+json"

private val serverName = Regex("[a-zA-Z0-9.-]+/[a-zA-Z0-9._-]+")
private val hostedUrl = Regex("""https?://[^/?#\\\s]+(?:[/?#][^\\\s]*)?""")
private val remoteTemplate = Regex("""\{[a-zA-Z_][a-zA-Z0-9_]*\}\S*""")
private val versionRange = Regex("""(?:[<>=~^*].*|.*\|\|.*|.+\s+-\s+.+)""")
private val versionWildcard = Regex("""(?:^|\.)[xX*](?:\.|$)""")

/**
 * Public, advisory metadata for connecting to a remote MCP server (SEP-2127).
 * Runtime protocol responses remain authoritative. Do not publish credentials or private endpoints.
 */
@ExperimentalMcpApi
@Serializable
public data class ServerCard(
    public val name: String,
    public val version: String,
    public val description: String,
    public val remotes: List<Remote>? = null,
    public val title: String? = null,
    public val websiteUrl: String? = null,
    public val repository: Repository? = null,
    public val icons: List<Icon>? = null,
    @SerialName("_meta") public val meta: JsonObject? = null,
    @Required @SerialName("\$schema") public val schema: String = SERVER_CARD_SCHEMA_URL,
) {
    init {
        require(schema == SERVER_CARD_SCHEMA_URL) { "Unsupported Server Card schema" }
        require(name.length in 3..200 && serverName.matches(name)) { "Invalid Server Card name" }
        require(
            version.isNotBlank() &&
                version.codePointCount() <= 255 &&
                !versionRange.matches(version) &&
                !versionWildcard.containsMatchIn(version.substringBefore('-').substringBefore('+')),
        ) {
            "Server Card version must identify a single version"
        }
        require(description.codePointCount() in 1..100) { "Server Card description must be 1 to 100 characters" }
        require(title == null || title.codePointCount() in 1..100) { "Server Card title must be 1 to 100 characters" }
    }

    // JSON Schema counts a UTF-16 surrogate pair as one Unicode code point.
    private fun String.codePointCount(): Int =
        length - (1 until length).count { this[it - 1].isHighSurrogate() && this[it].isLowSurrogate() }

    /** A remote HTTP transport. [url] may contain placeholders defined in [variables]. */
    @Serializable
    public data class Remote(
        public val type: Transport,
        public val url: String,
        public val headers: List<Header>? = null,
        public val variables: Map<String, Input>? = null,
        public val supportedProtocolVersions: List<String>? = null,
        public val extensionsInfo: Map<String, JsonObject>? = null,
    ) {
        init {
            require(hostedUrl.matches(url) || remoteTemplate.matches(url)) {
                "Server Card remote requires an HTTP(S) URL or URL template"
            }
        }
    }

    /** Server Card transport types; local transports are not advertised. */
    @Serializable
    public enum class Transport {
        @SerialName("streamable-http")
        StreamableHttp,

        @SerialName("sse")
        Sse,
    }

    /** Source repository metadata. */
    @Serializable
    public data class Repository(
        public val url: String,
        public val source: String,
        public val subfolder: String? = null,
        public val id: String? = null,
    )

    /** Configuration for a URL or header template variable. */
    @Serializable
    public data class Input(
        public val description: String? = null,
        public val isRequired: Boolean? = null,
        public val isSecret: Boolean? = null,
        public val format: InputFormat? = null,
        public val default: String? = null,
        public val placeholder: String? = null,
        public val value: String? = null,
        public val choices: List<String>? = null,
    )

    /** An advertised HTTP header and its optional template variables. */
    @Serializable
    public data class Header(
        public val name: String,
        public val description: String? = null,
        public val isRequired: Boolean? = null,
        public val isSecret: Boolean? = null,
        public val format: InputFormat? = null,
        public val default: String? = null,
        public val placeholder: String? = null,
        public val value: String? = null,
        public val choices: List<String>? = null,
        public val variables: Map<String, Input>? = null,
    )

    /** Expected format for a template input. */
    @Serializable
    public enum class InputFormat {
        @SerialName("string")
        String,

        @SerialName("number")
        Number,

        @SerialName("boolean")
        Boolean,

        @SerialName("filepath")
        FilePath,
    }
}

/**
 * An AI Catalog as used for MCP Server Card discovery. Entries may advertise other artifact types.
 */
@ExperimentalMcpApi
@Serializable
public data class AiCatalog(public val entries: List<Entry>, @Required public val specVersion: String = "1.0") {
    init {
        require(Regex("[0-9]+\\.[0-9]+").matches(specVersion)) { "Invalid AI Catalog specification version" }
    }

    /** An unverified entry that advertises either a hosted [url] or inline [data]. */
    @KeepGeneratedSerializer
    @Serializable(with = AiCatalogEntrySerializer::class)
    public data class Entry(
        public val identifier: String,
        public val url: String? = null,
        public val data: JsonElement? = null,
        @Required public val type: String = SERVER_CARD_MEDIA_TYPE,
    ) {
        init {
            require(identifier.isNotBlank() && type.isNotBlank()) { "AI Catalog entry requires an identifier and type" }
            require((url != null) xor (data != null)) { "AI Catalog entry must have exactly one of url or data" }
            require(type != SERVER_CARD_MEDIA_TYPE || url == null || hostedUrl.matches(url)) {
                "Hosted Server Card requires an absolute HTTP(S) URL"
            }
            require(type != SERVER_CARD_MEDIA_TYPE || data == null || data is JsonObject) {
                "Inline Server Card must be a JSON object"
            }
        }
    }
}

@OptIn(ExperimentalMcpApi::class)
internal object AiCatalogEntrySerializer :
    JsonTransformingSerializer<AiCatalog.Entry>(AiCatalog.Entry.generatedSerializer()) {
    override fun transformDeserialize(element: JsonElement): JsonElement {
        val entry = element.jsonObject
        require(entry.containsKey("url") xor entry.containsKey("data")) {
            "AI Catalog entry must have exactly one of url or data"
        }
        require(entry["url"] != JsonNull && entry["data"] != JsonNull) {
            "AI Catalog entry url or data cannot be null"
        }
        return element
    }
}
