package io.modelcontextprotocol.kotlin.sdk.server

import io.kotest.matchers.shouldBe
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.ElicitResult
import io.modelcontextprotocol.kotlin.sdk.types.McpException
import io.modelcontextprotocol.kotlin.sdk.types.RPCError
import io.modelcontextprotocol.kotlin.sdk.types.RequestMeta
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

class RequestStateCodecTest {

    private var now = Instant.parse("2026-12-30T12:00:00Z")
    private val clock = object : Clock {
        override fun now(): Instant = now
    }

    private val codec = RequestStateCodec(ByteArray(32) { 1 }, clock)

    private val request = call("path" to "/tmp", "mode" to "fast")

    private val answers = mapOf("key" to ElicitResult(ElicitResult.Action.Decline))

    private val state = checkNotNull(codec.encode(request, answers, "state"))

    @Test
    fun `should be accepted for the same request`() {
        val retry = call("mode" to "fast", "path" to "/tmp", progressToken = "next")

        val decoded = codec.decode(retry, state)

        decoded.answers shouldBe answers
        decoded.handlerState shouldBe "state"
    }

    @Test
    fun `should be refused when it is not what the server sent for this request`() {
        val changed = state.dropLast(8) + "AAAAAAAA"

        listOf(changed, "A", "not base64!", "").forEach { shouldBeRefused { codec.decode(request, it) } }
        shouldBeRefused { codec.decode(call("path" to "/", "mode" to "fast"), state) }
        shouldBeRefused { RequestStateCodec(ByteArray(32) { 2 }, clock).decode(request, state) }
    }

    @Test
    fun `should expire`() {
        now += 10.minutes

        shouldBeRefused { codec.decode(request, state) }
    }

    @Test
    fun `should compute the HMAC of RFC 4231`() {
        fun hmac(key: ByteArray, message: String) = hmacSha256(key, message.encodeToByteArray()).toHexString()

        hmac(ByteArray(20) { 0x0b }, "Hi There") shouldBe
            "b0344c61d8db38535ca8afceaf0bf12b881dc200c9833da726e9376c2e32cff7"
        hmac(ByteArray(131) { 0xaa.toByte() }, "Test Using Larger Than Block-Size Key - Hash Key First") shouldBe
            "60e431591ee0b67f0d8a26aacbf5b77f8e0bc6213728c5140546040f0ee37f54"
    }

    private fun shouldBeRefused(decode: () -> Unit) {
        assertFailsWith<McpException> { decode() }.code shouldBe RPCError.ErrorCode.INVALID_PARAMS
    }

    private fun call(vararg arguments: Pair<String, String>, progressToken: String = "first") = CallToolRequest(
        CallToolRequestParams(
            name = "delete",
            arguments = buildJsonObject { arguments.forEach { (name, value) -> put(name, value) } },
            meta = RequestMeta(buildJsonObject { put("progressToken", progressToken) }),
        ),
    )
}
