package io.modelcontextprotocol.kotlin.sdk.shared

import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.modelcontextprotocol.kotlin.sdk.types.Progress
import io.modelcontextprotocol.kotlin.sdk.types.RequestId
import kotlin.test.Test
import kotlin.time.Duration.Companion.seconds

class TransportSendOptionsTest {
    private val onToken: (String) -> Unit = {}

    @Test
    fun `should have no values by default`() {
        val options = TransportSendOptions()

        options.relatedRequestId shouldBe null
        options.resumptionToken shouldBe null
        options.onResumptionToken shouldBe null
    }

    @Test
    fun `should be equal when all fields are equal`() {
        val first = TransportSendOptions(RequestId(1), "token", onToken)
        val second = TransportSendOptions(RequestId(1), "token", onToken)

        first shouldBe second
        first.hashCode() shouldBe second.hashCode()
    }

    @Test
    fun `should differ when any field differs`() {
        val base = TransportSendOptions(RequestId(1), "token", onToken)

        base shouldNotBe TransportSendOptions(RequestId(2), "token", onToken)
        base shouldNotBe TransportSendOptions(RequestId(1), "other", onToken)
        base shouldNotBe TransportSendOptions(RequestId(1), "token") {}
        base shouldNotBe null
        base shouldNotBe "token"
    }

    @Test
    fun `should replace only the given fields on copy`() {
        val original = TransportSendOptions(RequestId("a"), "token", onToken)

        val copy = original.copy(resumptionToken = "next")

        copy.relatedRequestId shouldBe RequestId("a")
        copy.resumptionToken shouldBe "next"
        copy.onResumptionToken shouldBeSameInstanceAs onToken
        original.copy() shouldBe original
    }

    @Test
    fun `should destructure in declaration order`() {
        val (relatedRequestId, resumptionToken, onResumptionToken) =
            TransportSendOptions(RequestId(7), "token", onToken)

        relatedRequestId shouldBe RequestId(7)
        resumptionToken shouldBe "token"
        onResumptionToken shouldBeSameInstanceAs onToken
    }

    @Test
    fun `should list its fields in toString`() {
        val text = TransportSendOptions(RequestId(7), "token").toString()

        text shouldContain "TransportSendOptions("
        text shouldContain "resumptionToken=token"
    }
}

class RequestOptionsTest {
    private val onToken: (String) -> Unit = {}
    private val onProgress: ProgressCallback = { _: Progress -> }

    @Test
    fun `should use the default request timeout`() {
        val options = RequestOptions()

        options.timeout shouldBe DEFAULT_REQUEST_TIMEOUT
        options.onProgress shouldBe null
    }

    @Test
    fun `should be equal when all fields are equal`() {
        val first = RequestOptions(RequestId(1), "token", onToken, onProgress, 5.seconds)
        val second = RequestOptions(RequestId(1), "token", onToken, onProgress, 5.seconds)

        first shouldBe second
        first.hashCode() shouldBe second.hashCode()
    }

    @Test
    fun `should differ when an inherited or own field differs`() {
        val base = RequestOptions(RequestId(1), "token", onToken, onProgress, 5.seconds)

        base shouldNotBe base.copy(relatedRequestId = RequestId(2))
        base shouldNotBe base.copy(onProgress = null)
        base shouldNotBe base.copy(timeout = 6.seconds)
    }

    @Test
    fun `should not equal transport options with the same shared fields`() {
        val request = RequestOptions(RequestId(1), "token", onToken)
        val transport = TransportSendOptions(RequestId(1), "token", onToken)

        request shouldNotBe transport
        transport shouldNotBe request
    }

    @Test
    fun `should keep every field on copy`() {
        val original = RequestOptions(RequestId(1), "token", onToken, onProgress, 5.seconds)

        val copy = original.copy(timeout = 9.seconds)

        copy.relatedRequestId shouldBe RequestId(1)
        copy.resumptionToken shouldBe "token"
        copy.onResumptionToken shouldBeSameInstanceAs onToken
        copy.onProgress shouldBeSameInstanceAs onProgress
        copy.timeout shouldBe 9.seconds
    }

    @Test
    fun `should expose its own fields as the fourth and fifth components`() {
        val options = RequestOptions(RequestId(3), "token", onToken, onProgress, 5.seconds)

        options.component1() shouldBe RequestId(3)
        options.component4() shouldBeSameInstanceAs onProgress
        options.component5() shouldBe 5.seconds
    }

    @Test
    fun `should list its fields in toString`() {
        val text = RequestOptions(timeout = 5.seconds).toString()

        text shouldContain "RequestOptions("
        text shouldContain "timeout=5s"
    }
}
