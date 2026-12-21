package io.modelcontextprotocol.kotlin.sdk.server

import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.http.encodeURLPathPart
import io.ktor.util.sha256
import io.modelcontextprotocol.kotlin.sdk.ExperimentalMcpApi
import io.modelcontextprotocol.kotlin.sdk.server.utils.warnIfInvalidToolName
import io.modelcontextprotocol.kotlin.sdk.shared.ProtocolOptions
import io.modelcontextprotocol.kotlin.sdk.shared.RequestHandlerExtra
import io.modelcontextprotocol.kotlin.sdk.shared.RequestOptions
import io.modelcontextprotocol.kotlin.sdk.shared.Transport
import io.modelcontextprotocol.kotlin.sdk.types.BlobResourceContents
import io.modelcontextprotocol.kotlin.sdk.types.CacheScope
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.CreateMessageRequest
import io.modelcontextprotocol.kotlin.sdk.types.CreateMessageResult
import io.modelcontextprotocol.kotlin.sdk.types.DiscoverRequest
import io.modelcontextprotocol.kotlin.sdk.types.DiscoverResult
import io.modelcontextprotocol.kotlin.sdk.types.ElicitRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.ElicitResult
import io.modelcontextprotocol.kotlin.sdk.types.ElicitationCompleteNotification
import io.modelcontextprotocol.kotlin.sdk.types.EmptyJsonObject
import io.modelcontextprotocol.kotlin.sdk.types.EmptyResult
import io.modelcontextprotocol.kotlin.sdk.types.GetPromptRequest
import io.modelcontextprotocol.kotlin.sdk.types.GetPromptResult
import io.modelcontextprotocol.kotlin.sdk.types.GetSkillRequest
import io.modelcontextprotocol.kotlin.sdk.types.GetSkillResult
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.ListPromptsRequest
import io.modelcontextprotocol.kotlin.sdk.types.ListPromptsResult
import io.modelcontextprotocol.kotlin.sdk.types.ListResourceTemplatesRequest
import io.modelcontextprotocol.kotlin.sdk.types.ListResourceTemplatesResult
import io.modelcontextprotocol.kotlin.sdk.types.ListResourcesRequest
import io.modelcontextprotocol.kotlin.sdk.types.ListResourcesResult
import io.modelcontextprotocol.kotlin.sdk.types.ListRootsResult
import io.modelcontextprotocol.kotlin.sdk.types.ListSkillsRequest
import io.modelcontextprotocol.kotlin.sdk.types.ListSkillsResult
import io.modelcontextprotocol.kotlin.sdk.types.ListToolsRequest
import io.modelcontextprotocol.kotlin.sdk.types.ListToolsResult
import io.modelcontextprotocol.kotlin.sdk.types.LoggingMessageNotification
import io.modelcontextprotocol.kotlin.sdk.types.MODERN_PROTOCOL_VERSIONS
import io.modelcontextprotocol.kotlin.sdk.types.McpException
import io.modelcontextprotocol.kotlin.sdk.types.Method
import io.modelcontextprotocol.kotlin.sdk.types.Notification
import io.modelcontextprotocol.kotlin.sdk.types.Prompt
import io.modelcontextprotocol.kotlin.sdk.types.PromptArgument
import io.modelcontextprotocol.kotlin.sdk.types.RPCError
import io.modelcontextprotocol.kotlin.sdk.types.ReadResourceDirectoryRequest
import io.modelcontextprotocol.kotlin.sdk.types.ReadResourceDirectoryResult
import io.modelcontextprotocol.kotlin.sdk.types.ReadResourceRequest
import io.modelcontextprotocol.kotlin.sdk.types.ReadResourceResult
import io.modelcontextprotocol.kotlin.sdk.types.Resource
import io.modelcontextprotocol.kotlin.sdk.types.ResourceContents
import io.modelcontextprotocol.kotlin.sdk.types.ResourceTemplate
import io.modelcontextprotocol.kotlin.sdk.types.ResourceUpdatedNotification
import io.modelcontextprotocol.kotlin.sdk.types.SKILLS_EXTENSION_ID
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import io.modelcontextprotocol.kotlin.sdk.types.Skill
import io.modelcontextprotocol.kotlin.sdk.types.SkillResource
import io.modelcontextprotocol.kotlin.sdk.types.SkillResources
import io.modelcontextprotocol.kotlin.sdk.types.SubscribeRequest
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.TextResourceContents
import io.modelcontextprotocol.kotlin.sdk.types.Tool
import io.modelcontextprotocol.kotlin.sdk.types.ToolAnnotations
import io.modelcontextprotocol.kotlin.sdk.types.ToolExecution
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import io.modelcontextprotocol.kotlin.sdk.types.UnsubscribeRequest
import io.modelcontextprotocol.kotlin.sdk.types.UrlElicitationRequiredException
import io.modelcontextprotocol.kotlin.sdk.utils.MatchResult
import io.modelcontextprotocol.kotlin.sdk.utils.PathSegmentTemplateMatcher
import io.modelcontextprotocol.kotlin.sdk.utils.ResourceTemplateMatcher
import io.modelcontextprotocol.kotlin.sdk.utils.ResourceTemplateMatcherFactory
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.update
import kotlinx.collections.immutable.persistentMapOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.coroutines.CoroutineContext
import kotlin.io.encoding.Base64
import kotlin.jvm.JvmOverloads
import kotlin.time.ExperimentalTime

private val logger = KotlinLogging.logger {}

private const val SKILL_MD = "SKILL.md"
private const val SKILL_MD_MIME_TYPE = "text/markdown"
private val SKILL_NAME = Regex("[a-z0-9]+(-[a-z0-9]+)*")
private val SKILL_URI = Regex("""[a-zA-Z][a-zA-Z0-9+.-]*://[^?#]+/SKILL\.md""")

