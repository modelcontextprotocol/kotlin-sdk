package io.modelcontextprotocol.kotlin.sdk.server

import io.kotest.matchers.maps.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.modelcontextprotocol.kotlin.sdk.shared.InMemoryTransport
import io.modelcontextprotocol.kotlin.sdk.shared.Transport
import io.modelcontextprotocol.kotlin.sdk.types.BaseNotificationParams
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.InitializedNotification
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCNotification
import io.modelcontextprotocol.kotlin.sdk.types.RootsListChangedNotification
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import io.modelcontextprotocol.kotlin.sdk.types.toJSON
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test

class ServerNotificationHandlerTest {
    private val initialized = InitializedNotification()
    private val notification = RootsListChangedNotification(BaseNotificationParams(buildJsonObject { put("id", 1) }))
    private val method = notification.method
    private val received = mutableListOf<Pair<String, RootsListChangedNotification>>()
    private val server = Server(Implementation("test server", "1.0"), ServerOptions(ServerCapabilities())) {
        setNotificationHandler(method, record("setup"))
    }

    private fun record(name: String): (RootsListChangedNotification) -> Deferred<Unit> = {
        received += name to it
        CompletableDeferred(Unit)
    }

    private suspend fun connect(): InMemoryTransport {
        val (client, transport) = InMemoryTransport.createLinkedPair()
        server.createSession(transport)
        return client
    }

    @AfterEach
    fun tearDown() = runBlocking {
        server.sessions.values.forEach { it.close() }
        server.close()
    }

    @Test
    fun `should keep the setup handler after a session closes`() = runTest {
        val first = connect()
        first.send(notification.toJSON())
        first.close()
        server.sessions.shouldBeEmpty()

        connect().send(notification.toJSON())

        received shouldBe listOf("setup" to notification, "setup" to notification)
    }

    @Test
    fun `should replace and remove handlers for existing and future sessions`() = runTest {
        val first = connect()
        server.setNotificationHandler(method, record("replacement"))
        first.send(notification.toJSON())
        val second = connect()
        second.send(notification.toJSON())

        server.removeNotificationHandler(method)
        first.send(notification.toJSON())
        second.send(notification.toJSON())
        connect().send(notification.toJSON())

        received shouldBe listOf("replacement" to notification, "replacement" to notification)
    }

    @Test
    fun `should keep session specific changes local`() = runTest {
        val first = connect()
        val id = server.sessions.keys.single()
        server.setNotificationHandler(id, method, record("local"))
        first.send(notification.toJSON())
        server.removeNotificationHandler(id, method)
        first.send(notification.toJSON())
        connect().send(notification.toJSON())

        received shouldBe listOf("local" to notification, "setup" to notification)
    }

    @Test
    fun `should run session initialization callbacks alongside the server notification handler`() = runTest {
        val calls = mutableListOf<String>()
        val notifications = mutableListOf<InitializedNotification>()
        val first = connect()
        server.setNotificationHandler<InitializedNotification>(initialized.method) {
            notifications += it
            CompletableDeferred(Unit)
        }
        val second = connect()

        server.sessions.values.forEach { it.onInitialized { calls += "early" } }
        first.send(initialized.toJSON())
        second.send(initialized.toJSON())
        server.sessions.values.forEach { it.onInitialized { calls += "late" } }

        calls shouldBe listOf("early", "early", "late", "late")
        notifications shouldBe listOf(initialized, initialized)
    }

    @Test
    fun `should wait for a valid initialized notification before running callbacks`() = runTest {
        val client = connect()
        var calls = 0
        server.sessions.values.single().onInitialized { calls++ }

        val invalid = JSONRPCNotification(
            method = initialized.method.value,
            params = buildJsonObject { put("_meta", 1) },
        )
        client.send(invalid)
        calls shouldBe 0
        client.send(initialized.toJSON())
        calls shouldBe 1
    }

    @Test
    fun `should isolate cancellation of an initialization callback from the transport`() = runTest {
        val client = connect()
        var notified = false
        var cancelled = false
        server.setNotificationHandler<InitializedNotification>(initialized.method) {
            notified = true
            CompletableDeferred(Unit)
        }
        server.sessions.values.single().onInitialized {
            cancelled = true
            throw CancellationException("cancelled")
        }

        client.send(initialized.toJSON())
        cancelled shouldBe true
        notified shouldBe true
    }

    @Test
    fun `should handle notifications and registration changes during transport startup`() = runTest {
        val (client, transport) = InMemoryTransport.createLinkedPair()
        server.createSession(object : Transport by transport {
            override suspend fun start() {
                transport.start()
                server.sessions.shouldBeEmpty()
                client.send(notification.toJSON())
                server.setNotificationHandler(method, record("replacement"))
                client.send(notification.toJSON())
                server.removeNotificationHandler(method)
                client.send(notification.toJSON())
            }
        })
        client.send(notification.toJSON())

        received shouldBe listOf("setup" to notification, "replacement" to notification)
    }
}
