package io.modelcontextprotocol.kotlin.sdk.types

import io.modelcontextprotocol.kotlin.sdk.InternalMcpApi
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** A request for client input in an [InputRequiredResult]. */
@Serializable(with = InputRequestPolymorphicSerializer::class)
public sealed interface InputRequest : ServerRequest

/** The client's answer to an [InputRequest]. */
@Serializable(with = InputResponseSerializer::class)
public sealed interface InputResponse : ClientResult

/**
 * Parameters of a request that a server can answer with an [InputRequiredResult].
 *
 * @property inputResponses The answers to [InputRequiredResult.inputRequests], under the same keys.
 * @property requestState The [InputRequiredResult.requestState] the server sent, unchanged.
 */
public sealed interface InputResponseRequestParams : RequestParams {
    public val inputResponses: Map<String, InputResponse>?
    public val requestState: String?
}

/** Asks the client to repeat its request with the answers to [inputRequests] and with [requestState]. */
@Serializable
public data class InputRequiredResult(
    val inputRequests: Map<String, InputRequest>? = null,
    val requestState: String? = null,
    @SerialName("_meta")
    override val meta: ResultMeta? = null,
) : ServerResult {
    @EncodeDefault
    val resultType: String = INPUT_REQUIRED_RESULT_TYPE

    init {
        require(inputRequests != null || requestState != null) { "inputRequests or requestState is required" }
    }
}

internal const val INPUT_REQUIRED_RESULT_TYPE: String = "input_required"

/** Copies this request with [inputResponses] and [requestState]. */
@InternalMcpApi
public fun <T : Request> T.withInput(inputResponses: Map<String, InputResponse>?, requestState: String?): T {
    val request = when (this) {
        is CallToolRequest -> copy(params.copy(inputResponses = inputResponses, requestState = requestState))
        is GetPromptRequest -> copy(params.copy(inputResponses = inputResponses, requestState = requestState))
        is ReadResourceRequest -> copy(params.copy(inputResponses = inputResponses, requestState = requestState))
        else -> this
    }
    @Suppress("UNCHECKED_CAST")
    return request as T
}
