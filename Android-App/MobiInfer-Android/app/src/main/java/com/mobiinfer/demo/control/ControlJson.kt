package com.mobiinfer.demo.control

import com.mobiinfer.demo.ChatMessage
import com.mobiinfer.demo.ConversationMeta
import com.mobiinfer.demo.LlamaState
import com.mobiinfer.demo.PrefillProgress
import com.mobiinfer.demo.agent.AppEvent
import com.mobiinfer.demo.agent.RunItem
import com.mobiinfer.demo.agent.RunSnapshot
import com.mobiinfer.demo.agent.decision.DecisionStore
import com.mobiinfer.demo.agent.decision.Verdict
import com.mobiinfer.demo.monitor.CallRecord
import com.mobiinfer.demo.monitor.DecodeMeter
import com.mobiinfer.demo.monitor.EngineTelemetry
import com.mobiinfer.demo.monitor.LoadedModel
import com.mobiinfer.demo.monitor.ModelFile
import com.mobiinfer.demo.monitor.KvSnapshotEntry
import com.mobiinfer.demo.monitor.OnlineFacts

/**
 * How the app's own things are written for a caller: maps of plain values,
 * with short names, which the routes turn into JSON. Pure, and the same for
 * an answer and for the live stream, so both say a thing the same way.
 */
internal object ControlJson {

    /** Results of tools are cut here; the whole of one is on the card. */
    const val MAX_RESULT = 4_000

    fun state(value: LlamaState): Map<String, Any?> = when (value) {
        LlamaState.Uninitialized -> mapOf("name" to "uninitialized")
        LlamaState.Initializing -> mapOf("name" to "initializing")
        LlamaState.Initialized -> mapOf("name" to "initialized")
        LlamaState.LoadingModel -> mapOf("name" to "loading")
        LlamaState.ModelReady -> mapOf("name" to "ready")
        LlamaState.ProcessingSystemPrompt -> mapOf("name" to "system_prompt")
        LlamaState.PrefillingImage -> mapOf("name" to "prefilling_image")
        LlamaState.ProcessingUserPrompt -> mapOf("name" to "prefilling")
        LlamaState.Generating -> mapOf("name" to "generating")
        LlamaState.UnloadingModel -> mapOf("name" to "unloading")
        is LlamaState.Error -> mapOf("name" to "error", "message" to (value.exception.message ?: value.exception.javaClass.simpleName))
    }

    fun decode(r: DecodeMeter.Reading): Map<String, Any?> = mapOf(
        "active" to r.active,
        "prefilling" to r.prefilling,
        "processed" to r.processed,
        "total" to r.total,
        "cached" to r.cached,
        "tokens" to r.tokens,
        "tokensPerSecond" to r.tokensPerSecond,
        "firstTokenMs" to r.firstTokenMs,
        "elapsedMs" to r.elapsedMs,
        "history" to r.history.takeLast(60),
    )

    fun prefill(p: PrefillProgress?): Map<String, Any?>? = p?.let {
        mapOf(
            "processed" to it.processed,
            "total" to it.total,
            "cached" to it.cached,
            "fraction" to it.fraction,
            "tokensPerSecond" to it.tokensPerSecond,
            "elapsedMs" to it.elapsedMs,
        )
    }

    fun call(c: CallRecord): Map<String, Any?> = mapOf(
        "model" to mapOf("kind" to c.model.kind.name.lowercase(), "id" to c.model.id, "label" to c.model.label),
        "atMs" to c.atMs,
        "durationMs" to c.durationMs,
        "firstTokenMs" to c.firstTokenMs,
        "promptTokens" to c.promptTokens,
        "completionTokens" to c.completionTokens,
        "cachedTokens" to c.cachedTokens,
        "reasoningTokens" to c.reasoningTokens,
        "tokensPerSecond" to c.tokensPerSecond,
        "ok" to c.ok,
        "fellBack" to c.fellBack,
    )

    /** The run as it stands: nothing of a run, or what it holds so far. */
    fun run(snapshot: RunSnapshot?, resultTaken: Boolean = true): Map<String, Any?> {
        if (snapshot == null) return mapOf("running" to false, "sessionId" to null, "finished" to true, "failure" to null, "resultTaken" to true, "items" to emptyList<Any?>())
        return mapOf(
            "running" to !snapshot.finished,
            "sessionId" to snapshot.sessionId,
            "finished" to snapshot.finished,
            "failure" to snapshot.failure,
            "resultTaken" to resultTaken,
            "items" to snapshot.items.map { item(it) },
        )
    }

