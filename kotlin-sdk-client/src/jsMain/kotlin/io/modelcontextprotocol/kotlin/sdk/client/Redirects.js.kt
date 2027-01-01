package io.modelcontextprotocol.kotlin.sdk.client

import io.ktor.client.fetchOptions
import io.ktor.client.request.HttpRequestBuilder

internal actual fun HttpRequestBuilder.disableEngineRedirects() {
    fetchOptions { redirect = "manual" }
}
