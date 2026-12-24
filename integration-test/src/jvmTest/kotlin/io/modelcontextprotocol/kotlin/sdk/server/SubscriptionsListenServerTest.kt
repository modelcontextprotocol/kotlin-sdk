package io.modelcontextprotocol.kotlin.sdk.server

import io.kotest.assertions.json.shouldEqualJson
import io.kotest.matchers.shouldBe
import io.modelcontextprotocol.kotlin.sdk.shared.InMemoryTransport
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCMessage
import io.modelcontextprotocol.kotlin.sdk.types.LATEST_MODERN_VERSION
import io.modelcontextprotocol.kotlin.sdk.types.McpJson
import io.modelcontextprotocol.kotlin.sdk.types.Method
import io.modelcontextprotocol.kotlin.sdk.types.RPCError
import io.modelcontextprotocol.kotlin.sdk.types.ResourceUpdatedNotification
import io.modelcontextprotocol.kotlin.sdk.types.ResourceUpdatedNotificationParams
import io.modelcontextprotocol.kotlin.sdk.types.SUBSCRIPTION_ID_META_KEY
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.time.Duration.Companion.seconds

class SubscriptionsListenServerTest {

    @Test
    fun `the acknowledgement comes first and reports what the server honors`(): Unit = runBlocking {
        val server = server(
            ServerCapabilities(
                tools = ServerCapabilities.Tools(listChanged = true),
                prompts = ServerCapabilities.Prompts(listChanged = null),
                resources = ServerCapabilities.Resources(subscribe = true),
            ),
        )
        val peer = server.rawPeer()

        peer.send(
            listen(
                id = 7,
                filter = """
                    {"toolsListChanged":true,"promptsListChanged":true,"resourcesListChanged":true,
                     "resourceSubscriptions":["file:///a"]}
                """.trimIndent(),
            ),
        )

        peer.next().toString() shouldEqualJson """
            {"jsonrpc":"2.0","method":"notifications/subscriptions/acknowledged",
             "params":{"notifications":{"toolsListChanged":true,"resourceSubscriptions":["file:///a"]},
                       "_meta":{"$SUBSCRIPTION_ID_META_KEY":7}}}
        """.trimIndent()
        server.close()
    }

    @Test
    fun `a stream carries only what it asked for, tagged with its id, until the server closes`(): Unit = runBlocking {
        val server = server(ALL_CHANGES)
        val peer = server.rawPeer()
        peer.send(listen(id = 7, filter = """{"promptsListChanged":true,"resourceSubscriptions":["file:///a"]}"""))
        peer.next().method shouldBe Method.Defined.NotificationsSubscriptionsAcknowledged.value

        server.sendToolListChanged()
        server.sendPromptListChanged()
        server.sendResourceUpdated(ResourceUpdatedNotification(ResourceUpdatedNotificationParams("file:///b")))
        server.sendResourceUpdated(ResourceUpdatedNotification(ResourceUpdatedNotificationParams("file:///a")))

        peer.next().toString() shouldEqualJson """
            {"jsonrpc":"2.0","method":"notifications/prompts/list_changed",
             "params":{"_meta":{"$SUBSCRIPTION_ID_META_KEY":7}}}
        """.trimIndent()
        peer.next().toString() shouldEqualJson """
            {"jsonrpc":"2.0","method":"notifications/resources/updated",
             "params":{"uri":"file:///a","_meta":{"$SUBSCRIPTION_ID_META_KEY":7}}}
        """.trimIndent()
        server.close()
        val closing = peer.next()
        closing["id"] shouldBe JsonPrimitive(7)
        val result = closing.getValue("result").jsonObject
        result["resultType"] shouldBe JsonPrimitive("complete")
        result.getValue("_meta").jsonObject[SUBSCRIPTION_ID_META_KEY] shouldBe JsonPrimitive(7)
        peer.remaining() shouldBe emptyList()
    }

    @Test
    fun `a stream that honors nothing closes right after its acknowledgement`(): Unit = runBlocking {
        val server = server(ServerCapabilities(tools = ServerCapabilities.Tools(listChanged = true)))
        val peer = server.rawPeer()

        peer.send(listen(id = 7, filter = """{"promptsListChanged":true}"""))

        peer.next().getValue("params").jsonObject["notifications"] shouldBe JsonObject(emptyMap())
        peer.next()["id"] shouldBe JsonPrimitive(7)
        server.close()
    }

    @Test
    fun `a server with nothing to notify about does not serve listen`(): Unit = runBlocking {
        val server = server(ServerCapabilities(tools = ServerCapabilities.Tools(listChanged = null)))
        val peer = server.rawPeer()

        peer.send(listen(id = 7, filter = """{"toolsListChanged":true}"""))

        peer.next().getValue("error").jsonObject["code"] shouldBe JsonPrimitive(RPCError.ErrorCode.METHOD_NOT_FOUND)
        server.close()
    }

