package io.modelcontextprotocol.kotlin.sdk.server

import io.github.oshai.kotlinlogging.KotlinLogging
import io.modelcontextprotocol.kotlin.sdk.types.PromptListChangedNotification
import io.modelcontextprotocol.kotlin.sdk.types.ResourceListChangedNotification
import io.modelcontextprotocol.kotlin.sdk.types.ResourceUpdatedNotification
import io.modelcontextprotocol.kotlin.sdk.types.ResourceUpdatedNotificationParams
import io.modelcontextprotocol.kotlin.sdk.types.ServerNotification
import io.modelcontextprotocol.kotlin.sdk.types.ToolListChangedNotification
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.getAndUpdate
import kotlinx.atomicfu.update
import kotlinx.collections.immutable.persistentMapOf
import kotlinx.collections.immutable.persistentSetOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.ExperimentalTime

private val SUBSCRIPTION_CLOSE_TIMEOUT: Duration = 1.seconds

/**
 * Represents an event for the notification service.
 *
 * @property timestamp A timestamp for the event.
 */
private sealed class NotificationEvent(open val timestamp: Long)

/**
 * Represents an event for a notification.
 *
 * @property timestamp Timestamp at which this event was created.
 * @property notification The notification associated with the event.
 */
private class SendEvent(override val timestamp: Long, val notification: ServerNotification) :
    NotificationEvent(timestamp)

/** Represents an event marking the end of notification processing. */
private class EndEvent(override val timestamp: Long) : NotificationEvent(timestamp)

/**
 * Represents a job that handles session-specific notifications, processing events
 * and delivering relevant notifications to the associated session.
 *
 * This class listens to a stream of notification events and processes them
 * based on the event type and the resource subscriptions associated with the session.
 * It allows subscribing to or unsubscribing from specific resource keys for granular
 * notification handling. The job can also be canceled to stop processing further events.
 * Notification with timestamps older than the starting timestamp are skipped.
 */
private class SessionNotificationJob {
    private val job: Job
    private val resourceSubscriptions = atomic(persistentMapOf<FeatureKey, Long>())
    private val logger = KotlinLogging.logger {}

    /**
     * Constructor for the SessionNotificationJob, responsible for processing notification events
     * and dispatching appropriate notifications to the provided server session. The job operates
     * within the given coroutine scope and begins handling events starting from the specified
     * timestamp.
     *
     * @param session The server session where notifications will be dispatched.
     * @param scope The coroutine scope in which this job operates.
     * @param events A shared flow of notification events that the job listens to.
     * @param fromTimestamp The timestamp from which the job starts processing events.
     */
    constructor(
        session: ServerSession,
        scope: CoroutineScope,
        events: SharedFlow<NotificationEvent>,
        fromTimestamp: Long,
    ) {
        logger.info { "Starting notification job from timestamp $fromTimestamp for sessionId: ${session.sessionId} " }
        job = scope.launch {
            events.takeWhile { it !is EndEvent }.collect { event ->
                when (event) {
                    is SendEvent -> try {
                        handleSendNotificationEvent(event, session, fromTimestamp)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        logger.warn(e) { "Failed to notify sessionId: ${session.sessionId}" }
                    }

                    else -> {
                        logger.warn { "Skipping event: $event" }
                    }
                }
            }
        }
    }

    /**
     * Handles sending a notification event to a specific server session.
     *
     * @param event The notification event to be processed.
     * @param session The server session to which the notification should be sent.
     * @param fromTimestamp The timestamp to filter events.
     * Notifications with timestamps older than this value are skipped.
     */
    private suspend fun handleSendNotificationEvent(event: SendEvent, session: ServerSession, fromTimestamp: Long) {
        if (event.timestamp < fromTimestamp) {
            logger.info {
                "Skipping event with id: ${event.timestamp} as it is older than startingEventId $fromTimestamp: $event"
            }
            return
        }
        when (val notification = event.notification) {
            is PromptListChangedNotification,
            is ResourceListChangedNotification,
            is ToolListChangedNotification,
            -> if (session.protocolVersion == null) {
                logger.debug { "Skipping list changed notification for sessionId: ${session.sessionId}: no handshake" }
            } else {
                logger.info { "Sending list changed notification for sessionId: ${session.sessionId}" }
                session.notification(notification)
            }

            is ResourceUpdatedNotification -> {
                val uri = notification.params.uri
                val subscribedAt = resourceSubscriptions.value[uri]
                when {
                    subscribedAt == null -> logger.debug {
                        "No subscription for resource $uri in sessionId: ${session.sessionId}. Skipping notification"
                    }

                    event.timestamp < subscribedAt -> logger.info {
                        "Skipping resource updated notification for resource $uri " +
                            "as it is older than subscription timestamp $subscribedAt"
                    }

                    else -> {
                        logger.info {
                            "Sending resource updated notification for resource $uri " +
                                "to sessionId: ${session.sessionId}"
                        }
                        session.notification(notification)
                    }
                }
            }

            else -> {
                logger.warn { "Skipping notification: $notification" }
            }
        }
    }

