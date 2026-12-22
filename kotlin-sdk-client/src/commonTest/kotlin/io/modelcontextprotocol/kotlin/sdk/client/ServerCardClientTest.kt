package io.modelcontextprotocol.kotlin.sdk.client

import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.modelcontextprotocol.kotlin.sdk.ExperimentalMcpApi
import io.modelcontextprotocol.kotlin.sdk.types.McpJson
import io.modelcontextprotocol.kotlin.sdk.types.servercard.AI_CATALOG_MEDIA_TYPE
import io.modelcontextprotocol.kotlin.sdk.types.servercard.AiCatalog
import io.modelcontextprotocol.kotlin.sdk.types.servercard.SERVER_CARD_MEDIA_TYPE
import io.modelcontextprotocol.kotlin.sdk.types.servercard.ServerCard
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

@OptIn(ExperimentalMcpApi::class)
class ServerCardClientTest {
    private val info = mapOf("example.com/events" to JsonObject(emptyMap()))
    private val matching = "https://example.com:443/mcp"
    private val differentPort = "https://example.com:444/mcp"
    private val card = ServerCard(
        name = "com.example/weather",
        version = "1.0.0",
        description = "Weather forecasts",
        remotes = listOf(matching, differentPort, "{origin}/mcp").map {
            ServerCard.Remote(ServerCard.Transport.StreamableHttp, it, extensionsInfo = info)
        },
    )

    @Test
    fun `only hosted same-origin HTTPS metadata is trusted for the actual remote`() = runTest {
        val engine = MockEngine {
            respond(McpJson.encodeToString(card), headers = headersOf(HttpHeaders.ContentType, SERVER_CARD_MEDIA_TYPE))
        }
        try {
            ServerCardClient(engine).use { client ->
                val hosted = client.fetchServerCard("https://example.com/card")
                assertNull(hosted.card.remotes?.first()?.extensionsInfo)
                assertEquals(info, hosted.trustedExtensionsInfo(0))
                assertNull(hosted.trustedExtensionsInfo(0, differentPort))
                assertNull(hosted.trustedExtensionsInfo(1, matching))
                assertNull(hosted.trustedExtensionsInfo(2))
                assertNull(hosted.trustedExtensionsInfo(2, "https://other.example/mcp"))
                assertEquals(info, hosted.trustedExtensionsInfo(2, matching))
                val inline = client.fetchServerCard(AiCatalog.Entry("inline", data = McpJson.encodeToJsonElement(card)))
                assertNull(inline.trustedExtensionsInfo(0))
                assertNull(client.fetchServerCard("http://localhost/card").trustedExtensionsInfo(0))
            }
        } finally {
            engine.close()
        }
    }

    @Test
    fun `client uses the site-wide catalog and revalidates the hosted representation`() = runTest {
        val source = "https://example.com/metadata/card"
        val catalog = AiCatalog(listOf(AiCatalog.Entry("weather", url = source)))
        var cardRequests = 0
        val engine = MockEngine { request ->
            when (request.url.toString()) {
                "https://example.com/.well-known/ai-catalog.json" -> {
                    assertEquals(AI_CATALOG_MEDIA_TYPE, request.headers[HttpHeaders.Accept])
                    respond(
                        McpJson.encodeToString(catalog),
                        headers = headersOf(HttpHeaders.ContentType, AI_CATALOG_MEDIA_TYPE),
                    )
                }

                source -> {
                    assertEquals(SERVER_CARD_MEDIA_TYPE, request.headers[HttpHeaders.Accept])
                    if (cardRequests++ == 0) {
                        assertNull(request.headers[HttpHeaders.IfNoneMatch])
                        respond(
                            McpJson.encodeToString(card),
                            headers = headersOf(
                                HttpHeaders.ContentType to listOf(SERVER_CARD_MEDIA_TYPE),
                                HttpHeaders.ETag to listOf("\"v1\""),
                            ),
                        )
                    } else {
                        assertEquals("\"v1\"", request.headers[HttpHeaders.IfNoneMatch])
                        respond("", HttpStatusCode.NotModified, headersOf(HttpHeaders.CacheControl, "max-age=3600"))
                    }
                }

                else -> error("Unexpected discovery URL: ${request.url}")
            }
        }
        try {
            ServerCardClient(engine).use { client ->
                val entry = client.fetchAiCatalog("https://example.com/mcp?old=1").entries.single()
                val initial = client.fetchServerCard(entry)
                val revalidated = client.fetchServerCard(entry, initial)
                assertEquals(initial.card, revalidated.card)
                assertEquals(initial.etag, revalidated.etag)
                assertEquals(info, revalidated.trustedExtensionsInfo(0))
                assertEquals("max-age=3600", revalidated.cacheControl)
                assertEquals(2, cardRequests)
            }
        } finally {
            engine.close()
        }
    }

    @Test
    fun `client does not follow a cross-origin redirect`() = runTest {
        val engine = MockEngine { request ->
            assertEquals("example.com", request.url.host)
            respond("", HttpStatusCode.Found, headersOf(HttpHeaders.Location, "https://external.example/card"))
        }
        try {
            ServerCardClient(engine).use { client ->
                assertFailsWith<IllegalStateException> { client.fetchServerCard("https://example.com/card") }
            }
        } finally {
            engine.close()
        }
    }
}
