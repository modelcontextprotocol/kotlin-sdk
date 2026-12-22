package io.modelcontextprotocol.kotlin.sdk.server

import io.modelcontextprotocol.kotlin.sdk.ExperimentalMcpApi
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.GetPromptRequest
import io.modelcontextprotocol.kotlin.sdk.types.GetPromptResult
import io.modelcontextprotocol.kotlin.sdk.types.Prompt
import io.modelcontextprotocol.kotlin.sdk.types.ReadResourceRequest
import io.modelcontextprotocol.kotlin.sdk.types.ReadResourceResult
import io.modelcontextprotocol.kotlin.sdk.types.Resource
import io.modelcontextprotocol.kotlin.sdk.types.ResourceContents
import io.modelcontextprotocol.kotlin.sdk.types.ResourceTemplate
import io.modelcontextprotocol.kotlin.sdk.types.Skill
import io.modelcontextprotocol.kotlin.sdk.types.Tool
import io.modelcontextprotocol.kotlin.sdk.utils.ResourceTemplateMatcher

internal typealias FeatureKey = String

/**
 * Represents a feature with an associated unique key.
 */
internal interface Feature {
    val key: FeatureKey
}

/**
 * A wrapper class representing a registered tool on the server.
 *
 * @property tool The tool definition.
 * @property handler A suspend function to handle the tool call requests.
 */
public data class RegisteredTool(
    val tool: Tool,
    val handler: suspend ClientConnection.(CallToolRequest) -> CallToolResult,
) : Feature {
    override val key: String = tool.name
}

/**
 * A wrapper class representing a registered prompt on the server.
 *
 * @property prompt The prompt definition.
 * @property messageProvider A suspend function that returns the prompt content when requested by the client.
 */
public data class RegisteredPrompt(
    val prompt: Prompt,
    val messageProvider: suspend ClientConnection.(GetPromptRequest) -> GetPromptResult,
) : Feature {
    override val key: String = prompt.name
}

/**
 * A wrapper class representing a registered resource on the server.
 *
 * @property resource The resource definition.
 * @property readHandler A suspend function to handle read requests for this resource.
 */
public data class RegisteredResource(
    val resource: Resource,
    val readHandler: suspend ClientConnection.(ReadResourceRequest) -> ReadResourceResult,
) : Feature {
    override val key: String = resource.uri
}

/**
 * A registered resource template with its associated read handler.
 *
 * @property resourceTemplate The [ResourceTemplate] definition (RFC 6570 URI template).
 * @property matcher Pre-built matcher used to test incoming URIs against [resourceTemplate].
 * @property readHandler A suspend function invoked when a client reads a URI that matches
 *   this template. The second parameter contains the URI variables extracted from the match.
 */
internal class RegisteredResourceTemplate(
    val resourceTemplate: ResourceTemplate,
    val matcher: ResourceTemplateMatcher,
    val readHandler: suspend ClientConnection.(ReadResourceRequest, Map<String, String>) -> ReadResourceResult,
) : Feature {
    override val key: String = resourceTemplate.uriTemplate
}

@OptIn(ExperimentalMcpApi::class)
internal class RegisteredSkill(
    val skill: Skill,
    val skillMd: Resource,
    val contentByUri: Map<String, ResourceContents>,
    val childrenByDirectory: Map<String, Set<Resource>>,
) : Feature {
    override val key: String = skill.uri
}
