package io.modelcontextprotocol.kotlin.sdk.server

import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.GetPromptRequest
import io.modelcontextprotocol.kotlin.sdk.types.GetPromptResult
import io.modelcontextprotocol.kotlin.sdk.types.McpDsl
import io.modelcontextprotocol.kotlin.sdk.types.PromptArgument
import io.modelcontextprotocol.kotlin.sdk.types.ReadResourceRequest
import io.modelcontextprotocol.kotlin.sdk.types.ReadResourceResult
import io.modelcontextprotocol.kotlin.sdk.types.ToolAnnotations
import io.modelcontextprotocol.kotlin.sdk.types.ToolExecution
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.serialization.json.JsonObject

/**
 * Registers the tools declared in [block].
 *
 * ```kotlin
 * Server(serverInfo, options) {
 *     tools {
 *         tool("search", "Search the docs") { request -> CallToolResult(listOf(TextContent("..."))) }
 *     }
 * }
 * ```
 *
 * @param block Declares the tools.
 * @throws IllegalStateException If the block declares a tool and the server does not support tools.
 * @see Server.addTool
 */
public fun Server.tools(block: ServerToolsBuilder.() -> Unit) {
    ServerToolsBuilder(this).block()
}

/**
 * Registers the prompts declared in [block].
 *
 * @param block Declares the prompts.
 * @throws IllegalStateException If the block declares a prompt and the server does not support prompts.
 * @see Server.addPrompt
 */
public fun Server.prompts(block: ServerPromptsBuilder.() -> Unit) {
    ServerPromptsBuilder(this).block()
}

/**
 * Registers the resources declared in [block].
 *
 * @param block Declares the resources.
 * @throws IllegalStateException If the block declares a resource and the server does not support resources.
 * @see Server.addResource
 */
public fun Server.resources(block: ServerResourcesBuilder.() -> Unit) {
    ServerResourcesBuilder(this).block()
}

/** Receiver of the [tools] block. */
@McpDsl
public class ServerToolsBuilder internal constructor(private val server: Server) {
    /**
     * Registers a tool, like [Server.addTool].
     *
     * @param name The name of the tool.
     * @param description A human-readable description of what the tool does.
     * @param inputSchema The expected input schema for the tool.
     * @param title An optional human-readable tool title for display.
     * @param outputSchema The optional schema of the tool's structured output.
     * @param toolAnnotations Optional additional tool information.
     * @param execution Optional execution-related properties of the tool.
     * @param meta Optional metadata as a [JsonObject].
     * @param handler A suspend function that runs the tool when the client calls it.
     * @throws IllegalStateException If the server does not support tools.
     */
    public fun tool(
        name: String,
        description: String,
        inputSchema: ToolSchema = ToolSchema(),
        title: String? = null,
        outputSchema: ToolSchema? = null,
        toolAnnotations: ToolAnnotations? = null,
        execution: ToolExecution? = null,
        meta: JsonObject? = null,
        handler: suspend ClientConnection.(CallToolRequest) -> CallToolResult,
    ) {
        server.addTool(
            name = name,
            description = description,
            inputSchema = inputSchema,
            title = title,
            outputSchema = outputSchema,
            toolAnnotations = toolAnnotations,
            execution = execution,
            meta = meta,
            handler = handler,
        )
    }
}

/** Receiver of the [prompts] block. */
@McpDsl
public class ServerPromptsBuilder internal constructor(private val server: Server) {
    /**
     * Registers a prompt, like [Server.addPrompt].
     *
     * @param name The name of the prompt.
     * @param description An optional human-readable description of the prompt.
     * @param arguments An optional list of [PromptArgument] accepted by the prompt.
     * @param promptProvider A suspend function that returns the prompt content when the client requests it.
     * @throws IllegalStateException If the server does not support prompts.
     */
    public fun prompt(
        name: String,
        description: String? = null,
        arguments: List<PromptArgument>? = null,
        promptProvider: suspend ClientConnection.(GetPromptRequest) -> GetPromptResult,
    ) {
        server.addPrompt(name, description, arguments, promptProvider)
    }
}

/** Receiver of the [resources] block. */
@McpDsl
public class ServerResourcesBuilder internal constructor(private val server: Server) {
    /**
     * Registers a resource, like [Server.addResource].
     *
     * @param uri The URI of the resource.
     * @param name A human-readable name for the resource.
     * @param description A description of the resource's content.
     * @param mimeType The MIME type of the resource content.
     * @param readHandler A suspend function that returns the resource content when the client reads it.
     * @throws IllegalStateException If the server does not support resources.
     */
    public fun resource(
        uri: String,
        name: String,
        description: String,
        mimeType: String = "text/html",
        readHandler: suspend ClientConnection.(ReadResourceRequest) -> ReadResourceResult,
    ) {
        server.addResource(uri, name, description, mimeType, readHandler)
    }
}