    fun item(i: RunItem): Map<String, Any?> = when (i) {
        is RunItem.Prompt -> mapOf("type" to "prompt", "text" to i.message.text, "queued" to i.queued)
        is RunItem.Reply -> mapOf(
            "type" to "reply",
            "text" to i.message.text,
            "thinking" to i.message.thinking,
            "streaming" to i.streaming,
            "status" to i.status,
            "model" to i.message.model,
            "stopReason" to i.message.stopReason.name.lowercase(),
            "error" to i.message.errorMessage,
            "note" to i.message.note,
            "toolCalls" to i.message.toolCalls.map { mapOf("id" to it.id, "name" to it.name, "arguments" to it.arguments) },
            "usage" to i.message.usage?.let { u ->
                mapOf("input" to u.input, "output" to u.output, "total" to u.total, "cached" to u.cached)
            },
        )
        is RunItem.ToolCall -> mapOf(
            "type" to "tool",
            "callId" to i.callId,
            "name" to i.name,
            "arguments" to i.arguments,
            "state" to i.state.name.lowercase(),
            "result" to i.result?.take(MAX_RESULT),
            "isError" to i.isError,
            "panel" to i.ui?.let { mapOf("title" to it.title) },
        )
    }

    fun event(e: AppEvent): Map<String, Any?> {
        val base = LinkedHashMap<String, Any?>()
        base["kind"] = e.kind
        base["text"] = e.text
        base["conversation"] = e.conversation
        base["byDecision"] = e.byDecision
        e.trace?.let {
            base["runId"] = it.runId
            base["turn"] = it.turn
            base["elapsedMs"] = it.elapsedMs
            if (it.callId != null) base["callId"] = it.callId
        }
        when (e) {
            is AppEvent.ToolCalled -> base["tool"] = e.tool
            is AppEvent.ToolFinished -> {
                base["tool"] = e.tool
                base["ok"] = e.ok
                base["consecutiveFailures"] = e.consecutiveFailures
                e.failure?.let { base["failure"] = it.name.lowercase() }
                e.durationMs?.let { base["durationMs"] = it }
            }
            is AppEvent.RunFinished -> {
                base["outcome"] = e.outcome.name.lowercase()
                e.stopReason?.let { base["stopReason"] = it.name.lowercase() }
            }
            else -> Unit
        }
        return base
    }

    /** A message of a conversation as a caller reads it; the cards that say nothing, such as the welcome one, are left out. */
    fun message(m: ChatMessage): Map<String, Any?>? = when (m) {
        is ChatMessage.UserMessage -> mapOf(
            "id" to m.id,
            "role" to "user",
            "text" to m.text,
            "sentText" to m.promptText,
            "image" to (m.imageUri != null),
            "video" to m.isVideo,
            "document" to m.documentName,
        )
        is ChatMessage.AiMessage -> mapOf(
            "id" to m.id,
            "role" to "assistant",
            "text" to m.text,
            "generating" to m.isGenerating,
            "status" to m.status,
            "model" to m.model,
            "metrics" to m.metrics?.let { x ->
                mapOf("imageProcessingMs" to x.imageProcessingMs, "prefillTokensPerSecond" to x.prefillTokensPerSecond, "decodeTokensPerSecond" to x.decodeTokensPerSecond, "totalMs" to x.totalMs)
            },
        )
        is ChatMessage.ToolCall -> mapOf(
            "id" to m.id,
            "role" to "tool",
            "callId" to m.callId,
            "name" to m.name,
            "arguments" to m.arguments,
            "running" to m.isRunning,
            "error" to m.isError,
            "result" to m.result?.take(MAX_RESULT),
            "panel" to m.ui?.let { mapOf("title" to it.title) },
        )
        is ChatMessage.ImageResult -> mapOf(
            "id" to m.id,
            "role" to "image",
            "prompt" to m.prompt,
            "path" to m.pngPath,
            "generating" to m.isGenerating,
            "error" to m.error,
            "seed" to m.seedUsed,
            "model" to m.imageModelName,
        )
        else -> null
    }

    fun meta(m: ConversationMeta, current: Boolean): Map<String, Any?> = mapOf(
        "id" to m.id,
        "title" to m.title,
        "customTitle" to m.customTitle,
        "titleSource" to m.titleSource.name.lowercase(),
        "createdAt" to m.createdAt,
        "updatedAt" to m.updatedAt,
        "current" to current,
    )

    fun model(m: LoadedModel): Map<String, Any?> = mapOf(
        "id" to m.id,
        "name" to m.name,
        "quant" to m.quant,
        "backend" to m.backend,
        "contextSize" to m.contextSize,
        "requestedContextSize" to m.requestedContextSize,
        "elasticResize" to m.elasticResize,
        "memoryBudgetMb" to m.memoryBudgetMb,
        "kvPaged" to m.kvPaged,
        "weights" to m.weights?.let { file(it) },
        "vision" to m.vision?.let { file(it) },
        "experts" to m.experts?.let { file(it) },
    )

    private fun file(f: ModelFile): Map<String, Any?> = mapOf("name" to f.name, "bytes" to f.bytes)

    fun snapshot(e: KvSnapshotEntry): Map<String, Any?> = mapOf(
        "key" to e.key.take(12),
        "contextSize" to e.contextSize,
        "tokens" to e.tokens,
        "bytes" to e.totalBytes,
        "createdMs" to e.createdMs,
        "lastUsedMs" to e.lastUsedMs,
    )

