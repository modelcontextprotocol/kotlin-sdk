package io.modelcontextprotocol.kotlin.sdk.client

import io.modelcontextprotocol.kotlin.sdk.types.McpException
import io.modelcontextprotocol.kotlin.sdk.types.RPCError
import io.modelcontextprotocol.kotlin.sdk.types.RequestId
import io.modelcontextprotocol.kotlin.sdk.types.ServerNotification
import io.modelcontextprotocol.kotlin.sdk.types.SubscriptionFilter
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.getAndUpdate
import kotlinx.atomicfu.update
import kotlinx.collections.immutable.persistentSetOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.transform
import kotlin.concurrent.Volatile

private const val MAX_UNCONSUMED_NOTIFICATIONS = 1024

/** An open `subscriptions/listen` stream, the receiver of the [Client.listen] block. */
public interface Subscription {
    /** The JSON-RPC id of the `subscriptions/listen` request. */
    public val id: RequestId

    /** The part of the requested filter the server will deliver. */
    public val honored: SubscriptionFilter

    /**
     * The notifications delivered on the stream, for one collector at a time. A notification that is
     * already waiting to be collected is not queued again.
     *
     * Completes when the stream ends, and fails with [McpException] if it is lost.
     */
    public val notifications: Flow<ServerNotification>
}

internal class ClientSubscription : Subscription {
    @Volatile
    var requestId: RequestId? = null

    @Volatile
    var stream: Job? = null
    val acknowledged = CompletableDeferred<SubscriptionFilter>()
    private val waiting = atomic(persistentSetOf<ServerNotification>())
    private val wakeup = Channel<Unit>(Channel.CONFLATED)

    override val id: RequestId get() = checkNotNull(requestId)

    override lateinit var honored: SubscriptionFilter

    override val notifications: Flow<ServerNotification> = wakeup.receiveAsFlow()
        .onStart { emit(Unit) }
        .transform { while (true) emit(waiting.value.firstOrNull() ?: break) }
        .onEach { notification -> waiting.update { it.removing(notification) } }

    fun deliver(notification: ServerNotification) {
        val waitingBefore = waiting.getAndUpdate {
            if (it.size < MAX_UNCONSUMED_NOTIFICATIONS) it.adding(notification) else it
        }
        if (notification in waitingBefore) return
        if (waitingBefore.size < MAX_UNCONSUMED_NOTIFICATIONS) {
            wakeup.trySend(Unit)
        } else {
            end(
                McpException(
                    code = RPCError.ErrorCode.CONNECTION_CLOSED,
                    message = "Subscription lost: more than $MAX_UNCONSUMED_NOTIFICATIONS notifications not collected",
                ),
            )
        }
    }

    fun end(cause: Throwable?) {
        acknowledged.completeExceptionally(
            cause ?: McpException(
                code = RPCError.ErrorCode.CONNECTION_CLOSED,
                message = "The server ended subscriptions/listen before acknowledging it",
            ),
        )
        wakeup.close(cause)
        stream?.cancel()
    }
}
