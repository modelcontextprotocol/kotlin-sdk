package io.modelcontextprotocol.kotlin.sdk.client

import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import kotlin.test.Test
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class ReconnectionOptionsTest {

    @Test
    fun `should use the documented defaults`() {
        val options = ReconnectionOptions()

        options.initialReconnectionDelay shouldBe 1.seconds
        options.maxReconnectionDelay shouldBe 30.seconds
        options.reconnectionDelayMultiplier shouldBe 1.5
        options.maxRetries shouldBe 2
    }

    @Test
    fun `should be equal when all fields are equal`() {
        val first = ReconnectionOptions(500.milliseconds, 10.seconds, 2.0, 5)
        val second = ReconnectionOptions(500.milliseconds, 10.seconds, 2.0, 5)

        first shouldBe second
        first.hashCode() shouldBe second.hashCode()
    }

    @Test
    fun `should differ when any field differs`() {
        val base = ReconnectionOptions(500.milliseconds, 10.seconds, 2.0, 5)

        base shouldNotBe ReconnectionOptions(600.milliseconds, 10.seconds, 2.0, 5)
        base shouldNotBe ReconnectionOptions(500.milliseconds, 11.seconds, 2.0, 5)
        base shouldNotBe ReconnectionOptions(500.milliseconds, 10.seconds, 3.0, 5)
        base shouldNotBe ReconnectionOptions(500.milliseconds, 10.seconds, 2.0, 6)
        base shouldNotBe null
        base shouldNotBe "options"
    }

    @Test
    fun `should list its fields in toString`() {
        val text = ReconnectionOptions(maxRetries = 4).toString()

        text shouldContain "ReconnectionOptions("
        text shouldContain "maxRetries=4"
        text shouldContain "reconnectionDelayMultiplier=1.5"
    }
}
