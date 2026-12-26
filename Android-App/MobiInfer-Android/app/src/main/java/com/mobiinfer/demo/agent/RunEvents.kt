package com.mobiinfer.demo.agent

import java.util.UUID

/** One run's public events, independent of any classifier's batching or cooldown.
 * Tool completions may arrive in parallel and out of order. Compare full targets
 * here, before truncation. Never put the comparison key in the event stream. */
internal class RunEvents(private val session: String?) {
    private val id = UUID.randomUUID().toString()
    private val start = System.nanoTime()
    private var turn = 0
    private var stopReason: StopReason? = null
    private data class Call(val started: Long, val target: Any?)
    private val calls = mutableMapOf<String, Call>()
    private var lastTool: String? = null
    private var lastTarget: Any? = null
    private var lastFailure: AppEvent.Failure? = null
    private var failures = 0

    private fun trace(callId: String? = null) =
        AppEvent.Trace(id, turn, (System.nanoTime() - start) / 1_000_000, callId)

    fun started(byDecision: Boolean) = AppEvent.RunStarted(session, byDecision, trace())

    fun finished(error: String?, cancelled: Boolean, byDecision: Boolean): AppEvent.RunFinished {
        val outcome = when {
            cancelled || stopReason == StopReason.ABORTED -> AppEvent.Outcome.CANCELLED
            error != null || stopReason == StopReason.ERROR -> AppEvent.Outcome.FAILED
            else -> AppEvent.Outcome.COMPLETED
        }
        return AppEvent.RunFinished(AppEvent.cut(error.orEmpty()), session, byDecision, trace(), outcome, stopReason)
    }

    fun step(event: AgentEvent, byDecision: Boolean): AppEvent? {
        when (event) {
            AgentEvent.TurnStart -> turn++
            is AgentEvent.MessageEnd -> when (val message = event.message) {
                is AgentMessage.User -> {
                    failures = 0
                    lastTarget = null
                    return AppEvent.PromptReceived(AppEvent.cut(message.text), session, byDecision, trace())
                }
                is AgentMessage.Assistant -> {
                    stopReason = message.stopReason
                    if (stopReason != StopReason.TOOL_USE && message.text.isNotBlank()) {
                        return AppEvent.ReplyFinished(AppEvent.cut(message.text), session, byDecision, trace())
                    }
                }
                else -> Unit
            }
            is AgentEvent.ToolExecutionStart -> {
                val stamp = trace(event.toolCallId)
                val target = if (event.args.length > MAX_ARGUMENTS) null else runCatching {
                    val args = AgentJson.parseArguments(event.args)
                    if (event.toolName == "fetch_url") args["url"] as? String else args
                }.getOrNull()
                calls[event.toolCallId] = Call(stamp.elapsedMs, target)
                return AppEvent.ToolCalled(event.toolName, AppEvent.cut(event.args), session, byDecision, stamp)
            }
            is AgentEvent.ToolExecutionEnd -> {
                val stamp = trace(event.toolCallId)
                val call = calls.remove(event.toolCallId)
                val failure = if (event.isError) event.result.failure ?: AppEvent.Failure.OTHER else null
                failures = when {
                    failure == null -> 0
                    call?.target != null && lastTarget == call.target && lastTool == event.toolName &&
                        lastFailure == failure -> failures + 1
                    else -> 1
                }
                lastTarget = call?.target
                lastTool = event.toolName
                lastFailure = failure
                return AppEvent.ToolFinished(
                    event.toolName, !event.isError,
                    AppEvent.cut((if (event.isError) "[failed] " else "") + event.result.text),
                    session, byDecision, stamp, failure, failures, call?.let { stamp.elapsedMs - it.started },
                )
            }
            else -> Unit
        }
        return null
    }

    private companion object {
        const val MAX_ARGUMENTS = 16_384
    }
}
