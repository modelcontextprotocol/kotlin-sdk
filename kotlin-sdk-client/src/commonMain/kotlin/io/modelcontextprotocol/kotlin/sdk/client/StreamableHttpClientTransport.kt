package io.modelcontextprotocol.kotlin.sdk.client

import io.github.oshai.kotlinlogging.KLogger
import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeoutCapability
import io.ktor.client.plugins.HttpTimeoutConfig
import io.ktor.client.plugins.sse.ClientSSESession
import io.ktor.client.plugins.sse.SSEClientException
import io.ktor.client.plugins.sse.sseSession
import io.ktor.client.plugins.timeout
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.accept
import io.ktor.client.request.delete
import io.ktor.client.request.headers
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import io.ktor.utils.io.charsets.TooLongLineException
import io.ktor.utils.io.readUTF8Line
import io.modelcontextprotocol.kotlin.sdk.ExperimentalMcpApi
import io.modelcontextprotocol.kotlin.sdk.InternalMcpApi
import io.modelcontextprotocol.kotlin.sdk.shared.AbstractClientTransport
import io.modelcontextprotocol.kotlin.sdk.shared.TooLongFrameException
import io.modelcontextprotocol.kotlin.sdk.shared.TransportSendOptions
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCError
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCMessage
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCNotification
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCRequest
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCResponse
import io.modelcontextprotocol.kotlin.sdk.types.MCP_METHOD_HEADER
import io.modelcontextprotocol.kotlin.sdk.types.MCP_NAME_HEADER
import io.modelcontextprotocol.kotlin.sdk.types.MCP_PROTOCOL_VERSION_HEADER
import io.modelcontextprotocol.kotlin.sdk.types.McpException
import io.modelcontextprotocol.kotlin.sdk.types.McpJson
import io.modelcontextprotocol.kotlin.sdk.types.Method
import io.modelcontextprotocol.kotlin.sdk.types.NAME_BEARING_METHODS
import io.modelcontextprotocol.kotlin.sdk.types.PROTOCOL_VERSION_META_KEY
import io.modelcontextprotocol.kotlin.sdk.types.RPCError
import io.modelcontextprotocol.kotlin.sdk.types.RequestId
import io.modelcontextprotocol.kotlin.sdk.types.encodeMcpHeaderValue
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.getAndUpdate
import kotlinx.atomicfu.update
import kotlinx.collections.immutable.persistentMapOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement
import kotlin.math.pow
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

private const val MCP_SESSION_ID_HEADER = "mcp-session-id"
private const val MCP_RESUMPTION_TOKEN_HEADER = "Last-Event-ID"

/**
 * Default maximum size, in characters, of a single inline SSE event assembled from a POST response.
 *
 * Mirrors the stdio transport's 16 MiB frame cap: a server that streams `data:` lines without ever
 * terminating the event cannot grow the client's buffer without bound.
 */
private const val DEFAULT_MAX_INLINE_SSE_EVENT_SIZE: Int = 16 * 1024 * 1024

private val LISTEN_IDLE_TIMEOUT: Duration = 5.minutes

/**
 * Represents an error from the Streamable HTTP transport.
 *
 * @property code HTTP status code associated with the error, or `null` if unavailable
 * @param message detailed error description appended to the exception message
 */
public class StreamableHttpError(public val code: Int? = null, message: String? = null) :
    Exception("Streamable HTTP error: $message")

private sealed interface ConnectResult {
    data class Success(val session: ClientSSESession) : ConnectResult
    data object NonRetryable : ConnectResult
    data object Failed : ConnectResult
}

/**
 * Client transport implementing the MCP Streamable HTTP transport specification.
 *
 * Sends messages via HTTP POST and receives messages via HTTP GET with Server-Sent Events.
 * Supports automatic SSE reconnection with exponential backoff, stream resumption via the
 * `Last-Event-ID` header, and explicit session termination.
 *
 * A session the server has terminated answers `404`, reported through [onError] as a [StreamableHttpError].
 * Any other `4xx` whose body is a JSON-RPC error answering the request fails that request with the
 * error's code, message and data.
 * The transport does not start a new session; connect the client again with a new transport.
 *
 * @param client Ktor HTTP client used for all requests
 * @param url MCP endpoint URL
 * @param reconnectionOptions reconnection backoff and retry-limit settings for the SSE stream
 * @param maxInlineSseEventSize maximum size, in characters, of a single inline SSE event parsed from a
 *      POST response; a server that exceeds it (including by never terminating an event) fails the send
 *      with [io.modelcontextprotocol.kotlin.sdk.shared.TooLongFrameException]. Defaults to 16 MiB.
 * @param requestBuilder builder applied to every outgoing HTTP request, e.g. for adding auth headers
 */