    /** The dashboard's reading, whole; safe to take while the model generates. */
    fun reading(r: EngineTelemetry.Reading): Map<String, Any?> = mapOf(
        "atMs" to r.atMs,
        "state" to state(r.state),
        "model" to r.model?.let { model(it) },
        "prefill" to prefill(r.prefill),
        "decode" to decode(r.decode),
        "moe" to r.moe?.let { m ->
            mapOf(
                "ready" to m.ready,
                "contextSize" to m.contextSize,
                "width" to m.width,
                "windowBytes" to m.windowBytes,
                "poolBytes" to m.poolBytes,
                "uniqueExperts" to m.uniqueExperts,
                "missExperts" to m.missExperts,
                "hitRate" to m.hitRate,
                "pressure" to m.pressure.name.lowercase(),
                "kvOffloadMode" to m.kvOffloadMode,
                "kvTrimmedBytes" to m.kvTrimmedBytes,
                "kvOffloadedBytes" to m.kvOffloadedBytes,
                "lastStepUs" to m.lastStepUs,
            )
        },
        "api" to mapOf(
            "ready" to r.api.ready,
            "activeExternal" to r.api.activeExternal,
            "activeApp" to r.api.activeApp,
            "totalRequests" to r.api.totalRequests,
            "totalErrors" to r.api.totalErrors,
            "uptimeSec" to r.api.uptimeSec,
            "lastStatusCode" to r.api.lastStatusCode,
            "lastDurationMs" to r.api.lastDurationMs,
            "lastPromptTokens" to r.api.lastPromptTokens,
            "lastGenTokens" to r.api.lastGenTokens,
            "lastPrefillTps" to r.api.lastPrefillTps,
            "lastDecodeTps" to r.api.lastDecodeTps,
            "memAvailableMb" to r.api.memAvailableMb,
            "modelId" to r.api.modelId,
        ),
        "kvStore" to mapOf(
            "totalBytes" to r.kvStore.totalBytes,
            "maxBytes" to r.kvStore.maxBytes,
            "entryCount" to r.kvStore.entryCount,
            "maxEntries" to r.kvStore.maxEntries,
        ),
        "snapshots" to r.snapshots.take(20).map { snapshot(it) },
        "memory" to mapOf(
            "availableMb" to r.memory.availableMb,
            "pssMb" to r.memory.pssMb,
            "javaHeapMb" to r.memory.javaHeapMb,
            "nativeHeapMb" to r.memory.nativeHeapMb,
        ),
        "thermalHeadroomC" to r.thermalHeadroomC,
        "online" to r.online?.let { online(it) },
        "calls" to r.calls.take(10).map { call(it) },
    )

    fun online(f: OnlineFacts): Map<String, Any?> = mapOf(
        "settings" to mapOf(
            "endpoint" to f.settings.endpoint,
            "model" to f.settings.model,
            "thinking" to f.settings.thinking.name.lowercase(),
            "maxTokens" to f.settings.maxTokens,
            "contextWindow" to f.settings.contextWindow,
        ),
        "route" to f.route.name.lowercase(),
        "decode" to decode(f.decode),
        "lastCall" to f.last?.let { call(it) },
    )

    fun rule(rule: DecisionStore.Rule, enabled: Boolean, lastFired: Long?, timesFired: Int): Map<String, Any?> = mapOf(
        "name" to rule.name,
        "description" to rule.description,
        "on" to rule.on,
        "when" to rule.filter?.text,
        "labels" to rule.labels,
        "confidence" to rule.confidence,
        "classifier" to rule.classifier,
        "actions" to rule.actions.mapValues { action(it.value) },
        "guidance" to rule.guidance.take(4_000),
        "enabled" to enabled,
        "lastFired" to lastFired,
        "timesFired" to timesFired,
    )

    fun action(a: DecisionStore.Action): Map<String, Any?> = mapOf(
        "kind" to a.kind,
        "text" to a.text,
        "tool" to a.toolArgs.takeIf { it.isNotEmpty() },
    )

    fun verdict(v: Verdict): Map<String, Any?> = when (v) {
        is Verdict.Decided -> mapOf("label" to v.label, "confidence" to v.confidence, "reason" to v.reason)
        is Verdict.None -> mapOf("label" to null, "why" to v.why)
    }

    fun screen(s: ScreenState): Map<String, Any?> = mapOf(
        "inFront" to s.resumed,
        "conversation" to s.conversation,
        "busy" to s.busy,
        "generating" to s.generating,
        "agentRunning" to s.agentRunning,
        "draft" to s.draft?.take(2_000),
        "messageCount" to s.messageCount,
        "streaming" to s.streaming,
        "shade" to s.shade,
        "drawer" to s.drawer,
        "stage" to s.stage,
        "stagePanel" to s.stagePanel,
    )

    fun question(q: PendingQuestions.Question): Map<String, Any?> = mapOf(
        "id" to q.id,
        "kind" to q.kind,
        "title" to q.title,
        "lines" to q.lines.map { mapOf("label" to it.first, "text" to it.second.take(MAX_RESULT)) },
        "choices" to q.choices,
        "freeText" to q.freeText,
        "capability" to q.capability,
        "source" to q.detail?.take(8_000),
        "atMs" to q.atMs,
    )
}
