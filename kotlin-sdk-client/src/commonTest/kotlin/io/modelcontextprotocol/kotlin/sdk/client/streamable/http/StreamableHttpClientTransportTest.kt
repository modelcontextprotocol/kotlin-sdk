package io.modelcontextprotocol.kotlin.sdk.client.streamable.http

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandler
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.HttpTimeoutCapability
import io.ktor.client.plugins.HttpTimeoutConfig
import io.ktor.client.plugins.sse.SSE
import io.ktor.client.plugins.timeout
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.HttpRequestData
import io.ktor.http.ContentType
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.writeStringUtf8
import io.ktor.utils.io.writer
import io.modelcontextprotocol.kotlin.sdk.ExperimentalMcpApi
import io.modelcontextprotocol.kotlin.sdk.client.Client
import io.modelcontextprotocol.kotlin.sdk.client.ReconnectionOptions
import io.modelcontextprotocol.kotlin.sdk.client.StreamableHttpClientTransport
import io.modelcontextprotocol.kotlin.sdk.client.StreamableHttpError
import io.modelcontextprotocol.kotlin.sdk.shared.TooLongFrameException
import io.modelcontextprotocol.kotlin.sdk.types.EmptyResult
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.InitializeResult
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCMessage
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCNotification
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCRequest
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCResponse
import io.modelcontextprotocol.kotlin.sdk.types.LATEST_MODERN_VERSION
import io.modelcontextprotocol.kotlin.sdk.types.McpException
import io.modelcontextprotocol.kotlin.sdk.types.McpJson
import io.modelcontextprotocol.kotlin.sdk.types.PROTOCOL_VERSION_META_KEY
import io.modelcontextprotocol.kotlin.sdk.types.RPCError
import io.modelcontextprotocol.kotlin.sdk.types.RequestId
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.io.IOException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import kotlin.test.Test
import kotlin.time.Duration.Companion.milliseconds

private const val URL = "http://localhost:8080/mcp"
private const val SESSION_ID_HEADER = "mcp-session-id"
private const val SESSION_ID = "test-session-id"
private const val MAX_INLINE_SSE_EVENT_SIZE = 16 * 1024 * 1024
private val EVENT_STREAM_HEADERS = headersOf(HttpHeaders.ContentType, ContentType.Text.EventStream.toString())

@OptIn(ExperimentalMcpApi::class)
class StreamableHttpClientTransportTest {

    private val request = JSONRPCRequest(id = "req-1", method = "test")

    private val requests = mutableListOf<HttpRequestData>()
    private val messages = mutableListOf<JSONRPCMessage>()
    private val errors = mutableListOf<Throwable>()

    private fun createTransport(
        maxInlineSseEventSize: Int = MAX_INLINE_SSE_EVENT_SIZE,
        reconnectionOptions: ReconnectionOptions = ReconnectionOptions(),
        requestBuilder: HttpRequestBuilder.() -> Unit = {},
        handler: MockRequestHandler = { respond("", HttpStatusCode.Accepted) },
    ): StreamableHttpClientTransport {
        val engine = MockEngine { data ->
            requests += data
            handler(data)
        }
        val httpClient = HttpClient(engine) { install(SSE) }
        return StreamableHttpClientTransport(
            httpClient,
            URL,
            reconnectionOptions,
            maxInlineSseEventSize,
            requestBuilder,
        ).apply {
            onMessage { messages += it }
            onError { errors += it }
        }
    }

    @Test
    fun `should post the message as JSON to the endpoint`() = runTest {
        val message = JSONRPCRequest(id = "test-id", method = "test", params = buildJsonObject { })
        val transport = createTransport()

        transport.start()
        transport.send(message)
        transport.close()

        val post = requests.single()
        post.method shouldBe HttpMethod.Post
        post.url.toString() shouldBe URL
        post.body.contentType shouldBe ContentType.Application.Json
        McpJson.decodeFromString<JSONRPCMessage>((post.body as TextContent).text) shouldBe message
    }