@OptIn(InternalMcpApi::class)
public class StreamableHttpClientTransport(
    private val client: HttpClient,
    private val url: String,
    private val reconnectionOptions: ReconnectionOptions = ReconnectionOptions(),
    private val maxInlineSseEventSize: Int = DEFAULT_MAX_INLINE_SSE_EVENT_SIZE,
    private val requestBuilder: HttpRequestBuilder.() -> Unit = {},
) : AbstractClientTransport() {

    init {
        require(maxInlineSseEventSize > 0) { "maxInlineSseEventSize must be greater than 0" }
    }

    @Deprecated(
        "Use constructor with ReconnectionOptions",
        replaceWith = ReplaceWith(
            "StreamableHttpClientTransport(client, url, " +
                "ReconnectionOptions(initialReconnectionDelay = reconnectionTime ?: 1.seconds), requestBuilder)",
            "kotlin.time.Duration.Companion.seconds",
            "io.modelcontextprotocol.kotlin.sdk.client.ReconnectionOptions",
        ),
        level = DeprecationLevel.ERROR,
    )
    public constructor(
        client: HttpClient,
        url: String,
        reconnectionTime: Duration?,
        requestBuilder: HttpRequestBuilder.() -> Unit = {},
    ) : this(
        client,
        url,
        ReconnectionOptions(initialReconnectionDelay = reconnectionTime ?: 1.seconds),
        requestBuilder = requestBuilder,
    )

    override val logger: KLogger = KotlinLogging.logger {}

    /** Session identifier assigned by the server after initialization, or `null` before connection. */
    public var sessionId: String? = null
        private set

    /** MCP protocol version negotiated with the server, or `null` before connection. */
    public var protocolVersion: String? = null

    /** The GET stream for server-initiated messages, opened once the session is initialized. */
    private var standaloneSseJob: Job? = null

    /** Request streams being resumed until they deliver their response, by request id. */
    private val resumedStreams = atomic(persistentMapOf<RequestId, Job>())

    private val scope by lazy { CoroutineScope(SupervisorJob() + Dispatchers.Default) }

    /** Result of an SSE stream collection. Reconnect when [hasPrimingEvent] is true and [receivedResponse] is false. */
    private data class SseStreamResult(
        val hasPrimingEvent: Boolean,
        val receivedResponse: Boolean,
        val lastEventId: String? = null,
        val serverRetryDelay: Duration? = null,
    )

    override suspend fun initialize() {
        logger.debug { "Client transport is starting..." }
    }

    /**
     * Sends a single message with optional resumption support
     */
    override suspend fun performSend(message: JSONRPCMessage, options: TransportSendOptions?) {
        logger.debug { "Client sending message via POST to $url: ${McpJson.encodeToString(message)}" }

        // A cancelled request is never answered, so its resumed stream would reconnect until the transport closes.
        message.cancelledRequestId()?.let { requestId ->
            resumedStreams.getAndUpdate { it.remove(requestId) }[requestId]?.cancel()
        }

        // If we have a resumption token, reconnect the SSE stream with it
        options?.resumptionToken?.let { token ->
            resumeStream(
                resumptionToken = token,
                onResumptionToken = options.onResumptionToken,
                replayMessageId = if (message is JSONRPCRequest) message.id else null,
            )
            return
        }

        val jsonBody = McpJson.encodeToString(message)
        client.preparePost(url) {
            applyCommonHeaders(this)
            applyStandardPostHeaders(this, message)
            headers.append(HttpHeaders.Accept, "${ContentType.Application.Json}, ${ContentType.Text.EventStream}")
            contentType(ContentType.Application.Json)
            setBody(jsonBody)
            if (message is JSONRPCRequest && HttpTimeoutCapability in client.engine.supportedCapabilities) {
                timeout {
                    // requestTimeoutMillis = HttpTimeoutConfig.INFINITE_TIMEOUT_MS
                    if (message.method == Method.Defined.SubscriptionsListen.value) {
                        requestTimeoutMillis = HttpTimeoutConfig.INFINITE_TIMEOUT_MS
                        socketTimeoutMillis = LISTEN_IDLE_TIMEOUT.inWholeMilliseconds
                    }
                }
            }
            requestBuilder()
        }.execute { response -> handlePostResponse(message, response, options) }
    }

    private suspend fun handlePostResponse(
        message: JSONRPCMessage,
        response: HttpResponse,
        options: TransportSendOptions?,
    ) {
        response.headers[MCP_SESSION_ID_HEADER]?.let { sessionId = it }

        if (response.status == HttpStatusCode.Accepted) {
            if (message is JSONRPCNotification && message.method == "notifications/initialized") {
                openStandaloneStream(onResumptionToken = options?.onResumptionToken)
            }
            return
        }

        if (!response.status.isSuccess()) {
            val body = response.bodyAsText()
            rejectionAnswering(message, response.status, body)?.let {
                _onMessage(it)
                return
            }
            val error = StreamableHttpError(response.status.value, body)
            _onError(error)
            throw error
        }

        when (response.contentType()?.withoutParameters()) {
            ContentType.Application.Json -> response.bodyAsText().takeIf { it.isNotEmpty() }?.let { json ->
                runCatching { McpJson.decodeFromString<JSONRPCMessage>(json) }
                    .onSuccess { _onMessage(it) }
                    .onFailure {
                        _onError(it)
                        throw it
                    }
            }

            ContentType.Text.EventStream -> {
                val replayMessageId = if (message is JSONRPCRequest) message.id else null
                val result = handleInlineSse(response, replayMessageId, options?.onResumptionToken)
                if (result.receivedResponse) return
                if (result.hasPrimingEvent && !message.isModernRequest()) {
                    resumeStream(
                        resumptionToken = result.lastEventId,
                        replayMessageId = replayMessageId,
                        onResumptionToken = options?.onResumptionToken,
                        initialServerRetryDelay = result.serverRetryDelay,
                    )
                } else if (replayMessageId != null) {
                    throw McpException(
                        code = RPCError.ErrorCode.CONNECTION_CLOSED,
                        message = "The response stream of request $replayMessageId closed before the response",
                    )
                }
            }

            else -> {
                val body = response.bodyAsText()
                if (response.contentType() == null && body.isBlank()) return

                val ct = response.contentType()?.toString() ?: "<none>"
                val error = StreamableHttpError(-1, "Unexpected content type: $ct")
                _onError(error)
                throw error
            }
        }
    }

    /**
     * The JSON-RPC error a `4xx` body carries in answer to [message], or `null` when the body is
     * anything else. An error with a `null` id names no request, and a `404` on a session means the
     * session is gone, so both stay HTTP failures.
     */
    private fun rejectionAnswering(message: JSONRPCMessage, status: HttpStatusCode, body: String): JSONRPCError? {
        if (message !is JSONRPCRequest || status.value !in 400..499) return null
        if (status == HttpStatusCode.NotFound && sessionId != null) return null
        val error = try {
            McpJson.decodeFromString<JSONRPCMessage>(body) as? JSONRPCError
        } catch (_: SerializationException) {
            null
        }
        return error?.takeIf { it.id == message.id }
    }

    /**
     * Sends one or more messages with optional resumption support.
     * This is the main send method that matches the TypeScript implementation.
     */
    public suspend fun send(
        message: JSONRPCMessage,
        resumptionToken: String?,
        onResumptionToken: ((String) -> Unit)? = null,
    ): Unit = send(
        message = message,
        options = TransportSendOptions(
            resumptionToken = resumptionToken,
            onResumptionToken = onResumptionToken,
        ),
    )

    override suspend fun closeResources() {
        logger.debug { "Client transport closing." }
        scope.coroutineContext.job.cancelAndJoin()
    }

    /**
     * Terminates the current session by sending a DELETE request to the server.
     */
    public suspend fun terminateSession() {
        if (sessionId == null) return
        logger.debug { "Terminating session: $sessionId" }
        val response = client.delete(url) {
            applyCommonHeaders(this)
            requestBuilder()
        }

        // 405 means server doesn't support explicit session termination
        if (!response.status.isSuccess() && response.status != HttpStatusCode.MethodNotAllowed) {
            val error = StreamableHttpError(
                response.status.value,
                "Failed to terminate session: ${response.status.description}",
            )
            logger.error(error) { "Failed to terminate session" }
            _onError(error)
            throw error
        }

        sessionId = null
        logger.debug { "Session terminated successfully" }
    }

    private fun openStandaloneStream(onResumptionToken: ((String) -> Unit)?) {
        // Cancel-and-replace: cancel() signals the previous job, join() inside
        // the new coroutine ensures it completes before we start collecting.
        // This is intentionally non-suspend to avoid blocking performSend.
        val previousJob = standaloneSseJob
        previousJob?.cancel()
        standaloneSseJob = scope.launch(CoroutineName("StreamableHttpTransport.collect#${hashCode()}")) {
            previousJob?.join()
            runSseStream(
                resumptionToken = null,
                replayMessageId = null,
                onResumptionToken = onResumptionToken,
                initialServerRetryDelay = null,
            )
        }
    }

    /**
     * Resumes a request's stream on a GET of its own, next to the standalone stream and other resumed streams,
     * until it delivers the response, the request is cancelled, reconnecting gives up or the transport closes.
     */
    private fun resumeStream(
        resumptionToken: String?,
        replayMessageId: RequestId?,
        onResumptionToken: ((String) -> Unit)?,
        initialServerRetryDelay: Duration? = null,
    ) {
        val job = scope.launch(CoroutineName("StreamableHttpTransport.resume#${hashCode()}"), CoroutineStart.LAZY) {
            runSseStream(resumptionToken, replayMessageId, onResumptionToken, initialServerRetryDelay)
        }
        if (replayMessageId != null) {
            // Resuming the same request again replaces the earlier resumption.
            resumedStreams.getAndUpdate { it.put(replayMessageId, job) }[replayMessageId]?.cancel()
            job.invokeOnCompletion {
                resumedStreams.update { streams ->
                    if (streams[replayMessageId] === job) streams.remove(replayMessageId) else streams
                }
            }
        }
        job.start()
    }

    private suspend fun runSseStream(
        resumptionToken: String?,
        replayMessageId: RequestId?,
        onResumptionToken: ((String) -> Unit)?,
        initialServerRetryDelay: Duration?,
    ) {
        var lastEventId = resumptionToken
        var serverRetryDelay = initialServerRetryDelay
        var attempt = 0
        var needsDelay = initialServerRetryDelay != null

        while (currentCoroutineContext().isActive) {
            // Delay before (re)connection: skip only for first fresh SSE connection
            if (needsDelay) {
                delay(getNextReconnectionDelay(attempt, serverRetryDelay))
            }
            needsDelay = true

            // Connect
            val session = when (val cr = connectSse(lastEventId)) {
                is ConnectResult.Success -> {
                    attempt = 0
                    cr.session
                }

                ConnectResult.NonRetryable -> return

                ConnectResult.Failed -> {
                    // Give up after maxRetries consecutive failed connection attempts
                    if (++attempt >= reconnectionOptions.maxRetries) {
                        _onError(StreamableHttpError(null, "Maximum reconnection attempts exceeded"))
                        return
                    }
                    continue
                }
            }

            // Collect
            val result = collectSse(session, replayMessageId, onResumptionToken)
            lastEventId = result.lastEventId ?: lastEventId
            serverRetryDelay = result.serverRetryDelay ?: serverRetryDelay
            if (result.receivedResponse) break
        }
    }

    private suspend fun connectSse(lastEventId: String?): ConnectResult {
        logger.debug { "Client attempting to start SSE session at url: $url" }
        return try {
            val session = client.sseSession(urlString = url, showRetryEvents = true) {
                method = HttpMethod.Get
                applyCommonHeaders(this)
                accept(ContentType.Application.Json)
                lastEventId?.let { headers.append(MCP_RESUMPTION_TOKEN_HEADER, it) }
                requestBuilder()
            }
            logger.debug { "Client SSE session started successfully." }
            ConnectResult.Success(session)
        } catch (e: CancellationException) {
            throw e
        } catch (e: SSEClientException) {
            if (isNonRetryableSseError(e)) {
                ConnectResult.NonRetryable
            } else {
                logger.debug { "SSE connection failed: ${e.message}" }
                ConnectResult.Failed
            }
        } catch (e: Exception) {
            logger.debug { "SSE connection failed: ${e.message}" }
            ConnectResult.Failed
        }
    }

    private fun getNextReconnectionDelay(attempt: Int, serverRetryDelay: Duration?): Duration {
        // Per SSE specification, the server-sent `retry` field sets the reconnection time
        // for all subsequent attempts, taking priority over exponential backoff.
        serverRetryDelay?.let { return it }
        val delay = reconnectionOptions.initialReconnectionDelay *
            reconnectionOptions.reconnectionDelayMultiplier.pow(attempt)
        return delay.coerceAtMost(reconnectionOptions.maxReconnectionDelay)
    }

    /**
     * Checks if an SSE session error is non-retryable (404, 405, JSON-only).
     * Returns `true` if non-retryable (should stop trying), `false` otherwise.
     */
    private fun isNonRetryableSseError(e: SSEClientException): Boolean {
        val responseStatus = e.response?.status
        val responseContentType = e.response?.contentType()

        return when {
            responseStatus == HttpStatusCode.NotFound && sessionId != null -> {
                val error = StreamableHttpError(responseStatus.value, "Session $sessionId not found, stream disabled")
                logger.warn { error.message }
                _onError(error)
                true
            }

            responseStatus == HttpStatusCode.NotFound || responseStatus == HttpStatusCode.MethodNotAllowed -> {
                logger.info { "Server returned ${responseStatus.value} for GET/SSE, stream disabled." }
                true
            }

            responseContentType?.match(ContentType.Application.Json) == true -> {
                logger.info { "Server returned application/json for GET/SSE, using JSON-only mode." }
                true
            }

            else -> false
        }
    }

    private fun applyCommonHeaders(builder: HttpRequestBuilder) {
        builder.headers {
            sessionId?.let { append(MCP_SESSION_ID_HEADER, it) }
            protocolVersion?.let { append(MCP_PROTOCOL_VERSION_HEADER, it) }
        }
    }

    /**
     * Restates a request's method and named subject as headers, so an intermediary can route on them
     * without parsing the body.
     *
     * Requests only: the revision leaves header requirements for posted notifications undefined, and
     * a receiver cross-checking them against a notification would be checking a rule nobody wrote.
     * The subject is selected by method rather than by whichever of `name` or `uri` happens to be
     * present, so both ends compare the same field by construction.
     *
     * Modern-era requests only, recognized by [PROTOCOL_VERSION_META_KEY] in `_meta`: no earlier
     * revision checks these headers against the body.
     */
    @OptIn(ExperimentalMcpApi::class)
    private fun applyStandardPostHeaders(builder: HttpRequestBuilder, message: JSONRPCMessage) {
        if (message !is JSONRPCRequest || !message.isModernRequest()) return
        val params = message.params as? JsonObject ?: return

        builder.headers {
            append(MCP_METHOD_HEADER, message.method)

            val nameKey = NAME_BEARING_METHODS[message.method] ?: return@headers
            params.stringValue(nameKey)?.let { append(MCP_NAME_HEADER, it.encodeMcpHeaderValue()) }
        }
    }

    @OptIn(ExperimentalMcpApi::class)
    private fun JSONRPCMessage.isModernRequest(): Boolean {
        if (this !is JSONRPCRequest) return false
        val meta = (params as? JsonObject)?.get("_meta") as? JsonObject ?: return false
        return meta.containsKey(PROTOCOL_VERSION_META_KEY)
    }

    private fun JsonObject.stringValue(key: String): String? =
        (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content

    /** Re-addresses a replayed response or error to the request that resumed the stream. */
    private fun JSONRPCMessage.withReplayId(replayMessageId: RequestId?): JSONRPCMessage = when {
        replayMessageId == null -> this
        this is JSONRPCResponse -> copy(id = replayMessageId)
        this is JSONRPCError -> copy(id = replayMessageId)
        else -> this
    }

    /** The id of the request a `notifications/cancelled` message cancels, or `null` for any other message. */
    private fun JSONRPCMessage.cancelledRequestId(): RequestId? {
        if (this !is JSONRPCNotification || method != Method.Defined.NotificationsCancelled.value) return null
        val requestId = (params as? JsonObject)?.get("requestId") ?: return null
        return runCatching { McpJson.decodeFromJsonElement<RequestId>(requestId) }.getOrNull()
    }

    private suspend fun collectSse(
        session: ClientSSESession,
        replayMessageId: RequestId?,
        onResumptionToken: ((String) -> Unit)?,
    ): SseStreamResult {
        var hasPrimingEvent = false
        var receivedResponse = false
        var localLastEventId: String? = null
        var localServerRetryDelay: Duration? = null
        try {
            session.incoming.collect { event ->
                event.retry?.let { localServerRetryDelay = it.milliseconds }
                event.id?.let {
                    localLastEventId = it
                    hasPrimingEvent = true
                    onResumptionToken?.invoke(it)
                }
                logger.trace { "Client received SSE event: event=${event.event}, data=${event.data}, id=${event.id}" }
                when (event.event) {
                    null, "message" ->
                        event.data?.takeIf { it.isNotEmpty() }?.let { json ->
                            runCatching { McpJson.decodeFromString<JSONRPCMessage>(json) }
                                .onSuccess { msg ->
                                    if (msg is JSONRPCResponse || msg is JSONRPCError) receivedResponse = true
                                    _onMessage(msg.withReplayId(replayMessageId))
                                }
                                .onFailure(_onError)
                        }

                    "error" -> _onError(StreamableHttpError(null, event.data))
                }
            }
        } catch (_: CancellationException) {
            // ignore
        } catch (t: Throwable) {
            _onError(t)
        }
        return SseStreamResult(hasPrimingEvent, receivedResponse, localLastEventId, localServerRetryDelay)
    }

    private suspend fun handleInlineSse(
        response: HttpResponse,
        replayMessageId: RequestId?,
        onResumptionToken: ((String) -> Unit)?,
    ): SseStreamResult {
        logger.trace { "Handling inline SSE from POST response" }
        val channel = response.bodyAsChannel()

        var hasPrimingEvent = false
        var receivedResponse = false
        var localLastEventId: String? = null
        var localServerRetryDelay: Duration? = null
        val sb = StringBuilder()
        var id: String? = null
        var eventName: String? = null

        suspend fun dispatch(id: String?, eventName: String?, data: String) {
            id?.let {
                localLastEventId = it
                hasPrimingEvent = true
                onResumptionToken?.invoke(it)
            }
            if (data.isBlank()) {
                return
            }
            if (eventName == null || eventName == "message") {
                runCatching { McpJson.decodeFromString<JSONRPCMessage>(data) }
                    .onSuccess { msg ->
                        if (msg is JSONRPCResponse || msg is JSONRPCError) receivedResponse = true
                        _onMessage(msg.withReplayId(replayMessageId))
                    }
                    .onFailure {
                        _onError(it)
                        throw it
                    }
            }
            if (eventName == "error") {
                _onError(StreamableHttpError(null, data))
                return
            }
        }

        while (!receivedResponse && !channel.isClosedForRead) {
            // Bound each line so a server that streams a line without ever terminating it cannot
            // exhaust client memory; readUTF8Line returns null at the end of the stream.
            val line = try {
                channel.readUTF8Line(maxInlineSseEventSize)
            } catch (_: TooLongLineException) {
                throw TooLongFrameException(maxInlineSseEventSize.toLong() + 1, maxInlineSseEventSize)
            }
            if (line == null) break
            if (line.isEmpty()) {
                dispatch(id = id, eventName = eventName, data = sb.toString())
                // reset
                id = null
                eventName = null
                sb.clear()
                continue
            }
            when {
                line.startsWith("id:") -> id = line.substringAfter("id:").trim()

                line.startsWith("event:") -> eventName = line.substringAfter("event:").trim()

                line.startsWith("data:") -> {
                    sb.append(line.substringAfter("data:").trim())
                    // Cap an event assembled from many data: lines that never sees a terminating blank line.
                    if (sb.length > maxInlineSseEventSize) {
                        throw TooLongFrameException(sb.length.toLong(), maxInlineSseEventSize)
                    }
                }

                line.startsWith("retry:") -> line.substringAfter("retry:").trim().toLongOrNull()?.let {
                    localServerRetryDelay = it.milliseconds
                }
            }
        }
        return SseStreamResult(hasPrimingEvent, receivedResponse, localLastEventId, localServerRetryDelay)
    }
}
