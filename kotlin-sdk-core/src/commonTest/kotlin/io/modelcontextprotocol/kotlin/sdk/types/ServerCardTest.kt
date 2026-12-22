package io.modelcontextprotocol.kotlin.sdk.types

import io.modelcontextprotocol.kotlin.sdk.ExperimentalMcpApi
import io.modelcontextprotocol.kotlin.sdk.types.servercard.AiCatalog
import io.modelcontextprotocol.kotlin.sdk.types.servercard.SERVER_CARD_MEDIA_TYPE
import io.modelcontextprotocol.kotlin.sdk.types.servercard.ServerCard
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

@OptIn(ExperimentalMcpApi::class)
class ServerCardTest {
    @Test
    fun `catalog round trips hosted and inline entries`() {
        val card = ServerCard("com.example/weather", "1.0", "Weather forecasts")
        val catalog = AiCatalog(
            listOf(
                AiCatalog.Entry("urn:air:example.com:mcp:weather", url = "https://example.com/mcp/server-card"),
                AiCatalog.Entry("urn:air:example.com:mcp:inline", data = McpJson.encodeToJsonElement(card)),
            ),
        )
        assertEquals(catalog, McpJson.decodeFromString<AiCatalog>(McpJson.encodeToString(catalog)))
    }

    @Test
    fun `catalog rejects missing and competing entry carriers`() {
        assertFailsWith<IllegalArgumentException> { AiCatalog.Entry("missing") }
        assertFailsWith<IllegalArgumentException> {
            AiCatalog.Entry("both", url = "https://example.com/card", data = JsonObject(emptyMap()))
        }
        assertFailsWith<IllegalArgumentException> {
            McpJson.decodeFromString<AiCatalog.Entry>(
                """{"identifier":"both","type":"$SERVER_CARD_MEDIA_TYPE","url":"https://ex.test/card","data":null}""",
            )
        }
    }

    @Test
    fun `card requires a schema identifier and does not accept stdio remotes`() {
        val card = """{"name":"com.example/weather","version":"1.0","description":"Weather forecasts"}"""
        assertFailsWith<SerializationException> { McpJson.decodeFromString<ServerCard>(card) }
        assertFailsWith<SerializationException> {
            McpJson.decodeFromString<ServerCard.Remote>("""{"type":"stdio","url":"https://example.com/mcp"}""")
        }
    }
}
