@file:OptIn(ExperimentalAtomicApi::class, ExperimentalSerializationApi::class)

package io.modelcontextprotocol.kotlin.sdk.types

import io.modelcontextprotocol.kotlin.sdk.InternalMcpApi
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.jvm.JvmInline
import kotlin.jvm.JvmOverloads
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

/** JSON-RPC protocol version used by MCP (`"2.0"`). */
public const val JSONRPC_VERSION: String = "2.0"

/**
 * Creates a `RequestId` instance using the provided string value.
 *
 * @param value The string representation of the request ID. This value is used
 *              to uniquely identify a request in the JSON-RPC context.
 * @return A `RequestId` instance of type `StringId` with the provided string value.
 */
public fun RequestId(value: String): RequestId = RequestId.StringId(value)

/**
 * Creates a `RequestId` instance using the given numeric value.
 *
 * @param value The numeric value to be used for the `RequestId`. This should uniquely
 *              identify a request when represented as a `NumberId`.
 * @return A `RequestId.NumberId` instance encapsulating the provided numeric value.
 */
public fun RequestId(value: Long): RequestId = RequestId.NumberId(value)

/**
 * A uniquely identifying ID for a request in JSON-RPC.
 */
@Serializable(with = RequestIdPolymorphicSerializer::class)
public sealed interface RequestId {

    /**
     * A string-based request identifier.
     *
     * @property value the string representation of this request ID
     */
    @JvmInline
    @Serializable
    public value class StringId(public val value: String) : RequestId

    /**
     * A numeric request identifier.
     *
     * @property value the numeric representation of this request ID
     */
    @JvmInline
    @Serializable
    public value class NumberId(public val value: Long) : RequestId
}

/**
 * Converts the request to a JSON-RPC request.
 *
 * @return The JSON-RPC request representation.
 */
public fun Request.toJSON(): JSONRPCRequest = JSONRPCRequest(
    method = method.value,
    params = this.params?.let {
        McpJson.encodeToJsonElement(it)
    },
)

/**
 * Decodes a JSON-RPC request into a protocol-specific [Request].
 *
 * @return The decoded [Request]
 */
public fun JSONRPCRequest.fromJSON(): Request =
    McpJson.decodeFromJsonElement<Request>(McpJson.encodeToJsonElement(this))

/**
 * Converts the notification to a JSON-RPC notification.
 *
 * @return The JSON-RPC notification representation.
 */
public fun Notification.toJSON(): JSONRPCNotification = JSONRPCNotification(
    method = method.value,
    params = this.params?.let {
        McpJson.encodeToJsonElement(it)
    },
)

/**
 * Decodes a JSON-RPC notification into a protocol-specific [Notification].
 *
 * @return The decoded [Notification].
 */
@InternalMcpApi
public fun JSONRPCNotification.fromJSON(): Notification =
    McpJson.decodeFromJsonElement<Notification>(McpJson.encodeToJsonElement(this))

/**
 * Base interface for all JSON-RPC 2.0 messages.
 *
 * All messages in the MCP protocol follow the JSON-RPC 2.0 specification.
 */
@Serializable(with = JSONRPCMessagePolymorphicSerializer::class)
public sealed interface JSONRPCMessage {
    /** The JSON-RPC protocol version, always `"2.0"`. */
    public val jsonrpc: String
}

/**
 * Represents an empty JSON-RPC message used as a placeholder or no-op response.
 */
@Serializable
public data object JSONRPCEmptyMessage : JSONRPCMessage {
    override val jsonrpc: String = JSONRPC_VERSION
}

// ============================================================================
// JSONRPCRequest
// ============================================================================

/**
 * A request that expects a response.
 *
 * Requests are identified by a unique [id] and specify a [method] to invoke.
 * The server or client (depending on a direction) must respond with either a
 * [JSONRPCResponse] or [JSONRPCError] that has the same [id].
 *
 * @property id A unique identifier for this request. The response will include the same ID.
 * Can be a string or number. UUID string is used by default.
 * @property method The name of the method to invoke (e.g., "tools/list", "resources/read").
 * @property params Optional parameters for the method. Structure depends on the specific method.
 */
@Serializable
@OptIn(ExperimentalUuidApi::class)
public data class JSONRPCRequest @JvmOverloads public constructor(
    val id: RequestId = RequestId(Uuid.random().toHexString()),
    val method: String,
    val params: JsonElement? = null,
) : JSONRPCMessage {
    /** Always `"2.0"` to indicate JSON-RPC 2.0 protocol. */
    @EncodeDefault
    override val jsonrpc: String = JSONRPC_VERSION

    /**
     * Secondary constructor for creating a `JSONRPCRequest` using a string-based ID.
     *
     * @param id The string ID for the request.
     * @param method The method name for the request.
     * @param params The parameters for the request as a JSON element. Defaults to `null`.
     */
    public constructor(
        id: String,
        method: String,
        params: JsonElement? = null,
    ) : this(id = RequestId.StringId(id), method = method, params = params)

    /**
     * Constructs a JSON-RPC request using a numerical ID, method name, and optional parameters.
     *
     * @param id The numerical ID for the request.
     * @param method The method name for the request.
     * @param params The parameters for the request as a JSON element. Defaults to `null`.
     */
    public constructor(
        id: Long,
        method: String,
        params: JsonElement? = null,
    ) : this(id = RequestId.NumberId(id), method = method, params = params)
}

// ============================================================================
// JSONRPCNotification
// ============================================================================

