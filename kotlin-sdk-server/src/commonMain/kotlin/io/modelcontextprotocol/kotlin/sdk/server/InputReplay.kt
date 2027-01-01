package io.modelcontextprotocol.kotlin.sdk.server

import io.modelcontextprotocol.kotlin.sdk.InternalMcpApi
import io.modelcontextprotocol.kotlin.sdk.types.ElicitRequest
import io.modelcontextprotocol.kotlin.sdk.types.ElicitRequestURLParams
import io.modelcontextprotocol.kotlin.sdk.types.InputRequest
import io.modelcontextprotocol.kotlin.sdk.types.InputRequiredResult
import io.modelcontextprotocol.kotlin.sdk.types.InputResponse
import io.modelcontextprotocol.kotlin.sdk.types.InputResponseRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.Request
import io.modelcontextprotocol.kotlin.sdk.types.RequestResult
import io.modelcontextprotocol.kotlin.sdk.types.withInput
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

internal class InputReplay(
    val session: ServerSession,
    private val job: Job,
    private val answers: Map<String, InputResponse>,
) : AbstractCoroutineContextElement(InputReplay) {

    private val mutex = Mutex()
    private val asked = mutableMapOf<String, InputRequest>()

    val unanswered: Map<String, InputRequest> get() = asked - answers.keys

    val usedAnswers: Map<String, InputResponse> get() = answers.filterKeys { it in asked }

    suspend fun ask(request: InputRequest): InputResponse {
        currentCoroutineContext().ensureActive()
        val question = when (val params = request.params) {
            is ElicitRequestURLParams -> ElicitRequest(params.copy(elicitationId = null))
            else -> request
        }
        val digest = question.digest().toHexString()
        val key = mutex.withLock {
            val repeats = asked.keys.count { it.startsWith(digest) }
            "$digest-$repeats".also { asked[it] = question }
        }
        answers[key]?.let { return it }

        val interruption = CancellationException("Waiting for the client to answer ${request.method.value}")
        job.cancelChildren(interruption)
        throw interruption
    }

    companion object Key : CoroutineContext.Key<InputReplay>
}

@OptIn(InternalMcpApi::class)
internal suspend fun <T : Request> ServerSession.replay(
    request: T,
    params: InputResponseRequestParams,
    handler: suspend (T) -> RequestResult?,
): RequestResult? = coroutineScope {
    val state = params.requestState?.let { requestStates.decode(request, it) }
    val answers = state?.answers.orEmpty() + params.inputResponses.orEmpty()
    val replay = InputReplay(this@replay, coroutineContext.job, answers)
    val result = try {
        withContext(replay) { handler(request.withInput(answers.ifEmpty { null }, state?.handlerState)) }
    } catch (e: InputRequiredException) {
        e.result
    } catch (e: Exception) {
        if (replay.unanswered.isEmpty()) throw e
        return@coroutineScope InputRequiredResult(
            inputRequests = replay.unanswered,
            requestState = requestStates.encode(request, answers, state?.handlerState),
        )
    }

    if (result is InputRequiredResult) {
        result.inputRequests?.values?.forEach { clientConnection.requireClientCapabilities(it) }
        result.copy(requestState = requestStates.encode(request, replay.usedAnswers, result.requestState))
    } else {
        result
    }
}
