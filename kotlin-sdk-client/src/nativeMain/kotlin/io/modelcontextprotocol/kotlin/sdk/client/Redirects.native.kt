package io.modelcontextprotocol.kotlin.sdk.client

import io.ktor.client.request.HttpRequestBuilder

internal actual fun HttpRequestBuilder.disableEngineRedirects() = Unit
