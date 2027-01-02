package io.modelcontextprotocol.kotlin.sdk.server

import io.ktor.http.BadContentTypeFormatException
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.parseHeaderValue
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.contentType
import io.ktor.server.request.header
import io.ktor.server.request.httpMethod
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.sse.ServerSSESession
import io.ktor.util.AttributeKey
import io.ktor.util.collections.ConcurrentMap
import io.modelcontextprotocol.kotlin.sdk.shared.AbstractTransport
import io.modelcontextprotocol.kotlin.sdk.shared.TransportSendOptions
import io.modelcontextprotocol.kotlin.sdk.types.CancelledNotificationParams
import io.modelcontextprotocol.kotlin.sdk.types.DEFAULT_NEGOTIATED_PROTOCOL_VERSION
import io.modelcontextprotocol.kotlin.sdk.types.HANDSHAKE_PROTOCOL_VERSIONS
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCEmptyMessage
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCError
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCMessage
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCNotification
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCRequest
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCResponse
import io.modelcontextprotocol.kotlin.sdk.types.McpJson
import io.modelcontextprotocol.kotlin.sdk.types.Method
import io.modelcontextprotocol.kotlin.sdk.types.RPCError
import io.modelcontextprotocol.kotlin.sdk.types.RPCError.ErrorCode.REQUEST_TIMEOUT
import io.modelcontextprotocol.kotlin.sdk.types.RequestId
import io.modelcontextprotocol.kotlin.sdk.types.isVersionAtLeast
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

internal const val MCP_SESSION_ID_HEADER = "mcp-session-id"

/** The request body, already read by an entry that had to classify it before routing. */
internal val PRE_READ_BODY: AttributeKey<String> = AttributeKey("mcp-pre-read-body")
private const val MCP_PROTOCOL_VERSION_HEADER = "mcp-protocol-version"
private const val MCP_RESUMPTION_TOKEN_HEADER = "Last-Event-ID"
private const val MIN_PRIMING_EVENT_PROTOCOL_VERSION = "2025-11-25"
private const val MAX_INITIALIZE_SIZE = 32 * 1024
private const val JSON_VALUE_OVERHEAD = 256L

/** How long closing an SSE session may wait on a slow client before giving up. */
private val SSE_SESSION_CLOSE_TIMEOUT: Duration = 1.seconds

private const val MAX_BATCH_SIZE = 100

/**
 * A holder for an active request call.
 * If [StreamableHttpServerTransport.Configuration.enableJsonResponse] is true, the session is null.
 * Otherwise, the session is not null.
 */
private class SessionContext(session: ServerSSESession?, val call: ApplicationCall) {
    /** Null only for a reserved standalone stream whose SSE session is not attached yet. */
    var session: ServerSSESession? = session
        private set

    /** Completed when the transport drops this stream; the GET handler waits on it. */
    val released: CompletableDeferred<Unit> = CompletableDeferred()

    /** Serializes standalone-stream emits with [attach], so messages held back by a reservation stay in order. */
    private val gate = Mutex()
    private val held = mutableListOf<JSONRPCMessage>()

    /** Emits [message] through [emit], or holds it back until [attach] if no SSE session is attached yet. */
    suspend fun deliver(message: JSONRPCMessage, emit: suspend (ServerSSESession?) -> Unit) = gate.withLock {
        if (session == null) {
            // A reservation whose handler never ran must not grow without bound: drop like a send with no stream.
            if (held.size < MAX_HELD_MESSAGES) held += message
        } else {
            emit(session)
        }
    }

    /** Attaches the SSE session, then replays what was held back before any later [deliver] can run. */
    suspend fun attach(
        sseSession: ServerSSESession,
        first: suspend () -> Unit,
        emit: suspend (JSONRPCMessage) -> Unit,
    ) = gate.withLock {
        session = sseSession
        first()
        held.forEach { emit(it) }
        held.clear()
    }
}

private const val MAX_HELD_MESSAGES = 1_000

/** The standalone stream a GET request reserved before the SSE response started, claimed by its handler. */
private val ReservedStandaloneStream = AttributeKey<ReservedStandalone>("McpReservedStandaloneStream")

private class ReservedStandalone(val stream: SessionContext, val release: () -> Unit)

/**
 * Drops the stream this GET reserved if its handler is done without having attached it (it returned early or
 * failed), so that it neither keeps holding messages back nor the slot of the standalone stream.
 */
internal fun ApplicationCall.releaseReservedStandaloneStream() {
    attributes.getOrNull(ReservedStandaloneStream)?.release?.invoke()
}

/** Why a POST was not registered. */
private sealed interface PostRefusal {
    data object TransportClosed : PostRefusal

    class ReusedId(val id: RequestId) : PostRefusal
}

/** The requests of one POST; in JSON-response mode a cancelled request counts as settled, as it is never answered. */
private class StreamRequests(val ids: List<RequestId>) {
    private val responses: MutableMap<RequestId, JSONRPCMessage> = HashMap()
    private val settled: MutableSet<RequestId> = HashSet()

    val allSettled: Boolean get() = settled.size == ids.size

    fun settle(id: RequestId, response: JSONRPCMessage?) {
        if (response != null) responses[id] = response
        settled += id
    }

    fun responsesInOrder(): List<JSONRPCMessage> = ids.mapNotNull(responses::get)
}