/**
 * Configuration options for the MCP server.
 *
 * @property capabilities The capabilities this server supports.
 * @param enforceStrictCapabilities Whether to strictly enforce capabilities when interacting with clients.
 * Forwarded to [ProtocolOptions.enforceStrictCapabilities].
 * @property resourceTemplateMatcherFactory The factory used to create [ResourceTemplateMatcher] instances
 *   for matching resource URIs against registered templates. Defaults to [PathSegmentTemplateMatcher.factory].
 * @param handlerCoroutineContext Coroutine context for inbound handlers. See [ProtocolOptions.handlerCoroutineContext].
 * @property sendServerInfo Whether results served under the request-scoped lifecycle identify this
 *   server in their `_meta`. Results served under the handshake lifecycle are never stamped,
 *   whatever this says.
 * @property discoverTtlMs How long, in milliseconds, clients may treat this server's `server/discover`
 *   result as fresh. `0`, the default, is immediately stale.
 * @property discoverCacheScope Whether shared caches may serve this server's `server/discover` result
 *   to principals other than the one that fetched it. Private by default.
 * @throws IllegalArgumentException if [discoverTtlMs] is negative, or [capabilities] declare the Skills extension
 *   without resources
 */
@OptIn(ExperimentalMcpApi::class)
public class ServerOptions(
    public val capabilities: ServerCapabilities,
    enforceStrictCapabilities: Boolean = true,
    public val resourceTemplateMatcherFactory: ResourceTemplateMatcherFactory = PathSegmentTemplateMatcher.factory,
    handlerCoroutineContext: CoroutineContext = Dispatchers.Default,
    public val sendServerInfo: Boolean = true,
    public val discoverTtlMs: Long = 0,
    public val discoverCacheScope: CacheScope = CacheScope.Private,
) : ProtocolOptions(
    enforceStrictCapabilities = enforceStrictCapabilities,
    handlerCoroutineContext = handlerCoroutineContext,
) {
    init {
        // Checked here rather than where the result is built, so a misconfigured server fails at
        // startup instead of on the first request that would have carried the hint.
        require(discoverTtlMs >= 0) { "discoverTtlMs must be non-negative, but was $discoverTtlMs" }
        require(capabilities.extensions?.get(SKILLS_EXTENSION_ID) == null || capabilities.resources != null) {
            "The $SKILLS_EXTENSION_ID extension serves skill files as resources, so it needs the resources capability"
        }
    }

    @JvmOverloads
    public constructor(
        capabilities: ServerCapabilities,
        enforceStrictCapabilities: Boolean = true,
    ) : this(capabilities, enforceStrictCapabilities, PathSegmentTemplateMatcher.factory)

    @Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
    public constructor(
        capabilities: ServerCapabilities,
        enforceStrictCapabilities: Boolean = true,
        resourceTemplateMatcherFactory: ResourceTemplateMatcherFactory = PathSegmentTemplateMatcher.factory,
        handlerCoroutineContext: CoroutineContext = Dispatchers.Default,
    ) : this(
        capabilities = capabilities,
        enforceStrictCapabilities = enforceStrictCapabilities,
        resourceTemplateMatcherFactory = resourceTemplateMatcherFactory,
        handlerCoroutineContext = handlerCoroutineContext,
        sendServerInfo = true,
    )
}

/**
 * An MCP server is responsible for storing features and handling new connections.
 *
 * This server automatically responds to the initialization flow as initiated by the client.
 * You can register tools, prompts, and resources using [addTool], [addPrompt], and [addResource].
 * The server will then automatically handle listing and retrieval requests from the client.
 *
 * In case the server supports feature list notification or resource substitution,
 * the server will automatically send notifications for all connected clients.
 * Currently, after subscription to a resource, the server will NOT send the subscription confirmation
 * as this response schema is not defined in the protocol.
 *
 * @property serverInfo Information about this server implementation (name, version).
 * @property options Configuration options for the server.
 * @property instructionsProvider Optional provider for instructions from the server to the client about how to use
 * this server. The provider is called each time a new session is started to support dynamic instructions.
 * @param block A block to configure the mcp server.
 */
