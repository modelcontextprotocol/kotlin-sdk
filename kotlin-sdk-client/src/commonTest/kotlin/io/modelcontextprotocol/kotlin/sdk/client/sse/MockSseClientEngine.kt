package io.modelcontextprotocol.kotlin.sdk.client.sse

import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.HttpClientEngineConfig
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.Headers
import io.ktor.http.HttpMethod
import io.ktor.http.HttpProtocolVersion
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.util.date.GMTDate
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.InternalAPI
import io.ktor.utils.io.close
import io.ktor.utils.io.writeStringUtf8
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.io.IOException
import kotlin.coroutines.CoroutineContext

@OptIn(InternalAPI::class)
internal open class MockSseClientEngine(
    private val endpoint: String,
    private val onPostRequest: (postRequest: HttpRequestData) -> Unit,
    override val dispatcher: CoroutineDispatcher = Dispatchers.Default,
) : HttpClientEngine {

    override val config = HttpClientEngineConfig()

    private val job = SupervisorJob()
    override val coroutineContext: CoroutineContext = dispatcher + job

    private val channel by lazy { ByteChannel(true) }

    override suspend fun execute(data: HttpRequestData): HttpResponseData = when (data.method) {
        HttpMethod.Get -> respondWithSseEndpointEvent()

        HttpMethod.Post -> {
            onPostRequest(data)
            respondWithAccepted()
        }

        else -> error("Unsupported method: ${data.method}")
    }

    override fun close() {
        channel.close()
        job.cancel()
    }

    /**
     * Closes the SSE byte channel without disposing the engine, simulating a server-side
     * disconnect of the SSE stream.
     */
    fun disconnectSseStream(cause: IOException = IOException("Connection reset")) {
        channel.close(cause)
    }

    suspend fun writeSse(text: String) = channel.writeStringUtf8(text)

    private fun responseContext(): CoroutineContext = dispatcher + Job()

    private suspend fun respondWithSseEndpointEvent(): HttpResponseData {
        channel.writeStringUtf8(endpointEvent())
        channel.flush()
        return HttpResponseData(
            statusCode = HttpStatusCode.OK,
            requestTime = GMTDate(),
            headers = headersOf("Content-Type", "text/event-stream"),
            version = HttpProtocolVersion.HTTP_1_1,
            body = channel,
            callContext = responseContext(),
        )
    }

    private fun endpointEvent(): String = buildString {
        appendLine("event: endpoint")
        appendLine("data: $endpoint")
        appendLine()
    }

    private fun respondWithAccepted(): HttpResponseData = HttpResponseData(
        statusCode = HttpStatusCode.Accepted,
        requestTime = GMTDate(),
        headers = Headers.Empty,
        version = HttpProtocolVersion.HTTP_1_1,
        body = ByteReadChannel.Empty,
        callContext = responseContext(),
    )
}
