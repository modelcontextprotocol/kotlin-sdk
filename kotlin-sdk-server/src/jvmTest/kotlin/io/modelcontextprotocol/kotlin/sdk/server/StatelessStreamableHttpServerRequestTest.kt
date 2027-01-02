package io.modelcontextprotocol.kotlin.sdk.server

import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.ClientCapabilities
import io.modelcontextprotocol.kotlin.sdk.types.ElicitRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.EmptyJsonObject
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.InitializeRequest
import io.modelcontextprotocol.kotlin.sdk.types.InitializeRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCMessage
import io.modelcontextprotocol.kotlin.sdk.types.LATEST_HANDSHAKE_VERSION
import io.modelcontextprotocol.kotlin.sdk.types.MCP_PROTOCOL_VERSION_HEADER
import io.modelcontextprotocol.kotlin.sdk.types.McpException
import io.modelcontextprotocol.kotlin.sdk.types.McpJson
import io.modelcontextprotocol.kotlin.sdk.types.RPCError
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import io.modelcontextprotocol.kotlin.sdk.types.toJSON
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.time.Duration.Companion.seconds

/**
 * Over the stateless endpoint a legacy (2025-11-25 or earlier) request runs in a fresh session that
 * never saw the client's `initialize`, so a handler cannot send requests back to the client.
 */
class StatelessStreamableHttpServerRequestTest {

    @Test
    fun `legacy stateless request cannot elicit even after initialize declared elicitation`() = testApplication {
        val refusal = CompletableDeferred<Throwable>()
        application {
            mcpStatelessStreamableHttp {
                Server(
                    Implementation("test-server", "1.0"),
                    ServerOptions(capabilities = ServerCapabilities(tools = ServerCapabilities.Tools(null))),
                ).apply {
                    addTool(
                        name = "confirm",
                        description = "asks before acting",
                        inputSchema = ToolSchema(properties = EmptyJsonObject, required = null),
                    ) {
                        try {
                            createElicitation("Proceed?", ElicitRequestParams.RequestedSchema(properties = emptyMap()))
                            refusal.complete(AssertionError("elicitation was sent"))
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            refusal.complete(e)
                        }
                        CallToolResult(content = listOf(TextContent("not done")))
                    }
                }
            }
        }

        val initialize = InitializeRequest(
            InitializeRequestParams(
                protocolVersion = LATEST_HANDSHAKE_VERSION,
                capabilities = ClientCapabilities(elicitation = ClientCapabilities.Elicitation(form = EmptyJsonObject)),
                clientInfo = Implementation(name = "test-client", version = "1.0.0"),
            ),
        ).toJSON()
        client.post("/mcp") {
            header(HttpHeaders.Host, "localhost")
            streamableHeaders()
            setBody(McpJson.encodeToString(JSONRPCMessage.serializer(), initialize))
        }.status shouldBe HttpStatusCode.OK

        client.post("/mcp") {
            header(HttpHeaders.Host, "localhost")
            header(MCP_PROTOCOL_VERSION_HEADER, LATEST_HANDSHAKE_VERSION)
            streamableHeaders()
            setBody("""{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"confirm","arguments":{}}}""")
        }.status shouldBe HttpStatusCode.OK

        val error = withTimeout(5.seconds) { refusal.await() }
        error.shouldBeInstanceOf<McpException>()
        error.code shouldBe RPCError.ErrorCode.MISSING_REQUIRED_CLIENT_CAPABILITY
    }
}
