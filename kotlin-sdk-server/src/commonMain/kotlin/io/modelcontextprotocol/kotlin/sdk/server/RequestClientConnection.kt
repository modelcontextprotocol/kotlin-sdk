package io.modelcontextprotocol.kotlin.sdk.server

import io.modelcontextprotocol.kotlin.sdk.shared.RequestHandlerExtra
import io.modelcontextprotocol.kotlin.sdk.types.ClientCapabilities
import io.modelcontextprotocol.kotlin.sdk.types.Implementation

internal class RequestClientConnection(session: ServerSession, extra: RequestHandlerExtra) :
    ClientConnection by session.clientConnection {

    override val clientCapabilities: ClientCapabilities = extra.clientCapabilities

    override val clientInfo: Implementation? = extra.clientInfo
}
