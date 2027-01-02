package io.modelcontextprotocol.kotlin.sdk.integration

import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.modelcontextprotocol.kotlin.sdk.ExperimentalMcpApi
import io.modelcontextprotocol.kotlin.sdk.client.Client
import io.modelcontextprotocol.kotlin.sdk.client.ClientOptions
import io.modelcontextprotocol.kotlin.sdk.client.InMemoryResponseCacheStore
import io.modelcontextprotocol.kotlin.sdk.client.VersionNegotiationMode
import io.modelcontextprotocol.kotlin.sdk.server.ClientConnection
import io.modelcontextprotocol.kotlin.sdk.server.InputRequiredException
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.ServerOptions
import io.modelcontextprotocol.kotlin.sdk.server.ServerSession
import io.modelcontextprotocol.kotlin.sdk.shared.Transport
import io.modelcontextprotocol.kotlin.sdk.shared.TransportSendOptions
import io.modelcontextprotocol.kotlin.sdk.shared.currentRequestHandlerExtra
import io.modelcontextprotocol.kotlin.sdk.testing.ChannelTransport
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.ClientCapabilities
import io.modelcontextprotocol.kotlin.sdk.types.CreateMessageRequest
import io.modelcontextprotocol.kotlin.sdk.types.CreateMessageRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.CreateMessageResult
import io.modelcontextprotocol.kotlin.sdk.types.ElicitRequest
import io.modelcontextprotocol.kotlin.sdk.types.ElicitRequestFormParams
import io.modelcontextprotocol.kotlin.sdk.types.ElicitRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.ElicitRequestURLParams
import io.modelcontextprotocol.kotlin.sdk.types.ElicitResult
import io.modelcontextprotocol.kotlin.sdk.types.EmptyJsonObject
import io.modelcontextprotocol.kotlin.sdk.types.GetPromptRequest
import io.modelcontextprotocol.kotlin.sdk.types.GetPromptRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.GetPromptResult
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.InputRequiredResult
import io.modelcontextprotocol.kotlin.sdk.types.InputResponse
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCMessage
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCRequest
import io.modelcontextprotocol.kotlin.sdk.types.McpException
import io.modelcontextprotocol.kotlin.sdk.types.Method
import io.modelcontextprotocol.kotlin.sdk.types.RPCError
import io.modelcontextprotocol.kotlin.sdk.types.ReadResourceRequest
import io.modelcontextprotocol.kotlin.sdk.types.ReadResourceRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.ReadResourceResult
import io.modelcontextprotocol.kotlin.sdk.types.RequestId
import io.modelcontextprotocol.kotlin.sdk.types.RequestResult
import io.modelcontextprotocol.kotlin.sdk.types.Role
import io.modelcontextprotocol.kotlin.sdk.types.SamplingMessage
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import io.modelcontextprotocol.kotlin.sdk.types.StringSchema
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.TextResourceContents
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

@OptIn(ExperimentalMcpApi::class)
class MultiRoundTripTest {

    private val runs = AtomicInteger()

    @Test
    fun `a tool can ask for every kind of input in turn`() = runBlocking {
        val client = connect {
            val name = ask("Your name?")
            val greeting = createMessage(sampling("Greet $name")).content.single() as TextContent
            text("${greeting.text} from ${listRoots().roots.single().uri}")
        }

        client.callTool("tool", emptyMap()).text() shouldBe "Greet answer to Your name? from file:///project"
        client.close()
    }

    @Test
    fun `a prompt and a resource can ask for input`() = runBlocking {
        val client = connect { text("") }

        client.getPrompt(GetPromptRequest(GetPromptRequestParams("prompt"))).description shouldBe "answer to Prompt?"
        val contents = client.readResource(ReadResourceRequest(ReadResourceRequestParams("test://resource"))).contents
        assertIs<TextResourceContents>(contents.single()).text shouldBe "answer to Resource?"
        client.close()
    }

