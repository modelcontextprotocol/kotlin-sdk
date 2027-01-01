package io.modelcontextprotocol.kotlin.sdk.server

import io.kotest.matchers.shouldBe
import io.modelcontextprotocol.kotlin.sdk.client.Client
import io.modelcontextprotocol.kotlin.sdk.client.ClientOptions
import io.modelcontextprotocol.kotlin.sdk.types.CancelledNotification
import io.modelcontextprotocol.kotlin.sdk.types.ClientCapabilities
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.Method
import io.modelcontextprotocol.kotlin.sdk.types.RootsListChangedNotification
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import io.modelcontextprotocol.kotlin.test.utils.runIntegrationTest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import org.junit.jupiter.api.Test

class ServerNotificationHandlerTest {

    private val serverInfo = Implementation("test server", "1.0")

    @Test
    fun `server handler should answer the sender on present and later sessions`() = runIntegrationTest {
        val server = Server(serverInfo, ServerOptions(ServerCapabilities()))
        val roots = Channel<String?>()

        val first = connectClient(server, root = "first")
        server.setNotificationHandler<RootsListChangedNotification>(Method.Defined.NotificationsRootsListChanged) {
            roots.send(listRoots().roots.single().name)
        }
        val second = connectClient(server, root = "second")

        first.sendRootsListChanged()
        roots.receive() shouldBe "first"
        second.sendRootsListChanged()
        roots.receive() shouldBe "second"
    }

    @Test
    fun `server handler for cancelled should leave request cancellation in place`() = runIntegrationTest {
        val started = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        val notified = CompletableDeferred<Unit>()
        val server = Server(serverInfo, ServerOptions(ServerCapabilities(tools = ServerCapabilities.Tools()))) {
            setNotificationHandler<CancelledNotification>(Method.Defined.NotificationsCancelled) {
                notified.complete(Unit)
            }
            addTool("slow", "Runs until cancelled") {
                started.complete(Unit)
                try {
                    awaitCancellation()
                } finally {
                    cancelled.complete(Unit)
                }
            }
        }
        val client = Client(Implementation("test client", "1.0"))
        connect(server, client)

        val call = launch { client.callTool("slow", emptyMap()) }
        started.await()
        call.cancel()

        cancelled.await()
        notified.await()
    }

    private suspend fun connectClient(server: Server, root: String): Client {
        val client = Client(
            Implementation("test client", "1.0"),
            ClientOptions(ClientCapabilities(roots = ClientCapabilities.Roots(listChanged = true))),
        )
        client.addRoot("file:///$root", root)
        connect(server, client)
        return client
    }
}
