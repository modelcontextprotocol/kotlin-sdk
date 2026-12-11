package io.modelcontextprotocol.kotlin.sdk.server

import io.modelcontextprotocol.kotlin.sdk.types.BaseNotificationParams
import io.modelcontextprotocol.kotlin.sdk.types.McpJson
import io.modelcontextprotocol.kotlin.sdk.types.Method
import io.modelcontextprotocol.kotlin.sdk.types.PromptListChangedNotification
import io.modelcontextprotocol.kotlin.sdk.types.RequestId
import io.modelcontextprotocol.kotlin.sdk.types.ResourceListChangedNotification
import io.modelcontextprotocol.kotlin.sdk.types.ResourceUpdatedNotification
import io.modelcontextprotocol.kotlin.sdk.types.SUBSCRIPTION_ID_META_KEY
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import io.modelcontextprotocol.kotlin.sdk.types.ServerNotification
import io.modelcontextprotocol.kotlin.sdk.types.SubscriptionFilter
import io.modelcontextprotocol.kotlin.sdk.types.ToolListChangedNotification
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.update
import kotlinx.collections.immutable.persistentMapOf
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.encodeToJsonElement

internal const val MAX_OPEN_SUBSCRIPTIONS: Int = 10_000

internal class ListenSubscription(val honored: SubscriptionFilter, val job: Job) {
    private val pending = atomic(persistentMapOf<Pair<Method, String?>, ServerNotification>())
    private val wakeup = Channel<Unit>(Channel.CONFLATED)

    fun offer(notification: ServerNotification) {
        if (!honored.accepts(notification)) return
        val key = notification.method to (notification as? ResourceUpdatedNotification)?.params?.uri
        pending.update { it.putting(key, notification) }
        wakeup.trySend(Unit)
    }

    fun end() {
        wakeup.close()
    }

    suspend fun forward(send: suspend (ServerNotification) -> Unit) {
        do {
            val open = wakeup.receiveCatching().isSuccess
            pending.getAndSet(persistentMapOf()).values.forEach { send(it) }
        } while (open)
    }
}

internal val ServerCapabilities.offersSubscriptions: Boolean
    get() = tools?.listChanged == true ||
        prompts?.listChanged == true ||
        resources?.listChanged == true ||
        resources?.subscribe == true

internal fun SubscriptionFilter.honoredBy(capabilities: ServerCapabilities): SubscriptionFilter = SubscriptionFilter(
    toolsListChanged = toolsListChanged?.takeIf { it && capabilities.tools?.listChanged == true },
    promptsListChanged = promptsListChanged?.takeIf { it && capabilities.prompts?.listChanged == true },
    resourcesListChanged = resourcesListChanged?.takeIf { it && capabilities.resources?.listChanged == true },
    resourceSubscriptions = resourceSubscriptions?.takeIf {
        it.isNotEmpty() && capabilities.resources?.subscribe == true
    },
)

private fun SubscriptionFilter.accepts(notification: ServerNotification): Boolean = when (notification) {
    is ToolListChangedNotification -> toolsListChanged == true
    is PromptListChangedNotification -> promptsListChanged == true
    is ResourceListChangedNotification -> resourcesListChanged == true
    is ResourceUpdatedNotification -> resourceSubscriptions?.contains(notification.params.uri) == true
    else -> false
}

internal fun subscriptionMeta(id: RequestId, base: JsonObject? = null): JsonObject =
    JsonObject(base.orEmpty() + (SUBSCRIPTION_ID_META_KEY to McpJson.encodeToJsonElement(id)))

internal fun ServerNotification.taggedWith(id: RequestId): ServerNotification = when (this) {
    is ToolListChangedNotification -> copy(params = BaseNotificationParams(subscriptionMeta(id, params?.meta)))
    is PromptListChangedNotification -> copy(params = BaseNotificationParams(subscriptionMeta(id, params?.meta)))
    is ResourceListChangedNotification -> copy(params = BaseNotificationParams(subscriptionMeta(id, params?.meta)))
    is ResourceUpdatedNotification -> copy(params = params.copy(meta = subscriptionMeta(id, params.meta)))
    else -> this
}