/**
 * Server transport for Streamable HTTP: this implements the MCP Streamable HTTP transport specification.
 * It supports both SSE streaming and direct HTTP responses.
 *
 * In stateful mode:
 * - Session ID is generated and included in response headers
 * - Session ID is always included in initialization responses
 * - Requests with invalid session IDs are rejected with 404 Not Found
 * - Non-initialization requests without a session ID are rejected with 400 Bad Request
 * - State is maintained in-memory (connections, message history)
 *
 * In stateless mode:
 * - No Session ID is included in any responses
 * - No session validation is performed
 *
 * @param configuration Transport configuration. See [Configuration] for available options.
 */
@OptIn(ExperimentalUuidApi::class, ExperimentalAtomicApi::class)
public class StreamableHttpServerTransport(private val configuration: Configuration) : AbstractTransport() {

    @Deprecated("Use default constructor with explicit Configuration()", level = DeprecationLevel.ERROR)
    public constructor() : this(configuration = Configuration())

    /**
     * Secondary constructor for `StreamableHttpServerTransport` that simplifies initialization by directly taking the
     * configurable parameters without requiring a `Configuration` instance.
     *
     * @param enableJsonResponse Determines whether the server should return JSON responses.
     *          Defaults to `false`.
     * @param enableDnsRebindingProtection Enables DNS rebinding protection.
     *          Defaults to `false`.
     * @param allowedHosts A list of hosts allowed for server communication.
     *          Defaults to `null`, allowing all hosts.
     * @param allowedOrigins A list of allowed origins for CORS (Cross-Origin Resource Sharing).
     *          Defaults to `null`, allowing all origins.
     * @param eventStore The `EventStore` instance for handling resumable events.
     *          Defaults to `null`, disabling resumability.
     * @param retryIntervalMillis Retry interval in milliseconds for event handling or reconnection attempts.
     *          Defaults to `null`.
     */
    @Deprecated(
        "Use constructor with Configuration: StreamableHttpServerTransport(Configuration(enableJsonResponse = ...))",
        replaceWith = ReplaceWith(
            "StreamableHttpServerTransport(Configuration(enableJsonResponse = enableJsonResponse, enableDnsRebindingProtection = enableDnsRebindingProtection, allowedHosts = allowedHosts, allowedOrigins = allowedOrigins, eventStore = eventStore, retryIntervalMillis = retryIntervalMillis))",
        ),
        level = DeprecationLevel.ERROR,
    )
    public constructor(
        enableJsonResponse: Boolean = false,
        enableDnsRebindingProtection: Boolean = false,
        allowedHosts: List<String>? = null,
        allowedOrigins: List<String>? = null,
        eventStore: EventStore? = null,
        retryIntervalMillis: Long? = null,
    ) : this(
        Configuration(
            enableJsonResponse = enableJsonResponse,
            enableDnsRebindingProtection = enableDnsRebindingProtection,
            allowedHosts = allowedHosts,
            allowedOrigins = allowedOrigins,
            eventStore = eventStore,
            retryInterval = retryIntervalMillis?.milliseconds,
        ),
    )

    /**
     * Configuration options for [StreamableHttpServerTransport].
     *
     * @property enableJsonResponse when `true`, returns direct JSON responses instead of SSE streams
     * @property enableDnsRebindingProtection enables DNS rebinding protection
     * @property allowedHosts list of hosts allowed for server communication, or `null` to allow all
     * @property allowedOrigins list of allowed CORS origins, or `null` to allow all
     * @property eventStore store for resumable events, or `null` to disable resumability
     * @property retryInterval retry interval for SSE reconnection attempts
     * @property maxRequestBodySize Maximum allowed size (in bytes) for incoming request bodies.
     * Defaults to 4 MB (4,194,304 bytes).
     */
    public class Configuration(
        public val enableJsonResponse: Boolean = false,
        @Deprecated(
            message = "Use install(DnsRebindingProtection) on your Ktor route instead",
            level = DeprecationLevel.ERROR,
        )
        public val enableDnsRebindingProtection: Boolean = false,
        @Deprecated(
            message = "Use install(DnsRebindingProtection) on your Ktor route instead",
            level = DeprecationLevel.ERROR,
        )
        public val allowedHosts: List<String>? = null,
        @Deprecated(
            message = "Use install(DnsRebindingProtection) on your Ktor route instead",
            level = DeprecationLevel.ERROR,
        )
        public val allowedOrigins: List<String>? = null,
        public val eventStore: EventStore? = null,
        public val retryInterval: Duration? = null,
        public val maxRequestBodySize: Long = DEFAULT_MAX_REQUEST_BODY_SIZE,
    ) {
        init {
            require(maxRequestBodySize > 0) {
                "maxRequestBodySize must be greater than 0"
            }
        }
    }

    /** Session identifier assigned after initialization in stateful mode, or `null` in stateless mode. */
    public var sessionId: String? = null
        private set

    private var sessionIdGenerator: (() -> String)? = { Uuid.random().toString() }
    private var onSessionInitialized: ((sessionId: String) -> Unit)? = null
    private var onSessionClosed: ((sessionId: String) -> Unit)? = null

    private val started: AtomicBoolean = AtomicBoolean(false)
    private val initialized: AtomicBoolean = AtomicBoolean(false)

