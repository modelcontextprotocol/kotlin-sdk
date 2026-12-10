package io.modelcontextprotocol.kotlin.sdk.server

import io.kotest.matchers.shouldBe
import io.modelcontextprotocol.kotlin.sdk.types.SubscriptionFilter
import kotlinx.coroutines.Job
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.time.Duration.Companion.seconds

class FeatureNotificationServiceTest {

    @Test
    fun `a listen stream over the limit is refused until another closes`() = runTest {
        val service = FeatureNotificationService(maxOpenSubscriptions = 1)
        val first = listenSubscription()
        val second = listenSubscription()

        service.openSubscription(first) shouldBe true
        service.openSubscription(second) shouldBe false
        service.closeSubscription(first)
        service.openSubscription(second) shouldBe true

        service.close()
    }

    @Test
    fun `closing gives up on a listen stream that does not end`() = runTest(timeout = 5.seconds) {
        val service = FeatureNotificationService()
        service.openSubscription(ListenSubscription(SubscriptionFilter(toolsListChanged = true), Job()))

        service.close()
    }

    private fun listenSubscription() =
        ListenSubscription(SubscriptionFilter(toolsListChanged = true), Job().apply { complete() })
}
