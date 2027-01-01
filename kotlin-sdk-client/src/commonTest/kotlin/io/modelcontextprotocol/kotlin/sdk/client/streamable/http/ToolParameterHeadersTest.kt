package io.modelcontextprotocol.kotlin.sdk.client.streamable.http

import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.maps.shouldBeEmpty
import io.kotest.matchers.maps.shouldContainExactly
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.sse.SSE
import io.ktor.client.request.HttpRequestData
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import io.modelcontextprotocol.kotlin.sdk.ExperimentalMcpApi
import io.modelcontextprotocol.kotlin.sdk.client.CacheEntry
import io.modelcontextprotocol.kotlin.sdk.client.CacheKey
import io.modelcontextprotocol.kotlin.sdk.client.Client
import io.modelcontextprotocol.kotlin.sdk.client.ClientOptions
import io.modelcontextprotocol.kotlin.sdk.client.InMemoryResponseCacheStore
import io.modelcontextprotocol.kotlin.sdk.client.ResponseCacheStore
import io.modelcontextprotocol.kotlin.sdk.client.StreamableHttpClientTransport
import io.modelcontextprotocol.kotlin.sdk.client.VersionNegotiationMode
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCMessage
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCRequest
import io.modelcontextprotocol.kotlin.sdk.types.LATEST_HANDSHAKE_VERSION
import io.modelcontextprotocol.kotlin.sdk.types.LATEST_MODERN_VERSION
import io.modelcontextprotocol.kotlin.sdk.types.ListToolsRequest
import io.modelcontextprotocol.kotlin.sdk.types.McpJson
import io.modelcontextprotocol.kotlin.sdk.types.PaginatedRequestParams
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.encodeToJsonElement
import kotlin.test.Test

@OptIn(ExperimentalMcpApi::class)
class ToolParameterHeadersTest {

    /** `inputSchema` of each tool the server lists, by tool name. */
    private var schemas = mapOf<String, String>()

    private val calls = mutableListOf<HttpRequestData>()

    @Test
    fun `should send annotated arguments as headers`() = runClientTest {
        val client = connect(
            "query" to """{"properties":{
                "region":{"type":"string","x-mcp-header":"Region"},
                "limit":{"type":"integer","x-mcp-header":"Limit"},
                "dryRun":{"type":"boolean","x-mcp-header":"DryRun"},
                "target":{"type":"object","properties":{"zone":{"type":"string","x-mcp-header":"Zone"}}},
                "sql":{"type":"string"}
            }}""",
        )
        client.listTools()

        client.paramHeaders(
            "query",
            mapOf(
                "region" to "Hello, 世界",
                "limit" to 42,
                "dryRun" to false,
                "target" to mapOf("zone" to "a"),
                "sql" to "SELECT 1",
            ),
        ) shouldContainExactly mapOf(
            "Mcp-Param-Region" to "=?base64?SGVsbG8sIOS4lueVjA==?=",
            "Mcp-Param-Limit" to "42",
            "Mcp-Param-DryRun" to "false",
            "Mcp-Param-Zone" to "a",
        )
    }

    @Test
    fun `should omit headers for null and missing arguments`() = runClientTest {
        val client = connect(
            "query" to """{"properties":{
                "region":{"type":"string","x-mcp-header":"Region"},
                "target":{"type":"object","properties":{"zone":{"type":"string","x-mcp-header":"Zone"}}}
            }}""",
        )
        client.listTools()

        client.paramHeaders("query", mapOf("region" to null)).shouldBeEmpty()
        client.paramHeaders("query", mapOf("target" to "not an object")).shouldBeEmpty()
    }