    private val streamsMapping: ConcurrentMap<String, SessionContext> = ConcurrentMap()
    private val requestToStreamMapping: ConcurrentMap<RequestId, String> = ConcurrentMap()

    /** Each in-flight POST's requests by stream id, so settling one never scans the requests of the session. */
    private val streamRequests: ConcurrentMap<String, StreamRequests> = ConcurrentMap()

    /**
     * JSON-response mode only: one entry per in-flight POST, completed by [send] with the collected
     * responses once every request delivered by that POST has been answered. [handlePostRequest]
     * awaits it so the HTTP exchange stays open while handlers run concurrently.
     */
    private val pendingJsonResponses: ConcurrentMap<String, CompletableDeferred<List<JSONRPCMessage>>> = ConcurrentMap()

    private val sessionMutex = Mutex()
    private val streamMutex = Mutex()

    /** Set by [close]; later requests are refused. */
    private val closed: AtomicBoolean = AtomicBoolean(false)

    /** Starts every stream id this transport gives the event store, so that a replay can refuse other sessions'. */
    private val streamIdPrefix: String = Uuid.random().toString()
    private val standaloneStreamId: String = "${streamIdPrefix}_GET_stream"

    /**
     * Function that generates a session ID for the transport.
     * The session ID SHOULD be globally unique and cryptographically secure
     * (e.g., a securely generated UUID, a JWT, or a cryptographic hash)
     *
     * Set undefined to disable session management.
     */
    public fun setSessionIdGenerator(block: (() -> String)?) {
        sessionIdGenerator = block
    }

    /**
     * A callback for session initialization events
     * This is called when the server initializes a new session.
     * Useful in cases when you need to register multiple mcp sessions
     * and need to keep track of them.
     */
    public fun setOnSessionInitialized(block: ((String) -> Unit)?) {
        onSessionInitialized = block
    }

    /**
     * A callback for session close events
     * This is called when the server closes a session due to a DELETE request.
     * Useful in cases when you need to clean up resources associated with the session.
     * Note that this is different from the transport closing, if you are handling
     * HTTP requests from multiple nodes you might want to close each
     * StreamableHTTPServerTransport after a request is completed while still keeping the
     * session open/running.
     */
    public fun setOnSessionClosed(block: ((String) -> Unit)?) {
        onSessionClosed = block
    }

    override suspend fun start() {
        check(started.compareAndSet(expectedValue = false, newValue = true)) {
            "StreamableHttpServerTransport already started! If using Server class, " +
                "note that connect() calls start() automatically."
        }
    }

    override suspend fun send(message: JSONRPCMessage, options: TransportSendOptions?) {
        val responseRequestId: RequestId? = when (message) {
            is JSONRPCResponse -> message.id
            is JSONRPCError -> message.id
            else -> null
        }
        val routingRequestId = responseRequestId ?: options?.relatedRequestId

        // Standalone SSE stream
        if (routingRequestId == null) {
            require(message !is JSONRPCResponse && message !is JSONRPCError) {
                "Cannot send a response on a standalone SSE stream unless resuming a previous client request"
            }
            sendOnStandaloneStream(message)
            return
        }

        val isTerminated = message is JSONRPCResponse || message is JSONRPCError

        // In JSON mode request-related notifications have no per-request SSE stream. Route them to the
        // standalone GET stream before the lookup below, so a notification for an already-retired
        // request is delivered there instead of becoming a spurious error.
        if (configuration.enableJsonResponse && !isTerminated) {
            sendOnStandaloneStream(message)
            return
        }

        val streamId = requestToStreamMapping[routingRequestId]
        if (streamId == null) {
            // Request already retired (completed, cancelled, or the JSON POST disconnected). In JSON
            // mode a late terminal response is undeliverable and dropped. In SSE mode an unknown id
            // is a real routing error.
            if (configuration.enableJsonResponse) return
            error("No connection established for request id $routingRequestId")
        }
        val activeStream = streamsMapping[streamId]

        if (!configuration.enableJsonResponse) {
            activeStream?.let { stream ->
                emitOnStream(streamId, stream.session, message)
            }
            if (!isTerminated) return
        }

        streamMutex.withLock {
            // The request may have been retired (disconnect or cancellation cleanup) since the lookup above.
            if (requestToStreamMapping[routingRequestId] != streamId) return
            val requests = streamRequests[streamId] ?: return
            // Handlers may respond concurrently; only the sender that settles the last request retires them.
            requests.settle(routingRequestId, message.takeIf { configuration.enableJsonResponse })
            if (!requests.allSettled) return
            retireSettledRequests(streamId, requests)
        }
        // Every response is out, so end the stream; outside the lock, as closing can wait on a slow client.
        if (!configuration.enableJsonResponse) activeStream?.session?.closeQuietly()
    }

    /** Retires a POST whose requests are all settled and, in JSON-response mode, completes its HTTP exchange. */
    private fun retireSettledRequests(streamId: String, requests: StreamRequests) {
        cleanUpRequests(requests.ids, streamId)
        // No pending POST means it was already retired (disconnect or cancellation): the responses are dropped.
        pendingJsonResponses.remove(streamId)?.complete(requests.responsesInOrder())
    }

