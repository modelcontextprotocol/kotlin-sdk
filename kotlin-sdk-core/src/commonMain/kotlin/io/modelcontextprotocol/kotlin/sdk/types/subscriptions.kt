package io.modelcontextprotocol.kotlin.sdk.types

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/** `_meta` key carrying the id of the `subscriptions/listen` request a notification or result belongs to. */
public const val SUBSCRIPTION_ID_META_KEY: String = "io.modelcontextprotocol/subscriptionId"

/**
 * The notification types a client opts in to on a `subscriptions/listen` stream.
 *
 * @property toolsListChanged whether to receive `notifications/tools/list_changed`
 * @property promptsListChanged whether to receive `notifications/prompts/list_changed`
 * @property resourcesListChanged whether to receive `notifications/resources/list_changed`
 * @property resourceSubscriptions the resource URIs to receive `notifications/resources/updated` for
 */
@Serializable
public data class SubscriptionFilter(
    val toolsListChanged: Boolean? = null,
    val promptsListChanged: Boolean? = null,
    val resourcesListChanged: Boolean? = null,
    val resourceSubscriptions: List<String>? = null,
)

/**
 * Parameters for a `subscriptions/listen` request.
 *
 * @property notifications the notification types to receive on the stream
 * @property meta request-scoped protocol and client metadata
 */
@Serializable
public data class SubscriptionsListenRequestParams(
    val notifications: SubscriptionFilter,
    @SerialName("_meta")
    override val meta: RequestMeta? = null,
) : RequestParams

/**
 * Opens a stream on which the server delivers the notifications [params] asks for.
 *
 * @property params the notification types to receive
 */
@Serializable
public data class SubscriptionsListenRequest(override val params: SubscriptionsListenRequestParams) : ClientRequest {
    @OptIn(ExperimentalSerializationApi::class)
    @EncodeDefault
    override val method: Method = Method.Defined.SubscriptionsListen
}

/**
 * Parameters for a `notifications/subscriptions/acknowledged` notification.
 *
 * @property notifications the part of the requested filter the server will deliver
 * @property meta notification metadata, carrying [SUBSCRIPTION_ID_META_KEY]
 */
@Serializable
public data class SubscriptionsAcknowledgedNotificationParams(
    val notifications: SubscriptionFilter,
    @SerialName("_meta")
    override val meta: JsonObject? = null,
) : NotificationParams

/**
 * Acknowledges a `subscriptions/listen` stream with the notification types the server will deliver.
 *
 * @property params the honored filter and the subscription id
 */
@Serializable
public data class SubscriptionsAcknowledgedNotification(
    override val params: SubscriptionsAcknowledgedNotificationParams,
) : ServerNotification {
    @OptIn(ExperimentalSerializationApi::class)
    @EncodeDefault
    override val method: Method = Method.Defined.NotificationsSubscriptionsAcknowledged
}
