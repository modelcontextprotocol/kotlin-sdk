package io.modelcontextprotocol.kotlin.sdk.integration

import io.kotest.assertions.nondeterministic.eventually
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.modelcontextprotocol.kotlin.sdk.ExperimentalMcpApi
import io.modelcontextprotocol.kotlin.sdk.client.Client
import io.modelcontextprotocol.kotlin.sdk.client.ClientOptions
import io.modelcontextprotocol.kotlin.sdk.client.VersionNegotiationMode
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.ServerOptions
import io.modelcontextprotocol.kotlin.sdk.shared.InMemoryTransport
import io.modelcontextprotocol.kotlin.sdk.shared.RequestOptions
import io.modelcontextprotocol.kotlin.sdk.types.COMPLETE_RESULT_TYPE
import io.modelcontextprotocol.kotlin.sdk.types.DiscoverResult
import io.modelcontextprotocol.kotlin.sdk.types.EmptyResult
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCMessage
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCNotification
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCRequest
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCResponse
import io.modelcontextprotocol.kotlin.sdk.types.LATEST_MODERN_VERSION
import io.modelcontextprotocol.kotlin.sdk.types.McpException
import io.modelcontextprotocol.kotlin.sdk.types.McpJson
import io.modelcontextprotocol.kotlin.sdk.types.Method
import io.modelcontextprotocol.kotlin.sdk.types.PromptListChangedNotification
import io.modelcontextprotocol.kotlin.sdk.types.RPCError
import io.modelcontextprotocol.kotlin.sdk.types.RequestId
import io.modelcontextprotocol.kotlin.sdk.types.SUBSCRIPTION_ID_META_KEY
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import io.modelcontextprotocol.kotlin.sdk.types.SubscriptionFilter
import io.modelcontextprotocol.kotlin.sdk.types.ToolListChangedNotification
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class SubscriptionsListenTest {

    @Test
    fun `each stream sees what the server honored and only its own notifications`(): Unit = runBlocking {
        val server = Server(
            Implementation("listen-server", "1.0"),
            ServerOptions(
                ServerCapabilities(
                    tools = ServerCapabilities.Tools(listChanged = true),
                    prompts = ServerCapabilities.Prompts(listChanged = true),
                ),
            ),
        )
        val client = Client(
            Implementation("listen-client", "1.0"),
            ClientOptions(versionNegotiation = VersionNegotiationMode.Auto),
        )
        val (clientTransport, serverTransport) = InMemoryTransport.createLinkedPair()
        server.createSession(serverTransport)
        client.connect(clientTransport)
        val listening = List(2) { CompletableDeferred<Unit>() }
        val tools = async {
            client.listen(SubscriptionFilter(toolsListChanged = true, resourcesListChanged = true)) {
                honored shouldBe SubscriptionFilter(toolsListChanged = true)
                listening[0].complete(Unit)
                notifications.first().also {
                    it.params?.meta?.get(SUBSCRIPTION_ID_META_KEY) shouldBe McpJson.encodeToJsonElement(id)
                }
            }
        }
        val prompts = async {
            client.listen(SubscriptionFilter(promptsListChanged = true)) {
                listening[1].complete(Unit)
                notifications.first()
            }
        }
        withTimeout(5.seconds) { listening.awaitAll() }

        server.sendPromptListChanged()
        server.sendToolListChanged()

        withTimeout(5.seconds) { tools.await() }.shouldBeInstanceOf<ToolListChangedNotification>()
        withTimeout(5.seconds) { prompts.await() }.shouldBeInstanceOf<PromptListChangedNotification>()
        client.close()
        server.close()
    }

    @Test
    fun `leaving the block cancels the stream and completes its notifications`(): Unit = runBlocking {
        val peer = ScriptedServer()
        val client = peer.connectClient()

        val escaped = client.listen(SubscriptionFilter(toolsListChanged = true)) { notifications }

        withTimeout(5.seconds) { escaped.toList() } shouldBe emptyList()
        val received = peer.received()
        val listen = received.filterIsInstance<JSONRPCRequest>().single {
            it.method ==
                Method.Defined.SubscriptionsListen.value
        }
        val cancelled = received.last().shouldBeInstanceOf<JSONRPCNotification>()
        cancelled.method shouldBe Method.Defined.NotificationsCancelled.value
        cancelled.params?.jsonObject?.get("requestId") shouldBe McpJson.encodeToJsonElement(listen.id)
        client.close()
    }

    @Test
    fun `a server that cancels the stream completes the notifications`(): Unit = runBlocking {
        val peer = ScriptedServer { id ->
            listOf(
                JSONRPCNotification(
                    method = Method.Defined.NotificationsCancelled.value,
                    params = buildJsonObject { put("requestId", McpJson.encodeToJsonElement(id)) },
                ),
            )
        }
        val client = peer.connectClient()

        val delivered = withTimeout(5.seconds) {
            client.listen(SubscriptionFilter(toolsListChanged = true)) { notifications.toList() }
        }

        delivered shouldBe emptyList()
        client.close()
    }

    @Test
    fun `a stream the server does not acknowledge in time fails listen`(): Unit = runBlocking {
        val peer = ScriptedServer(acknowledge = false)
        val client = peer.connectClient()

        val failure = shouldThrow<McpException> {
            client.listen(SubscriptionFilter(toolsListChanged = true), RequestOptions(timeout = 100.milliseconds)) { }
        }

        failure.code shouldBe RPCError.ErrorCode.REQUEST_TIMEOUT
        client.close()
    }

    @Test
    fun `a stream the server ends before acknowledging fails listen`(): Unit = runBlocking {
        val peer = ScriptedServer(acknowledge = false) { id ->
            listOf(JSONRPCResponse(id = id, result = EmptyResult(resultType = COMPLETE_RESULT_TYPE)))
        }
        val client = peer.connectClient()

        val failure = shouldThrow<McpException> {
            client.listen(SubscriptionFilter(toolsListChanged = true)) { error("ran without an acknowledgement") }
        }

        failure.code shouldBe RPCError.ErrorCode.CONNECTION_CLOSED
        client.close()
    }

    @Test
    fun `a stream completed right before the connection closes still ends gracefully`(): Unit = runBlocking {
        val peer = ScriptedServer(closeAfterScript = true) { id ->
            listOf(JSONRPCResponse(id = id, result = EmptyResult(resultType = COMPLETE_RESULT_TYPE)))
        }
        val client = peer.connectClient()

        val delivered = withTimeout(5.seconds) {
            client.listen(SubscriptionFilter(toolsListChanged = true)) { notifications.toList() }
        }

        delivered shouldBe emptyList()
    }

    @Test
    fun `identical notifications waiting to be collected arrive once`(): Unit = runBlocking {
        val peer = ScriptedServer { id ->
            List(3) { tagged(Method.Defined.NotificationsToolsListChanged, id) } +
                tagged(Method.Defined.NotificationsPromptsListChanged, id) +
                tagged(Method.Defined.NotificationsToolsListChanged, id) +
                JSONRPCResponse(id = id, result = EmptyResult(resultType = COMPLETE_RESULT_TYPE))
        }
        val client = peer.connectClient()

        val delivered = withTimeout(5.seconds) {
            client.listen(SubscriptionFilter(toolsListChanged = true, promptsListChanged = true)) {
                notifications.toList()
            }
        }

        delivered.map { it.method } shouldBe listOf(
            Method.Defined.NotificationsToolsListChanged,
            Method.Defined.NotificationsPromptsListChanged,
        )
        client.close()
    }

    @Test
    fun `a stream flooded past what the client collects is cancelled`(): Unit = runBlocking {
        val peer = ScriptedServer { id ->
            List(1025) { n ->
                JSONRPCNotification(
                    method = Method.Defined.NotificationsResourcesUpdated.value,
                    params = buildJsonObject {
                        put("uri", "file:///$n")
                        put("_meta", subscriptionMeta(id))
                    },
                )
            }
        }
        val client = peer.connectClient()

        val failure = withTimeout(5.seconds) {
            client.listen(SubscriptionFilter(resourceSubscriptions = listOf("file:///0"))) {
                eventually(5.seconds) {
                    peer.received().filterIsInstance<JSONRPCNotification>().map { it.method } shouldContain
                        Method.Defined.NotificationsCancelled.value
                }
                shouldThrow<McpException> { notifications.collect {} }
            }
        }

        failure.code shouldBe RPCError.ErrorCode.CONNECTION_CLOSED
        client.close()
    }

    @OptIn(ExperimentalMcpApi::class)
    private class ScriptedServer(
        private val acknowledge: Boolean = true,
        private val closeAfterScript: Boolean = false,
        private val script: (RequestId) -> List<JSONRPCMessage> = { emptyList() },
    ) {
        private val transport: InMemoryTransport
        private val clientTransport: InMemoryTransport
        private val inbox = Channel<JSONRPCMessage>(Channel.UNLIMITED)

        fun received(): List<JSONRPCMessage> = generateSequence { inbox.tryReceive().getOrNull() }.toList()

        init {
            val (client, server) = InMemoryTransport.createLinkedPair()
            clientTransport = client
            transport = server
            transport.onMessage { message ->
                inbox.send(message)
                if (message !is JSONRPCRequest) return@onMessage
                when (message.method) {
                    Method.Defined.ServerDiscover.value -> transport.send(
                        JSONRPCResponse(
                            id = message.id,
                            result = DiscoverResult(
                                supportedVersions = listOf(LATEST_MODERN_VERSION),
                                capabilities = ALL_CHANGES,
                            ),
                        ),
                    )

                    Method.Defined.SubscriptionsListen.value -> {
                        if (acknowledge) transport.send(acknowledgement(message.id))
                        script(message.id).forEach { transport.send(it) }
                        if (closeAfterScript) transport.close()
                    }
                }
            }
        }

        suspend fun connectClient(): Client = Client(
            Implementation("listen-client", "1.0"),
            ClientOptions(versionNegotiation = VersionNegotiationMode.Auto),
        ).also { it.connect(clientTransport) }

        private fun acknowledgement(id: RequestId) = JSONRPCNotification(
            method = Method.Defined.NotificationsSubscriptionsAcknowledged.value,
            params = buildJsonObject {
                put("notifications", McpJson.encodeToJsonElement(SubscriptionFilter(toolsListChanged = true)))
                put("_meta", subscriptionMeta(id))
            },
        )
    }

    private companion object {
        val ALL_CHANGES = ServerCapabilities(
            tools = ServerCapabilities.Tools(listChanged = true),
            prompts = ServerCapabilities.Prompts(listChanged = true),
            resources = ServerCapabilities.Resources(listChanged = true, subscribe = true),
        )

        fun subscriptionMeta(id: RequestId): JsonObject =
            buildJsonObject { put(SUBSCRIPTION_ID_META_KEY, McpJson.encodeToJsonElement(id)) }

        fun tagged(method: Method.Defined, id: RequestId) = JSONRPCNotification(
            method = method.value,
            params = buildJsonObject { put("_meta", subscriptionMeta(id)) },
        )
    }
}
