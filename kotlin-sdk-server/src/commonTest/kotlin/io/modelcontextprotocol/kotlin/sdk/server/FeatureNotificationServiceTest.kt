package io.modelcontextprotocol.kotlin.sdk.server

import io.kotest.matchers.shouldBe
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import io.modelcontextprotocol.kotlin.sdk.types.SubscriptionFilter
import kotlinx.coroutines.Job
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.time.Duration.Companion.seconds

class FeatureNotificationServiceTest {

    @Test
    fun `a listen stream over the limit is refused until another closes`() = runTest {
        val service = FeatureNotificationService(maxOpenSubscriptions = 1)
        val session = ServerSession(Implementation("test", "1.0"), ServerOptions(ServerCapabilities()), null)
        val first = listenSubscription()
        val second = listenSubscription()

        service.openSubscription(session, first) shouldBe true
        service.openSubscription(session, second) shouldBe false
        service.closeSubscription(session, first)
        service.openSubscription(session, second) shouldBe true

        service.close()
    }

    @Test
    fun `closing gives up on a listen stream that does not end`() = runTest(timeout = 5.seconds) {
        val service = FeatureNotificationService()
        val session = ServerSession(Implementation("test", "1.0"), ServerOptions(ServerCapabilities()), null)
        service.openSubscription(session, ListenSubscription(SubscriptionFilter(toolsListChanged = true), Job()))

        service.close()
    }

    private fun listenSubscription() =
        ListenSubscription(SubscriptionFilter(toolsListChanged = true), Job().apply { complete() })
}
