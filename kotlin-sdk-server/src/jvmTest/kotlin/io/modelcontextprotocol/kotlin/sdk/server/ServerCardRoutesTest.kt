package io.modelcontextprotocol.kotlin.sdk.server

import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.options
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import io.modelcontextprotocol.kotlin.sdk.ExperimentalMcpApi
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.McpJson
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import io.modelcontextprotocol.kotlin.sdk.types.servercard.AI_CATALOG_MEDIA_TYPE
import io.modelcontextprotocol.kotlin.sdk.types.servercard.AI_CATALOG_PATH
import io.modelcontextprotocol.kotlin.sdk.types.servercard.AiCatalog
import io.modelcontextprotocol.kotlin.sdk.types.servercard.SERVER_CARD_MEDIA_TYPE
import io.modelcontextprotocol.kotlin.sdk.types.servercard.ServerCard
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

@OptIn(ExperimentalMcpApi::class)
class ServerCardRoutesTest {
    private val path = "/api/mcp/server-card"
    private val card = ServerCard("com.example/weather", "1.0.0", "Weather forecasts")
    private val catalog = AiCatalog(listOf(AiCatalog.Entry("weather", url = "https://example.com$path")))

    @Test
    fun `public card bypasses the stateful transport guards without disabling them`() = testApplication {
        application {
            mcpStreamableHttp(path = "/api/mcp") {
                Server(Implementation(card.name, card.version), ServerOptions(ServerCapabilities()))
            }
            routing { mcpServerCard(path, card) }
        }
        val origin = "https://consumer.example"
        val cardResponse = client.get(path) { header(HttpHeaders.Origin, origin) }
        assertEquals(HttpStatusCode.OK, cardResponse.status)
        assertEquals("*", cardResponse.headers[HttpHeaders.AccessControlAllowOrigin])
        assertEquals(card, McpJson.decodeFromString<ServerCard>(cardResponse.bodyAsText()))

        val missingSession = client.get("/api/mcp") {
            header(HttpHeaders.Host, "localhost")
            header(HttpHeaders.Accept, "text/event-stream")
        }
        assertEquals(HttpStatusCode.BadRequest, missingSession.status)
        val foreignOrigin = client.get("/api/mcp") {
            header(HttpHeaders.Host, "localhost")
            header(HttpHeaders.Accept, "text/event-stream")
            header(HttpHeaders.Origin, origin)
        }
        assertEquals(HttpStatusCode.Forbidden, foreignOrigin.status)
    }

    @Test
    fun `routes are opt in and serve the catalog and hosted card at distinct locations`() = testApplication {
        application {
            routing {
                mcpAiCatalog(catalog)
                mcpServerCard(path, card)
            }
        }
        val catalogResponse = client.get(AI_CATALOG_PATH)
        assertEquals(AI_CATALOG_MEDIA_TYPE, catalogResponse.headers[HttpHeaders.ContentType])
        assertEquals(catalog, McpJson.decodeFromString<AiCatalog>(catalogResponse.bodyAsText()))
        val cardResponse = client.get(path)
        assertEquals(SERVER_CARD_MEDIA_TYPE, cardResponse.headers[HttpHeaders.ContentType])
        assertEquals(card, McpJson.decodeFromString<ServerCard>(cardResponse.bodyAsText()))
        assertEquals(HttpStatusCode.NotFound, client.get("/.well-known/mcp/server-card").status)
        assertEquals(HttpStatusCode.NotFound, client.get("/mcp/server-card").status)
    }

    @Test
    fun `hosted card supports browser preflight and weak conditional GET`() = testApplication {
        application {
            mcpStatelessStreamableHttp(path = "/api/mcp") {
                Server(Implementation(card.name, card.version), ServerOptions(ServerCapabilities()))
            }
            routing { mcpServerCard(path, card) }
        }
        val origin = "https://consumer.example"
        val preflight = client.options(path) {
            header(HttpHeaders.Origin, origin)
            header(HttpHeaders.AccessControlRequestMethod, "GET")
            header(HttpHeaders.AccessControlRequestHeaders, "content-type, if-none-match")
        }
        assertEquals(HttpStatusCode.NoContent, preflight.status)
        assertEquals("GET", preflight.headers[HttpHeaders.AccessControlAllowMethods])
        assertEquals("Content-Type, If-None-Match", preflight.headers[HttpHeaders.AccessControlAllowHeaders])

        val crossOriginCard = client.get(path) { header(HttpHeaders.Origin, origin) }
        assertEquals(HttpStatusCode.OK, crossOriginCard.status)
        val etag = assertNotNull(crossOriginCard.headers[HttpHeaders.ETag])
        assertEquals(
            HttpStatusCode.Forbidden,
            client.post("/api/mcp") { header(HttpHeaders.Origin, origin) }.status,
        )
        val revalidated = client.get(path) { header(HttpHeaders.IfNoneMatch, "\"old\", W/$etag") }
        assertEquals(HttpStatusCode.NotModified, revalidated.status)
        assertEquals("", revalidated.bodyAsText())
        assertEquals(etag, revalidated.headers[HttpHeaders.ETag])
        assertEquals("*", revalidated.headers[HttpHeaders.AccessControlAllowOrigin])
        assertEquals("ETag", revalidated.headers[HttpHeaders.AccessControlExposeHeaders])
        assertEquals("public, max-age=3600", revalidated.headers[HttpHeaders.CacheControl])
        assertEquals(HttpStatusCode.OK, client.get(path) { header(HttpHeaders.IfNoneMatch, "\"old\"") }.status)
    }
}