    @Test
    fun `should send whole numbers as decimal integers`() = runClientTest {
        val client = connect("query" to """{"properties":{"limit":{"type":"integer","x-mcp-header":"Limit"}}}""")
        client.listTools()

        listOf(
            42.0 to "42",
            1.0E10 to "10000000000",
            9_007_199_254_740_991L to "9007199254740991",
            1.5 to "1.5",
            "42.0" to "42.0",
        ).forEach { (argument, expected) ->
            withClue(argument) {
                client.paramHeaders("query", mapOf("limit" to argument)) shouldContainExactly
                    mapOf("Mcp-Param-Limit" to expected)
            }
        }
        client.paramHeaders("query", mapOf("limit" to 9_007_199_254_740_992L)).shouldBeEmpty()
    }

    @Test
    fun `should leave out tools with an invalid annotation`() = runClientTest {
        val client = connect(
            "valid" to """{"properties":{"x-mcp-header":{"type":"string","default":{"x-mcp-header":""}}}}""",
            "empty" to """{"properties":{"a":{"type":"string","x-mcp-header":""}}}""",
            "not a string" to """{"properties":{"a":{"type":"string","x-mcp-header":1}}}""",
            "not a token" to """{"properties":{"a":{"type":"string","x-mcp-header":"Région"}}}""",
            "line break" to """{"properties":{"a":{"type":"string","x-mcp-header":"A\r\nB"}}}""",
            "number" to """{"properties":{"a":{"type":"number","x-mcp-header":"A"}}}""",
            "type array" to """{"properties":{"a":{"type":["string","null"],"x-mcp-header":"A"}}}""",
            "no type" to """{"properties":{"a":{"x-mcp-header":"A"}}}""",
            "duplicate" to """{"properties":{
                "a":{"type":"string","x-mcp-header":"Id"},
                "b":{"type":"object","properties":{"c":{"type":"string","x-mcp-header":"id"}}}
            }}""",
            "in items" to """{"properties":{"a":{"type":"array","items":{"type":"string","x-mcp-header":"A"}}}}""",
            "in anyOf" to """{"properties":{"a":{"anyOf":[{"type":"string","x-mcp-header":"A"}]}}}""",
            "in contentSchema" to
                """{"properties":{"a":{"type":"string","contentSchema":{"type":"string","x-mcp-header":"A"}}}}""",
            "in defs" to $$"""{"$defs":{"d":{"type":"string","x-mcp-header":"A"}}}""",
        )

        client.listTools().tools.map { it.name } shouldContainExactly listOf("valid")
    }

    @Test
    fun `should follow the latest listing`() = runClientTest {
        val client = connect("query" to """{"properties":{"region":{"type":"string","x-mcp-header":"Old"}}}""")
        client.listTools()

        schemas = mapOf("query" to """{"properties":{"region":{"type":"string","x-mcp-header":"New"}}}""")
        client.listTools()
        client.paramHeaders("query", mapOf("region" to "r")) shouldContainExactly mapOf("Mcp-Param-New" to "r")

        schemas = mapOf("query" to """{"properties":{"region":{"type":"string"}}}""")
        client.listTools()
        client.paramHeaders("query", mapOf("region" to "r")).shouldBeEmpty()
    }

    @Test
    fun `should keep the headers of earlier pages`() = runClientTest {
        val client = connect("query" to """{"properties":{"region":{"type":"string","x-mcp-header":"Region"}}}""")
        client.listTools()

        schemas = mapOf("other" to """{"properties":{}}""")
        client.listTools(ListToolsRequest(PaginatedRequestParams(cursor = "2")))

        client.paramHeaders("query", mapOf("region" to "r")) shouldContainExactly mapOf("Mcp-Param-Region" to "r")
    }

    @Test
    fun `should not apply a listing to a later connection`() = runClientTest {
        lateinit var client: Client
        val reconnecting = object : ResponseCacheStore by InMemoryResponseCacheStore() {
            override suspend fun put(key: CacheKey, entry: CacheEntry) {
                client.close()
                client.connect(transport())
            }
        }
        client = connect(
            "query" to """{"properties":{"region":{"type":"string","x-mcp-header":"Region"}}}""",
            cache = reconnecting,
        )

        client.listTools()

        client.paramHeaders("query", mapOf("region" to "r")).shouldBeEmpty()
    }