    @Test
    fun `should store the session id and send it with later requests`() = runTest {
        val transport = createTransport { respond("", HttpStatusCode.OK, headersOf(SESSION_ID_HEADER, SESSION_ID)) }

        transport.start()
        transport.send(request)
        transport.sessionId shouldBe SESSION_ID
        transport.send(JSONRPCNotification(method = "test"))
        transport.close()

        requests.map { it.headers[SESSION_ID_HEADER] } shouldBe listOf(null, SESSION_ID)
    }

    @Test
    fun `terminateSession should send DELETE with the session id and clear it`() = runTest {
        val transport = transportWithSession(deleteStatus = HttpStatusCode.OK)

        transport.terminateSession()

        val delete = requests.last()
        delete.method shouldBe HttpMethod.Delete
        delete.headers[SESSION_ID_HEADER] shouldBe SESSION_ID
        transport.sessionId.shouldBeNull()
        transport.close()
    }

    @Test
    fun `terminateSession should tolerate 405 and clear the session id`() = runTest {
        val transport = transportWithSession(deleteStatus = HttpStatusCode.MethodNotAllowed)

        transport.terminateSession()

        requests.last().method shouldBe HttpMethod.Delete
        transport.sessionId.shouldBeNull()
        transport.close()
    }

    @Test
    fun `terminateSession should throw without calling onError and retain the session on failure`() = runTest {
        val transport = transportWithSession(deleteStatus = HttpStatusCode.ServiceUnavailable)
        try {
            val exception = shouldThrow<StreamableHttpError> { transport.terminateSession() }

            exception.code shouldBe 503
            requests.last().method shouldBe HttpMethod.Delete
            requests.last().headers[SESSION_ID_HEADER] shouldBe SESSION_ID
            transport.sessionId shouldBe SESSION_ID
            errors.shouldBeEmpty()
        } finally {
            transport.close()
        }
    }

    @Test
    fun `should send the protocol version header once it is set`() = runTest {
        val headers = postHeaders(JSONRPCNotification(method = "test")) { protocolVersion = "2025-06-18" }

        headers["mcp-protocol-version"] shouldBe "2025-06-18"
    }

    @Test
    fun `connect should apply the negotiated protocol version to subsequent streamable HTTP requests`() = runTest {
        val negotiated = "2025-03-26"
        val jsonHeaders = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())
        val transport = createTransport { data ->
            if (data.method != HttpMethod.Post) {
                return@createTransport respond("", HttpStatusCode.MethodNotAllowed)
            }
            when (val message = McpJson.decodeFromString<JSONRPCMessage>((data.body as TextContent).text)) {
                is JSONRPCRequest -> when (message.method) {
                    "initialize" -> respond(
                        McpJson.encodeToString(
                            JSONRPCMessage.serializer(),
                            JSONRPCResponse(
                                id = message.id,
                                result = InitializeResult(
                                    protocolVersion = negotiated,
                                    capabilities = ServerCapabilities(),
                                    serverInfo = Implementation("test-server", "1.0.0"),
                                ),
                            ),
                        ),
                        HttpStatusCode.OK,
                        jsonHeaders,
                    )

                    "ping" -> respond(
                        McpJson.encodeToString(
                            JSONRPCMessage.serializer(),
                            JSONRPCResponse(id = message.id, result = EmptyResult()),
                        ),
                        HttpStatusCode.OK,
                        jsonHeaders,
                    )

                    else -> respond("", HttpStatusCode.Accepted)
                }

                else -> respond("", HttpStatusCode.Accepted)
            }
        }