    @Test
    fun `a change reaches listen streams but no session that skipped the handshake`(): Unit = runBlocking {
        val server = server(ALL_CHANGES)
        val listening = server.rawPeer()
        listening.send(listen(id = 7, filter = """{"toolsListChanged":true}"""))
        listening.next().method shouldBe Method.Defined.NotificationsSubscriptionsAcknowledged.value
        val silent = server.rawPeer()

        server.sendToolListChanged()

        listening.next().method shouldBe Method.Defined.NotificationsToolsListChanged.value
        server.close()
        silent.remaining() shouldBe emptyList()
    }

    @Test
    fun `a change a handler announces reaches streams opened on other sessions`(): Unit = runBlocking {
        val server = server(ALL_CHANGES)
        server.addTool("announce", "announces a change") {
            sendToolListChanged()
            CallToolResult(content = emptyList())
        }
        val listening = server.rawPeer()
        listening.send(listen(id = 7, filter = """{"toolsListChanged":true}"""))
        listening.next().method shouldBe Method.Defined.NotificationsSubscriptionsAcknowledged.value

        server.rawPeer().send(
            """
                {"jsonrpc":"2.0","id":8,"method":"tools/call",
                 "params":{"name":"announce","arguments":{},$ENVELOPE}}
            """.trimIndent(),
        )

        listening.next().method shouldBe Method.Defined.NotificationsToolsListChanged.value
        server.close()
    }

    @Test
    fun `a resource update a handler announces reaches only the streams of its session`(): Unit = runBlocking {
        val server = server(ALL_CHANGES)
        server.addTool("touch", "updates a resource") {
            sendResourceUpdated(ResourceUpdatedNotification(ResourceUpdatedNotificationParams("file:///a")))
            CallToolResult(content = emptyList())
        }
        val other = server.rawPeer()
        other.send(listen(id = 7, filter = """{"resourceSubscriptions":["file:///a"]}"""))
        other.next().method shouldBe Method.Defined.NotificationsSubscriptionsAcknowledged.value
        val own = server.rawPeer()
        own.send(listen(id = 7, filter = """{"resourceSubscriptions":["file:///a"]}"""))
        own.next().method shouldBe Method.Defined.NotificationsSubscriptionsAcknowledged.value

        own.send(
            """
                {"jsonrpc":"2.0","id":8,"method":"tools/call",
                 "params":{"name":"touch","arguments":{},$ENVELOPE}}
            """.trimIndent(),
        )

        val (responses, notifications) = listOf(own.next(), own.next()).partition { "id" in it }
        responses.single()["id"] shouldBe JsonPrimitive(8)
        notifications.single().method shouldBe Method.Defined.NotificationsResourcesUpdated.value
        server.close()
        other.next()["id"] shouldBe JsonPrimitive(7)
    }

    private fun server(capabilities: ServerCapabilities) =
        Server(Implementation("listen-server", "1.0"), ServerOptions(capabilities))

    private suspend fun Server.rawPeer(): RawPeer {
        val (clientTransport, serverTransport) = InMemoryTransport.createLinkedPair()
        val peer = RawPeer(clientTransport)
        createSession(serverTransport)
        return peer
    }

    private class RawPeer(private val transport: InMemoryTransport) {
        private val frames = Channel<JsonObject>(Channel.UNLIMITED)

        init {
            transport.onMessage { frames.send(McpJson.encodeToJsonElement<JSONRPCMessage>(it).jsonObject) }
        }

        suspend fun send(json: String) {
            transport.send(McpJson.decodeFromString<JSONRPCMessage>(json))
        }

        suspend fun next(): JsonObject = withTimeout(5.seconds) { frames.receive() }

        fun remaining(): List<JsonObject> = generateSequence { frames.tryReceive().getOrNull() }.toList()
    }

    private val JsonObject.method: String? get() = (this["method"] as? JsonPrimitive)?.content

    private fun listen(id: Int, filter: String): String = """
        {"jsonrpc":"2.0","id":$id,"method":"subscriptions/listen","params":{"notifications":$filter,$ENVELOPE}}
    """.trimIndent()

    private companion object {
        val ALL_CHANGES = ServerCapabilities(
            tools = ServerCapabilities.Tools(listChanged = true),
            prompts = ServerCapabilities.Prompts(listChanged = true),
            resources = ServerCapabilities.Resources(listChanged = true, subscribe = true),
        )

        const val ENVELOPE = """"_meta":{"io.modelcontextprotocol/protocolVersion":"$LATEST_MODERN_VERSION",""" +
            """"io.modelcontextprotocol/clientCapabilities":{}}"""
    }
}