    @Test
    fun `should send headers for a listing another client cached`() = runClientTest {
        val store = InMemoryResponseCacheStore()
        val tool = "query" to """{"properties":{"region":{"type":"string","x-mcp-header":"Region"}}}"""
        connect(tool, cache = store).listTools()
        val client = connect(tool, cache = store)
        schemas = emptyMap()

        client.listTools()

        client.paramHeaders("query", mapOf("region" to "r")) shouldContainExactly mapOf("Mcp-Param-Region" to "r")
    }

    @Test
    fun `should ignore annotations on a connection settled by the handshake`() = runClientTest {
        val client = connect(
            "query" to """{"properties":{"region":{"type":"string","x-mcp-header":"Region"}}}""",
            "invalid" to """{"properties":{"region":{"type":"string","x-mcp-header":""}}}""",
            mode = VersionNegotiationMode.Legacy,
        )

        client.listTools().tools.map { it.name } shouldContainExactly listOf("query", "invalid")
        client.paramHeaders("query", mapOf("region" to "r")).shouldBeEmpty()
    }

    /** Runs [block] on real time, so that request timeouts do not fire while the engine answers. */
    private fun runClientTest(block: suspend () -> Unit) = runTest { withContext(Dispatchers.Default) { block() } }

    private suspend fun connect(
        vararg tools: Pair<String, String>,
        mode: VersionNegotiationMode = VersionNegotiationMode.Auto,
        cache: ResponseCacheStore? = null,
    ): Client {
        schemas = tools.toMap()
        val options = ClientOptions(versionNegotiation = mode, responseCache = cache, cachePartition = "test")
        return Client(Implementation("client", "1.0"), options).apply { connect(transport()) }
    }

    private fun transport(): StreamableHttpClientTransport {
        val engine = MockEngine { data ->
            val message = (data.body as? TextContent)?.let { McpJson.decodeFromString<JSONRPCMessage>(it.text) }
            val request = message as? JSONRPCRequest
            if (request?.method == "tools/call") calls += data
            when (val result = request?.let { resultOf(it.method) }) {
                null -> respond("", if (message == null) HttpStatusCode.MethodNotAllowed else HttpStatusCode.Accepted)

                else -> respond(
                    """{"jsonrpc":"2.0","id":${McpJson.encodeToJsonElement(request.id)},"result":$result}""",
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )
            }
        }
        return StreamableHttpClientTransport(HttpClient(engine) { install(SSE) }, "http://localhost/mcp")
    }

    private fun resultOf(method: String): String? = when (method) {
        "server/discover" ->
            """{"supportedVersions":["$LATEST_MODERN_VERSION"],"capabilities":{"tools":{}},
                "resultType":"complete","ttlMs":0,"cacheScope":"private"}"""

        "initialize" ->
            """{"protocolVersion":"$LATEST_HANDSHAKE_VERSION","capabilities":{"tools":{}},
                "serverInfo":{"name":"server","version":"1.0"}}"""

        "tools/list" -> schemas.entries.joinToString(
            prefix = """{"resultType":"complete","ttlMs":60000,"cacheScope":"private","tools":[""",
            postfix = "]}",
        ) { (name, schema) -> """{"name":"$name","inputSchema":{"type":"object",${schema.trimStart().drop(1)}}""" }

        "tools/call" -> """{"resultType":"complete","content":[]}"""

        else -> null
    }

    /** Calls [tool] and returns the `Mcp-Param-*` headers the request carried. */
    private suspend fun Client.paramHeaders(tool: String, arguments: Map<String, Any?>): Map<String, String?> {
        callTool(tool, arguments)
        val headers = calls.last().headers
        return headers.names().filter { it.startsWith("Mcp-Param-") }.associateWith { headers[it] }
    }
}