    /**
     * Subscribes to a resource identified by the given feature key.
     *
     * @param resourceKey The key representing the resource to subscribe to.
     * @param timestamp The timestamp of the subscription.
     */
    fun subscribe(resourceKey: FeatureKey, timestamp: Long) {
        resourceSubscriptions.getAndUpdate { it.put(resourceKey, timestamp) }
    }

    /**
     * Unsubscribes from a resource identified by the given feature key.
     *
     * @param resourceKey The key representing the resource to unsubscribe from.
     */
    fun unsubscribe(resourceKey: FeatureKey) {
        resourceSubscriptions.getAndUpdate { it.remove(resourceKey) }
    }

    /**
     * Waits for the notification service to complete its operations.
     */
    suspend fun join() {
        job.join()
    }

    /**
     * Cancels the notification service job.
     */
    fun cancel() {
        job.cancel()
    }
}

/**
 * Service responsible for managing and emitting notifications related to feature changes.
 *
 * This service facilitates notification subscriptions for different sessions and supports managing
 * listeners for feature-related events. Notifications include changes in tool lists, prompt lists,
 * resource lists, and updates to specific resources.
 *
 * This class operates on a background coroutine scope to handle notifications asynchronously.
 * It maintains jobs associated with sessions and features for controlling active subscriptions.
 *
 * Key Responsibilities:
 * - Emit notifications for various feature-related events.
 * - Provide listeners for handling feature change events.
 * - Allow clients to subscribe or unsubscribe from specific notifications.
 *
 * Notifications managed:
 * - Tool list change notifications.
 * - Prompt list change notifications.
 * - Resource list change notifications.
 * - Resource updates pertaining to specific resources.
 */