    /** Retires [ids] that are still routed to [streamId], leaving any later request that reused an id alone. */
    private fun cleanUpRequests(ids: Collection<RequestId>, streamId: String) {
        streamRequests.remove(streamId)
        ids.forEach { requestToStreamMapping.remove(it, streamId) }
    }

    /**
     * Scans a delivered POST body for `notifications/cancelled` and retires each referenced request
     * that is awaiting on a JSON-mode POST. No-op unless [Configuration.enableJsonResponse].
     */
    private suspend fun retireCancelledJsonRequests(messages: List<JSONRPCMessage>) {
        if (!configuration.enableJsonResponse) return
        val cancelledIds = messages.asSequence()
            .filterIsInstance<JSONRPCNotification>()
            .filter { it.method == Method.Defined.NotificationsCancelled.value }
            .mapNotNull { notification ->
                val params = notification.params ?: return@mapNotNull null
                runCatching {
                    McpJson.decodeFromJsonElement<CancelledNotificationParams>(params).requestId
                }.getOrNull()
            }
            .toList()
        cancelledIds.forEach { retireCancelledJsonRequest(it) }
    }

    /**
     * Marks a request cancelled by the peer as settled without a response and completes its POST once
     * every request that POST delivered is settled (answered or cancelled). Without this, a cancelled
     * request leaves the POST awaiting a response that, by design, is never sent.
     */
    private suspend fun retireCancelledJsonRequest(requestId: RequestId) {
        streamMutex.withLock {
            val streamId = requestToStreamMapping[requestId] ?: return
            val requests = streamRequests[streamId] ?: return
            requests.settle(requestId, response = null)
            if (requests.allSettled) retireSettledRequests(streamId, requests)
        }
    }

    override suspend fun close() {
        withContext(NonCancellable) {
            val streams = streamMutex.withLock {
                closed.store(true)
                val contexts = streamsMapping.values.toList()
                streamsMapping.clear()
                requestToStreamMapping.clear()
                streamRequests.clear()
                // Release any POST calls suspended awaiting JSON responses.
                pendingJsonResponses.values.forEach { it.cancel() }
                pendingJsonResponses.clear()
                contexts
            }
            // Closing an SSE session can wait on a slow client, so it happens outside the lock, bounded, and after
            // the close callbacks, which cancel the server's own pending sends.
            streams.forEach { it.released.complete(Unit) }
            invokeOnCloseCallback()
            streams.forEach { it.session?.closeQuietly() }
        }
    }

    /**
     * Handles an incoming HTTP request, whether GET, POST or DELETE.
     *
     * **Note:** this method does not perform DNS rebinding protection on its own.
     * When using this transport outside the [mcpStreamableHttp] / [mcpStatelessStreamableHttp]
     * DSL, install the [DnsRebindingProtection] plugin on your Ktor route
     * (or apply equivalent middleware) to validate `Host` / `Origin` headers.
     */
    public suspend fun handleRequest(session: ServerSSESession?, call: ApplicationCall) {
        validateHeaders(call)?.let { reason ->
            call.reject(HttpStatusCode.Forbidden, RPCError.ErrorCode.CONNECTION_CLOSED, reason)
            _onError(Error(reason))
            return
        }

        when (call.request.httpMethod) {
            HttpMethod.Post -> handlePostRequest(session, call)

            HttpMethod.Get -> handleGetRequest(session, call)

            HttpMethod.Delete -> handleDeleteRequest(call)

            else -> call.run {
                response.header(HttpHeaders.Allow, "GET, POST, DELETE")
                reject(HttpStatusCode.MethodNotAllowed, RPCError.ErrorCode.CONNECTION_CLOSED, "Method not allowed.")
            }
        }
    }

