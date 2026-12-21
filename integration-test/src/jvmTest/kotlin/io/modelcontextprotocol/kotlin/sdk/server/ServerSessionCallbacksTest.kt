package io.modelcontextprotocol.kotlin.sdk.server

import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.modelcontextprotocol.kotlin.sdk.client.Client
import io.modelcontextprotocol.kotlin.sdk.client.ClientOptions
import io.modelcontextprotocol.kotlin.sdk.types.ClientCapabilities
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.Method
import io.modelcontextprotocol.kotlin.sdk.types.Root
import io.modelcontextprotocol.kotlin.sdk.types.RootsListChangedNotification
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList

class ServerSessionCallbacksTest {

    private val server = Server(
        Implementation(name = "test server", version = "1.0"),
        ServerOptions(ServerCapabilities()),
    )

    private val clients = mutableListOf<Client>()

    private fun newClient(rootUri: String): Client = Client(
        Implementation(name = "client for $rootUri", version = "1.0"),
        ClientOptions(ClientCapabilities(roots = ClientCapabilities.Roots(listChanged = true))),
    ).also {
        it.addRoot(rootUri, rootUri)
        clients += it
    }

    @AfterEach
    fun tearDown() = runTest {
        clients.forEach { it.close() }
        server.close()
    }

    /** Records, for each roots/list_changed notification, the session it arrived on and that session's roots. */
    private fun CoroutineScope.listRootsOnChange(received: CompletableDeferred<Pair<ServerSession, List<Root>>>) {
        server.setNotificationHandler<RootsListChangedNotification>(
            Method.Defined.NotificationsRootsListChanged,
        ) { session, _ ->
            async { received.complete(session to session.listRoots().roots) }
            CompletableDeferred(Unit)
        }
    }

    @Test
    fun `onSessionConnect should provide each connected session`() = runTest {
        val connected = CopyOnWriteArrayList<ServerSession>()
        server.onSessionConnect { session -> connected += session }

        val first = connect(server, newClient("file:///first"))
        val second = connect(server, newClient("file:///second"))

        connected shouldContainExactly listOf(first, second)
    }

    @Test
    fun `onConnect and onSessionConnect callbacks should run in registration order`() = runTest {
        val calls = CopyOnWriteArrayList<String>()
        server.onConnect { calls += "legacy-1" }
        server.onSessionConnect { session -> calls += "session:${session.sessionId}" }
        server.onConnect { calls += "legacy-2" }

        val session = connect(server, newClient("file:///project"))

        calls shouldContainExactly listOf("legacy-1", "session:${session.sessionId}", "legacy-2")
    }

    @Test
    fun `session-aware notification handler should reach sessions created after it is registered`() = runTest {
        val received = CompletableDeferred<Pair<ServerSession, List<Root>>>()
        listRootsOnChange(received)

        connect(server, newClient("file:///first"))
        val secondClient = newClient("file:///second")
        val second = connect(server, secondClient)

        secondClient.sendRootsListChanged()

        val (session, roots) = received.await()
        session shouldBeSameInstanceAs second
        roots.map { it.uri } shouldContainExactly listOf("file:///second")
    }

    @Test
    fun `session-aware notification handler should reach sessions that are already active`() = runTest {
        val firstClient = newClient("file:///first")
        val first = connect(server, firstClient)
        connect(server, newClient("file:///second"))

        val received = CompletableDeferred<Pair<ServerSession, List<Root>>>()
        listRootsOnChange(received)
        firstClient.sendRootsListChanged()

        val (session, roots) = received.await()
        session shouldBeSameInstanceAs first
        roots.map { it.uri } shouldContainExactly listOf("file:///first")
    }

    @Test
    fun `removeNotificationHandler should stop adding the session-aware handler to new sessions`() = runTest {
        val handled = CopyOnWriteArrayList<ServerSession>()
        server.setNotificationHandler<RootsListChangedNotification>(
            Method.Defined.NotificationsRootsListChanged,
        ) { session, _ ->
            handled += session
            CompletableDeferred(Unit)
        }
        server.removeNotificationHandler(Method.Defined.NotificationsRootsListChanged)

        val session = connect(server, newClient("file:///project"))

        session.notificationHandlers.keys shouldNotContain Method.Defined.NotificationsRootsListChanged.value
        handled.shouldBeEmpty()
    }

    @Test
    fun `notification handler without session should still cover only active sessions`() = runTest {
        val activeClient = newClient("file:///active")
        connect(server, activeClient)
        val received = CompletableDeferred<RootsListChangedNotification>()
        server.setNotificationHandler<RootsListChangedNotification>(Method.Defined.NotificationsRootsListChanged) {
            received.complete(it)
            CompletableDeferred(Unit)
        }

        val later = connect(server, newClient("file:///later"))
        activeClient.sendRootsListChanged()

        received.await()
        later.notificationHandlers.keys shouldNotContain Method.Defined.NotificationsRootsListChanged.value
    }
}
