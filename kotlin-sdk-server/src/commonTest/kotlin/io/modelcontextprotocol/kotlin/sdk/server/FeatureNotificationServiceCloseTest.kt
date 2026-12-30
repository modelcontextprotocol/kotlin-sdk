package io.modelcontextprotocol.kotlin.sdk.server

import io.kotest.matchers.shouldBe
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test

class FeatureNotificationServiceCloseTest {
    @Test
    fun `close should complete when the end event is emitted before collection starts`() = runTest {
        val tasks = ArrayDeque<Runnable>()
        val dispatcher = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                tasks.addLast(block)
            }
        }
        val service = FeatureNotificationService(dispatcher = dispatcher)
        val session = ServerSession(
            serverInfo = Implementation(name = "test", version = "1"),
            options = ServerOptions(capabilities = ServerCapabilities()),
            instructions = null,
        )

        service.subscribeSession(session)
        val closing = async { service.close() }
        testScheduler.runCurrent()

        // Run the end event before the queued session collector.
        while (tasks.isNotEmpty()) tasks.removeLast().run()
        testScheduler.runCurrent()
        try {
            closing.isCompleted shouldBe true
            closing.await()
        } finally {
            service.unsubscribeSession(session)
            while (tasks.isNotEmpty()) tasks.removeFirst().run()
            session.close()
        }
    }
}
