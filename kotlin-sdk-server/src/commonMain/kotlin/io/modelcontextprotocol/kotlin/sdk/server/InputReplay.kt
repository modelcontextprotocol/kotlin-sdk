package io.modelcontextprotocol.kotlin.sdk.server

import io.modelcontextprotocol.kotlin.sdk.InternalMcpApi
import io.modelcontextprotocol.kotlin.sdk.shared.RequestOptions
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

private const val KEY_PREFIX = "kotlin-sdk-"
private const val HANDLER_KEY_PREFIX = "${KEY_PREFIX}handler-"

internal class InputReplay(
    val session: ServerSession,
    private val answers: Map<String, InputResponse>,
    private val askClient: suspend (InputRequest, RequestOptions?) -> InputResponse,
) : AbstractCoroutineContextElement(InputReplay) {

    private val mutex = Mutex()
    private val asked = mutableSetOf<String>()
    private val pending = mutableMapOf<String, InputRequest>()
    private val newAnswers = mutableMapOf<String, InputResponse>()

    val unanswered: Map<String, InputRequest> get() = pending.toMap()

    val usedAnswers: Map<String, InputResponse> get() = answers.filterKeys { it in asked } + newAnswers

    suspend fun ask(request: InputRequest, options: RequestOptions?): InputResponse {
        currentCoroutineContext().ensureActive()
        val question = when (val params = request.params) {
            is ElicitRequestURLParams -> ElicitRequest(params.copy(elicitationId = null))
            else -> request
        }
        val digest = KEY_PREFIX + question.digest().toHexString()
        val key = mutex.withLock {
            val repeats = asked.count { it.startsWith(digest) }
            "$digest-$repeats".also {
                asked += it
                if (it !in answers) pending[it] = question
            }
        }
        return answers[key] ?: askClient(request, options).also {
            mutex.withLock {
                pending -= key
                newAnswers[key] = it
            }
        }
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
    val job = coroutineContext.job
    val replay = InputReplay(this@replay, answers) { question, _ ->
        val interruption = CancellationException("Waiting for the client to answer ${question.method.value}")
        job.cancelChildren(interruption)
        throw interruption
    }
    val ownAnswers = answers
        .filterKeys { !it.startsWith(KEY_PREFIX) || it.startsWith(HANDLER_KEY_PREFIX) }
        .mapKeys { (key, _) -> key.removePrefix(HANDLER_KEY_PREFIX) }
    val result = try {
        withContext(replay) { handler(request.withInput(ownAnswers.ifEmpty { null }, state?.handlerState)) }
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
        result.copy(
            inputRequests = result.inputRequests?.mapKeys { (key, _) ->
                if (key.startsWith(KEY_PREFIX)) HANDLER_KEY_PREFIX + key else key
            },
            requestState = requestStates.encode(request, replay.usedAnswers, result.requestState),
        )
    } else {
        result
    }
}