/**
 * A notification which does not expect a response.
 *
 * Notifications are fire-and-forget messages. They do not have an `id` and
 * the recipient does not send any response (neither success nor error).
 *
 * Examples: progress updates, resource change notifications, log messages.
 *
 * @property method The name of the notification method (e.g., "notifications/progress",
 * "notifications/resources/updated").
 * @property params Optional parameters for the notification. Structure depends on the specific method.
 */
@Serializable
public data class JSONRPCNotification(val method: String, val params: JsonElement? = null) : JSONRPCMessage {
    /** Always `"2.0"` to indicate JSON-RPC 2.0 protocol. */
    @EncodeDefault
    override val jsonrpc: String = JSONRPC_VERSION
}

// ============================================================================
// JSONRPCResponse
// ============================================================================

/**
 * A successful (non-error) response to a request.
 *
 * Sent in response to a [JSONRPCRequest] when the method execution succeeds.
 * The [id] must match the [id] of the original request.
 *
 * @property id The identifier from the original request. Used to match responses to requests.
 * @property result The result of the method execution. Structure depends on the method that was called.
 */
@Serializable
public data class JSONRPCResponse(val id: RequestId, val result: RequestResult = EmptyResult()) : JSONRPCMessage {
    /** Always `"2.0"` to indicate JSON-RPC 2.0 protocol. */
    @EncodeDefault
    override val jsonrpc: String = JSONRPC_VERSION
}

// ============================================================================
// JSONRPCError
// ============================================================================

/**
 * A response to a request that indicates an error occurred.
 *
 * Sent in response to a [JSONRPCRequest] when the method execution fails.
 * The [id] must match the [id] of the original request.
 *
 * @property id The identifier from the original request. Used to match error responses to requests.
 * @property error Details about the error that occurred, including error code and message.
 */
@Serializable
public data class JSONRPCError(val id: RequestId?, val error: RPCError) : JSONRPCMessage {
    /** Always `"2.0"` to indicate JSON-RPC 2.0 protocol. */
    @EncodeDefault
    override val jsonrpc: String = JSONRPC_VERSION
}

/**
 * Error information for a failed JSON-RPC request.
 *
 * @property code The error type that occurred. A number indicating the error category.
 * See standard JSON-RPC 2.0 error codes:
 * - -32700: Parse error (invalid JSON)
 * - -32600: Invalid request (not valid JSON-RPC)
 * - -32601: Method not found
 * - -32602: Invalid params
 * - -32603: Internal error
 * - -32000 to -32099: Server-defined errors
 * @property message A short description of the error.
 * The message SHOULD be limited to a concise single sentence.
 * @property data Additional information about the error.
 * The value of this member is defined by the sender
 * (e.g., detailed error information, nested errors, etc.).
 */
@Serializable
public data class RPCError(val code: Int, val message: String, val data: JsonElement? = null) {
    /**
     * Standard JSON-RPC 2.0 and MCP SDK error codes.
     */
    public object ErrorCode {
        // SDK-specific codes in the grandfathered -32000..-32019 range. The protocol reserves
        // -32020..-32099 for itself, so nothing new may be allocated here.

        /** Connection was closed */
        public const val CONNECTION_CLOSED: Int = -32000

        /**
         * A request the SDK gave up waiting for.
         *
         * Raised locally and never sent on the wire: a timeout is this peer's own decision, and the
         * protocol requires that a local failure not be mistakable for one the other side reported.
         */
        public const val REQUEST_TIMEOUT: Int = -32001

        /** Resource not found */
        @Deprecated(
            "Removed as of MCP protocol version 2026-07-28; resource-not-found is reported as " +
                "INVALID_PARAMS (-32602). Still accepted from peers that predate the removal.",
            ReplaceWith("INVALID_PARAMS"),
            DeprecationLevel.WARNING,
        )
        public const val RESOURCE_NOT_FOUND: Int = -32002

        // -32020..-32099 is reserved for the MCP specification.

        /**
         * A standard MCP header disagrees with the request body, or a required one is absent.
         *
         * Headers restate what the body already says so that an intermediary can route on them
         * without parsing; a disagreement means one of the two is wrong and neither can be trusted.
         */
        public const val HEADER_MISMATCH: Int = -32020

        /**
         * Serving the request needs a client capability the request did not declare.
         * The error [data][RPCError.data] carries the missing capabilities
         * (see [MissingRequiredClientCapabilityData]).
         */
        public const val MISSING_REQUIRED_CLIENT_CAPABILITY: Int = -32021

        /**
         * The request selected a protocol version that the receiver does not support.
         * The error [data][RPCError.data] names the versions it does support
         * (see [UnsupportedProtocolVersionData]).
         */
        public const val UNSUPPORTED_PROTOCOL_VERSION: Int = -32022

        /**
         * A URL-mode elicitation must be completed before the request can be processed.
         * The error [data][RPCError.data] carries the required URL-mode elicitations
         * (see [UrlElicitationRequiredException]).
         */
        @Deprecated(
            "Removed as of MCP protocol version 2026-07-28 along with URL-elicitation completion. " +
                "Still accepted from peers that predate the removal.",
            level = DeprecationLevel.WARNING,
        )
        public const val URL_ELICITATION_REQUIRED: Int = -32042

        // Standard JSON-RPC 2.0 error codes

        /** Invalid JSON was received */
        public const val PARSE_ERROR: Int = -32700

        /** The JSON sent is not a valid Request object */
        public const val INVALID_REQUEST: Int = -32600

        /** The method does not exist or is not available */
        public const val METHOD_NOT_FOUND: Int = -32601

        /** Invalid method parameter(s) */
        public const val INVALID_PARAMS: Int = -32602

        /** Internal JSON-RPC error */
        public const val INTERNAL_ERROR: Int = -32603
    }
}