internal class FeatureNotificationService(
    notificationBufferCapacity: Int = Channel.UNLIMITED,
    @OptIn(ExperimentalTime::class)
    private val clock: Clock = Clock.System,
    private val maxOpenSubscriptions: Int = MAX_OPEN_SUBSCRIPTIONS,
) {
    /** Coroutine scope used to handle asynchronous notifications. */
    private val notificationScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** Shared flow used to emit events within the feature notification service. */
    private val notificationEvents = MutableSharedFlow<NotificationEvent>(
        extraBufferCapacity = notificationBufferCapacity,
        onBufferOverflow = BufferOverflow.SUSPEND,
    )

    /** Active emit jobs. */
    private val emitJobs = atomic(persistentSetOf<Job>())

    /** Notification jobs associated with sessions. */
    private val sessionNotificationJobs = atomic(persistentMapOf<ServerSessionKey, SessionNotificationJob>())

    private val listenSubscriptions = atomic(persistentSetOf<ListenSubscription>())

    private val closed = atomic(false)

    private val logger = KotlinLogging.logger {}

    private fun featureListener(notificationProvider: (FeatureKey) -> ServerNotification): FeatureListener =
        object : FeatureListener {
            override fun onFeatureUpdated(featureKey: FeatureKey) {
                val notification = notificationProvider(featureKey)
                logger.debug { "Emitting notification: ${notification.method.value}" }
                emit(notification)
            }
        }

    /** Listener for tool feature events. */
    internal val toolListChangedListener: FeatureListener = featureListener { ToolListChangedNotification() }

    /** Listener for prompt feature events. */
    internal val promptListChangedListener: FeatureListener = featureListener { PromptListChangedNotification() }

    /** Listener for resource feature events. */
    internal val resourceListChangedListener: FeatureListener = featureListener { ResourceListChangedNotification() }

    /** Listener for resource update events. */
    internal val resourceUpdatedListener: FeatureListener =
        featureListener { ResourceUpdatedNotification(ResourceUpdatedNotificationParams(uri = it)) }

    /**
     * Subscribes session to list changed notifications for all features and resource update notifications.
     * For each session the job is created and stored until the [unsubscribeSession] method is called.
     * In case of session already subscribed to list changed notifications, the method will skip the subscription and
     * continue to send notification using the existing job.
     *
     * @param session The session to subscribe.
     */
    internal fun subscribeSession(session: ServerSession) {
        logger.info { "Subscribing session for notifications sessionId: ${session.sessionId}" }

        val timestamp = getCurrentTimestamp()

        sessionNotificationJobs.getAndUpdate {
            if (it.containsKey(session.sessionId)) {
                logger.info { "Session already subscribed: ${session.sessionId}" }
                return@getAndUpdate it
            } else {
                it.put(
                    session.sessionId,
                    SessionNotificationJob(
                        session = session,
                        scope = notificationScope,
                        events = notificationEvents,
                        // Save the first event id to process, as notification can be emitted after the subscription
                        fromTimestamp = timestamp,
                    ),
                )
            }
        }

        logger.info { "Subscribed session for notifications sessionId: ${session.sessionId}" }
    }

    /**
     * Unsubscribes a session from list changed notifications for all features.
     * Cancels and removes the job associated with the given session's notifications.
     *
     * @param session The session to unsubscribe from list changed notifications.
     */
    internal fun unsubscribeSession(session: ServerSession) {
        logger.info { "Unsubscribing from list changed notifications for sessionId: ${session.sessionId}" }
        sessionNotificationJobs.getAndUpdate {
            it[session.sessionId]?.cancel()
            it.remove(session.sessionId)
        }
        logger.info { "Unsubscribed from list changed notifications for sessionId: ${session.sessionId}" }
    }

    /**
     * Subscribes a session to notifications for resource updates pertaining to the given resource key.
     *
     * @param session The session to subscribe.
     * @param resourceKey The resource key to subscribe to.
     */
    internal fun subscribeToResourceUpdate(session: ServerSession, resourceKey: FeatureKey) {
        logger.info { "Subscribing to resource $resourceKey update notifications for sessionId: ${session.sessionId}" }
        // Set starting event id for resources notifications to skip events emitted before the subscription
        sessionNotificationJobs.value[session.sessionId]?.subscribe(resourceKey, getCurrentTimestamp())
        logger.info { "Subscribed to resource $resourceKey update notifications for sessionId: ${session.sessionId}" }
    }

    /**
     * Unsubscribes a session from notifications for resource updates pertaining to the given resource key.
     *
     * @param session The session to unsubscribe from.
     * @param resourceKey The resource key to unsubscribe from.
     */
    internal fun unsubscribeFromResourceUpdate(session: ServerSession, resourceKey: FeatureKey) {
        logger.info {
            "Unsubscribing from resource $resourceKey update notifications for sessionId: ${session.sessionId}"
        }
        sessionNotificationJobs.value[session.sessionId]?.unsubscribe(resourceKey)
        logger.info {
            "Unsubscribed from resource $resourceKey update notifications for sessionId: ${session.sessionId}"
        }
    }

    internal fun openSubscription(session: ServerSession, subscription: ListenSubscription): Boolean {
        val before = listenSubscriptions.getAndUpdate { open ->
            if (open.size < maxOpenSubscriptions) open.adding(subscription) else open
        }
        if (before.size >= maxOpenSubscriptions) return false
        session.listenSubscriptions.update { it.adding(subscription) }
        if (closed.value) subscription.end()
        return true
    }

    internal fun closeSubscription(session: ServerSession, subscription: ListenSubscription) {
        listenSubscriptions.update { it.removing(subscription) }
        session.listenSubscriptions.update { it.removing(subscription) }
    }

    internal fun offerToListenStreams(notification: ServerNotification) {
        listenSubscriptions.value.forEach { it.offer(notification) }
    }

    /** Emits a notification to all active sessions. */
    internal fun emit(notification: ServerNotification) {
        offerToListenStreams(notification)

        // Create a timestamp before emit to ensure notifications are processed in order
        val timestamp = getCurrentTimestamp()

        logger.info { "Emitting notification $timestamp: $notification" }

        // Launching emit lazily to put it to the jobs queue before the completion
        val job = notificationScope.launch(start = CoroutineStart.LAZY) {
            logger.debug { "Actually emitting notification $timestamp: $notification" }
            notificationEvents.emit(SendEvent(timestamp, notification))
            logger.debug { "Notification emitted $timestamp: $notification" }
        }

        // Add job to set before starting
        emitJobs.getAndUpdate { it.add(job) }

        // Register completion
        job.invokeOnCompletion { _ ->
            emitJobs.getAndUpdate { it.remove(job) }
        }

        // Start the job after it's safely added
        job.start()
    }

    /** Returns the current timestamp in milliseconds since Unix epoch. */
    @OptIn(ExperimentalTime::class)
    private fun getCurrentTimestamp(): Long = clock.now().toEpochMilliseconds()

    suspend fun close() {
        logger.info { "Closing feature notification service" }

        closed.value = true
        val streams = listenSubscriptions.value
        streams.forEach { it.end() }
        withTimeoutOrNull(SUBSCRIPTION_CLOSE_TIMEOUT) { streams.forEach { it.job.join() } }
            ?: logger.warn { "Listen streams did not end within $SUBSCRIPTION_CLOSE_TIMEOUT" }

        // Making sure all emitting jobs are completed
        emitJobs.value.joinAll()

        // Emitting end event to complete all session notification jobs
        notificationScope.launch {
            logger.info { "Emitting end event" }
            notificationEvents.emit(EndEvent(getCurrentTimestamp()))
            logger.info { "End event emitted" }
        }.join()

        // Making sure all session notification jobs are completed (after receiving the end event)
        sessionNotificationJobs.value.values.forEach { it.join() }
        // Cancelling notification scope to stop processing further events
        notificationScope.cancel()
    }
}
