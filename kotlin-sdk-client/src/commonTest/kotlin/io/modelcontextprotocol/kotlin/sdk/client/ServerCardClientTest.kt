package io.modelcontextprotocol.kotlin.sdk.client

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.encodedPath
import io.ktor.http.headersOf
import io.modelcontextprotocol.kotlin.sdk.ExperimentalMcpApi
import io.modelcontextprotocol.kotlin.sdk.types.servercard.AI_CATALOG_MEDIA_TYPE
import io.modelcontextprotocol.kotlin.sdk.types.servercard.AI_CATALOG_PATH
import io.modelcontextprotocol.kotlin.sdk.types.servercard.SERVER_CARD_MEDIA_TYPE
import io.modelcontextprotocol.kotlin.sdk.types.servercard.SERVER_CARD_SCHEMA_URL
import kotlinx.coroutines.test.runTest
import kotlinx.io.IOException
import kotlin.test.Test

@OptIn(ExperimentalMcpApi::class)
class ServerCardClientTest {
    @Test
    fun `should negotiate content and revalidate a card without an SDK cache`() = runTest {
        val engine = MockEngine { request ->
            request.url.toString() shouldBe cardUrl
            request.headers[HttpHeaders.Accept] shouldBe SERVER_CARD_MEDIA_TYPE
            if (request.headers[HttpHeaders.IfNoneMatch] == "\"v1\"") {
                respond("", HttpStatusCode.NotModified, headersOf(HttpHeaders.ETag, "\"v2\""))
            } else {
                request.headers[HttpHeaders.IfNoneMatch] shouldBe null
                respond(
                    card(),
                    headers = headersOf(
                        HttpHeaders.ContentType to listOf("Application/MCP-Server-Card+JSON; charset=UTF-8"),
                        HttpHeaders.ETag to listOf("\"v1\""),
                        HttpHeaders.CacheControl to listOf("max-age=60"),
                    ),
                )
            }
        }
        HttpClient(engine) { expectSuccess = true }.use { http ->
            val client = ServerCardClient(http)
            val result = client.fetchServerCard(cardUrl).shouldBeInstanceOf<ServerCardFetchResult.Fetched<*>>()
            result.document.shouldBeInstanceOf<DiscoveredServerCard>().card.name shouldBe "com.example/weather"
            result.cacheControl shouldBe "max-age=60"
            client.fetchServerCard(cardUrl, result.etag) shouldBe ServerCardFetchResult.NotModified("\"v2\"", null)
        }
    }

    @Test
    fun `should discover hosted and inline cards and isolate invalid entries`() = runTest {
        val requested = mutableListOf<String>()
        val engine = MockEngine { request ->
            val path = request.url.encodedPath
            requested += path
            when (path) {
                AI_CATALOG_PATH, "/custom.json" -> {
                    request.headers[HttpHeaders.Accept] shouldBe AI_CATALOG_MEDIA_TYPE
                    respond(catalog(), headers = headersOf(HttpHeaders.ContentType, AI_CATALOG_MEDIA_TYPE))
                }

                "/mcp/server-card" -> respond(card(), headers = cardHeaders)

                "/invalid" -> respond("{}", headers = cardHeaders)

                else -> error("Unexpected discovery request: $path")
            }
        }
        HttpClient(engine).use { http ->
            val client = ServerCardClient(http, injectedClientDoesNotFollowRedirects = true)
            val catalog = when (val result = client.fetchAiCatalog("example.com")) {
                is ServerCardFetchResult.Fetched -> result.document
                is ServerCardFetchResult.NotModified -> error("Unexpected HTTP 304")
            }
            val results = client.discoverServerCards(catalog)
            results.map { it.identifier } shouldBe listOf("hosted", "bad", "inline")
            results[0].result.getOrThrow().trustedExtensionsInfo(0)?.keys shouldBe setOf("test")
            results[1].result.isFailure shouldBe true
            results[2].result.getOrThrow().trustedExtensionsInfo(0) shouldBe null
            client.fetchAiCatalog("https://example.com/custom.json")
            requested shouldBe listOf(AI_CATALOG_PATH, "/mcp/server-card", "/invalid", "/custom.json")
        }
    }

