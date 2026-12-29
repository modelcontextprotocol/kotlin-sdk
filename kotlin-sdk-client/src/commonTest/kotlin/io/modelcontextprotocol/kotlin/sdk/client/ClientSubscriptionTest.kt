package io.modelcontextprotocol.kotlin.sdk.client

import io.kotest.matchers.shouldBe
import io.modelcontextprotocol.kotlin.sdk.types.ToolListChangedNotification
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.time.Duration.Companion.seconds

class ClientSubscriptionTest {

    @Test
    fun `a cancelled collector leaves its undelivered notification to the next one`() = runTest {
        val subscription = ClientSubscription()
        val cancelled = launch(start = CoroutineStart.UNDISPATCHED) { subscription.notifications.collect {} }

        subscription.deliver(ToolListChangedNotification())
        cancelled.cancel()

        withTimeout(1.seconds) { subscription.notifications.first() } shouldBe ToolListChangedNotification()
    }

    @Test
    fun `the end of the stream does not drop an undelivered notification`() = runTest {
        val subscription = ClientSubscription()
        val cancelled = launch(start = CoroutineStart.UNDISPATCHED) { subscription.notifications.collect {} }

        subscription.deliver(ToolListChangedNotification())
        subscription.end(cause = null)
        cancelled.cancel()

        subscription.notifications.toList() shouldBe listOf(ToolListChangedNotification())
    }
}
