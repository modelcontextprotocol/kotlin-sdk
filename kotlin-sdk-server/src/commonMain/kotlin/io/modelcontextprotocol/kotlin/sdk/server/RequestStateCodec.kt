package io.modelcontextprotocol.kotlin.sdk.server

import io.ktor.util.sha256
import io.modelcontextprotocol.kotlin.sdk.types.InputResponse
import io.modelcontextprotocol.kotlin.sdk.types.McpException
import io.modelcontextprotocol.kotlin.sdk.types.McpJson
import io.modelcontextprotocol.kotlin.sdk.types.RPCError
import io.modelcontextprotocol.kotlin.sdk.types.Request
import io.modelcontextprotocol.kotlin.sdk.types.toJSON
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlin.io.encoding.Base64
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

internal const val SHA256_SIZE: Int = 32
private const val SHA256_BLOCK_SIZE = 64
private const val INNER_PAD = 0x36
private const val OUTER_PAD = 0x5c

internal val INPUT_TIMEOUT = 10.minutes

@OptIn(ExperimentalUuidApi::class)
private val processKey by lazy { Uuid.random().toByteArray() + Uuid.random().toByteArray() }

@Serializable
internal class RequestState(val answers: Map<String, InputResponse>, val handlerState: String?, val expiresAt: Instant)

internal class RequestStateCodec(key: ByteArray?, private val clock: Clock = Clock.System) {

    private val key = key ?: processKey

    fun encode(request: Request, answers: Map<String, InputResponse>, handlerState: String?): String? {
        if (answers.isEmpty() && handlerState == null) return null
        val state = RequestState(answers, handlerState, clock.now() + INPUT_TIMEOUT)
        val payload = McpJson.encodeToString(state).encodeToByteArray()
        return Base64.encode(sign(request, payload) + payload)
    }

    fun decode(request: Request, requestState: String): RequestState = try {
        val bytes = Base64.decode(requestState)
        require(bytes.size >= SHA256_SIZE)
        val payload = bytes.copyOfRange(SHA256_SIZE, bytes.size)
        require(bytes.copyOf(SHA256_SIZE).constantTimeEquals(sign(request, payload)))
        McpJson.decodeFromString<RequestState>(payload.decodeToString()).also { require(it.expiresAt > clock.now()) }
    } catch (e: IllegalArgumentException) {
        throw McpException(
            code = RPCError.ErrorCode.INVALID_PARAMS,
            message = "Invalid or expired requestState",
            cause = e,
        )
    }

    private fun sign(request: Request, payload: ByteArray) = hmacSha256(key, request.digest() + payload)
}

internal fun Request.digest(): ByteArray {
    val params = toJSON().params?.jsonObject.orEmpty() - setOf("_meta", "inputResponses", "requestState")
    return sha256("${method.value} ${JsonObject(params).sorted()}".encodeToByteArray())
}

private fun JsonElement.sorted(): JsonElement = when (this) {
    is JsonObject -> JsonObject(entries.sortedBy { it.key }.associate { (key, value) -> key to value.sorted() })
    is JsonArray -> JsonArray(map { it.sorted() })
    else -> this
}

private fun ByteArray.constantTimeEquals(other: ByteArray): Boolean =
    size == other.size && indices.fold(0) { acc, i -> acc or (this[i].toInt() xor other[i].toInt()) } == 0

internal fun hmacSha256(key: ByteArray, message: ByteArray): ByteArray {
    val block = (if (key.size > SHA256_BLOCK_SIZE) sha256(key) else key).copyOf(SHA256_BLOCK_SIZE)
    fun padded(pad: Int) = ByteArray(SHA256_BLOCK_SIZE) { (block[it].toInt() xor pad).toByte() }
    return sha256(padded(OUTER_PAD) + sha256(padded(INNER_PAD) + message))
}