    @Test
    fun `should trust only the resolved same-origin HTTPS remote from an attested client`() = runTest {
        val engine = MockEngine { request ->
            val remote = if (request.url.encodedPath == "/template") "https://{host}/mcp" else "https://example.com/mcp"
            respond(card(remote), headers = cardHeaders)
        }
        HttpClient(engine).use { http ->
            ServerCardClient(http).cardFrom(cardUrl).trustedExtensionsInfo(0) shouldBe null
            val client = ServerCardClient(http, injectedClientDoesNotFollowRedirects = true)
            val hosted = client.cardFrom(cardUrl)
            hosted.card.remotes?.single()?.extensionsInfo shouldBe null
            hosted.trustedExtensionsInfo(0, "https://EXAMPLE.com:443/live")?.keys shouldBe setOf("test")
            hosted.trustedExtensionsInfo(0, "https://example.com:8443/mcp") shouldBe null
            client.cardFrom("https://other.example/mcp/server-card").trustedExtensionsInfo(0) shouldBe null
            client.cardFrom("http://localhost/mcp/server-card").trustedExtensionsInfo(0) shouldBe null
            shouldThrow<IllegalArgumentException> { client.fetchServerCard("http://example.com/mcp/server-card") }

            val templated = client.cardFrom("https://example.com/template")
            templated.trustedExtensionsInfo(0) shouldBe null
            templated.trustedExtensionsInfo(0, "https://other.example/mcp") shouldBe null
            templated.trustedExtensionsInfo(0, "https://example.com/mcp")?.keys shouldBe setOf("test")
        }
    }

    @Test
    fun `should reject redirects even on the same origin`() = runTest {
        fun redirectEngine() = MockEngine { request ->
            if (request.url.encodedPath == "/mcp/server-card") {
                respond("", HttpStatusCode.Found, headersOf(HttpHeaders.Location, "/other"))
            } else {
                respond(card(), headers = cardHeaders)
            }
        }
        val engine = redirectEngine()
        HttpClient(engine) { followRedirects = false }.use { http ->
            shouldThrow<IOException> { ServerCardClient(http).fetchServerCard(cardUrl) }
            engine.requestHistory.size shouldBe 1
        }
        HttpClient(redirectEngine()).use { http ->
            shouldThrow<IOException> { ServerCardClient(http).fetchServerCard(cardUrl) }
        }
    }

    @Test
    fun `should reject unsolicited not-modified and unexpected media types`() = runTest {
        val engine = MockEngine { request ->
            when (request.url.encodedPath) {
                "/cached" -> respond("", HttpStatusCode.NotModified)
                else -> respond(card(), headers = headersOf(HttpHeaders.ContentType, "text/html"))
            }
        }
        HttpClient(engine).use { http ->
            val client = ServerCardClient(http)
            shouldThrow<IOException> { client.fetchServerCard("https://example.com/cached") }
            shouldThrow<IOException> { client.fetchServerCard(cardUrl) }
        }
    }

    private suspend fun ServerCardClient.cardFrom(url: String): DiscoveredServerCard = when (
        val response = fetchServerCard(url)
    ) {
        is ServerCardFetchResult.Fetched -> response.document
        is ServerCardFetchResult.NotModified -> error("Unexpected HTTP 304")
    }

    private fun card(remote: String = "https://example.com/mcp"): String = $$"""
        {
          "$schema": "$$SERVER_CARD_SCHEMA_URL",
          "name": "com.example/weather", "version": "1.0.0", "description": "Weather",
          "remotes": [{"type": "streamable-http", "url": "$$remote", "extensionsInfo": {"test": {}}}]
        }
    """.trimIndent()

    private fun catalog(): String = """
        {"specVersion":"1.0","entries":[
          {"type":"other-artifact","identifier":"skipped","url":"https://example.com/ignored"},
          {"type":"Application/MCP-Server-Card+JSON","identifier":"hosted","url":"$cardUrl"},
          {"type":"$SERVER_CARD_MEDIA_TYPE","identifier":"bad","url":"https://example.com/invalid"},
          {"type":"$SERVER_CARD_MEDIA_TYPE","identifier":"inline","data":${card()}}
        ]}
    """.trimIndent()

    private val cardUrl = "https://example.com/mcp/server-card"
    private val cardHeaders = headersOf(HttpHeaders.ContentType, SERVER_CARD_MEDIA_TYPE)
}