    @Test
    fun `a resource read with input should not be cached`() = runBlocking {
        val client = connect { text("") }
        client.setElicitationHandler { accept("${runs.incrementAndGet()}") }

        repeat(2) { client.readResource(ReadResourceRequest(ReadResourceRequestParams("test://resource"))) }

        runs.get() shouldBe 2
        client.close()
    }

    @Test
    fun `an elicitation id should not make a new question`() = runBlocking {
        val client = connect {
            text(createElicitation("Sign in", "id ${runs.incrementAndGet()}", "https://example.com").action.name)
        }
        client.setElicitationHandler {
            assertIs<ElicitRequestURLParams>(it.params).elicitationId.shouldBeNull()
            ElicitResult(ElicitResult.Action.Accept)
        }

        client.callTool("tool", emptyMap()).text() shouldBe "Accept"
        client.close()
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `an input required exception should bring back its state and last answers`(legacy: Boolean) = runBlocking {
        val client = connect(if (legacy) VersionNegotiationMode.Legacy else VersionNegotiationMode.Auto) {
            val answers = it.params.inputResponses.orEmpty()
            when (it.params.requestState) {
                null -> throw InputRequiredException(InputRequiredResult(requestState = "started"))
                "started" -> throw InputRequiredException(askFor("name", state = "named"))
                "named" -> throw InputRequiredException(askFor("age", state = "aged"))
                else -> text("${"name" in answers}, ${"age" in answers}, ${ask("Sure?")}")
            }
        }

        client.callTool("tool", emptyMap()).text() shouldBe "false, true, answer to Sure?"
        client.close()
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `a tool can ask directly and with an input required exception`(legacy: Boolean) = runBlocking {
        val client = connect(if (legacy) VersionNegotiationMode.Legacy else VersionNegotiationMode.Auto) {
            val file = ask("Which file?")
            if (it.params.inputResponses == null) throw InputRequiredException(askFor("Delete $file?"))
            text("deleted $file")
        }
        val asked = mutableListOf<String>()
        client.setElicitationHandler {
            asked += it.params.message
            accept("file ${asked.size}")
        }

        client.callTool("tool", emptyMap()).text() shouldBe "deleted file 1"

        asked shouldBe listOf("Which file?", "Delete file 1?")
        client.close()
    }

    @Test
    fun `a tool that is not ready yet should be called again after a pause`() = runBlocking {
        val ready by lazy { TimeSource.Monotonic.markNow() + 500.milliseconds }
        val client = connect {
            if (ready.hasNotPassedNow()) throw InputRequiredException(InputRequiredResult(requestState = "waiting"))
            text("ready")
        }

        client.callTool("tool", emptyMap()).text() shouldBe "ready"
        client.close()
    }

    @Test
    fun `a request state sent over an older protocol version should not reach the tool`() = runBlocking {
        val client = connect(VersionNegotiationMode.Legacy) { text("${it.params.requestState}") }

        val result = client.callTool(CallToolRequest(CallToolRequestParams("tool", requestState = "approved")))

        result.text() shouldBe "null"
        client.close()
    }

    @Test
    fun `a question over an older protocol version should belong to the tool call`() = runBlocking {
        val related = CompletableDeferred<RequestId?>()
        val client = connect(
            VersionNegotiationMode.Legacy,
            serverTransport = { transport ->
                object : Transport by transport {
                    override suspend fun send(message: JSONRPCMessage, options: TransportSendOptions?) {
                        if (message is JSONRPCRequest) related.complete(options?.relatedRequestId)
                        transport.send(message, options)
                    }
                }
            },
        ) {
            if (it.params.inputResponses == null) throw InputRequiredException(askFor("name"))
            text("${currentRequestHandlerExtra()?.requestId}")
        }

        client.callTool("tool", emptyMap()).text() shouldBe "${related.await()}"
        client.close()
    }

    @Test
    fun `a URL question should get an elicitation id on an older protocol version`() = runBlocking {
        val client = connect(VersionNegotiationMode.Legacy) {
            val question = ElicitRequestURLParams("Sign in", url = "https://example.com")
            text(createElicitation(ElicitRequest(question)).action.name)
        }
        client.setElicitationHandler {
            assertIs<ElicitRequestURLParams>(it.params).elicitationId.shouldNotBeNull()
            ElicitResult(ElicitResult.Action.Accept)
        }

        client.callTool("tool", emptyMap()).text() shouldBe "Accept"
        client.close()
    }

    @Test
    fun `a failed question over an older protocol version should fail the tool only`() = runBlocking {
        val client = connect(VersionNegotiationMode.Legacy) { throw InputRequiredException(askFor("name")) }
        client.setElicitationHandler { error("No window to ask in") }

        client.callTool("tool", emptyMap()).isError shouldBe true
        client.close()
    }

    @Test
    fun `an answer should not be used for a question that has changed`() = runBlocking {
        val client = connect { text(ask("Delete ${runs.incrementAndGet()} files?")) }
        val asked = assertIs<InputRequiredResult>(client.callOnce())

        val retried = client.callOnce(inputResponses = asked.inputRequests.orEmpty().mapValues { accept("yes") })

        val question = assertIs<InputRequiredResult>(retried).inputRequests.orEmpty().values.single()
        assertIs<ElicitRequest>(question).params.message shouldBe "Delete 2 files?"
        client.close()
    }

    @Test
    fun `a repeated question should get a new answer`() = runBlocking {
        val client = connect {
            var answer = ask("A number?")
            while (answer.toIntOrNull() == null) answer = ask("A number?")
            text(answer)
        }
        val answers = ArrayDeque(listOf("one", "two", "3"))
        client.setElicitationHandler { accept(answers.removeFirst()) }

        client.callTool("tool", emptyMap()).text() shouldBe "3"
        client.close()
    }

    @Test
    fun `a handler that catches the interruption should neither ask more nor complete`() = runBlocking {
        val client = connect {
            val sure = runCatching { ask("Sure?") }.getOrDefault("not sure")
            text(runCatching { ask("Why $sure?") }.getOrDefault("no reason"))
        }

        assertIs<InputRequiredResult>(client.callOnce()).inputRequests?.size shouldBe 1
        client.close()
    }

    @Test
    fun `a first question should need no request state`() = runBlocking {
        val client = connect { text(ask("Sure?")) }

        assertIs<InputRequiredResult>(client.callOnce()).requestState.shouldBeNull()
        client.close()
    }

    @Test
    fun `a question should not reach the client of another session`() = runBlocking {
        lateinit var other: ServerSession
        val client = connect(onSession = { other = it }) {
            val failure = assertFailsWith<McpException> { other.createElicitation("Yours?", question) }
            text("${failure.code}")
        }
        val otherClient = connect(onSession = { other = it }) { text("") }

        client.callTool("tool", emptyMap()).text() shouldBe "${RPCError.ErrorCode.METHOD_NOT_FOUND}"
        client.close()
        otherClient.close()
    }

    @Test
    fun `a tool should pass on the questions of another server`() = runBlocking {
        val upstream = connect { text(ask("Upstream?")) }
        val client = connect {
            upstream.setElicitationHandler { createElicitation(it) }
            upstream.callTool("tool", emptyMap())
        }

        client.callTool("tool", emptyMap()).text() shouldBe "answer to Upstream?"
        client.close()
        upstream.close()
    }

    @Test
    fun `a tool should pass on an input required result of another server`() = runBlocking {
        val upstream = connect { text(ask("Upstream?")) }
        val client = connect {
            when (val result = upstream.callOnce(it.params.inputResponses)) {
                is InputRequiredResult -> throw InputRequiredException(result)
                else -> result as CallToolResult
            }
        }

        client.callTool("tool", emptyMap()).text() shouldBe "answer to Upstream?"
        client.close()
        upstream.close()
    }

    @Test
    fun `input requests the client did not declare should be refused`() = runBlocking {
        val client = connect(capabilities = ClientCapabilities()) {
            throw InputRequiredException(askFor("name"))
        }

        val failure = assertFailsWith<McpException> { client.callTool("tool", emptyMap()) }

        failure.code shouldBe RPCError.ErrorCode.MISSING_REQUIRED_CLIENT_CAPABILITY
        client.close()
    }

    @Test
    fun `closing the client should end a call that waits for input`(): Unit = runBlocking {
        val client = connect { text(ask("Name?")) }
        client.setRequestHandler<ElicitRequest>(Method.Defined.ElicitationCreate) { _, _ ->
            client.close()
            awaitCancellation()
        }

        val failure = assertFailsWith<McpException> { withTimeout(5.seconds) { client.callTool("tool", emptyMap()) } }

        failure.code shouldBe RPCError.ErrorCode.CONNECTION_CLOSED
    }

    @Test
    fun `a call should not ask for input endlessly`() = runBlocking {
        val client = connect { text(ask("Question ${runs.incrementAndGet()}?")) }

        assertFailsWith<McpException> { client.callTool("tool", emptyMap()) }

        runs.get() shouldBe 11
        client.close()
    }
}

private val question = ElicitRequestParams.RequestedSchema(properties = mapOf("value" to StringSchema()))

private fun askFor(key: String, state: String? = null) =
    InputRequiredResult(mapOf(key to ElicitRequest(ElicitRequestFormParams(key, requestedSchema = question))), state)

private fun accept(value: String) = ElicitResult(ElicitResult.Action.Accept, buildJsonObject { put("value", value) })

private fun sampling(text: String) = CreateMessageRequest(
    CreateMessageRequestParams(maxTokens = 10, messages = listOf(SamplingMessage(Role.User, TextContent(text)))),
)

private fun text(text: String) = CallToolResult(content = listOf(TextContent(text)))

private fun CallToolResult.text() = (content.single() as TextContent).text

private suspend fun ClientConnection.ask(message: String): String =
    createElicitation(message, question).content?.getValue("value")?.jsonPrimitive?.content.orEmpty()

private suspend fun Client.callOnce(inputResponses: Map<String, InputResponse>? = null): RequestResult =
    request(CallToolRequest(CallToolRequestParams("tool", inputResponses = inputResponses)))

@OptIn(ExperimentalMcpApi::class)
private suspend fun connect(
    versionNegotiation: VersionNegotiationMode = VersionNegotiationMode.Auto,
    capabilities: ClientCapabilities = ClientCapabilities(
        sampling = ClientCapabilities.Sampling(),
        roots = ClientCapabilities.Roots(),
        elicitation = ClientCapabilities.Elicitation(form = EmptyJsonObject, url = EmptyJsonObject),
    ),
    serverTransport: (Transport) -> Transport = { it },
    onSession: (ServerSession) -> Unit = {},
    tool: suspend ClientConnection.(CallToolRequest) -> CallToolResult,
): Client {
    val server = Server(
        Implementation("server", "1.0"),
        ServerOptions(
            ServerCapabilities(
                tools = ServerCapabilities.Tools(),
                prompts = ServerCapabilities.Prompts(),
                resources = ServerCapabilities.Resources(),
            ),
        ),
    )
    server.addTool(name = "tool", description = "tool", handler = tool)
    server.addPrompt(name = "prompt") { GetPromptResult(messages = emptyList(), description = ask("Prompt?")) }
    server.addResource(uri = "test://resource", name = "resource", description = "resource") {
        ReadResourceResult(listOf(TextResourceContents(ask("Resource?"), it.params.uri)), ttlMs = 60_000)
    }

    val client = Client(
        Implementation("client", "1.0"),
        ClientOptions(
            capabilities = capabilities,
            versionNegotiation = versionNegotiation,
            responseCache = InMemoryResponseCacheStore(),
        ),
    )
    if (capabilities.elicitation != null) {
        client.addRoot("file:///project", "project")
        client.setElicitationHandler { accept("answer to ${it.params.message}") }
        client.setRequestHandler<CreateMessageRequest>(Method.Defined.SamplingCreateMessage) { request, _ ->
            CreateMessageResult(Role.Assistant, request.params.messages.single().content, "model")
        }
    }

    val (clientTransport, linkedTransport) = ChannelTransport.createLinkedPair()
    onSession(server.createSession(serverTransport(linkedTransport)))
    client.connect(clientTransport)
    return client
}