        // Protocol request timeouts use delay(); runTest would skip the 60s budget before MockEngine replies.
        withContext(Dispatchers.Default) {
            val client = Client(Implementation("test-client", "1.0.0"))
            try {
                client.connect(transport)
                transport.protocolVersion shouldBe negotiated

                client.ping()
                val ping = requests.last { req ->
                    req.method == HttpMethod.Post &&
                        (req.body as TextContent).text.contains("\"method\":\"ping\"")
                }
                ping.headers["mcp-protocol-version"] shouldBe negotiated
            } finally {
                client.close()
            }
        }
    }

    @Test
    fun `should send MCP method and name headers on a modern request`() = runTest {
        listOf(
            modernRequest("tools/call", buildJsonObject { put("name", "read_file") }) to "read_file",
            modernRequest("resources/read", buildJsonObject { put("uri", "file:///README.md") }) to "file:///README.md",
            modernRequest("prompts/get", buildJsonObject { put("name", "code_review") }) to "code_review",
            modernRequest("resources/subscribe", buildJsonObject { put("uri", "file:///README.md") }) to null,
            modernRequest("tools/list", buildJsonObject { put("cursor", "next-page") }) to null,
        ).forEach { (request, expectedName) ->
            withClue(request.method) {
                val headers = postHeaders(request)
                headers["Mcp-Method"] shouldBe request.method
                headers["Mcp-Name"] shouldBe expectedName
            }
        }
    }

    @Test
    fun `should encode MCP name header values when required`() = runTest {
        listOf(
            "Hello, 世界" to "=?base64?SGVsbG8sIOS4lueVjA==?=",
            " padded " to "=?base64?IHBhZGRlZCA=?=",
            "line1\nline2" to "=?base64?bGluZTEKbGluZTI=?=",
            "=?base64?literal?=" to "=?base64?PT9iYXNlNjQ/bGl0ZXJhbD89?=",
        ).forEach { (name, expectedHeader) ->
            withClue(name) {
                val headers = postHeaders(modernRequest("tools/call", buildJsonObject { put("name", name) }))
                headers["Mcp-Name"] shouldBe expectedHeader
            }
        }
    }

    @Test
    fun `should omit MCP standard headers on a request without a protocol version claim`() = runTest {
        val headers = postHeaders(
            JSONRPCRequest(
                id = "test-id",
                method = "tools/call",
                params = buildJsonObject {
                    put("name", "read_file")
                    putJsonObject("_meta") { put("progressToken", 1) }
                },
            ),
        )

        headers["Mcp-Method"].shouldBeNull()
        headers["Mcp-Name"].shouldBeNull()
    }

    @Test
    fun `should omit MCP standard headers on messages other than requests`() = runTest {
        listOf(
            JSONRPCNotification(
                method = "notifications/resources/updated",
                params = buildJsonObject {
                    put("uri", "file:///README.md")
                    putJsonObject("_meta") { put(PROTOCOL_VERSION_META_KEY, LATEST_MODERN_VERSION) }
                },
            ),
            JSONRPCResponse(id = RequestId.StringId("test-id")),
        ).forEach { message ->
            withClue(message) {
                val headers = postHeaders(message)
                headers["Mcp-Method"].shouldBeNull()
                headers["Mcp-Name"].shouldBeNull()
            }
        }
    }

    @Test
    fun `should fail the send without calling onError when a JSON response is invalid`() = runTest {
        val transport = createTransport {
            respond(
                "this is not valid json",
                HttpStatusCode.OK,
                headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
            )
        }
        transport.start()
        try {
            val exception = shouldThrow<McpException> { transport.send(request) }

            exception.code shouldBe RPCError.ErrorCode.INTERNAL_ERROR
            exception.cause.shouldBeInstanceOf<IllegalArgumentException>()
            errors.shouldBeEmpty()
        } finally {
            transport.close()
        }
    }

    @Test
    fun `should fail the send without calling onError for an HTTP error status`() = runTest {
        val transport = createTransport { respond("Server failed", HttpStatusCode.InternalServerError) }
        transport.start()
        try {
            val exception = shouldThrow<McpException> { transport.send(request) }

            exception.cause.shouldBeInstanceOf<StreamableHttpError>().code shouldBe 500
            errors.shouldBeEmpty()
        } finally {
            transport.close()
        }
    }

    @Test
    fun `should fail the send with the HTTP error for a 4xx body that is not JSON-RPC`() = runTest {
        val transport = createTransport { respond("Not Found", HttpStatusCode.NotFound) }
        transport.start()
        try {
            val exception = shouldThrow<McpException> { transport.send(request) }

            exception.cause.shouldBeInstanceOf<StreamableHttpError>().code shouldBe 404
        } finally {
            transport.close()
        }
    }

    @Test
    fun `should fail the send without calling onError for an unexpected content type`() = runTest {
        val transport = createTransport {
            respond("not JSON", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/plain"))
        }
        transport.start()
        try {
            val exception = shouldThrow<McpException> { transport.send(request) }

            exception.cause.shouldBeInstanceOf<StreamableHttpError>().code shouldBe -1
            errors.shouldBeEmpty()
        } finally {
            transport.close()
        }
    }

    @Test
    fun `should fail the send without calling onError for invalid inline SSE JSON`() = runTest {
        val exception = shouldThrow<McpException> {
            sendWithInlineSse(sseEvent("event: message", "data: not JSON"))
        }

        exception.cause.shouldBeInstanceOf<IllegalArgumentException>()
        errors.shouldBeEmpty()
    }

    @Test
    fun `should skip blank inline SSE events and join multi-line data`() = runTest {
        sendWithInlineSse(
            sseEvent("retry: 5000", "id: a", "data:") +
                sseEvent("id: b", "data:  \t ") +
                sseEvent(
                    "id: c",
                    "event: message",
                    """data: {"jsonrpc":"2.0",""",
                    """data: "id":"req-1",""",
                    """data: "result":{"tools":[]}}""",
                ),
        )

        messages.single().shouldBeInstanceOf<JSONRPCResponse>().id shouldBe RequestId.StringId("req-1")
        errors.shouldBeEmpty()
    }

    @Test
    fun `should dispatch inline SSE notifications in order`() = runTest {
        sendWithInlineSse(
            sseEvent(
                "event: message",
                "id: 1",
                """data: {"jsonrpc":"2.0","method":"notifications/progress","params":{"progressToken":"t","progress":50}}""",
            ) + sseEvent("id: 2", """data: {"jsonrpc":"2.0","method":"notifications/tools/list_changed"}"""),
        )

        messages.map { it.shouldBeInstanceOf<JSONRPCNotification>().method } shouldBe
            listOf("notifications/progress", "notifications/tools/list_changed")
        errors.shouldBeEmpty()
    }

    @Test
    fun `should report inline SSE error events without failing the send`() = runTest {
        sendWithInlineSse(sseEvent("event: error", "data: Something went wrong"))

        errors.single().shouldBeInstanceOf<StreamableHttpError>().message shouldBe
            "Streamable HTTP error: Something went wrong"
        messages.shouldBeEmpty()
    }

    @Test
    fun `should reject an inline SSE event larger than the size limit`() = runTest {
        // 20 data lines of 16 chars without the blank line that would dispatch the event.
        val exception = shouldThrow<McpException> {
            sendWithInlineSse("event: message\n" + "data: ${"A".repeat(16)}\n".repeat(20), maxInlineSseEventSize = 64)
        }

        exception.cause.shouldBeInstanceOf<TooLongFrameException>()
        errors.shouldBeEmpty()
        messages.shouldBeEmpty()
    }

    @Test
    fun `should accept an inline SSE event exactly at the size limit`() = runTest {
        val part1 = """{"jsonrpc":"2.0","""
        val part2 = """"method":"notifications/tools/list_changed"}"""

        sendWithInlineSse(
            sseEvent("event: message", "data: $part1", "data: $part2"),
            maxInlineSseEventSize = (part1 + part2).length,
        )

        messages.single().shouldBeInstanceOf<JSONRPCNotification>().method shouldBe "notifications/tools/list_changed"
        errors.shouldBeEmpty()
    }

    @Test
    fun `should fail the send on a reply larger than the size limit without waiting for its end`() = runTest {
        listOf(
            HttpStatusCode.OK to ContentType.Application.Json,
            HttpStatusCode.OK to ContentType.Text.Plain,
            HttpStatusCode.InternalServerError to ContentType.Text.Plain,
        ).forEach { (status, contentType) ->
            withClue("$status, $contentType") {
                val transport = createTransport(maxInlineSseEventSize = 64) {
                    respond(
                        unfinishedBody("A".repeat(65)),
                        status,
                        headersOf(HttpHeaders.ContentType, contentType.toString()),
                    )
                }
                transport.start()

                val exception = shouldThrow<McpException> { transport.send(request) }

                exception.cause.shouldBeInstanceOf<TooLongFrameException>()
                transport.close()
            }
        }
    }

    @Test
    fun `should deliver inline SSE events while the reply is still open`() = runTest {
        val received = CompletableDeferred<JSONRPCMessage>()
        val transport = createTransport {
            respond(
                unfinishedBody(sseEvent("""data: {"jsonrpc":"2.0","method":"notifications/tools/list_changed"}""")),
                HttpStatusCode.OK,
                EVENT_STREAM_HEADERS,
            )
        }
        transport.onMessage { received.complete(it) }
        transport.start()

        val send = launch { transport.send(request) }

        received.await() shouldBe JSONRPCNotification(method = "notifications/tools/list_changed")
        send.cancel()
        transport.close()
    }

    @Test
    fun `should not wait for the end of a body it does not need`() = runTest {
        val rejection = CompletableDeferred<Throwable>()
        val transport = createTransport { data ->
            val status = when (data.method) {
                HttpMethod.Get -> HttpStatusCode.NotFound
                HttpMethod.Delete -> HttpStatusCode.OK
                else -> HttpStatusCode.Accepted
            }
            respond(unfinishedBody("A"), status, headersOf(SESSION_ID_HEADER, SESSION_ID))
        }
        transport.onError { rejection.complete(it) }
        transport.start()

        transport.send(JSONRPCNotification(method = "notifications/initialized"))
        rejection.await().shouldBeInstanceOf<StreamableHttpError>().code shouldBe 404
        transport.terminateSession()

        transport.sessionId.shouldBeNull()
        transport.close()
    }

    @Test
    fun `should stop the GET stream on an event larger than the size limit`() = runTest {
        val reported = CompletableDeferred<Throwable>()
        val transport = createTransport(
            maxInlineSseEventSize = 64,
            reconnectionOptions = ReconnectionOptions(initialReconnectionDelay = 1.milliseconds),
        ) { data ->
            if (data.method == HttpMethod.Get) {
                respond(unfinishedBody("data: ${"A".repeat(64)}"), HttpStatusCode.OK, EVENT_STREAM_HEADERS)
            } else {
                respond("", HttpStatusCode.Accepted)
            }
        }
        transport.onError { reported.complete(it) }
        transport.start()

        transport.send(JSONRPCNotification(method = "notifications/initialized"))

        reported.await().shouldBeInstanceOf<TooLongFrameException>()
        withContext(Dispatchers.Default) { delay(200.milliseconds) }
        requests.count { it.method == HttpMethod.Get } shouldBe 1
        transport.close()
    }

    @Test
    fun `should reopen a dropped GET stream without reporting an error`() = runTest {
        val reopened = CompletableDeferred<Unit>()
        val transport = createTransport(
            reconnectionOptions = ReconnectionOptions(initialReconnectionDelay = 1.milliseconds),
        ) { data ->
            if (data.method == HttpMethod.Get) {
                if (requests.count { it.method == HttpMethod.Get } == 2) reopened.complete(Unit)
                val dropped = CoroutineScope(Dispatchers.Default).writer {
                    delay(10.milliseconds)
                    throw IOException("Connection reset")
                }
                respond(dropped.channel, HttpStatusCode.OK, EVENT_STREAM_HEADERS)
            } else {
                respond("", HttpStatusCode.Accepted)
            }
        }
        transport.start()

        transport.send(JSONRPCNotification(method = "notifications/initialized"))

        reopened.await()
        errors.shouldBeEmpty()
        transport.close()
    }

    @Test
    fun `should open the GET stream without a request timeout and bypassing the HTTP cache`() = runTest {
        val opened = CompletableDeferred<HttpRequestData>()
        val transport = createTransport(
            requestBuilder = {
                timeout {
                    requestTimeoutMillis = 1_000
                    socketTimeoutMillis = 2_000
                }
            },
        ) { data ->
            if (data.method == HttpMethod.Get) opened.complete(data)
            respond("", HttpStatusCode.Accepted)
        }
        transport.start()

        transport.send(JSONRPCNotification(method = "notifications/initialized"))

        val get = opened.await()
        get.getCapabilityOrNull(HttpTimeoutCapability) shouldBe HttpTimeoutConfig(
            requestTimeoutMillis = HttpTimeoutConfig.INFINITE_TIMEOUT_MS,
            socketTimeoutMillis = 2_000,
        )
        get.headers[HttpHeaders.CacheControl] shouldBe "no-store"
        transport.close()
    }

    @Test
    fun `should reject a non-positive inline SSE event size limit`() {
        shouldThrow<IllegalArgumentException> { createTransport(maxInlineSseEventSize = 0) }
    }

    private suspend fun transportWithSession(deleteStatus: HttpStatusCode): StreamableHttpClientTransport {
        val transport = createTransport { data ->
            if (data.method == HttpMethod.Delete) {
                respond("", deleteStatus)
            } else {
                respond("", HttpStatusCode.Accepted, headersOf(SESSION_ID_HEADER, SESSION_ID))
            }
        }
        transport.start()
        transport.send(JSONRPCNotification(method = "test"))
        transport.sessionId shouldBe SESSION_ID
        return transport
    }

    /** A request carrying the protocol version claim that marks it as modern-era. */
    private fun modernRequest(method: String, params: JsonObject): JSONRPCRequest = JSONRPCRequest(
        id = "test-id",
        method = method,
        params = JsonObject(
            params + ("_meta" to buildJsonObject { put(PROTOCOL_VERSION_META_KEY, LATEST_MODERN_VERSION) }),
        ),
    )

    private suspend fun postHeaders(
        message: JSONRPCMessage,
        configure: StreamableHttpClientTransport.() -> Unit = {},
    ): Headers {
        val transport = createTransport().apply(configure)
        transport.start()
        transport.send(message)
        transport.close()
        return requests.last().headers
    }

    /** Sends [request] and answers the POST with [sse] as an inline event stream. */
    private suspend fun sendWithInlineSse(sse: String, maxInlineSseEventSize: Int = MAX_INLINE_SSE_EVENT_SIZE) {
        val transport = createTransport(maxInlineSseEventSize) { data ->
            if (data.method == HttpMethod.Post) {
                respond(ByteReadChannel(sse), HttpStatusCode.OK, EVENT_STREAM_HEADERS)
            } else {
                respond("", HttpStatusCode.MethodNotAllowed)
            }
        }
        transport.start()
        try {
            transport.send(request)
        } finally {
            transport.close()
        }
    }

    private fun sseEvent(vararg lines: String): String = lines.joinToString(separator = "\n", postfix = "\n\n")

    private suspend fun unfinishedBody(text: String): ByteReadChannel =
        ByteChannel(autoFlush = true).apply { writeStringUtf8(text) }
}