    /**
     * Handles POST requests containing JSON-RPC messages.
     *
     * In JSON-response mode this suspends until a response has been produced for every request in
     * the POST body, then completes the HTTP exchange with the collected JSON (a single object for
     * one request, an array for a batch). Bodies without requests are acknowledged with 202
     * immediately. In SSE mode the responses are emitted onto the per-request SSE stream instead.
     */
    public suspend fun handlePostRequest(session: ServerSSESession?, call: ApplicationCall) {
        try {
            if (!configuration.enableJsonResponse && session == null) {
                error("Server session can't be null for SSE responses")
            }

            if (call.rejectUnsupportedPostMediaTypes()) return

            val messages = parseBody(call) ?: return
            val initializationRequest = messages.filterIsInstance<JSONRPCRequest>().firstOrNull {
                it.method == Method.Defined.Initialize.value
            }
            val isInitializationRequest = initializationRequest != null

            if (isInitializationRequest) {
                if (initialized.load() && sessionId != null) {
                    call.reject(
                        HttpStatusCode.BadRequest,
                        RPCError.ErrorCode.INVALID_REQUEST,
                        "Invalid Request: Server already initialized",
                        initializationRequest.id,
                    )
                    return
                }
                if (!validateProtocolVersion(call, initializationRequest.id)) return
                if (messages.size > 1) {
                    call.reject(
                        HttpStatusCode.BadRequest,
                        RPCError.ErrorCode.INVALID_REQUEST,
                        "Invalid Request: Only one initialization request is allowed",
                        initializationRequest.id,
                    )
                    return
                }
                val size = initializationRequest.params?.estimatedSize() ?: 0
                if (size > MAX_INITIALIZE_SIZE) {
                    call.reject(
                        HttpStatusCode.PayloadTooLarge,
                        RPCError.ErrorCode.INVALID_REQUEST,
                        "Invalid Request: initialize parameters are too large",
                        initializationRequest.id,
                    )
                    return
                }

                sessionMutex.withLock {
                    if (sessionId != null) return@withLock
                    sessionId = sessionIdGenerator?.invoke()
                    initialized.store(true)
                    sessionId?.let { onSessionInitialized?.invoke(it) }
                }
            } else {
                val requestId = messages.filterIsInstance<JSONRPCRequest>().firstOrNull()?.id
                if (!validateSession(call, requestId) || !validateProtocolVersion(call, requestId)) return
            }

            val hasRequest = messages.any { it is JSONRPCRequest }
            if (!hasRequest) {
                call.respond(HttpStatusCode.Accepted)
                messages.forEach { message -> _onMessage(message) }
                // A cancellation may target a request still awaiting delivery on a JSON-mode POST;
                // retire it so that POST completes instead of waiting for a response that never comes.
                retireCancelledJsonRequests(messages)
                return
            }

            // Extract protocol version for priming event decision.
            // For initialize requests, get from request params.
            // For other requests, get from header (already validated).
            val clientProtocolVersion = if (isInitializationRequest) {
                (initializationRequest.params as? JsonObject)?.get("protocolVersion")
                    ?.let { McpJson.decodeFromJsonElement<String>(it) }
                    ?: DEFAULT_NEGOTIATED_PROTOCOL_VERSION
            } else {
                call.request.header(MCP_PROTOCOL_VERSION_HEADER) ?: DEFAULT_NEGOTIATED_PROTOCOL_VERSION
            }

            val streamId = "$streamIdPrefix-${Uuid.random()}"
            if (!configuration.enableJsonResponse) {
                call.appendSseHeaders()
                flushSse(session) // flush headers immediately
                maybeSendPrimingEvent(streamId, session, clientProtocolVersion)
            }

            val pendingPost = if (configuration.enableJsonResponse) {
                CompletableDeferred<List<JSONRPCMessage>>()
            } else {
                null
            }

            val requestIds = messages.filterIsInstance<JSONRPCRequest>().map { it.id }
            val refusal = streamMutex.withLock {
                // close() may have run since validateSession.
                if (closed.load()) return@withLock PostRefusal.TransportClosed
                // MCP forbids reusing a request id in a session: a reused in-flight id would take its response.
                val seen = HashSet<RequestId>()
                val reusedId = requestIds.firstOrNull { !seen.add(it) || it in requestToStreamMapping }
                if (reusedId != null) return@withLock PostRefusal.ReusedId(reusedId)
                streamsMapping[streamId] = SessionContext(session, call)
                requestIds.forEach { requestToStreamMapping[it] = streamId }
                streamRequests[streamId] = StreamRequests(requestIds)
                pendingPost?.let { pendingJsonResponses[streamId] = it }
                null
            }
            if (refusal != null) {
                // An SSE response has already started, so only a JSON one can still carry the error.
                if (pendingPost == null) return
                when (refusal) {
                    PostRefusal.TransportClosed -> call.rejectSessionNotFound(requestIds.firstOrNull())

                    is PostRefusal.ReusedId -> call.reject(
                        HttpStatusCode.BadRequest,
                        RPCError.ErrorCode.INVALID_REQUEST,
                        "Invalid Request: Request id is already in use",
                        refusal.id,
                    )
                }
                return
            }
            call.coroutineContext.job.invokeOnCompletion { streamsMapping.remove(streamId) }

            if (pendingPost == null) {
                // SSE mode: responses are emitted onto this call's SSE stream by send().
                messages.forEach { message -> _onMessage(message) }
                return
            }

            // JSON-response mode. Handlers may run concurrently, so returning from delivery no longer
            // implies the responses were produced. Suspend until send() has collected a response for
            // every request in this POST. A client disconnect or transport close cancels this call.
            try {
                messages.forEach { message -> _onMessage(message) }
                retireCancelledJsonRequests(messages)
                val responses = pendingPost.await()
                sessionId?.let { call.response.header(MCP_SESSION_ID_HEADER, it) }
                if (responses.isEmpty()) {
                    // Every request in this POST was cancelled before producing a response; there is
                    // nothing to return, so acknowledge with 202 rather than an empty JSON body.
                    call.respond(HttpStatusCode.Accepted)
                } else {
                    call.response.header(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                    val payload = if (responses.size == 1) responses.first() else responses
                    call.respond(payload)
                }
            } finally {
                // On cancellation or failure, retire this POST's ids so a late response is dropped
                // quietly at the send() boundary instead of leaking mappings. Idempotent no-ops on
                // the success path (send() or retirement already cleaned up).
                pendingJsonResponses.remove(streamId)
                pendingPost.cancel()
                cleanUpRequests(requestIds, streamId)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            call.reject(
                HttpStatusCode.BadRequest,
                RPCError.ErrorCode.PARSE_ERROR,
                "Parse error: ${e.message}",
            )
            _onError(e)
        }
    }

    /** Handles an HTTP GET request by establishing a standalone SSE stream for server-initiated notifications. */
    public suspend fun handleGetRequest(session: ServerSSESession?, call: ApplicationCall) {
        // NOTE: enableJsonResponse only controls how POST responses are delivered (JSON vs. SSE).
        // The standalone GET SSE stream is always supported — it is the only channel available
        // for server-to-client notifications when enableJsonResponse = true.
        val sseSession = session ?: error("Server session can't be null for streaming GET requests")

        if (!call.validateAcceptsEventStream()) return
        if (!validateSession(call) || !validateProtocolVersion(call)) return

        configuration.eventStore?.let { store ->
            call.request.header(MCP_RESUMPTION_TOKEN_HEADER)?.let { lastEventId ->
                replayEvents(store, lastEventId, sseSession)
                return
            }
        }

        // Normally reserved by the route before the response started; other embedders reserve it here.
        // Registration precedes the first write: the client may open the next stream as soon as it sees an event.
        val newContext = call.attributes.getOrNull(ReservedStandaloneStream)?.stream ?: reserve(call) ?: return
        val clientProtocolVersion =
            call.request.header(MCP_PROTOCOL_VERSION_HEADER) ?: DEFAULT_NEGOTIATED_PROTOCOL_VERSION
        // Keep the stream open until the client leaves, a newer GET replaces it, or the transport closes.
        try {
            // SSE headers (Content-Type, Cache-Control, Connection) are already set by the framework's SSE handler
            flushSse(sseSession)
            newContext.attach(
                sseSession,
                first = { maybeSendPrimingEvent(standaloneStreamId, sseSession, clientProtocolVersion) },
                emit = { emitOnStream(standaloneStreamId, sseSession, it) },
            )
            newContext.released.await()
        } finally {
            // Atomic compare-and-remove — only evict our own entry, not a replacement's.
            streamsMapping.remove(standaloneStreamId, newContext)
        }
    }

    /** Handles an HTTP DELETE request by closing the session and the transport. */
    public suspend fun handleDeleteRequest(call: ApplicationCall) {
        if (!validateSession(call) || !validateProtocolVersion(call)) return
        sessionId?.let { onSessionClosed?.invoke(it) }
        close()
        call.respond(HttpStatusCode.OK)
    }

    /**
     * Closes the SSE stream associated with the given [requestId], prompting the client to reconnect.
     * Useful for implementing polling behavior for long-running operations.
     */
    public suspend fun closeSseStream(requestId: RequestId) {
        if (configuration.enableJsonResponse) return
        val streamId = requestToStreamMapping[requestId] ?: return
        val sessionContext = streamsMapping[streamId] ?: return

        withContext(NonCancellable) {
            try {
                sessionContext.session?.close()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _onError(e)
            } finally {
                streamsMapping.remove(streamId)
            }
        }
    }

    private suspend fun replayEvents(store: EventStore, lastEventId: String, session: ServerSSESession) {
        val call: ApplicationCall = session.call

        try {
            val streamId = store.getStreamIdForEventId(lastEventId)
                ?.takeIf { sessionIdGenerator == null || it.startsWith(streamIdPrefix) }
                ?: run {
                    call.reject(
                        HttpStatusCode.BadRequest,
                        RPCError.ErrorCode.CONNECTION_CLOSED,
                        "Invalid event ID format",
                    )
                    return
                }

            if (streamId in streamsMapping) {
                call.reject(
                    HttpStatusCode.Conflict,
                    RPCError.ErrorCode.CONNECTION_CLOSED,
                    "Conflict: Stream already has an active connection",
                )
                return
            }

            // SSE headers are already set by the framework's SSE handler.
            flushSse(session)

            store.replayEventsAfter(lastEventId) { eventId, message ->
                try {
                    session.send(
                        event = "message",
                        id = eventId,
                        data = McpJson.encodeToString(message),
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    _onError(IllegalStateException("Failed to replay event: ${e.message}", e))
                }
            }

            streamsMapping[streamId] = SessionContext(session, call)

            session.coroutineContext.job.invokeOnCompletion { throwable ->
                streamsMapping.remove(streamId)
                if (throwable != null && throwable !is CancellationException) _onError(throwable)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _onError(e)
        }
    }

    private suspend fun validateSession(call: ApplicationCall, id: RequestId? = null): Boolean {
        if (sessionIdGenerator == null) return true

        if (!initialized.load()) {
            call.reject(
                HttpStatusCode.BadRequest,
                RPCError.ErrorCode.CONNECTION_CLOSED,
                "Bad Request: Server not initialized",
                id,
            )
            return false
        }

        val headerId = call.request.header(MCP_SESSION_ID_HEADER)

        if (headerId == null) {
            call.reject(
                HttpStatusCode.BadRequest,
                RPCError.ErrorCode.CONNECTION_CLOSED,
                "Bad Request: Mcp-Session-Id header is required",
                id,
            )
            return false
        }

        // A closed transport's session has ended, and the spec requires 404 for it.
        if (headerId != sessionId || closed.load()) {
            call.rejectSessionNotFound(id)
            return false
        }
        return true
    }

    internal suspend fun validateProtocolVersion(call: ApplicationCall, id: RequestId? = null): Boolean {
        val versions = call.request.headers.getAll(MCP_PROTOCOL_VERSION_HEADER).orEmpty()

        return when {
            HANDSHAKE_PROTOCOL_VERSIONS.containsAll(versions) -> true

            versions.size > 1 -> {
                call.reject(
                    HttpStatusCode.BadRequest,
                    RPCError.ErrorCode.HEADER_MISMATCH,
                    "Bad Request: MCP-Protocol-Version appears more than once",
                    id,
                )
                false
            }

            else -> {
                call.reject(
                    HttpStatusCode.BadRequest,
                    RPCError.ErrorCode.CONNECTION_CLOSED,
                    "Bad Request: Unsupported protocol version (supported versions: ${
                        HANDSHAKE_PROTOCOL_VERSIONS.joinToString(
                            ", ",
                        )
                    })",
                    id,
                )
                false
            }
        }
    }

    @Suppress("DEPRECATION_ERROR")
    private fun validateHeaders(call: ApplicationCall): String? {
        if (!configuration.enableDnsRebindingProtection) return null

        configuration.allowedHosts?.let { hosts ->
            val hostHeader = call.request.headers[HttpHeaders.Host]
            val hostname = hostHeader?.let { extractHostname(it) }?.lowercase()
            val allowedHostsLowercase = hosts.map {
                extractHostname(it)?.lowercase() ?: it.lowercase()
            }

            if (hostname == null || hostname !in allowedHostsLowercase) {
                return "Invalid Host header: $hostHeader"
            }
        }

        configuration.allowedOrigins?.let { origins ->
            val originHeader = call.request.headers[HttpHeaders.Origin]?.lowercase()
            val allowedOriginsLowercase = origins.map { it.lowercase() }

            // Allow requests without Origin (non-browser clients cannot perform DNS rebinding)
            if (originHeader != null && originHeader !in allowedOriginsLowercase) {
                return "Invalid Origin header: $originHeader"
            }
        }

        return null
    }

    private suspend fun flushSse(session: ServerSSESession?) {
        try {
            session?.send(data = "")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _onError(e)
        }
    }

    private suspend fun parseBody(call: ApplicationCall): List<JSONRPCMessage>? {
        val body = try {
            // A dual-era entry has already read the body to classify it; Ktor's request channel is
            // single-use, so it hands the text over rather than letting this read it again.
            call.attributes.getOrNull(PRE_READ_BODY) ?: call.receiveTextWithLimit(configuration.maxRequestBodySize)
        } catch (e: RequestBodyTooLargeException) {
            call.reject(
                HttpStatusCode.PayloadTooLarge,
                RPCError.ErrorCode.INVALID_REQUEST,
                "Invalid Request: message size exceeds maximum of ${e.maxBodySize} bytes",
            )
            return null
        }

        return when (val element = McpJson.parseToJsonElement(body)) {
            is JsonObject -> listOf(McpJson.decodeFromJsonElement(element))

            is JsonArray if element.size > MAX_BATCH_SIZE -> {
                call.reject(
                    HttpStatusCode.BadRequest,
                    RPCError.ErrorCode.INVALID_REQUEST,
                    "Invalid Request: batch size exceeds maximum of $MAX_BATCH_SIZE messages",
                )
                null
            }

            is JsonArray -> McpJson.decodeFromJsonElement<List<JSONRPCMessage>>(element)

            else -> {
                call.reject(
                    HttpStatusCode.BadRequest,
                    RPCError.ErrorCode.INVALID_REQUEST,
                    "Invalid Request: unable to parse JSON body",
                )
                null
            }
        }
    }

    private suspend fun emitOnStream(streamId: String, session: ServerSSESession?, message: JSONRPCMessage) {
        val eventId = configuration.eventStore?.storeEvent(streamId, message)
        try {
            session?.send(event = "message", id = eventId, data = McpJson.encodeToString(message))
        } catch (e: CancellationException) {
            releaseStream(streamId, session)
            throw e
        } catch (_: Exception) {
            releaseStream(streamId, session)
        }
    }

    private suspend fun sendOnStandaloneStream(message: JSONRPCMessage) {
        val stream = streamsMapping[standaloneStreamId] ?: return
        stream.deliver(message) { emitOnStream(standaloneStreamId, it, message) }
    }

    /**
     * Makes this transport route server-initiated messages to the standalone stream of a GET [call] that was
     * accepted but whose SSE response has not started. Ktor starts the response before the `sse {}` handler runs,
     * so a client may see it, and send a request, before [handleGetRequest] could register anything. Messages
     * sent in the meantime are held back and replayed once the handler attaches its SSE session.
     */
    internal suspend fun reserveStandaloneStream(call: ApplicationCall) {
        reserve(call)
    }

    private suspend fun reserve(call: ApplicationCall): SessionContext? {
        val reservation = SessionContext(null, call)
        streamMutex.withLock {
            if (closed.load()) return null
            // Release the stream this one replaces; its own handler then returns and closes it.
            streamsMapping.put(standaloneStreamId, reservation)?.released?.complete(Unit)
        }
        call.attributes.put(
            ReservedStandaloneStream,
            ReservedStandalone(reservation) {
                streamsMapping.remove(standaloneStreamId, reservation)
                reservation.released.complete(Unit)
            },
        )
        return reservation
    }

    /** Evicts the stream [streamId] if [session] still serves it, and releases a GET handler waiting on it. */
    private fun releaseStream(streamId: String, session: ServerSSESession?) {
        // Atomic compare-and-remove — only evict this stream's entry, not a replacement's.
        val current = streamsMapping[streamId]
        if (current != null && current.session === session) {
            streamsMapping.remove(streamId, current)
            current.released.complete(Unit)
        }
    }

    private suspend fun maybeSendPrimingEvent(
        streamId: String,
        session: ServerSSESession?,
        clientProtocolVersion: String,
    ) {
        val store = configuration.eventStore
        if (store == null || session == null) return
        // Priming events have empty data which older clients cannot handle.
        // Only send priming events to clients with protocol version >= 2025-11-25
        // which includes the fix for handling empty SSE data.
        if (!isVersionAtLeast(clientProtocolVersion, MIN_PRIMING_EVENT_PROTOCOL_VERSION)) return
        try {
            val primingEventId = store.storeEvent(streamId, JSONRPCEmptyMessage)
            session.send(
                id = primingEventId,
                retry = configuration.retryInterval?.inWholeMilliseconds,
                data = "",
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _onError(e)
        }
    }

    private fun ApplicationCall.appendSseHeaders() {
        this.response.headers.append(HttpHeaders.ContentType, ContentType.Text.EventStream.toString())
        this.response.headers.append(HttpHeaders.CacheControl, "no-cache, no-transform")
        this.response.headers.append(HttpHeaders.Connection, "keep-alive")
        sessionId?.let { this.response.headers.append(MCP_SESSION_ID_HEADER, it) }
        this.response.status(HttpStatusCode.OK)
    }
}

private fun JsonElement.estimatedSize(): Long = JSON_VALUE_OVERHEAD + when (this) {
    is JsonPrimitive -> content.length.toLong()
    is JsonArray -> sumOf { it.estimatedSize() }
    is JsonObject -> entries.sumOf { (key, value) -> key.length + value.estimatedSize() }
}

/**
 * Reports whether the `Accept` header admits [mime].
 *
 * Comparison is over parsed media ranges rather than raw substrings, so wildcards are honored
 * and a near miss such as `application/jsonp` no longer passes as `application/json`. An absent
 * header states no preference and admits any type.
 */
private fun String?.accepts(mime: ContentType): Boolean {
    if (this == null) return true
    return parseHeaderValue(this).any { range ->
        if (range.quality <= 0.0) return@any false
        try {
            mime.match(ContentType.parse(range.value))
        } catch (_: BadContentTypeFormatException) {
            false
        }
    }
}

/**
 * Answers 406 unless the POST accepts both `application/json` and `text/event-stream`, or 415 unless
 * its body is `application/json`. Returns `true` when it has answered.
 *
 * A malformed `Content-Type` header counts as unsupported rather than throwing: the dual-era route
 * runs this before its exception handling, where an escaping [BadContentTypeFormatException] would
 * surface as a 500 instead of a JSON-RPC client error.
 */
internal suspend fun ApplicationCall.rejectUnsupportedPostMediaTypes(): Boolean {
    val acceptHeader = request.header(HttpHeaders.Accept)
    if (!acceptHeader.accepts(ContentType.Text.EventStream) || !acceptHeader.accepts(ContentType.Application.Json)) {
        reject(
            HttpStatusCode.NotAcceptable,
            RPCError.ErrorCode.CONNECTION_CLOSED,
            "Not Acceptable: Client must accept both application/json and text/event-stream",
        )
        return true
    }
    val contentType = try {
        request.contentType()
    } catch (_: BadContentTypeFormatException) {
        null
    }
    if (contentType?.match(ContentType.Application.Json) != true) {
        reject(
            HttpStatusCode.UnsupportedMediaType,
            RPCError.ErrorCode.CONNECTION_CLOSED,
            "Unsupported Media Type: Content-Type must be application/json",
        )
        return true
    }
    return false
}

/** Writes an already serialized body so a client accepting only `text/event-stream` still receives [status]. */
internal suspend fun ApplicationCall.reject(
    status: HttpStatusCode,
    code: Int,
    message: String,
    id: RequestId? = null,
) {
    val error = JSONRPCError(id = id, error = RPCError(code = code, message = message))
    respondText(McpJson.encodeToString(error), ContentType.Application.Json, status)
}

/** Answers a request for a session that does not exist or has ended. */
internal suspend fun ApplicationCall.rejectSessionNotFound(id: RequestId? = null) {
    reject(HttpStatusCode.NotFound, REQUEST_TIMEOUT, "Session not found", id)
}

/** Answers `406 Not Acceptable` and returns `false` unless the `Accept` header admits `text/event-stream`. */
internal suspend fun ApplicationCall.validateAcceptsEventStream(): Boolean {
    if (request.header(HttpHeaders.Accept).accepts(ContentType.Text.EventStream)) return true
    reject(
        HttpStatusCode.NotAcceptable,
        RPCError.ErrorCode.CONNECTION_CLOSED,
        "Not Acceptable: Client must accept text/event-stream",
    )
    return false
}

/** Closes this session, ignoring failures and giving up after [SSE_SESSION_CLOSE_TIMEOUT]. */
private suspend fun ServerSSESession.closeQuietly() {
    try {
        withTimeoutOrNull(SSE_SESSION_CLOSE_TIMEOUT) { close() }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        // Ignore — the stream may already be closed.
    }
}
