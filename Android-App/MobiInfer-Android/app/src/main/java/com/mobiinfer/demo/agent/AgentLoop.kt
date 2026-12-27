package com.mobiinfer.demo.agent

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

/**
 * The conversation the model sees: system prompt, transcript and tools
 * (pi-agent-core's `AgentContext`). The loop appends to [messages] as it goes.
 */
class AgentContext(
    val systemPrompt: String,
    val messages: MutableList<AgentMessage>,
    val tools: List<AgentTool>,
)

/** State handed to the per-turn hooks after `TurnEnd`. */
class TurnContext(
    val message: AgentMessage.Assistant,
    val toolResults: List<AgentMessage.ToolResult>,
    val context: AgentContext,
    /** Messages produced since the run started, prompts included. */
    val newMessages: List<AgentMessage>,
)

/** Replacement state for the next turn, returned from `prepareNextTurn`. */
class AgentLoopTurnUpdate(val context: AgentContext)

class BeforeToolCallContext(
    val assistantMessage: AgentMessage.Assistant,
    val toolCall: ContentBlock.ToolCall,
    /** Arguments after validation against the tool's schema. */
    val args: Map<String, Any?>,
    val context: AgentContext,
)

/** Return `block = true` from `beforeToolCall` to refuse a call; [reason] is reported to the model. */
class BeforeToolCallResult(val block: Boolean, val reason: String? = null)

class AfterToolCallContext(
    val assistantMessage: AgentMessage.Assistant,
    val toolCall: ContentBlock.ToolCall,
    val args: Map<String, Any?>,
    val result: AgentToolResult,
    val isError: Boolean,
    val context: AgentContext,
)

/** Field-by-field override of a tool result; null keeps the executed value. */
class AfterToolCallResult(
    val content: List<ContentBlock>? = null,
    val details: Any? = null,
    val isError: Boolean? = null,
    val terminate: Boolean? = null,
)

/**
 * Hooks of the loop, all optional; each is the option of the same name in
 * pi-agent-core's `AgentLoopConfig`.
 *
 * - [transformContext]: work on the transcript before every model call
 *   (pruning, injected context) without changing it.
 * - [convertToLlm]: final filter or translation before the model call.
 * - [shouldStopAfterTurn]: end the run gracefully after the current turn.
 * - [prepareNextTurn]: replace the context before the next turn (compaction).
 * - [steeringMessages]: messages queued by the user while the agent works;
 *   injected once the current turn's tool calls have run.
 * - [followUpMessages]: messages to process only once the agent would stop.
 * - [toolExecution]: parallel (default) or one by one.
 * - [beforeToolCall]: approve or refuse a call after its arguments validated.
 * - [afterToolCall]: inspect or override a tool's result.
 * - [maxTurns]: model calls allowed in one run. On the last of them the model
 *   gets no tools and is told to answer, so a run always ends even when the
 *   model would keep calling tools. 0 means no limit.
 */
class AgentLoopConfig(
    val transformContext: (suspend (List<AgentMessage>) -> List<AgentMessage>)? = null,
    val convertToLlm: (suspend (List<AgentMessage>) -> List<AgentMessage>)? = null,
    val shouldStopAfterTurn: (suspend (TurnContext) -> Boolean)? = null,
    val prepareNextTurn: (suspend (TurnContext) -> AgentLoopTurnUpdate?)? = null,
    val steeringMessages: (suspend () -> List<AgentMessage>)? = null,
    val followUpMessages: (suspend () -> List<AgentMessage>)? = null,
    val toolExecution: ToolExecutionMode = ToolExecutionMode.PARALLEL,
    val beforeToolCall: (suspend (BeforeToolCallContext) -> BeforeToolCallResult?)? = null,
    val afterToolCall: (suspend (AfterToolCallContext) -> AfterToolCallResult?)? = null,
    val maxTurns: Int = DEFAULT_MAX_TURNS,
) {
    companion object {
        const val DEFAULT_MAX_TURNS = 24
        const val NO_TURN_LIMIT = 0
    }
}

