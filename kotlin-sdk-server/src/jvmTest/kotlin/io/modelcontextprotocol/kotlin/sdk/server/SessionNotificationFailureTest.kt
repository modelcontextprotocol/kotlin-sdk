package io.modelcontextprotocol.kotlin.sdk.server

import io.kotest.matchers.shouldBe
import io.modelcontextprotocol.kotlin.sdk.shared.AbstractTransport
import io.modelcontextprotocol.kotlin.sdk.shared.TransportSendOptions
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCMessage
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCNotification
import io.modelcontextprotocol.kotlin.sdk.types.Method
import io.modelcontextprotocol.kotlin.sdk.types.ReadResourceResult
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import io.modelcontextprotocol.kotlin.sdk.types.SubscribeRequest
import io.modelcontextprotocol.kotlin.sdk.types.SubscribeRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.toJSON
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Regression for https://github.com/modelcontextprotocol/kotlin-sdk/issues/1225
 *
 * A failed `session.notification()` call must not kill the per-session notification collector,
 * while a [CancellationException] must still propagate.
 */
class SessionNotificationFailureTest {

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    fun `should keep delivering notifications after a failed send`(): Unit = runBlocking(Dispatchers.Default) {
        val server = listChangedServer()
        val transport = FaultyTransport(IllegalStateException("send failed"))
        try {
            server.createSession(transport)

            server.emitToolsChangedUntil(transport.firstAttempt)

            server.addTool("after-failure", "Added after the failed send") { CallToolResult(emptyList()) }

            withTimeout(5.seconds) { transport.delivered.receive() } shouldBe TOOLS_LIST_CHANGED
        } finally {
            server.close()
        }
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    fun `should propagate CancellationException from session notification`(): Unit = runBlocking(Dispatchers.Default) {
        val server = listChangedServer()
        val transport = FaultyTransport(CancellationException("send cancelled"))
        try {
            server.createSession(transport)

            server.emitToolsChangedUntil(transport.firstAttempt)

            server.addTool("after-cancellation", "Added after the cancelled send") { CallToolResult(emptyList()) }
        } finally {
            // close() joins every session job after the end event, so a collector that swallowed
            // the CancellationException would have attempted at least one more send by now.
            server.close()
        }

        transport.attempts.get() shouldBe 1
        transport.delivered.tryReceive().getOrNull() shouldBe null
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    fun `failed send on one session should not affect other sessions`(): Unit = runBlocking(Dispatchers.Default) {
        val server = listChangedServer()
        val faulty = FaultyTransport(IllegalStateException("send failed"))
        val healthy = FaultyTransport()
        try {
            server.createSession(faulty)
            server.createSession(healthy)

            server.emitToolsChangedUntil(faulty.firstAttempt, healthy.firstAttempt)

            server.addTool("after-failure", "Added after the failed send") { CallToolResult(emptyList()) }

            withTimeout(5.seconds) { healthy.delivered.receive() } shouldBe TOOLS_LIST_CHANGED
            withTimeout(5.seconds) { faulty.delivered.receive() } shouldBe TOOLS_LIST_CHANGED
        } finally {
            server.close()
        }
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    fun `should keep delivering notifications after a failed resource updated send`(): Unit =
        runBlocking(Dispatchers.Default) {
            val server = Server(
                Implementation("test server", "1.0"),
                ServerOptions(ServerCapabilities(resources = ServerCapabilities.Resources(subscribe = true))),
            )
            val transport = FaultyTransport(IllegalStateException("send failed"), failingMethod = RESOURCES_UPDATED)
            try {
                server.createSession(transport)
                transport.receive(SubscribeRequest(SubscribeRequestParams(uri = RESOURCE_URI)).toJSON())

                server.emitResourceUpdatedUntil(transport.firstAttempt)

                server.touchResource()

                withTimeout(5.seconds) { transport.delivered.receive() } shouldBe RESOURCES_UPDATED
            } finally {
                server.close()
            }
        }

    private fun listChangedServer(): Server = Server(
        Implementation("test server", "1.0"),
        ServerOptions(ServerCapabilities(tools = ServerCapabilities.Tools(listChanged = true))),
    )

    /**
     * Emits `tools/list_changed` until every [attempts] deferred completes. The session collector
     * subscribes to the shared flow asynchronously, so a single emit right after `createSession`
     * may be dropped before anyone listens.
     */
    private suspend fun Server.emitToolsChangedUntil(vararg attempts: CompletableDeferred<Unit>) {
        val counter = AtomicInteger()
        withTimeout(5.seconds) {
            while (attempts.any { !it.isCompleted }) {
                addTool("warm-up-${counter.incrementAndGet()}", "Warm-up tool") { CallToolResult(emptyList()) }
                delay(10.milliseconds)
            }
        }
    }

    /** Adds and removes [RESOURCE_URI]; each change emits `resources/updated` for it. */
    private fun Server.touchResource() {
        addResource(uri = RESOURCE_URI, name = "resource", description = "Test resource") {
            ReadResourceResult(emptyList())
        }
        removeResource(RESOURCE_URI)
    }

    /**
     * Emits `resources/updated` for [RESOURCE_URI] until every [attempts] deferred completes. The
     * subscription request and the session collector are both processed asynchronously, so early
     * emits may be dropped.
     */
    private suspend fun Server.emitResourceUpdatedUntil(vararg attempts: CompletableDeferred<Unit>) {
        withTimeout(5.seconds) {
            while (attempts.any { !it.isCompleted }) {
                touchResource()
                delay(10.milliseconds)
            }
        }
    }

    /**
     * Transport whose first sends throw the given [failures] in order; later sends succeed and
     * record the notification method in [delivered]. When [failingMethod] is set, notifications with
     * any other method are ignored. Incoming messages can be fed to the server via [receive].
     */
    private class FaultyTransport(vararg failures: Throwable, private val failingMethod: String? = null) :
        AbstractTransport() {
        private val failures = ConcurrentLinkedQueue(failures.toList())

        val attempts = AtomicInteger()
        val firstAttempt = CompletableDeferred<Unit>()
        val delivered = Channel<String>(Channel.UNLIMITED)

        override suspend fun start() = Unit

        override suspend fun send(message: JSONRPCMessage, options: TransportSendOptions?) {
            if (message !is JSONRPCNotification) return
            if (failingMethod != null && message.method != failingMethod) return
            attempts.incrementAndGet()
            firstAttempt.complete(Unit)
            failures.poll()?.let { throw it }
            delivered.send(message.method)
        }

        suspend fun receive(message: JSONRPCMessage) = _onMessage(message)

        override suspend fun close() {
            invokeOnCloseCallback()
        }
    }

    private companion object {
        const val RESOURCE_URI = "test://resource"
        val TOOLS_LIST_CHANGED: String = Method.Defined.NotificationsToolsListChanged.value
        val RESOURCES_UPDATED: String = Method.Defined.NotificationsResourcesUpdated.value
    }
}
