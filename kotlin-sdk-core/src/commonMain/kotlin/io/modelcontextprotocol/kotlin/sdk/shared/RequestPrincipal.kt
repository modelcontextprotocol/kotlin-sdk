package io.modelcontextprotocol.kotlin.sdk.shared

import io.modelcontextprotocol.kotlin.sdk.InternalMcpApi
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCMessage
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** The principal a transport authenticated for [message]; it applies to that message only. */
@InternalMcpApi
public class RequestPrincipal(public val message: JSONRPCMessage, public val principal: Any?) :
    AbstractCoroutineContextElement(Key) {
    /** Context key of [RequestPrincipal]. */
    public companion object Key : CoroutineContext.Key<RequestPrincipal>
}