/**
 * The agent loop, a Kotlin port of pi-agent-core's `agent-loop.js`.
 *
 * A turn is one model call plus the tool calls it asked for. Tool calls from
 * one assistant message run in parallel unless the config or the tool says
 * otherwise. After each turn the steering queue is drained; the follow-up
 * queue is only read when the agent is about to stop, so a follow-up never
 * interrupts work in progress. `AgentEnd` is emitted exactly once per run.
 *
 * [abort] stops the model call or the tools in flight. The run then finishes
 * on its own with an [StopReason.ABORTED] turn and a normal `AgentEnd`, as Pi
 * does.
 */
class AgentLoop(
    private val llm: AgentLlmClient,
    private val config: AgentLoopConfig = AgentLoopConfig(),
) {
    private class ActiveRun(val owner: Job, val work: Job)

    @Volatile
    private var active: ActiveRun? = null

    /** The assistant message being streamed; kept in case the owner's scope dies mid-stream. */
    @Volatile
    private var streamingPartial: AgentMessage.Assistant? = null

    val isRunning: Boolean get() = active != null

    /** Stops the run after the work in flight; a no-op when nothing is running. */
    fun abort() {
        active?.work?.cancel()
    }

    /**
     * Runs the loop for [prompts] on top of [context], emitting [AgentEvent]s
     * through [emit]. Returns the messages the run produced, prompts included.
     *
     * Cancelling the caller's coroutine ends the run for good: what streamed
     * so far is still emitted as an aborted turn before the cancellation
     * propagates.
     */
    suspend fun run(
        prompts: List<AgentMessage>,
        context: AgentContext,
        emit: suspend (AgentEvent) -> Unit,
    ): List<AgentMessage> {
        require(prompts.isNotEmpty()) { "An agent run needs at least one prompt message" }
        val owner = currentCoroutineContext()[Job] ?: error("AgentLoop.run must run inside a coroutine scope")
        check(active == null) { "AgentLoop is already running" }
        // A private child job: aborting cancels only the model call and the
        // tools in flight, while this coroutine stays alive to close the run.
        // A supervisor, so a failing tool job is reported to its caller instead
        // of taking the owner down with it.
        val run = ActiveRun(owner, SupervisorJob(owner))
        active = run
        val newMessages = ArrayList<AgentMessage>(prompts.size + 8)
        try {
            emit(AgentEvent.AgentStart)
            emit(AgentEvent.TurnStart)
            for (prompt in prompts) {
                emit(AgentEvent.MessageStart(prompt))
                emit(AgentEvent.MessageEnd(prompt))
                context.messages += prompt
                newMessages += prompt
            }
            runLoop(context, newMessages, run, emit)
        } catch (e: CancellationException) {
            if (owner.isActive) throw e
            // The owner is gone (Activity destroyed, scope cancelled). Nothing
            // more can be produced, but the partial answer must still be seen.
            withContext(NonCancellable) {
                emitAbortedRun(context, newMessages, emit)
            }
            throw e
        } finally {
            streamingPartial = null
            active = null
            run.work.cancel()
        }
        return newMessages
    }

    private suspend fun runLoop(
        initialContext: AgentContext,
        newMessages: MutableList<AgentMessage>,
        run: ActiveRun,
        emit: suspend (AgentEvent) -> Unit,
    ) {
        var context = initialContext
        var firstTurn = true
        var turns = 0
        // The user may have typed while the previous run was finishing.
        var pending = config.steeringMessages?.invoke().orEmpty()
        // Outer loop: continues when follow-ups are queued after the agent would stop.
        while (true) {
            var hasMoreToolCalls = true
            // Inner loop: tool calls and steering messages.
            while (hasMoreToolCalls || pending.isNotEmpty()) {
                if (firstTurn) {
                    firstTurn = false
                } else {
                    emit(AgentEvent.TurnStart)
                }
                for (message in pending) {
                    emit(AgentEvent.MessageStart(message))
                    emit(AgentEvent.MessageEnd(message))
                    context.messages += message
                    newMessages += message
                }
                pending = emptyList()

                turns += 1
                val withoutTools = config.maxTurns > 0 && turns >= config.maxTurns
                val message = streamAssistantResponse(context, run, emit, withoutTools)
                newMessages += message
                if (message.stopReason == StopReason.ERROR || message.stopReason == StopReason.ABORTED) {
                    emit(AgentEvent.TurnEnd(message, emptyList()))
                    emit(AgentEvent.AgentEnd(newMessages.toList()))
                    return
                }
                if (withoutTools && message.toolCalls.isNotEmpty()) {
                    // Tools were asked for on a turn that offers none. The calls are
                    // answered rather than run, so the transcript stays well formed,
                    // and the run ends here whatever the model does next.
                    val refused = message.toolCalls.map { call ->
                        AgentMessage.ToolResult(call.id, call.name, toolResultText(TURN_LIMIT_RESULT), isError = true)
                    }
                    for (result in refused) {
                        context.messages += result
                        newMessages += result
                        emit(AgentEvent.MessageStart(result))
                        emit(AgentEvent.MessageEnd(result))
                    }
                    emit(AgentEvent.TurnEnd(message, refused))
                    emit(AgentEvent.AgentEnd(newMessages.toList()))
                    return
                }

                val toolCalls = message.toolCalls
                val toolResults = ArrayList<AgentMessage.ToolResult>(toolCalls.size)
                hasMoreToolCalls = false
                if (toolCalls.isNotEmpty()) {
                    val batch = executeToolCalls(context, message, toolCalls, run, emit)
                    toolResults.addAll(batch.messages)
                    hasMoreToolCalls = !batch.terminate
                    context.messages.addAll(toolResults)
                    newMessages.addAll(toolResults)
                }
                emit(AgentEvent.TurnEnd(message, toolResults))
                context = try {
                    // Under the run's own job, so an abort also stops a summary being written here.
                    withContext(run.work) {
                        config.prepareNextTurn?.invoke(TurnContext(message, toolResults, context, newMessages))
                    }?.context ?: context
                } catch (e: CancellationException) {
                    // The owner lives, so the run was aborted while the next turn was
                    // being prepared: the context stays as it is and the loop closes
                    // the run as it does after any abort.
                    run.owner.ensureActive()
                    context
                }
                if (config.shouldStopAfterTurn?.invoke(TurnContext(message, toolResults, context, newMessages)) == true) {
                    emit(AgentEvent.AgentEnd(newMessages.toList()))
                    return
                }
                pending = config.steeringMessages?.invoke().orEmpty()
            }
            // The agent would stop here; follow-ups get the last word.
            val followUps = config.followUpMessages?.invoke().orEmpty()
            if (followUps.isNotEmpty()) {
                pending = followUps
                continue
            }
            break
        }
        emit(AgentEvent.AgentEnd(newMessages.toList()))
    }

    private suspend fun streamAssistantResponse(
        context: AgentContext,
        run: ActiveRun,
        emit: suspend (AgentEvent) -> Unit,
        withoutTools: Boolean = false,
    ): AgentMessage.Assistant {
        // Aborted between turns: nothing is requested, the run closes.
        if (!run.work.isActive) {
            val aborted = AgentMessage.Assistant(stopReason = StopReason.ABORTED)
            context.messages += aborted
            emit(AgentEvent.MessageStart(aborted))
            emit(AgentEvent.MessageEnd(aborted))
            return aborted
        }
        val messages = config.transformContext?.invoke(context.messages) ?: context.messages
        val llmMessages = config.convertToLlm?.invoke(messages) ?: messages
        // A snapshot: the transcript keeps growing while the request is in flight.
        val request = AgentLlmRequest(
            systemPrompt = if (withoutTools) context.systemPrompt + TURN_LIMIT_NOTE else context.systemPrompt,
            messages = llmMessages.toList(),
            tools = if (withoutTools) emptyList() else context.tools,
        )
        var started = false
        val final = try {
            withContext(run.work) {
                llm.stream(request) { delta, partial ->
                    streamingPartial = partial
                    if (!started) {
                        started = true
                        // Like Pi's `start` event: the empty message opens the turn
                        // and is replaced by the finished one below.
                        context.messages += AgentMessage.Assistant()
                        emit(AgentEvent.MessageStart(context.messages.last()))
                    }
                    emit(AgentEvent.MessageUpdate(partial, delta))
                }
            }
        } catch (e: CancellationException) {
            // The owner's scope died: end the run. An abort of our own job
            // keeps the partial answer and reports it as an aborted turn.
            run.owner.ensureActive()
            (streamingPartial ?: AgentMessage.Assistant()).copy(stopReason = StopReason.ABORTED)
        }
        streamingPartial = null
        if (started) {
            context.messages[context.messages.size - 1] = final
        } else {
            context.messages += final
            emit(AgentEvent.MessageStart(final))
        }
        emit(AgentEvent.MessageEnd(final))
        return final
    }

    private class ToolBatch(val messages: List<AgentMessage.ToolResult>, val terminate: Boolean)

    private sealed class Preparation {
        class Immediate(val result: AgentToolResult) : Preparation()

        class Prepared(
            val toolCall: ContentBlock.ToolCall,
            val tool: AgentTool,
            val args: Map<String, Any?>,
        ) : Preparation()
    }

    private class Executed(val result: AgentToolResult, val isError: Boolean)

    private class FinalizedCall(
        val toolCall: ContentBlock.ToolCall,
        val result: AgentToolResult,
        val isError: Boolean,
    )

    /**
     * A tool call in flight. The outcome is recorded here rather than returned:
     * an aborted job cannot hand a value back through its `Deferred`.
     */
    private class ToolRun(val toolCall: ContentBlock.ToolCall) {
        var deferred: Deferred<*>? = null

        @Volatile
        var finalized: FinalizedCall? = null

        @Volatile
        var endEmitted: Boolean = false
    }

    private suspend fun executeToolCalls(
        context: AgentContext,
        message: AgentMessage.Assistant,
        toolCalls: List<ContentBlock.ToolCall>,
        run: ActiveRun,
        emit: suspend (AgentEvent) -> Unit,
    ): ToolBatch {
        val hasSequentialToolCall = toolCalls.any { call ->
            context.tools.any { it.name == call.name && it.executionMode == ToolExecutionMode.SEQUENTIAL }
        }
        val finalized = if (config.toolExecution == ToolExecutionMode.SEQUENTIAL || hasSequentialToolCall) {
            executeToolCallsSequential(context, message, toolCalls, run, emit)
        } else {
            executeToolCallsParallel(context, message, toolCalls, run, emit)
        }
        // Results reach the transcript in the order the model asked for them.
        val messages = finalized.map { call ->
            AgentMessage.ToolResult(call.toolCall.id, call.toolCall.name, call.result.content, call.isError)
        }
        for (result in messages) {
            emit(AgentEvent.MessageStart(result))
            emit(AgentEvent.MessageEnd(result))
        }
        val terminate = finalized.isNotEmpty() && finalized.all { it.result.terminate == true }
        return ToolBatch(messages, terminate)
    }

    private suspend fun executeToolCallsSequential(
        context: AgentContext,
        message: AgentMessage.Assistant,
        toolCalls: List<ContentBlock.ToolCall>,
        run: ActiveRun,
        emit: suspend (AgentEvent) -> Unit,
    ): List<FinalizedCall> = coroutineScope {
        val finalized = ArrayList<FinalizedCall>(toolCalls.size)
        for (toolCall in toolCalls) {
            emit(AgentEvent.ToolExecutionStart(toolCall.id, toolCall.name, toolCall.arguments))
            finalized += awaitTool(launchToolCall(context, message, toolCall, run, emit), run, emit)
            if (!run.work.isActive) break
        }
        finalized
    }

    private suspend fun executeToolCallsParallel(
        context: AgentContext,
        message: AgentMessage.Assistant,
        toolCalls: List<ContentBlock.ToolCall>,
        run: ActiveRun,
        emit: suspend (AgentEvent) -> Unit,
    ): List<FinalizedCall> = coroutineScope {
        // Calls are prepared one by one, so hooks run in a deterministic order,
        // then the allowed ones execute concurrently.
        val started = ArrayList<ToolRun>(toolCalls.size)
        for (toolCall in toolCalls) {
            emit(AgentEvent.ToolExecutionStart(toolCall.id, toolCall.name, toolCall.arguments))
            started += launchToolCall(context, message, toolCall, run, emit)
            if (!run.work.isActive) break
        }
        started.map { awaitTool(it, run, emit) }
    }

    /** Prepares one call: a refused or invalid one ends right here, the rest start now. */
    private suspend fun CoroutineScope.launchToolCall(
        context: AgentContext,
        message: AgentMessage.Assistant,
        toolCall: ContentBlock.ToolCall,
        run: ActiveRun,
        emit: suspend (AgentEvent) -> Unit,
    ): ToolRun {
        val toolRun = ToolRun(toolCall)
        when (val preparation = prepareToolCall(context, message, toolCall, run)) {
            is Preparation.Immediate -> {
                val call = FinalizedCall(toolCall, preparation.result, isError = true)
                toolRun.finalized = call
                emitToolExecutionEnd(toolRun, call, emit)
            }
            is Preparation.Prepared -> {
                toolRun.deferred = async(run.work) {
                    executeToolCall(toolRun, context, message, preparation, run, emit)
                }
            }
        }
        return toolRun
    }

    /** The tool's own job. `ToolExecutionEnd` is only emitted from here while the job is alive. */
    private suspend fun executeToolCall(
        toolRun: ToolRun,
        context: AgentContext,
        message: AgentMessage.Assistant,
        prepared: Preparation.Prepared,
        run: ActiveRun,
        emit: suspend (AgentEvent) -> Unit,
    ) {
        val toolCall = prepared.toolCall
        val executed = try {
            Executed(
                prepared.tool.execute(
                    ToolCallContext(toolCall.id, AgentArgs(prepared.args)) { partial ->
                        emit(AgentEvent.ToolExecutionUpdate(toolCall.id, toolCall.name, toolCall.arguments, partial))
                    }
                ),
                isError = false,
            )
        } catch (e: CancellationException) {
            if (!run.owner.isActive) throw e
            toolRun.finalized = FinalizedCall(toolCall, AgentToolResult.error("Operation aborted", AppEvent.Failure.ABORTED), isError = true)
            return
        } catch (e: Exception) {
            val cause = when (e) {
                is SecurityException, is com.mobiinfer.demo.agent.device.CapabilityRefused -> AppEvent.Failure.REFUSED
                is PageRequestFailed -> when (e.status) {
                    401, 403, 407, 429 -> AppEvent.Failure.REFUSED
                    408, 504 -> AppEvent.Failure.TIMEOUT
                    else -> AppEvent.Failure.IO
                }
                is java.net.SocketTimeoutException -> AppEvent.Failure.TIMEOUT
                is java.net.UnknownHostException, is java.net.SocketException -> AppEvent.Failure.NETWORK
                is java.io.IOException -> AppEvent.Failure.IO
                is IllegalArgumentException -> AppEvent.Failure.INVALID
                else -> AppEvent.Failure.OTHER
            }
            Executed(AgentToolResult.error(e.message ?: e.javaClass.simpleName, cause, ToolFailure.from(e)), isError = true)
        }
        val call = try {
            finalizeExecutedToolCall(context, message, prepared, executed)
        } catch (e: CancellationException) {
            if (!run.owner.isActive) throw e
            // Aborted inside the hook: keep the result as executed.
            FinalizedCall(toolCall, executed.result, executed.isError)
        }
        toolRun.finalized = call
        // Throws if the job was aborted a moment ago; the awaiter emits it then.
        emitToolExecutionEnd(toolRun, call, emit)
    }

    private suspend fun awaitTool(toolRun: ToolRun, run: ActiveRun, emit: suspend (AgentEvent) -> Unit): FinalizedCall {
        val deferred = toolRun.deferred
        if (deferred != null) {
            try {
                deferred.await()
            } catch (e: CancellationException) {
                // Our own abort; the owner's cancellation is rethrown here.
                run.owner.ensureActive()
            } catch (e: Exception) {
                if (toolRun.finalized == null) {
                    toolRun.finalized = FinalizedCall(
                        toolRun.toolCall,
                        AgentToolResult.error(e.message ?: e.javaClass.simpleName),
                        isError = true,
                    )
                }
            }
        }
        val call = toolRun.finalized
            ?: FinalizedCall(toolRun.toolCall, AgentToolResult.error("Operation aborted", AppEvent.Failure.ABORTED), isError = true)
        emitToolExecutionEnd(toolRun, call, emit)
        return call
    }

    private suspend fun emitToolExecutionEnd(
        toolRun: ToolRun,
        call: FinalizedCall,
        emit: suspend (AgentEvent) -> Unit,
    ) {
        if (toolRun.endEmitted) return
        emit(AgentEvent.ToolExecutionEnd(toolRun.toolCall.id, toolRun.toolCall.name, call.result, call.isError))
        // Only once the event is out: if this throws (the job was just aborted)
        // the awaiter must still deliver it.
        toolRun.endEmitted = true
    }

    private suspend fun prepareToolCall(
        context: AgentContext,
        message: AgentMessage.Assistant,
        toolCall: ContentBlock.ToolCall,
        run: ActiveRun,
    ): Preparation {
        val tool = context.tools.firstOrNull { it.name == toolCall.name }
            ?: return Preparation.Immediate(AgentToolResult.error("Tool ${toolCall.name} not found", AppEvent.Failure.INVALID, ToolFailure("UNKNOWN_TOOL")))
        return try {
            val preparedJson = tool.prepareArguments?.invoke(toolCall.arguments) ?: toolCall.arguments
            val args = AgentJson.parseArguments(preparedJson)
            JsonSchema.validate(tool.schema, args)?.let { violation ->
                return Preparation.Immediate(
                    AgentToolResult.error("Invalid arguments for ${tool.name}: $violation", AppEvent.Failure.INVALID, ToolFailure("INVALID_ARGUMENTS"))
                )
            }
            if (!run.work.isActive) {
                return Preparation.Immediate(AgentToolResult.error("Operation aborted", AppEvent.Failure.ABORTED))
            }
            val before = config.beforeToolCall?.invoke(BeforeToolCallContext(message, toolCall, args, context))
            if (!run.work.isActive) {
                return Preparation.Immediate(AgentToolResult.error("Operation aborted", AppEvent.Failure.ABORTED))
            }
            if (before?.block == true) {
                return Preparation.Immediate(
                    AgentToolResult.error(before.reason ?: "Tool execution was blocked", AppEvent.Failure.REFUSED)
                )
            }
            Preparation.Prepared(toolCall, tool, args)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Preparation.Immediate(AgentToolResult.error(e.message ?: e.javaClass.simpleName))
        }
    }

    private suspend fun finalizeExecutedToolCall(
        context: AgentContext,
        message: AgentMessage.Assistant,
        prepared: Preparation.Prepared,
        executed: Executed,
    ): FinalizedCall {
        var result = executed.result
        var isError = executed.isError
        try {
            val after = config.afterToolCall?.invoke(
                AfterToolCallContext(message, prepared.toolCall, prepared.args, result, isError, context)
            )
            if (after != null) {
                result = AgentToolResult(
                    content = after.content ?: result.content,
                    details = after.details ?: result.details,
                    terminate = after.terminate ?: result.terminate,
                    failure = result.failure,
                )
                isError = after.isError ?: isError
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            result = AgentToolResult.error(e.message ?: e.javaClass.simpleName)
            isError = true
        }
        return FinalizedCall(prepared.toolCall, result, isError)
    }

    /** The owner's scope is gone: record the partial answer and close the run. */
    private suspend fun emitAbortedRun(
        context: AgentContext,
        newMessages: MutableList<AgentMessage>,
        emit: suspend (AgentEvent) -> Unit,
    ) {
        val partial = streamingPartial ?: return
        streamingPartial = null
        val aborted = partial.copy(stopReason = StopReason.ABORTED)
        val index = context.messages.indexOfLast { it === partial }
        if (index >= 0) context.messages[index] = aborted
        newMessages += aborted
        emit(AgentEvent.MessageEnd(aborted))
        emit(AgentEvent.TurnEnd(aborted, emptyList()))
        emit(AgentEvent.AgentEnd(newMessages.toList()))
    }

    private companion object {
        const val TURN_LIMIT_NOTE =

            "\n\nThis run has used all of its turns, so it has no tools left. Answer the user now in plain text. " +
                "If the task is not finished, say what was done and what is still open."

        const val TURN_LIMIT_RESULT = "Not run: the agent had reached its turn limit."
    }
}