public open class Server(
    protected val serverInfo: Implementation,
    protected val options: ServerOptions,
    protected val instructionsProvider: (() -> String)? = null,
    block: Server.() -> Unit = {},
) {
    /**
     * Alternative constructor that provides the instructions directly as a string.
     *
     * @param serverInfo Information about this server implementation (name, version).
     * @param options Configuration options for the server.
     * @param instructions Instructions from the server to the client about how to use this server.
     * @param block A block to configure the mcp server.
     */
    public constructor(
        serverInfo: Implementation,
        options: ServerOptions,
        instructions: String,
        block: Server.() -> Unit = {},
    ) : this(serverInfo, options, { instructions }, block)

    private var _onConnect: (ServerSession) -> Unit = {}

    private var _onClose: () -> Unit = {}

    /**
     * Session-aware notification handlers registered on the server, keyed by method. Each entry installs
     * its handler on a given session, so it can be applied to the active sessions and to every new one.
     */
    private val sessionNotificationHandlers = atomic(persistentMapOf<String, (ServerSession) -> Unit>())

    @OptIn(ExperimentalTime::class)
    private val notificationService = FeatureNotificationService()

    private val sessionRegistry = ServerSessionRegistry()

    private val toolRegistry = FeatureRegistry<RegisteredTool>("Tool").apply {
        if (options.capabilities.tools?.listChanged ?: false) {
            addListener(notificationService.toolListChangedListener)
        }
    }
    private val promptRegistry = FeatureRegistry<RegisteredPrompt>("Prompt").apply {
        if (options.capabilities.prompts?.listChanged ?: false) {
            addListener(notificationService.promptListChangedListener)
        }
    }
    private val resourceRegistry = FeatureRegistry<RegisteredResource>("Resource").apply {
        if (options.capabilities.resources?.listChanged ?: false) {
            addListener(notificationService.resourceListChangedListener)
        }
        if (options.capabilities.resources?.subscribe ?: false) {
            addListener(notificationService.resourceUpdatedListener)
        }
    }
    private val resourceTemplateRegistry = FeatureRegistry<RegisteredResourceTemplate>("ResourceTemplate").apply {
        if (options.capabilities.resources?.listChanged == true) {
            addListener(notificationService.resourceListChangedListener)
        }
    }

    private val skillRegistry = FeatureRegistry<RegisteredSkill>("Skill").apply {
        if (options.capabilities.resources?.listChanged == true) {
            addListener(notificationService.resourceListChangedListener)
        }
    }

    /**
     * Provides a snapshot of all sessions currently registered in the server
     */
    public val sessions: Map<ServerSessionKey, ServerSession>
        get() = sessionRegistry.sessions

    /**
     * Provides a snapshot of all tools currently registered in the server
     */
    public val tools: Map<String, RegisteredTool>
        get() = toolRegistry.values

    /**
     * Provides a snapshot of all prompts currently registered in the server
     */
    public val prompts: Map<String, RegisteredPrompt>
        get() = promptRegistry.values

    /**
     * Provides a snapshot of all resources currently registered in the server
     */
    public val resources: Map<String, RegisteredResource>
        get() = resourceRegistry.values

    /**
     * Provides a snapshot of all resource templates currently registered in the server.
     */
    public val resourceTemplates: List<ResourceTemplate>
        get() = resourceTemplateRegistry.values.values.map { it.resourceTemplate }

    init {
        block(this)
    }

    /** Closes this server, shutting down the notification service and all active sessions. */
    public suspend fun close() {
        logger.debug { "Closing MCP server" }
        notificationService.close()
        sessions.forEach { (sessionId, session) ->
            logger.info { "Closing session $sessionId" }
            session.close()
        }
        _onClose()
    }

    /**
     * Starts a new server session with the given transport and initializes
     * internal request handlers based on the server's capabilities.
     *
     * @param transport The transport layer to connect the session with.
     * @return The initialized and connected server session.
     */
    public suspend fun createSession(transport: Transport): ServerSession =
        createSession(transport, subscribeToFeatureNotifications = true)

    /**
     * @param subscribeToFeatureNotifications whether the session joins the shared bus that fans
     *   `list_changed` / `resources/updated` out to every connection. A request-scoped session must
     *   not: the request-scoped wire requires every notification on a response stream to relate to
     *   its originating request, and one arriving unrelated would also commit the SSE stream early
     *   and lock its status. Such a session is unsubscribed and emits none.
     */
    @OptIn(ExperimentalMcpApi::class)
    internal suspend fun createSession(transport: Transport, subscribeToFeatureNotifications: Boolean): ServerSession {
        val instructions = instructionsProvider?.invoke()
        val session = ServerSession(serverInfo, options, instructions)

        // Installed before connecting, so no notification from this session can arrive before its handler
        val installedNotificationHandlers = sessionNotificationHandlers.value
        installedNotificationHandlers.values.forEach { install -> install(session) }

        // Discovery is what replaces the initialize handshake, so every server answers it — there is
        // no capability to gate it on, and a server that did not would be undiscoverable.
        session.setRequestHandler<DiscoverRequest>(Method.Defined.ServerDiscover) { _, _ ->
            DiscoverResult(
                supportedVersions = MODERN_PROTOCOL_VERSIONS,
                capabilities = options.capabilities,
                instructions = instructions,
                ttlMs = options.discoverTtlMs,
                cacheScope = options.discoverCacheScope,
            )
        }

        // Internal handlers for tools
        if (options.capabilities.tools != null) {
            session.setRequestHandler<ListToolsRequest>(Method.Defined.ToolsList) { _, _ ->
                handleListTools()
            }
            session.setRequestHandler<CallToolRequest>(Method.Defined.ToolsCall) { request, extra ->
                handleCallTool(session, request, requestScoped = extra.isRequestScoped)
            }
        }

        // Internal handlers for prompts
        if (options.capabilities.prompts != null) {
            session.setRequestHandler<ListPromptsRequest>(Method.Defined.PromptsList) { _, _ ->
                handleListPrompts()
            }
            session.setRequestHandler<GetPromptRequest>(Method.Defined.PromptsGet) { request, _ ->
                handleGetPrompt(session, request)
            }
        }

        // Internal handlers for resources
        if (options.capabilities.resources != null) {
            session.setRequestHandler<ListResourcesRequest>(Method.Defined.ResourcesList) { _, _ ->
                handleListResources()
            }
            session.setRequestHandler<ReadResourceRequest>(Method.Defined.ResourcesRead) { request, _ ->
                handleReadResource(session, request)
            }
            session.setRequestHandler<ListResourceTemplatesRequest>(Method.Defined.ResourcesTemplatesList) { _, _ ->
                handleListResourceTemplates()
            }
            if (options.capabilities.resources?.subscribe ?: false) {
                session.setRequestHandler<SubscribeRequest>(Method.Defined.ResourcesSubscribe) { request, _ ->
                    handleSubscribeResources(session, request)
                    // Does not return any confirmation as the structure is not stated in the protocol
                    null
                }
                session.setRequestHandler<UnsubscribeRequest>(Method.Defined.ResourcesUnsubscribe) { request, _ ->
                    handleUnsubscribeResources(session, request)
                    // Does not return any confirmation as the structure is not stated in the protocol
                    null
                }
            }
        }

        val skills = options.capabilities.extensions?.get(SKILLS_EXTENSION_ID)
        if (skills != null) {
            session.setRequestHandler<ListSkillsRequest>(Method.Defined.SkillsList) { _, _ ->
                ListSkillsResult(skillRegistry.values.values.map { it.skill })
            }
            session.setRequestHandler<GetSkillRequest>(Method.Defined.SkillsGet) { request, _ ->
                handleGetSkill(request)
            }
        }
        if (skills?.get("directoryRead") == JsonPrimitive(true)) {
            session.setRequestHandler<ReadResourceDirectoryRequest>(
                Method.Defined.ResourcesDirectoryRead,
            ) { request, _ ->
                handleReadResourceDirectory(request)
            }
        }

        // Register cleanup handler to remove session from list when it closes
        session.onClose {
            logger.debug { "Removing closed session from active sessions list" }
            if (subscribeToFeatureNotifications) notificationService.unsubscribeSession(session)
            sessionRegistry.removeSession(session.sessionId)
        }

        logger.debug { "Server session connecting to transport" }
        session.connect(transport)
        logger.debug { "Server session successfully connected to transport" }
        sessionRegistry.addSession(session)
        if (subscribeToFeatureNotifications) notificationService.subscribeSession(session)
        catchUpNotificationHandlers(session, installedNotificationHandlers)

        _onConnect(session)
        return session
    }

    /**
     * Applies session-aware notification handlers that were registered or removed while [session] was
     * being set up, after it took [installed] but before it was added to [sessions].
     */
    private fun catchUpNotificationHandlers(session: ServerSession, installed: Map<String, (ServerSession) -> Unit>) {
        val current = sessionNotificationHandlers.value
        if (current === installed) return
        current.forEach { (method, install) -> if (installed[method] !== install) install(session) }
        installed.keys.filterNot { it in current }.forEach { method ->
            session.removeNotificationHandler(Method.Custom(method))
        }
    }

    /**
     * Registers a callback to be invoked when the new server session connected.
     *
     * To get the connected session in the callback, use [onSessionConnect].
     */
    public fun onConnect(block: () -> Unit) {
        onSessionConnect { block() }
    }

    /**
     * Registers a callback to be invoked each time a new server session is connected.
     *
     * The callback receives the connected [ServerSession], so per-session setup such as
     * [ServerSession.setNotificationHandler], [ServerSession.onInitialized] or [ServerSession.onClose]
     * can be done without looking the session up in [sessions].
     *
     * The callback runs at the same point as [onConnect] callbacks: after the session is connected to
     * its transport and added to [sessions]. Callbacks registered through either function run in the
     * order they were registered.
     *
     * @param block The callback, receiving the newly connected session.
     */
    public fun onSessionConnect(block: (session: ServerSession) -> Unit) {
        val old = _onConnect
        _onConnect = { session ->
            old(session)
            block(session)
        }
    }

    /**
     * Registers a callback to be invoked when the server connection is closing.
     */
    public fun onClose(block: () -> Unit) {
        val old = _onClose
        _onClose = {
            old()
            block()
        }
    }

    /**
     * Registers a single tool. The client can then call this tool.
     *
     * @param tool A [Tool] object describing the tool.
     * @param handler A suspend function that handles executing the tool when called by the client.
     * @throws IllegalStateException If the server does not support tools.
     */
    public fun addTool(tool: Tool, handler: suspend ClientConnection.(CallToolRequest) -> CallToolResult) {
        checkNotNull(options.capabilities.tools) {
            logger.error { "Failed to add tool '${tool.name}': Server does not support tools capability" }
            "Server does not support tools capability. Enable it in ServerOptions."
        }
        warnIfInvalidToolName(tool.name)
        toolRegistry.add(RegisteredTool(tool, handler))
    }

    /**
     * Registers a single tool. The client can then call this tool.
     *
     * @param name The name of the tool.
     * @param description A human-readable description of what the tool does.
     * @param inputSchema The expected input schema for the tool.
     * @param title An optional human-readable name of the tool for display purposes.
     * @param outputSchema The optional expected output schema for the tool.
     * @param toolAnnotations Optional additional tool information.
     * @param execution Optional execution-related properties, such as task-augmented execution support.
     * @param meta Optional metadata as a [JsonObject].
     * @param handler A suspend function that handles executing the tool when called by the client.
     * @throws IllegalStateException If the server does not support tools.
     */
    public fun addTool(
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
        val tool = Tool(
            name = name,
            inputSchema = inputSchema,
            outputSchema = outputSchema,
            description = description,
            title = title,
            annotations = toolAnnotations,
            execution = execution,
            meta = meta,
        )
        addTool(tool, handler)
    }

    /**
     * Registers multiple tools at once.
     *
     * @param toolsToAdd A list of [RegisteredTool] objects representing the tools to register.
     * @throws IllegalStateException If the server does not support tools.
     */
    public fun addTools(toolsToAdd: List<RegisteredTool>) {
        checkNotNull(options.capabilities.tools) {
            logger.error { "Failed to add tools: Server does not support tools capability" }
            "Server does not support tools capability."
        }
        toolsToAdd.forEach { warnIfInvalidToolName(it.tool.name) }
        toolRegistry.addAll(toolsToAdd)
    }

    /**
     * Removes a single tool by name.
     *
     * @param name The name of the tool to remove.
     * @return True if the tool was removed, false if it wasn't found.
     * @throws IllegalStateException If the server does not support tools.
     */
    public fun removeTool(name: String): Boolean {
        checkNotNull(options.capabilities.tools) {
            logger.error { "Failed to remove tool '$name': Server does not support tools capability" }
            "Server does not support tools capability."
        }
        return toolRegistry.remove(name)
    }

    /**
     * Removes multiple tools at once.
     *
     * @param toolNames A list of tool names to remove.
     * @return The number of tools that were successfully removed.
     * @throws IllegalStateException If the server does not support tools.
     */
    public fun removeTools(toolNames: List<String>): Int {
        checkNotNull(options.capabilities.tools) {
            logger.error { "Failed to remove tools: Server does not support tools capability" }
            "Server does not support tools capability."
        }

        val removedCount = toolRegistry.removeAll(toolNames)
        return removedCount
    }

    /**
     * Registers a single prompt. The client can then retrieve the prompt.
     *
     * @param prompt A [Prompt] object describing the prompt.
     * @param promptProvider A suspend function that returns the prompt content when requested by the client.
     * @throws IllegalStateException If the server does not support prompts.
     */
    public fun addPrompt(
        prompt: Prompt,
        promptProvider: suspend ClientConnection.(GetPromptRequest) -> GetPromptResult,
    ) {
        checkNotNull(options.capabilities.prompts) {
            logger.error { "Failed to add prompt '${prompt.name}': Server does not support prompts capability" }
            "Server does not support prompts capability."
        }
        promptRegistry.add(RegisteredPrompt(prompt, promptProvider))
    }

    /**
     * Registers a single prompt by constructing a [Prompt] from given parameters.
     *
     * @param name The name of the prompt.
     * @param description An optional human-readable description of the prompt.
     * @param arguments An optional list of [PromptArgument] that the prompt accepts.
     * @param promptProvider A suspend function that returns the prompt content when requested.
     * @throws IllegalStateException If the server does not support prompts.
     */
    public fun addPrompt(
        name: String,
        description: String? = null,
        arguments: List<PromptArgument>? = null,
        promptProvider: suspend ClientConnection.(GetPromptRequest) -> GetPromptResult,
    ) {
        val prompt = Prompt(name = name, description = description, arguments = arguments)
        addPrompt(prompt, promptProvider)
    }

    /**
     * Registers multiple prompts at once.
     *
     * @param promptsToAdd A list of [RegisteredPrompt] objects representing the prompts to register.
     * @throws IllegalStateException If the server does not support prompts.
     */
    public fun addPrompts(promptsToAdd: List<RegisteredPrompt>) {
        checkNotNull(options.capabilities.prompts) {
            logger.error { "Failed to add prompts: Server does not support prompts capability" }
            "Server does not support prompts capability."
        }
        promptRegistry.addAll(promptsToAdd)
    }

    /**
     * Removes a single prompt by name.
     *
     * @param name The name of the prompt to remove.
     * @return True if the prompt was removed, false if it wasn't found.
     * @throws IllegalStateException If the server does not support prompts.
     */
    public fun removePrompt(name: String): Boolean {
        checkNotNull(options.capabilities.prompts) {
            logger.error { "Failed to remove prompt '$name': Server does not support prompts capability" }
            "Server does not support prompts capability."
        }

        return promptRegistry.remove(name)
    }

    /**
     * Removes multiple prompts at once.
     *
     * @param promptNames A list of prompt names to remove.
     * @return The number of prompts that were successfully removed.
     * @throws IllegalStateException If the server does not support prompts.
     */
    public fun removePrompts(promptNames: List<String>): Int {
        checkNotNull(options.capabilities.prompts) {
            logger.error { "Failed to remove prompts: Server does not support prompts capability" }
            "Server does not support prompts capability."
        }

        return promptRegistry.removeAll(promptNames)
    }

    /**
     * Registers a single resource. The client can then read the resource content.
     *
     * @param uri The URI of the resource.
     * @param name A human-readable name for the resource.
     * @param description A description of the resource's content.
     * @param mimeType The MIME type of the resource content.
     * @param readHandler A suspend function that returns the resource content when read by the client.
     * @throws IllegalStateException If the server does not support resources.
     */
    public fun addResource(
        uri: String,
        name: String,
        description: String,
        mimeType: String = "text/html",
        readHandler: suspend ClientConnection.(ReadResourceRequest) -> ReadResourceResult,
    ) {
        checkNotNull(options.capabilities.resources) {
            logger.error { "Failed to add resource '$name': Server does not support resources capability" }
            "Server does not support resources capability."
        }
        require(skillFile(uri) == null) { "Resource $uri is already served as a skill file. Remove the skill first." }
        val resource = Resource(uri, name, description, mimeType)
        resourceRegistry.add(RegisteredResource(resource, readHandler))
    }

    /**
     * Registers multiple resources at once.
     *
     * @param resourcesToAdd A list of [RegisteredResource] objects representing the resources to register.
     * @throws IllegalStateException If the server does not support resources.
     */
    public fun addResources(resourcesToAdd: List<RegisteredResource>) {
        checkNotNull(options.capabilities.resources) {
            logger.error { "Failed to add resources: Server does not support resources capability" }
            "Server does not support resources capability."
        }
        val taken = resourcesToAdd.map { it.resource.uri }.firstOrNull { skillFile(it) != null }
        require(taken == null) { "Resource $taken is already served as a skill file. Remove the skill first." }
        resourceRegistry.addAll(resourcesToAdd)
    }

    /**
     * Removes a single resource by URI.
     *
     * @param uri The URI of the resource to remove.
     * @return True if the resource was removed, false if it wasn't found.
     * @throws IllegalStateException If the server does not support resources.
     */
    public fun removeResource(uri: String): Boolean {
        checkNotNull(options.capabilities.resources) {
            logger.error { "Failed to remove resource '$uri': Server does not support resources capability" }
            "Server does not support resources capability."
        }
        return resourceRegistry.remove(uri)
    }

    /**
     * Removes multiple resources at once.
     *
     * @param uris A list of resource URIs to remove.
     * @return The number of resources that were successfully removed.
     * @throws IllegalStateException If the server does not support resources.
     */
    public fun removeResources(uris: List<String>): Int {
        checkNotNull(options.capabilities.resources) {
            logger.error { "Failed to remove resources: Server does not support resources capability" }
            "Server does not support resources capability."
        }
        return resourceRegistry.removeAll(uris)
    }

    /**
     * Registers a resource template. Clients can discover it via `resources/templates/list`
     * and read matching URIs via `resources/read`.
     *
     * @param template The [ResourceTemplate] describing the URI template pattern.
     * @param readHandler A suspend function invoked when a client reads a URI that matches
     *   the template. The second parameter contains the URI variables extracted from the match.
     * @throws IllegalStateException If the server does not support resources.
     */
    public fun addResourceTemplate(
        template: ResourceTemplate,
        readHandler: suspend ClientConnection.(ReadResourceRequest, Map<String, String>) -> ReadResourceResult,
    ) {
        checkNotNull(options.capabilities.resources) {
            "Server does not support resources capability."
        }
        val matcher = options.resourceTemplateMatcherFactory.create(template)
        resourceTemplateRegistry.add(
            RegisteredResourceTemplate(
                template,
                matcher,
                readHandler = readHandler,
            ),
        )
    }

    /**
     * Registers a resource template by constructing a [ResourceTemplate] from given parameters.
     *
     * @param uriTemplate The RFC 6570 URI template string (e.g. `"file:///{path}"`).
     * @param name A human-readable name for the template.
     * @param description A human-readable description of the resource template.
     * @param mimeType The MIME type of resource content served by this template.
     * @param readHandler A suspend function invoked when a client reads a URI that matches
     *   the template. The second parameter contains the URI variables extracted from the match.
     * @throws IllegalStateException If the server does not support resources.
     */
    public fun addResourceTemplate(
        uriTemplate: String,
        name: String,
        description: String? = null,
        mimeType: String? = null,
        readHandler: suspend ClientConnection.(ReadResourceRequest, Map<String, String>) -> ReadResourceResult,
    ) {
        addResourceTemplate(ResourceTemplate(uriTemplate, name, description, mimeType), readHandler)
    }

    /**
     * Removes a resource template by its URI template string.
     *
     * @param uriTemplate The URI template string identifying the template to remove.
     * @return True if the template was removed, false if it was not found.
     * @throws IllegalStateException If the server does not support resources.
     */
    public fun removeResourceTemplate(uriTemplate: String): Boolean {
        checkNotNull(options.capabilities.resources) {
            "Server does not support resources capability."
        }
        return resourceTemplateRegistry.remove(uriTemplate)
    }

    /**
     * Registers a skill of the Skills extension and serves its files as resources.
     *
     * @param uri The URI of the skill's `SKILL.md`, such as `skill://git-workflow/SKILL.md`.
     * @param frontmatter The YAML frontmatter of `SKILL.md` as JSON, every field of it.
     * @param files Every file of the skill by its path from the skill's directory, `SKILL.md` included.
     * @param meta Optional metadata for the skill's entry.
     * @throws IllegalStateException If the server does not declare the Skills extension.
     * @throws IllegalArgumentException If the skill breaks a rule of the extension, [uri] is already registered,
     *   or a resource or another skill with different content already serves one of its files.
     */
    @ExperimentalMcpApi
    public fun addSkill(
        uri: String,
        frontmatter: JsonObject,
        files: Map<String, ByteArray>,
        meta: JsonObject? = null,
    ) {
        checkNotNull(options.capabilities.extensions?.get(SKILLS_EXTENSION_ID)) {
            "Server does not support skills. Declare the $SKILLS_EXTENSION_ID extension in ServerOptions."
        }
        require(SKILL_URI.matches(uri)) {
            "Skill URI must have the form <scheme>://<skill-path>/$SKILL_MD with no query or fragment, but was $uri"
        }
        val root = uri.removeSuffix("/$SKILL_MD")
        val name = (frontmatter["name"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        val description = (frontmatter["description"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        require(name != null && description != null) { "Skill frontmatter must hold a string name and description" }
        require(name == root.substringAfterLast('/')) {
            "Skill name '$name' must be the last segment of its path in $uri"
        }
        require(name.length <= 64 && SKILL_NAME.matches(name)) {
            "Skill name '$name' must be 1-64 lowercase letters, digits and hyphens, with no leading, " +
                "trailing or double hyphen"
        }
        require(SKILL_MD in files) { "Skill files must include $SKILL_MD" }

        val skillMd = Resource(uri, name, description, SKILL_MD_MIME_TYPE, files.getValue(SKILL_MD).size.toLong())
        val entries = mutableListOf<SkillResource>()
        val contentByUri = mutableMapOf<String, ResourceContents>()
        val childrenByDirectory = mutableMapOf<String, MutableSet<Resource>>()
        for ((path, bytes) in files) {
            val segments = path.split('/')
            require(segments.none { it.isEmpty() || it == "." || it == ".." }) { "Invalid skill file path: $path" }
            val fileUri = "$root/${segments.joinToString("/") { it.encodeURLPathPart() }}"
            val size = bytes.size.toLong()
            entries += SkillResource(fileUri, "sha256:${sha256(bytes).toHexString()}", size)
            val mimeType = if (segments.last() == SKILL_MD) SKILL_MD_MIME_TYPE else null
            contentByUri[fileUri] = try {
                TextResourceContents(bytes.decodeToString(throwOnInvalidSequence = true), fileUri, mimeType)
            } catch (_: CharacterCodingException) {
                BlobResourceContents(Base64.encode(bytes), fileUri, mimeType)
            }

            var child = if (path == SKILL_MD) skillMd else Resource(fileUri, segments.last(), size = size)
            var directory = fileUri.substringBeforeLast('/')
            while (directory.substringAfter("://", "").isNotEmpty()) {
                childrenByDirectory.getOrPut(directory) { mutableSetOf() } += child
                child = Resource(directory, directory.substringAfterLast('/'), mimeType = "inode/directory")
                directory = directory.substringBeforeLast('/')
            }
        }
        val clash = childrenByDirectory.keys.firstOrNull { it in contentByUri }
        require(clash == null) { "Skill file $clash is also a directory" }
        val taken = contentByUri.entries.firstOrNull { (fileUri, content) ->
            resourceRegistry.get(fileUri) != null || skillFile(fileUri).let { it != null && it != content }
        }?.key
        require(taken == null) {
            "Skill file $taken is already served by a resource or by another skill with different content"
        }

        skillRegistry.add(
            RegisteredSkill(
                skill = Skill(uri, frontmatter, SkillResources.Manifest(entries), meta),
                skillMd = skillMd,
                contentByUri = contentByUri,
                childrenByDirectory = childrenByDirectory,
            ),
        )
    }

    /**
     * Removes a skill and its files.
     *
     * @param uri The URI of the skill's `SKILL.md`.
     * @return True if the skill was removed, false if it was not found.
     * @throws IllegalStateException If the server does not declare the Skills extension.
     */
    @ExperimentalMcpApi
    public fun removeSkill(uri: String): Boolean {
        checkNotNull(options.capabilities.extensions?.get(SKILLS_EXTENSION_ID)) {
            "Server does not support skills."
        }
        return skillRegistry.remove(uri)
    }

    // --- Internal Handlers ---
    private fun handleSubscribeResources(session: ServerSession, request: SubscribeRequest) {
        if (options.capabilities.resources?.subscribe ?: false) {
            logger.debug { "Subscribing to resources" }
            notificationService.subscribeToResourceUpdate(session, request.params.uri)
        } else {
            logger.debug { "Failed to subscribe to resources: Server does not support resources capability" }
        }
    }

    private fun handleUnsubscribeResources(session: ServerSession, request: UnsubscribeRequest) {
        if (options.capabilities.resources?.subscribe ?: false) {
            logger.debug { "Unsubscribing from resources" }
            notificationService.unsubscribeFromResourceUpdate(session, request.params.uri)
        } else {
            logger.debug { "Failed to unsubscribe from resources: Server does not support resources capability" }
        }
    }

    private fun handleListTools(): ListToolsResult {
        val toolList = tools.values.map { it.tool }
        return ListToolsResult(tools = toolList, nextCursor = null)
    }

    private suspend fun handleCallTool(
        session: ServerSession,
        request: CallToolRequest,
        requestScoped: Boolean,
    ): CallToolResult {
        val requestParams = request.params
        logger.debug { "Handling tool call request for tool: ${requestParams.name}" }

        // Check if the tool exists
        val tool = toolRegistry.get(requestParams.name) ?: run {
            logger.error { "Tool not found: ${requestParams.name}" }
            throw McpException(
                code = RPCError.ErrorCode.INVALID_PARAMS,
                message = "Tool not found: ${requestParams.name}",
            )
        }

        // Execute the tool handler and catch any errors
        return try {
            logger.trace { "Executing tool ${requestParams.name} with input: ${requestParams.arguments}" }
            tool.run {
                session.clientConnection.handler(request)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: UrlElicitationRequiredException) {
            // Surface a required URL-mode elicitation as a JSON-RPC error (-32042)
            throw e
        } catch (e: McpException) {
            // A tool that fails is a result marked isError, but a capability the client never
            // declared is a defect of the request rather than of the run — the revision answers
            // that as a JSON-RPC error, and on HTTP it is the one in-band code that is not 200.
            // The handshake revisions define no such code, so their requests keep the failed result.
            if (requestScoped && e.code == RPCError.ErrorCode.MISSING_REQUIRED_CLIENT_CAPABILITY) throw e
            logger.error(e) { "Error executing tool ${requestParams.name}" }
            CallToolResult(
                content = listOf(TextContent(text = "Error executing tool ${requestParams.name}: ${e.message}")),
                isError = true,
            )
        } catch (e: Exception) {
            logger.error(e) { "Error executing tool ${requestParams.name}" }
            CallToolResult(
                content = listOf(TextContent(text = "Error executing tool ${requestParams.name}: ${e.message}")),
                isError = true,
            )
        }
    }

    private fun handleListPrompts(): ListPromptsResult {
        logger.debug { "Handling list prompts request" }
        return ListPromptsResult(prompts = prompts.values.map { it.prompt })
    }

    private suspend fun handleGetPrompt(session: ServerSession, request: GetPromptRequest): GetPromptResult {
        val requestParams = request.params
        logger.debug { "Handling get prompt request for: ${requestParams.name}" }
        val prompt = promptRegistry.get(requestParams.name)
            ?: run {
                logger.error { "Prompt not found: ${requestParams.name}" }
                throw McpException(
                    code = RPCError.ErrorCode.INVALID_PARAMS,
                    message = "Prompt not found: ${requestParams.name}",
                )
            }
        return prompt.run {
            session.clientConnection.messageProvider(request)
        }
    }

    private fun handleListResources(): ListResourcesResult {
        logger.debug { "Handling list resources request" }
        val skillMds = skillRegistry.values.values.map { it.skillMd }
        return ListResourcesResult(resources = resources.values.map { it.resource } + skillMds)
    }

    private fun skillFile(uri: String): ResourceContents? =
        skillRegistry.values.values.firstNotNullOfOrNull { it.contentByUri[uri] }

    private suspend fun handleReadResource(session: ServerSession, request: ReadResourceRequest): ReadResourceResult {
        val uri = request.params.uri
        logger.debug { "Handling read resource request for: $uri" }

        // Priority 1: exact URI match
        resourceRegistry.get(uri)?.let { resource ->
            return resource.run { session.clientConnection.readHandler(request) }
        }
        skillFile(uri)?.let { content ->
            return ReadResourceResult(listOf(content))
        }

        // Priority 2: most-specific matching template.
        // Selection: highest score wins; on tie, fewest variables wins; on tie, registration order wins.
        val (template, matchResult) = resourceTemplateRegistry.values.values
            .mapNotNull { tmpl -> tmpl.matcher.match(uri)?.let { tmpl to it } }
            .maxWithOrNull(
                compareBy<Pair<RegisteredResourceTemplate, MatchResult>> { (_, result) -> result.score }
                    .thenByDescending { (_, result) -> result.variables.size },
            )
            ?: run {
                logger.error { "Resource not found: $uri" }
                // Reported as INVALID_PARAMS rather than the retired RESOURCE_NOT_FOUND (-32002),
                // which 2026-07-28 removed and which the reference SDKs stopped emitting on both
                // eras. The offending URI stays in the error data either way.
                throw McpException(
                    code = RPCError.ErrorCode.INVALID_PARAMS,
                    message = "Resource not found",
                    data = buildJsonObject { put("uri", uri) },
                )
            }

        logger.debug { "Matched resource template '${template.key}' for URI: $uri" }
        return template.run { session.clientConnection.readHandler(request, matchResult.variables) }
    }

    private fun handleListResourceTemplates(): ListResourceTemplatesResult {
        logger.debug { "Handling list resource templates request" }
        return ListResourceTemplatesResult(resourceTemplateRegistry.values.values.map { it.resourceTemplate })
    }

    @OptIn(ExperimentalMcpApi::class)
    private fun handleGetSkill(request: GetSkillRequest): GetSkillResult {
        val uri = request.params.uri
        val skill = skillRegistry.get(uri) ?: throw McpException(
            code = RPCError.ErrorCode.INVALID_PARAMS,
            message = "Skill not found",
            data = buildJsonObject { put("uri", uri) },
        )
        return GetSkillResult(skill.skill)
    }

    @OptIn(ExperimentalMcpApi::class)
    private fun handleReadResourceDirectory(request: ReadResourceDirectoryRequest): ReadResourceDirectoryResult {
        val uri = request.params.uri
        val children = skillRegistry.values.values.flatMap { it.childrenByDirectory[uri].orEmpty() }
        if (children.isEmpty()) {
            throw McpException(
                code = RPCError.ErrorCode.INVALID_PARAMS,
                message = "Directory not found",
                data = buildJsonObject { put("uri", uri) },
            )
        }
        return ReadResourceDirectoryResult(children.distinctBy { it.uri }.sortedBy { it.uri })
    }

    // Start the ServerSession / ClientConnection redirection section

    /** Returns the [ClientConnection] for the session identified by [sessionId]. */
    public fun clientConnection(sessionId: String): ClientConnection =
        sessionRegistry.getSession(sessionId).clientConnection

    /**
     * Triggers [ClientConnection.ping] request for session by provided [sessionId].
     * @param sessionId The session ID to ping
     */
    public suspend fun ping(sessionId: String): EmptyResult = clientConnection(sessionId).ping()

    /**
     * Triggers [ClientConnection.createMessage] request for session by provided [sessionId].
     *
     * @param sessionId The session ID to create a message.
     * @param params The parameters for creating a message.
     * @param options Optional request options.
     * @return The created message result.
     * @throws IllegalStateException If the server does not support sampling or if the request fails.
     */
    public suspend fun createMessage(
        sessionId: String,
        params: CreateMessageRequest,
        options: RequestOptions? = null,
    ): CreateMessageResult = clientConnection(sessionId).createMessage(params, options)

    /**
     * Triggers [ClientConnection.listRoots] request for session by provided [sessionId].
     *
     * @param sessionId The session ID to list roots for.
     * @param params JSON parameters for the request, usually empty.
     * @param options Optional request options.
     * @return The list of roots.
     * @throws IllegalStateException If the server or client does not support roots.
     */
    public suspend fun listRoots(
        sessionId: String,
        params: JsonObject = EmptyJsonObject,
        options: RequestOptions? = null,
    ): ListRootsResult = sessionRegistry.getSession(sessionId).listRoots(params, options)

    /**
     * Triggers [ClientConnection.createElicitation] request for session by provided [sessionId].
     *
     * @param sessionId The session ID to create elicitation for.
     * @param message The elicitation message.
     * @param requestedSchema The requested schema for the elicitation.
     * @param options Optional request options.
     * @return The created elicitation result.
     * @throws IllegalStateException If the server does not support elicitation or if the request fails.
     */
    public suspend fun createElicitation(
        sessionId: String,
        message: String,
        requestedSchema: ElicitRequestParams.RequestedSchema,
        options: RequestOptions? = null,
    ): ElicitResult = clientConnection(sessionId).createElicitation(
        message = message,
        requestedSchema = requestedSchema,
        options = options,
    )

    /**
     * Triggers URL mode [ClientConnection.createElicitation] request for session by provided [sessionId].
     *
     * @param sessionId The session ID to create elicitation for.
     * @param message The message explaining why the interaction is needed.
     * @param elicitationId A unique identifier for the elicitation.
     * @param url The URL that the user should navigate to.
     * @param options Optional request options.
     * @return The created elicitation result.
     * @throws IllegalStateException If the server does not support elicitation or if the request fails.
     */
    public suspend fun createElicitation(
        sessionId: String,
        message: String,
        elicitationId: String,
        url: String,
        options: RequestOptions? = null,
    ): ElicitResult = clientConnection(sessionId).createElicitation(
        message = message,
        elicitationId = elicitationId,
        url = url,
        options = options,
    )

    /**
     * Triggers [ClientConnection.sendLoggingMessage] for session by provided [sessionId].
     *
     * @param sessionId The session ID to send the logging message to.
     * @param notification The logging message notification.
     */
    public suspend fun sendLoggingMessage(sessionId: String, notification: LoggingMessageNotification) {
        clientConnection(sessionId).sendLoggingMessage(notification)
    }

    /**
     * Triggers [ClientConnection.sendResourceUpdated] for session by provided [sessionId].
     *
     * @param sessionId The session ID to send the resource updated notification to.
     * @param notification Details of the updated resource.
     */
    public suspend fun sendResourceUpdated(sessionId: String, notification: ResourceUpdatedNotification) {
        clientConnection(sessionId).sendResourceUpdated(notification)
    }

    /**
     * Triggers [ClientConnection.sendResourceListChanged] for session by provided [sessionId].
     *
     * @param sessionId The session ID to send the resource list changed notification to.
     */
    public suspend fun sendResourceListChanged(sessionId: String) {
        clientConnection(sessionId).sendResourceListChanged()
    }

    /**
     * Triggers [ClientConnection.sendToolListChanged] for session by provided [sessionId].
     *
     * @param sessionId The session ID to send the tool list changed notification to.
     */
    public suspend fun sendToolListChanged(sessionId: String) {
        clientConnection(sessionId).sendToolListChanged()
    }

    /**
     * Triggers [ClientConnection.sendPromptListChanged] for session by provided [sessionId].
     *
     * @param sessionId The session ID to send the prompt list changed notification to.
     */
    public suspend fun sendPromptListChanged(sessionId: String) {
        clientConnection(sessionId).sendPromptListChanged()
    }

    /**
     * Triggers [ClientConnection.sendElicitationComplete] for session by provided [sessionId].
     *
     * @param sessionId The session ID to send the elicitation complete notification to.
     * @param notification Details of the completed elicitation.
     */
    public suspend fun sendElicitationComplete(sessionId: String, notification: ElicitationCompleteNotification) {
        clientConnection(sessionId).sendElicitationComplete(notification)
    }
    // End the ServerSession / ClientConnection redirection section

    // Start the notification handling section

    /**
     * Registers a notification [handler] for the given [method] on all active sessions.
     *
     * Sessions created later do not get this handler. To also cover them, and to know which session
     * a notification came from, use the `setNotificationHandler` overload whose handler receives the
     * [ServerSession]. This call replaces a handler registered for [method] through that overload.
     */
    public fun <T : Notification> setNotificationHandler(method: Method, handler: (notification: T) -> Deferred<Unit>) {
        sessionNotificationHandlers.update { it.remove(method.value) }
        sessions.forEach { (_, session) ->
            session.setNotificationHandler(method, handler)
        }
    }

    /**
     * Registers a notification [handler] for the given [method] on all active sessions and on every
     * session created afterwards.
     *
     * The [handler] receives the session the notification arrived on, so it can respond per session,
     * for example by calling [ServerSession.listRoots] when the client sends `notifications/roots/list_changed`.
     * A new session gets the handler before it connects to its transport, so no notification can
     * arrive on it before the handler is in place.
     *
     * Registering a handler for the same [method] again replaces the previous one.
     * [removeNotificationHandler] removes it from the active sessions and stops it being added to new ones.
     *
     * @param method The notification method to handle.
     * @param handler The handler, receiving the session the notification arrived on and the notification.
     */
    public fun <T : Notification> setNotificationHandler(
        method: Method,
        handler: (session: ServerSession, notification: T) -> Deferred<Unit>,
    ) {
        val install: (ServerSession) -> Unit = { session ->
            session.setNotificationHandler<T>(method) { notification -> handler(session, notification) }
        }
        sessionNotificationHandlers.update { it.put(method.value, install) }
        sessions.forEach { (_, session) -> install(session) }
    }

    /**
     * Removes the notification handler for the given [method] from all active sessions.
     *
     * A handler registered through the session-aware `setNotificationHandler` overload is also no
     * longer added to sessions created afterwards.
     */
    public fun removeNotificationHandler(method: Method) {
        sessionNotificationHandlers.update { it.remove(method.value) }
        sessions.forEach { (_, session) ->
            session.removeNotificationHandler(method)
        }
    }

    /** Registers a notification [handler] for the given [method] on a specific session. */
    public fun <T : Notification> setNotificationHandler(
        sessionId: String,
        method: Method,
        handler: (notification: T) -> Deferred<Unit>,
    ) {
        sessionRegistry.getSessionOrNull(sessionId)?.setNotificationHandler(method, handler)
    }

    /** Removes the notification handler for the given [method] from a specific session. */
    public fun removeNotificationHandler(sessionId: String, method: Method) {
        sessionRegistry.getSessionOrNull(sessionId)?.removeNotificationHandler(method)
    }
    // End the notification handling section

    override fun toString(): String {
        val name = this::class.simpleName ?: "Server"
        return "$name(serverInfo=${serverInfo.name}@${serverInfo.version}, sessions=${sessions.size})"
    }
}

@OptIn(ExperimentalMcpApi::class)
private val RequestHandlerExtra.isRequestScoped: Boolean get() = envelope != null
