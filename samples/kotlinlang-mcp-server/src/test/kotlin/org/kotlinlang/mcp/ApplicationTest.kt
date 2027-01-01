package org.kotlinlang.mcp

import io.ktor.client.plugins.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.config.*
import io.ktor.server.testing.*
import kotlinx.serialization.json.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

class ApplicationTest {

    private fun mcpApp(block: suspend (io.ktor.client.HttpClient) -> Unit) = testApplication {
        environment {
            config = MapApplicationConfig(
                "algolia.appId" to "test-app-id",
                "algolia.apiKey" to "test-api-key",
                "algolia.indexName" to "test-index",
            )
        }
        application { module() }
        val client = createClient { defaultRequest { header(HttpHeaders.Host, "localhost") } }
        block(client)
    }

    private val initialize = """
        {"jsonrpc":"2.0","id":1,"method":"initialize","params":{
        "protocolVersion":"2025-06-18","capabilities":{},
        "clientInfo":{"name":"test-client","version":"1.0"}}}
    """.trimIndent()

    private fun HttpRequestBuilder.mcpHeaders() {
        header(HttpHeaders.ContentType, "application/json")
        header(HttpHeaders.Accept, "application/json, text/event-stream")
    }

    private fun requestScoped(method: String) = """
        {"jsonrpc":"2.0","id":1,"method":"$method","params":{"_meta":{
        "io.modelcontextprotocol/protocolVersion":"2026-07-28",
        "io.modelcontextprotocol/clientCapabilities":{}}}}
    """.trimIndent()

    private fun HttpRequestBuilder.requestScopedHeaders(method: String) {
        mcpHeaders()
        header("MCP-Protocol-Version", "2026-07-28")
        header("Mcp-Method", method)
    }

    private suspend fun HttpResponse.result(): JsonObject {
        val body = bodyAsText()
        return Json.parseToJsonElement(body).jsonObject["result"]?.jsonObject
            ?: fail("expected a JSON-RPC result, got: $body")
    }

    @Test
    fun `initialize succeeds and issues no session id`() = mcpApp { client ->
        val response = client.post("/mcp") {
            mcpHeaders()
            setBody(initialize)
        }

        assertEquals(HttpStatusCode.OK, response.status)
        assertNull(
            response.headers["Mcp-Session-Id"],
            "stateless transport must not issue a session id — another replica could not honour it",
        )
    }

    @Test
    fun `a request needs no session id from a previous one`() = mcpApp { client ->
        client.post("/mcp") {
            mcpHeaders()
            setBody(initialize)
        }

        val response = client.post("/mcp") {
            mcpHeaders()
            setBody("""{"jsonrpc":"2.0","id":2,"method":"tools/list"}""")
        }

        assertEquals(HttpStatusCode.OK, response.status)
    }

    @Test
    fun `server discover offers the 2026-07-28 revision`() = mcpApp { client ->
        val response = client.post("/mcp") {
            requestScopedHeaders("server/discover")
            setBody(requestScoped("server/discover"))
        }

        assertEquals(HttpStatusCode.OK, response.status)
        val result = response.result()
        assertEquals(
            listOf("2026-07-28"),
            result["supportedVersions"]?.jsonArray?.map { it.jsonPrimitive.content },
        )
        assertTrue(
            "tools" in result["capabilities"]?.jsonObject.orEmpty(),
            "discovery must advertise the tools capability, got: $result",
        )
        assertNull(response.headers["Mcp-Session-Id"])
    }

    @Test
    fun `a 2026-07-28 request needs no handshake`() = mcpApp { client ->
        val response = client.post("/mcp") {
            requestScopedHeaders("tools/list")
            setBody(requestScoped("tools/list"))
        }

        assertEquals(HttpStatusCode.OK, response.status)
        val tools = response.result()["tools"]?.jsonArray?.map { it.jsonObject.getValue("name").jsonPrimitive.content }
        assertEquals(setOf("search_kotlinlang", "get_kotlinlang_page"), tools?.toSet())
    }

    @Test
    fun `GET never opens a server-initiated stream`() = mcpApp { client ->
        val sse = client.get("/mcp") { header(HttpHeaders.Accept, "text/event-stream") }
        assertEquals(
            HttpStatusCode.MethodNotAllowed,
            sse.status,
            "GET must not yield a stream, got ${sse.status}",
        )

        assertEquals(HttpStatusCode.MethodNotAllowed, client.get("/mcp").status)
    }

    @Test
    fun `DELETE is not allowed - there is no session to terminate`() = mcpApp { client ->
        assertEquals(HttpStatusCode.MethodNotAllowed, client.delete("/mcp").status)
    }

    @Test
    fun `CORS preflight allows the MCP-Protocol-Version header`() = mcpApp { client ->
        val response = client.request("/mcp") {
            method = HttpMethod.Options
            header(HttpHeaders.Origin, "https://browser-tool.example")
            header(HttpHeaders.AccessControlRequestMethod, "POST")
            header(HttpHeaders.AccessControlRequestHeaders, "content-type, mcp-protocol-version")
        }

        assertEquals(HttpStatusCode.OK, response.status)
        val allowedHeaders = response.headers[HttpHeaders.AccessControlAllowHeaders].orEmpty().lowercase()
        assertTrue(
            "mcp-protocol-version" in allowedHeaders,
            "preflight must allow the MCP-Protocol-Version header, got: $allowedHeaders",
        )
    }

    @Test
    fun `CORS preflight allows the Mcp-Method and Mcp-Name headers`() = mcpApp { client ->
        val response = client.request("/mcp") {
            method = HttpMethod.Options
            header(HttpHeaders.Origin, "https://browser-tool.example")
            header(HttpHeaders.AccessControlRequestMethod, "POST")
            header(HttpHeaders.AccessControlRequestHeaders, "content-type, mcp-method, mcp-name")
        }

        assertEquals(HttpStatusCode.OK, response.status)
        val allowedHeaders = response.headers[HttpHeaders.AccessControlAllowHeaders].orEmpty().lowercase()
        assertTrue("mcp-method" in allowedHeaders, "preflight must allow Mcp-Method, got: $allowedHeaders")
        assertTrue("mcp-name" in allowedHeaders, "preflight must allow Mcp-Name, got: $allowedHeaders")
    }
}
