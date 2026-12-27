package com.mobiinfer.demo.agent

import com.mobiinfer.demo.agent.decision.ChatRecovery
import com.mobiinfer.demo.agent.decision.ReplyChoices
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Runs agents for the whole process, one at a time.
 *
 * A run belongs to the runtime rather than to a screen, so it keeps going
 * when the chat screen is stopped or rebuilt, which is what the keep-alive
 * service is for. Everything a run shows is in [snapshot]: a screen attaches
 * by collecting it, and can be rebuilt at any moment.
 *
 * The transcript given to [start] records every finished message of the run
 * in Pi's session format, so nothing the model saw is lost even though the
 * chat list keeps only what it can show.
 *
 * What a run did, step by step, is on [events], for rules to act on.
 */
class AgentRuntime(
    private val llm: AgentLlmClient,
    private val scope: CoroutineScope,
    private val tools: () -> List<AgentTool>,
    private val systemPrompt: () -> String,
    /** Tokens the loaded model can see at once; null leaves compaction off. */
    private val contextWindow: () -> Int? = { null },
    /**
     * True when [tools] changed since the runtime last read them, as after a
     * plugin was added or changed during a run. The next turn of that run is
     * then built on the new tools.
     */
    private val toolsChanged: () -> Boolean = { false },
    /**
     * True when the prompt changed since the runtime last built it, as when
     * the conversation switched between the phone and the online model during
     * a run. The next turn of that run is then built on the new prompt.
     */
    private val promptChanged: () -> Boolean = { false },
    /** The question open right now, if the owner keeps one; text typed while it is open answers it. */
    private val questions: OpenQuestions? = null,
    val inspector: RuntimeTrace = RuntimeTrace(),
    /** What a panel that asked for the feed is given, as JSON; null when there is nothing to feed it with. */
    private val panelFeed: suspend () -> String? = { null },
) {
    /** Installed by the provider before publishing the runtime. */
    internal var recovery: ChatRecovery? = null
    internal var replyChoices: ReplyChoices? = null

    internal fun invalidateSuggestions() {
        recovery?.invalidate()
        replyChoices?.invalidate()
    }

    private class Run(val loop: AgentLoop, val job: Job, @Volatile var byDecision: Boolean) {
        val stopRequested = AtomicBoolean(false)

        /** For work of the runtime's own between two loop runs, such as a summary; aborted with the run. */
        // Attaching a child starts a lazy parent. Wait until the run actually
        // needs side work so the first prompt cannot race RunStarted and its trace.
        val sideWork by lazy { SupervisorJob(job) }
    }

    private val lock = Any()
    private var run: Run? = null
    private val steering = ArrayList<AgentMessage>()
    private var projection = RunProjection(sessionId = null)

    private val _snapshot = MutableStateFlow<RunSnapshot?>(null)
    val snapshot: StateFlow<RunSnapshot?> = _snapshot.asStateFlow()

    // The newest are kept when a collector falls behind: how a run ended
    // matters more to a rule than a step in the middle of it.
    private val _events = MutableSharedFlow<AppEvent>(extraBufferCapacity = EVENT_BUFFER, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /**
     * What the agent did, as it does; see [AppEvent]. Nothing is kept for a
     * subscriber that comes later: [recentEvents] has the last ones instead.
     */
    val events: SharedFlow<AppEvent> = _events.asSharedFlow()

    private val eventLock = Any()
    private val recent = ArrayDeque<AppEvent>()

    /**
     * The last events, the newest last; for a rule being written against
     * what just happened. With [conversation], only its own: one chat's
     * model is not shown another's.
     */
    fun recentEvents(limit: Int = RECENT_DEFAULT, conversation: String? = null): List<AppEvent> = synchronized(eventLock) {
        recent.filter { conversation == null || it.conversation == conversation }.takeLast(limit.coerceIn(0, RECENT_MOST))
    }

    val isRunning: Boolean get() = synchronized(lock) { run != null }

    /**
     * The conversation of the run in progress, or of the last one; null before
     * any. What is on offer is read per conversation.
     */
    val currentSessionId: String? get() = _snapshot.value?.sessionId

    /**
     * True once a screen has taken the latest run's result into the chat it
     * shows. Until then the result is in [snapshot] and the transcript only:
     * a run that ended while no screen was drawing it has been saved by nobody,
     * so the next screen to open its conversation draws it from here.
     */
    @Volatile
    var resultTaken: Boolean = true
        private set

    /** Notes that the run in [snapshot] is now part of a chat. Ignored for a run since replaced. */
    fun markResultTaken(snapshot: RunSnapshot) {
        if (_snapshot.value !== snapshot) return
        resultTaken = true
    }

    /**
     * Starts a run for [prompt] on top of [history], belonging to the
     * conversation [sessionId]. Returns false when a run is already going;
     * the caller can then offer the text as steering.
     *
     * A run started by a rule's prompt action passes [byDecision]: its own
     * events then prompt or steer nothing.
     */
    fun start(
        history: List<AgentMessage>,
        prompt: AgentMessage.User,
        sessionId: String? = null,
        transcript: AgentTranscript? = null,
        byDecision: Boolean = false,
    ): Boolean {
        // One per run: a tool that failed the same way three times in a run is said to be hopeless.
        val repeats = RepeatGuard()
        val loop = AgentLoop(
            AgentLlmClient { request, delta ->
                inspector.infer(sessionId, request, contextWindow()) {
                    var first = true
                    llm.stream(request) { part, partial ->
                        if (first) {
                            first = false
                            inspector.firstDelta(sessionId)
                        }
                        delta(part, partial)
                    }
                }
            },
            AgentLoopConfig(
                steeringMessages = ::takeSteering,
                prepareNextTurn = { turn -> prepareNextTurn(turn, projection) },
                afterToolCall = { call ->
                    val said = if (call.isError) repeats.failed(call.toolCall.name, call.result.text) else null
                    said?.let { AfterToolCallResult(content = listOf(ContentBlock.Text(it))) }
                },
            ),
        )
        val events = RunEvents(sessionId)
        val job = synchronized(lock) {
            if (run != null) return false
            steering.clear()
            resultTaken = false
            projection = RunProjection(sessionId).also { it.queue(prompt) }
            scope.launch(start = CoroutineStart.LAZY) {
                execute(loop, prompt, history, sessionId, transcript, projection, events)
            }.also { run = Run(loop, it, byDecision) }
        }
        publish()
        // Before the job starts, so no step of the run comes before it.
        replyChoices?.invalidate()
        inspector.begin(sessionId)
        note(events.started(byDecision))
        job.start()
        return true
    }

    /**
     * Queues [text] for the running agent, which takes it once the current
     * turn's tool calls are done. Returns false when nothing is running.
     *
     * Text a rule steers with passes [byDecision]: what the run does from
     * here is the rule's doing too.
     */
    fun steer(text: String, byDecision: Boolean = false): Boolean {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return false
        // A text typed while a question is open is that question's answer, not a steering.
        if (!byDecision && questions?.answer(trimmed) == true) return true
        synchronized(lock) {
            val current = run ?: return false
            invalidateSuggestions()
            if (byDecision) current.byDecision = true
            val message = userMessage(trimmed)
            steering += message
            projection.queue(message)
        }
        publish()
        return true
    }

    /** Stops the run after the work in flight; what was produced so far is kept. */
    fun abort() {
        val current = synchronized(lock) { run } ?: return
        current.stopRequested.set(true)
        invalidateSuggestions()
        current.loop.abort()
        current.sideWork.cancel()
    }

    /** The loop asks for steering here, at its start and after every turn. */
    private fun takeSteering(): List<AgentMessage> = synchronized(lock) {
        val taken = steering.toList()
        steering.clear()
        taken
    }

    private fun publish() {
        _snapshot.value = synchronized(lock) { projection.snapshot() }
    }

    private fun compactor(): Compactor? =
        contextWindow()?.takeIf { it > 0 }?.let { Compactor(llm, Compactor.Config(it)) }

    /** Set by [requestCompaction]: the user wants the older turns summarized before the next model call. */
    private val compactionRequested = AtomicBoolean(false)

    /**
     * The user asked for the context to be compacted. It happens before the
     * agent's next reply, whether a run is going or the next one is started.
     */
    fun requestCompaction() {
        compactionRequested.set(true)
    }

    /**
     * Runs one of the tools for something other than the model, such as a
     * panel the agent designed; null when there is no such tool.
     */
    suspend fun call(name: String, args: Map<String, Any?>): AgentToolResult? =
        tools().firstOrNull { it.name == name }?.execute(ToolCallContext("panel", AgentArgs(args)) {})

    /** What a panel that asked for the feed is given: the engine's readings and whether a run is going. */
    suspend fun panelFeed(conversation: String? = null): String? {
        val feed = panelFeed() ?: return null
        if (conversation == null) return feed
        return AgentJson.write(AgentJson.parseObject(feed) + mapOf(
            "trace" to inspector.read(conversation, limit = 6),
        ))
    }

    /** The tools on offer, each with the first sentence of what it is for. */
    fun describeTools(): List<Pair<String, String>> = tools().map { tool ->
        tool.name to tool.description.substringBefore(". ").trimEnd('.')
    }

    /**
     * After a turn: when the next request would not leave room for an answer,
     * or the user asked for it, the older turns give way to a summary now. The
     * chat and the transcript keep everything; only the model's own view shrinks.
     */
    private suspend fun prepareNextTurn(turn: TurnContext, projection: RunProjection): AgentLoopTurnUpdate? {
        // Plugins may have been added, changed or switched while the turn ran:
        // the model's next request offers what there is now.
        var context = turn.context
        if (toolsChanged() || promptChanged()) context = AgentContext(systemPrompt(), context.messages, tools())
        val requested = compactionRequested.getAndSet(false)
        val compactor = compactor()
        if (compactor == null) {
            if (requested) projection.announceNextReply(Compactor.NOTHING_NOTE)
            return if (context === turn.context) null else AgentLoopTurnUpdate(context)
        }
        // What the next request will hold: what the model just saw, then what was said and done since.
        val seen = turn.message.usage?.input
            ?: compactor.estimateTokens(turn.context.systemPrompt) + compactor.estimateTokens(turn.context.messages)
        val next = seen + compactor.estimateTokens(turn.message) + compactor.estimateTokens(turn.toolResults)
        if (!requested && !compactor.isNeeded(next)) return if (context === turn.context) null else AgentLoopTurnUpdate(context)
        val result = compactor.compact(context.messages)
        if (result == null) {
            // Only a request the user made is answered; whether the context fits is otherwise left to show.
            if (requested) projection.announceNextReply(Compactor.NOTHING_NOTE)
            return if (context === turn.context) null else AgentLoopTurnUpdate(context)
        }
        inspector.compacted(context.messages.size, result.messages.size)
        projection.announceNextReply(result.note)
        return AgentLoopTurnUpdate(AgentContext(context.systemPrompt, ArrayList(result.messages), context.tools))
    }

    private suspend fun execute(
        loop: AgentLoop,
        prompt: AgentMessage.User,
        history: List<AgentMessage>,
        sessionId: String?,
        transcript: AgentTranscript?,
        projection: RunProjection,
        events: RunEvents,
    ) {
        val current = synchronized(lock) { run }
        try {
            if (current?.stopRequested?.get() == true) return
            var context = AgentContext(systemPrompt(), ArrayList(history), tools())
            runCatching {
                withContext(Dispatchers.IO) {
                    transcript?.ensureHeader(sessionId ?: UUID.randomUUID().toString(), System.currentTimeMillis())
                }
            }
            if (compactionRequested.getAndSet(false)) {
                // Asked for before the run began: the earlier conversation is summarized first.
                val result = compactor()?.compact(context.messages)
                projection.announceNextReply(result?.note ?: Compactor.NOTHING_NOTE)
                result?.let {
                    inspector.compacted(context.messages.size, it.messages.size)
                    context = AgentContext(context.systemPrompt, ArrayList(it.messages), context.tools)
                }
            }
            var prompts = listOf<AgentMessage>(prompt)
            // A prompt of the runtime's own, which resumes after a compaction; not shown.
            var own: AgentMessage? = null
            // The context is compacted at most once for not fitting.
            var compactedAfterOverflow = false
            while (true) {
                loop.run(prompts, context) { event ->
                    val isOwn = own != null && event is AgentEvent.MessageStart && event.message === own ||
                        own != null && event is AgentEvent.MessageEnd && event.message === own
                    if (event is AgentEvent.ToolExecutionStart || event is AgentEvent.ToolExecutionEnd) {
                        inspector.event(sessionId, event)
                    }
                    if (!isOwn) projection.apply(event)
                    publish()
                    if (!isOwn && event !is AgentEvent.MessageUpdate && event !is AgentEvent.ToolExecutionUpdate) {
                        synchronized(eventLock) {
                            events.step(event, current?.byDecision == true)?.let(::note)
                        }
                    }
                    if (event is AgentEvent.MessageEnd) append(transcript, event.message)
                }
                val last = context.messages.lastOrNull() as? AgentMessage.Assistant
                val overflow = last?.stopReason == StopReason.ERROR && Compactor.looksLikeOverflow(last.errorMessage)
                val result = try {
                    if (overflow && !compactedAfterOverflow) {
                        // Under the run's own job, so stopping the run also stops the summary.
                        withContext(current!!.sideWork) { compactor()?.compact(context.messages.dropLast(1)) }
                    } else {
                        null
                    }
                } catch (e: CancellationException) {
                    // Stopped while the summary was being written: the run ends with what exists.
                    currentCoroutineContext().ensureActive()
                    null
                }
                if (result != null) {
                    // The request did not fit: the context is shrunk and the run goes on
                    // from there. The error it ended with is only a note on screen.
                    inspector.compacted(context.messages.size, result.messages.size, overflow = true)
                    compactedAfterOverflow = true
                    projection.softenLastError(result.note)
                    publish()
                    context = AgentContext(context.systemPrompt, ArrayList(result.messages), context.tools)
                    own = userMessage(CONTINUATION_PROMPT).also { prompts = listOf(it) }
                    continue
                }
                // Text typed as the last turn closed still gets its answer.
                val late = takeSteering()
                if (late.isEmpty() || current?.stopRequested?.get() == true) break
                prompts = late
                own = null
            }
        } catch (e: CancellationException) {
            // Only the process scope itself ends a run this way.
            current?.stopRequested?.set(true)
            projection.finish("Stopped")
        } catch (e: Exception) {
            projection.finish(e.message ?: e.javaClass.simpleName)
        } finally {
            current?.sideWork?.cancel()
            projection.finish()
            inspector.end(sessionId, projection.snapshot().failure != null)
            synchronized(lock) {
                if (run === current) run = null
                publish()
                val snapshot = projection.snapshot()
                val end = events.finished(snapshot.failure, current?.stopRequested?.get() == true, current?.byDecision == true)
                note(end)
                // Only the final, visible reply can invite a follow-up. Intermediate
                // turns and the prefix kept in the public event stream are unsuitable.
                val last = snapshot.items.lastOrNull() as? RunItem.Reply
                if (!end.byDecision && end.outcome == AppEvent.Outcome.COMPLETED &&
                    last != null && !last.streaming && last.message.stopReason == StopReason.STOP) {
                    replyChoices?.submit(sessionId, last.message.text)
                }
            }
        }
    }

    private fun note(event: AppEvent) {
        synchronized(eventLock) {
            recent.addLast(event)
            while (recent.size > RECENT_MOST) recent.removeFirst()
        }
        recovery?.observe(event)
        _events.tryEmit(event)
    }

    private suspend fun append(transcript: AgentTranscript?, message: AgentMessage) {
        if (transcript == null) return
        // The record is a convenience; it is never a reason to fail a run.
        runCatching { withContext(Dispatchers.IO) { transcript.append(message) } }
    }

    private companion object {
        const val CONTINUATION_PROMPT =
            "[The conversation's context was compacted to fit. Carry on with the user's latest request.]"
        const val EVENT_BUFFER = 64
        const val RECENT_MOST = 100
        const val RECENT_DEFAULT = 20
    }
}
