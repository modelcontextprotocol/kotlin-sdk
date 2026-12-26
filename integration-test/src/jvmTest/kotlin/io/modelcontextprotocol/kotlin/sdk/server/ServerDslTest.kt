package io.modelcontextprotocol.kotlin.sdk.server

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.modelcontextprotocol.kotlin.sdk.client.Client
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.GetPromptRequest
import io.modelcontextprotocol.kotlin.sdk.types.GetPromptRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.GetPromptResult
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.PromptArgument
import io.modelcontextprotocol.kotlin.sdk.types.PromptMessage
import io.modelcontextprotocol.kotlin.sdk.types.ReadResourceRequest
import io.modelcontextprotocol.kotlin.sdk.types.ReadResourceRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.ReadResourceResult
import io.modelcontextprotocol.kotlin.sdk.types.Role
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.TextResourceContents
import io.modelcontextprotocol.kotlin.sdk.types.ToolAnnotations
import io.modelcontextprotocol.kotlin.sdk.types.ToolExecution
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Test

class ServerDslTest {

    private val serverInfo = Implementation("test server", "1.0")
    private val allFeatures = ServerOptions(
        ServerCapabilities(
            tools = ServerCapabilities.Tools(),
            prompts = ServerCapabilities.Prompts(),
            resources = ServerCapabilities.Resources(),
        ),
    )
    private val input = ToolSchema(required = listOf("query"))
    private val output = ToolSchema(required = listOf("hits"))
    private val annotations = ToolAnnotations(readOnlyHint = true)
    private val execution = ToolExecution()
    private val meta = buildJsonObject { put("team", "docs") }
    private val arguments = listOf(PromptArgument("page", "Page to summarize", true))

    private val toolResult = CallToolResult(listOf(TextContent("found")))
    private val promptResult = GetPromptResult(listOf(PromptMessage(Role.User, TextContent("Summarize"))))
    private val resourceResult = ReadResourceResult(listOf(TextResourceContents("index", "docs://index")))

    @Test
    fun `blocks should register the same features as the add functions`() = runTest {
        val dsl = Server(serverInfo, allFeatures) {
            tools {
                tool("search", "Search", input, "Title", output, annotations, execution, meta) { toolResult }
                tool("plain", "Defaults only") { toolResult }
            }
            prompts {
                prompt("summarize", "Summarize a page", arguments) { promptResult }
                prompt("plain") { promptResult }
            }
            resources {
                resource("docs://index", "Index", "All pages", "text/plain") { resourceResult }
                resource("docs://plain", "Plain", "Defaults only") { resourceResult }
            }
        }
        val expected = Server(serverInfo, allFeatures).apply {
            addTool("search", "Search", input, "Title", output, annotations, execution, meta) { toolResult }
            addTool("plain", "Defaults only") { toolResult }
            addPrompt("summarize", "Summarize a page", arguments) { promptResult }
            addPrompt("plain") { promptResult }
            addResource("docs://index", "Index", "All pages", "text/plain") { resourceResult }
            addResource("docs://plain", "Plain", "Defaults only") { resourceResult }
        }

        dsl.tools.values.map { it.tool } shouldContainExactly expected.tools.values.map { it.tool }
        dsl.prompts.values.map { it.prompt } shouldContainExactly expected.prompts.values.map { it.prompt }
        dsl.resources.values.map { it.resource } shouldContainExactly expected.resources.values.map { it.resource }
    }

    @Test
    fun `client should reach features added by blocks to an existing server`() = runTest {
        val server = Server(serverInfo, allFeatures)
        val client = Client(Implementation("test client", "1.0"))
        connect(server, client)

        server.tools { tool("search", "Search") { toolResult } }
        server.prompts { prompt("summarize") { promptResult } }
        server.resources { resource("docs://index", "Index", "All pages") { resourceResult } }

        client.callTool("search", emptyMap()).content shouldBe toolResult.content
        client.getPrompt(GetPromptRequest(GetPromptRequestParams("summarize"))).messages shouldBe promptResult.messages
        client.readResource(ReadResourceRequest(ReadResourceRequestParams("docs://index"))).contents shouldBe
            resourceResult.contents

        client.close()
        server.close()
    }

    @Test
    fun `blocks should fail when the server does not declare the capability`() {
        val server = Server(serverInfo, ServerOptions(ServerCapabilities()))

        shouldThrow<IllegalStateException> { server.tools { tool("search", "Search") { toolResult } } }
        shouldThrow<IllegalStateException> { server.prompts { prompt("summarize") { promptResult } } }
        shouldThrow<IllegalStateException> {
            server.resources { resource("docs://index", "Index", "All pages") { resourceResult } }
        }
    }
}
