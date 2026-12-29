package io.modelcontextprotocol.kotlin.sdk.server

import io.kotest.matchers.shouldBe
import io.modelcontextprotocol.kotlin.sdk.shared.AbstractTransport
import io.modelcontextprotocol.kotlin.sdk.shared.TransportSendOptions
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCMessage
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test

class FeatureNotificationServiceTest {
    @Test
    fun `overlapping subscriptions should send once per session and stop after unsubscribe`() = runTest {
        val delegate = StandardTestDispatcher(testScheduler)
        var onFirstDispatch: (() -> Unit)? = null
        val dispatcher = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                val action = onFirstDispatch
                onFirstDispatch = null
                action?.invoke()
                delegate.dispatch(context, block)
            }
        }
        val service = FeatureNotificationService(dispatcher = dispatcher)
        val first = newSession()
        val second = newSession()
        val firstTransport = CountingTransport()
        val secondTransport = CountingTransport()
        first.connect(firstTransport)
        second.connect(secondTransport)
        try {
            // Change the session map during the first launch to force a retry if launch happens inside the update.
            onFirstDispatch = { service.subscribeSession(second) }
            service.subscribeSession(first)
            service.subscribeSession(first)
            testScheduler.runCurrent()

            service.toolListChangedListener.onFeatureUpdated("tool")
            testScheduler.runCurrent()
            firstTransport.sends shouldBe 1
            secondTransport.sends shouldBe 1

            service.unsubscribeSession(first)
            service.toolListChangedListener.onFeatureUpdated("another")
            testScheduler.runCurrent()
            firstTransport.sends shouldBe 1
            secondTransport.sends shouldBe 2
        } finally {
            service.close()
            first.close()
            second.close()
        }
    }

    private fun newSession() = ServerSession(
        serverInfo = Implementation(name = "test", version = "1"),
        options = ServerOptions(
            capabilities = ServerCapabilities(tools = ServerCapabilities.Tools(listChanged = true)),
        ),
        instructions = null,
    )

    private class CountingTransport : AbstractTransport() {
        var sends = 0

        override suspend fun start() = Unit
        override suspend fun close() = invokeOnCloseCallback()

        override suspend fun send(message: JSONRPCMessage, options: TransportSendOptions?) {
            sends++
        }
    }
}
