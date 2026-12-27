package com.mobiinfer.demo.agent.online

import com.mobiinfer.demo.LocalServerChatClient.ChatCompletionRequest
import com.mobiinfer.demo.LocalServerChatClient.StreamEvent
import com.mobiinfer.demo.agent.AgentMessage
import com.mobiinfer.demo.agent.ChatCompletionSource
import com.mobiinfer.demo.monitor.CallLog
import com.mobiinfer.demo.monitor.DecodeMeter
import com.mobiinfer.demo.monitor.ModelRef
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map

/**
 * Sends each completion to the model its conversation is switched to. The
 * phone is the fallback: when the online model fails before its first token,
 * the same request is answered on the device, and the reply says so. Once a
 * token was shown the reply is the online model's, cut short or not; it is
 * never mixed with another model's words.
 */
class RoutedChatCompletionSource(
    private val local: ChatCompletionSource,
    private val online: ChatCompletionSource,
    /** Read for every call, so a switch made between turns applies to the next one. */
    private val route: (String?) -> ChatRoute,
    private val agentSession: () -> String?,
    private val canFallBack: () -> Boolean,
    private val settings: () -> OnlineSettings,
    private val calls: CallLog,
    /** The online model's own speed, kept apart from the phone's. */
    val meter: DecodeMeter,
    private val onFallBack: () -> Unit = {},
) : ChatCompletionSource {

    /** Only agent requests use the running agent's session. */
    fun routeNow(): ChatRoute = route(agentSession())

    override fun stream(request: ChatCompletionRequest): Flow<StreamEvent> =
        streamFor(agentSession(), request)

    /** Pin the conversation to the request, but recheck its route and consent at collection. */
    internal fun streamFor(conversationId: String?, request: ChatCompletionRequest): Flow<StreamEvent> = flow {
        val observer = kotlin.coroutines.coroutineContext[com.mobiinfer.demo.agent.RouteObserver]
        val remote = route(conversationId) == ChatRoute.ONLINE
        observer?.record?.invoke(remote, false)
        if (!remote) {
            emitAll(local.stream(request))
            return@flow
        }
        val model = ModelRef.online(settings().model)
        val timing = calls.time(model)
        meter.requestStarted()
        var shown = false
        var completed: StreamEvent.Completed? = null
        var failure: Throwable? = null
        try {
            online.stream(request).collect { event ->
                if (event.isToken) shown = true
                if (event is StreamEvent.Completed) completed = event
                timing.onEvent(event)
                meter.onEvent(event)
                emit(if (event is StreamEvent.Completed) event.copy(model = model.id) else event)
            }
        } catch (e: CancellationException) {
            // The turn was stopped: the call ended early, and the log says so.
            timing.failed()
            meter.failed()
            throw e
        } catch (e: Exception) {
            failure = e
        }
        if (failure == null) {
            timing.finished(completed?.usage)
            return@flow
        }
        timing.failed()
        meter.failed()
        val problem = failure
        if (shown || !canFallBack()) throw problem

        // Nothing was shown, so the turn can be the phone's as if it had been asked first.
        observer?.record?.invoke(false, true)
        onFallBack()
        try {
            emitAll(
                local.stream(request).map { event ->
                    // The answer is the phone's own: it carries neither the online model's name nor a note of it.
                    if (event is StreamEvent.Completed) event.copy(model = null, note = AgentMessage.NOTE_FELL_BACK) else event
                },
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Neither could answer; the online failure is the one worth reading, with the phone's after it.
            problem.addSuppressed(e)
            throw problem
        }
        calls.markFellBack()
    }

    private val StreamEvent.isToken: Boolean
        get() = this is StreamEvent.ReasoningDelta || this is StreamEvent.ContentDelta || this is StreamEvent.ToolCallDelta
}
