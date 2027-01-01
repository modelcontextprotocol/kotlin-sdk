package io.modelcontextprotocol.kotlin.sdk.client

import io.ktor.client.fetchOptions
import io.ktor.client.request.HttpRequestBuilder

@OptIn(ExperimentalWasmJsInterop::class)
internal actual fun HttpRequestBuilder.disableEngineRedirects() {
    fetchOptions { redirect = "manual".toJsString() }
}
