package io.modelcontextprotocol.kotlin.sdk.server

import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.modelcontextprotocol.kotlin.sdk.types.BaseNotificationParams
import io.modelcontextprotocol.kotlin.sdk.types.PromptListChangedNotification
import io.modelcontextprotocol.kotlin.sdk.types.ResourceUpdatedNotification
import io.modelcontextprotocol.kotlin.sdk.types.ResourceUpdatedNotificationParams
import io.modelcontextprotocol.kotlin.sdk.types.ServerNotification
import io.modelcontextprotocol.kotlin.sdk.types.SubscriptionFilter
import io.modelcontextprotocol.kotlin.sdk.types.ToolListChangedNotification
import kotlinx.coroutines.Job
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test

class ListenSubscriptionTest {

    @Test
    fun `changes waiting to be sent collapse to the latest per type and resource`() = runTest {
        val subscription = ListenSubscription(
            SubscriptionFilter(
                toolsListChanged = true,
                promptsListChanged = true,
                resourceSubscriptions = listOf("file:///a", "file:///b"),
            ),
            Job(),
        )
        listOf(
            toolsChanged(revision = 1),
            updated("file:///a", revision = 1),
            PromptListChangedNotification(),
            updated("file:///b", revision = 1),
            toolsChanged(revision = 2),
            updated("file:///a", revision = 2),
        ).forEach(subscription::offer)
        subscription.end()

        val sent = mutableListOf<ServerNotification>()
        subscription.forward { sent += it }

        sent shouldContainExactlyInAnyOrder listOf(
            toolsChanged(revision = 2),
            PromptListChangedNotification(),
            updated("file:///a", revision = 2),
            updated("file:///b", revision = 1),
        )
    }

    private fun meta(revision: Int) = buildJsonObject { put("revision", revision) }

    private fun toolsChanged(revision: Int) = ToolListChangedNotification(BaseNotificationParams(meta(revision)))

    private fun updated(uri: String, revision: Int) =
        ResourceUpdatedNotification(ResourceUpdatedNotificationParams(uri, meta(revision)))
}
