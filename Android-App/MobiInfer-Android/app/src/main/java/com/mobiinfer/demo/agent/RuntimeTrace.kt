package com.mobiinfer.demo.agent

import java.util.UUID
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** A run owns a trace, even when an inference falls back or a tool runs in parallel.
 * Only fixed labels, validated catalog names and counts enter this buffer. */
class RuntimeTrace(private val clock: () -> Long = { System.nanoTime() / 1_000_000 }) {
    private class Run(val owner: String, val start: Long) {
        val startedAt = System.currentTimeMillis()
        var request = 0
        var footprint: Map<String, Any?> = emptyMap()
        var promptCounts: Map<String, Int> = emptyMap()
        var firstDelta = false
        var compactions = 0
        val id = UUID.randomUUID().toString()
        val events = ArrayDeque<Map<String, Any>>()
        val tasks = mutableMapOf<String, Long>()
        var known = emptySet<String>()
        var route: String? = null
        var finished = false
        var dropped = 0
    }
    private val runs = ArrayDeque<Run>()
    private val changes = ArrayDeque<Pair<Long, String>>()

    @Synchronized internal fun changed(state: String) {
        if (changes.lastOrNull()?.second == state) return
        if (changes.size >= 24) changes.removeFirst()
        changes.addLast(clock() to state)
        runs.lastOrNull()?.let { add(it.owner, "engine", "LlamaEngine", "state" to state) }
    }

    @Synchronized internal fun lifecycle() = changes.takeLast(10).map { (ms, state) ->
        mapOf("agoMs" to clock() - ms, "state" to state)
    }


    @Synchronized internal fun begin(owner: String?) {
        if (owner == null) return
        if (runs.size >= 16) runs.removeFirst()
        runs.addLast(Run(owner, clock()))
        add(owner, "run", "AgentRuntime.execute")
    }

    @Synchronized private fun add(owner: String?, step: String, site: String, vararg fields: Pair<String, Any?>) {
        val run = active(owner) ?: return
        if (run.events.size >= 96) {
            run.events.removeFirst()
            run.dropped++
        }
        run.events.addLast(buildMap {
            put("ms", clock() - run.start)
            if (run.request > 0) put("request", run.request)
            put("step", step)
            put("site", site)
            fields.forEach { (k, v) -> if (v != null) put(k, v) }
        })
    }

    private fun active(owner: String?) = runs.lastOrNull()?.takeIf { it.owner == owner && !it.finished }

    @Synchronized internal fun route(owner: String?, online: Boolean, fallback: Boolean = false) {
        val run = active(owner) ?: return
        run.route = if (online) "online" else "phone"
        add(owner, "route", "RoutedChatCompletionSource.streamFor", "route" to run.route, "fallback" to fallback)
    }

    @Synchronized internal fun executing(owner: String?) = active(owner)?.route

    internal suspend fun infer(owner: String?, request: AgentLlmRequest, window: Int? = null, call: suspend () -> AgentMessage.Assistant): AgentMessage.Assistant {
        synchronized(this) {
            active(owner)?.let {
                it.known = request.tools.map { tool -> tool.name }.toSet()
                it.request++
                it.firstDelta = false
                it.footprint = RequestFootprint.measure(request, window)
            }
            add(owner, "request", "AgentLoop.streamAssistantResponse", "messages" to request.messages.size,
                "promptChars" to request.systemPrompt.length, "tools" to request.tools.size,
                "schemaChars" to request.tools.sumOf { it.parameters.length })
        }
        val start = clock()
        val reply = kotlinx.coroutines.withContext(RouteObserver { online, fallback -> route(owner, online, fallback) }) { call() }
        synchronized(this) {
            active(owner)?.let { run ->
                val usage = reply.usage
                run.footprint = run.footprint + mapOf("usage" to usage?.let {
                    mapOf("inputTokens" to it.input, "outputTokens" to it.output, "cachedTokens" to it.cached)
                }, "durationMs" to clock() - start, "stop" to reply.stopReason.name)
            }
        }
        add(owner, "inference", "EngineAgentLlmClient.stream", "durationMs" to clock() - start,
            "input" to reply.usage?.input, "output" to reply.usage?.output, "cached" to reply.usage?.cached,
            "stop" to reply.stopReason.name, "error" to if (reply.stopReason == StopReason.ERROR) "MODEL_ERROR" else null)
        return reply
    }

    @Synchronized internal fun assembled(memoryLines: Int, skills: Int, instructions: Int) {
        runs.lastOrNull()?.takeUnless { it.finished }?.promptCounts =
            mapOf("memoryLines" to memoryLines, "skillDescriptions" to skills, "instructions" to instructions)
    }

    @Synchronized internal fun compacted(before: Int, after: Int, overflow: Boolean = false) {
        val run = runs.lastOrNull()?.takeUnless { it.finished } ?: return
        run.compactions++
        add(run.owner, "compaction", "Compactor.compact", "before" to before, "after" to after, "overflow" to overflow)
    }

    @Synchronized internal fun firstDelta(owner: String?) {
        val run = active(owner) ?: return
        if (run.firstDelta) return
        run.firstDelta = true
        add(owner, "first_delta", "EngineAgentLlmClient.stream")
    }

    @Synchronized internal fun event(owner: String?, event: AgentEvent) {
        val r = active(owner) ?: return
        fun safe(name: String) = name.takeIf { it in r.known } ?: "unregistered"
        when (event) {
            is AgentEvent.ToolExecutionStart -> {
                r.tasks[event.toolCallId] = clock()
                add(owner, "tool_start", "AgentLoop.prepareToolCall", "tool" to safe(event.toolName),
                    "argumentChars" to event.args.length)
            }
            is AgentEvent.ToolExecutionEnd -> {
                val failure = event.result.details as? ToolFailure
                add(owner, "tool_end", "AgentLoop.executeToolCall", "tool" to safe(event.toolName),
                    "durationMs" to r.tasks.remove(event.toolCallId)?.let { clock() - it },
                    "resultChars" to event.result.text.length, "ok" to !event.isError,
                    "error" to if (event.isError) failure?.code ?: "TOOL_ERROR" else null,
                    "frames" to failure?.frames)
            }
            else -> Unit
        }
    }

    @Synchronized internal fun experiment(owner: String, phase: String, chars: Int? = null,
        tokens: Int? = null, durationMs: Long? = null) {
        add(owner, "experiment", "ControlledExperiments.run", "phase" to phase,
            "toolJsonChars" to chars, "inputTokens" to tokens, "durationMs" to durationMs,
            "error" to if (phase == "failed" || phase == "cancelled") "EXPERIMENT_" + phase.uppercase() else null)
    }

    @Synchronized internal fun lab(owner: String?, code: LabReady, operation: String) {
        add(owner, "lab", "NeuronTools", "status" to code.name, "operation" to operation,
            "error" to code.takeUnless { it == LabReady.READY }?.name)
    }

    @Synchronized internal fun end(owner: String?, failed: Boolean) {
        add(owner, "finish", "AgentRuntime.execute", "failed" to failed)
        active(owner)?.finished = true
    }

    /** Compare completed runs only. Partial windows are explicitly labelled. */
    @Synchronized internal fun compare(owner: String?): Map<String, Any> {
        val pair = runs.filter { it.owner == owner && it.finished }.takeLast(2)
        if (pair.size < 2) return mapOf("status" to "need_two_completed_runs")
        fun summary(r: Run): Map<String, Any?> {
            val inference = r.events.filter { it["step"] == "inference" }
            fun total(field: String) = inference.mapNotNull { it[field] as? Number }
                .takeIf { it.size == inference.size && it.isNotEmpty() }?.sumOf { it.toLong() }
            return mapOf("trace" to r.id, "route" to r.route, "omitted" to r.dropped,
                "calls" to inference.size, "input" to total("input"), "output" to total("output"),
                "inferenceMs" to total("durationMs"), "elapsedMs" to r.events.lastOrNull()?.get("ms"),
                "tools" to r.events.count { it["step"] == "tool_end" },
                "toolFailures" to r.events.count { it["step"] == "tool_end" && it["ok"] == false })
        }
        return mapOf("baseline" to summary(pair.first()), "latest" to summary(pair.last()))
    }

    @Synchronized internal fun display(owner: String?): List<String> {
        val r = runs.lastOrNull { it.owner == owner } ?: return emptyList()
        return listOf("#${r.id.take(8)}  ·  ${r.route ?: "…"}") + r.events.takeLast(8).map { e ->
            listOfNotNull("+${e["ms"]} ms", e["step"], e["phase"], e["tool"], e["state"], e["operation"],
                e["route"], e["stop"], e["error"], e["durationMs"]?.let { "$it ms" }).joinToString("  ")
        }
    }

    @Synchronized internal fun context(owner: String?, id: String? = null): Map<String, Any?> {
        val run = find(owner, id) ?: return mapOf("status" to "no_trace")
        if (run.request == 0) return mapOf("status" to "no_request")
        return mapOf("trace" to run.id, "request" to run.request, "route" to run.route,
            "compactions" to run.compactions, "promptParts" to run.promptCounts) + run.footprint
    }

    @Synchronized internal fun read(owner: String?, id: String? = null, errors: Boolean = false, limit: Int = 20): Map<String, Any?> {
        val r = find(owner, id) ?: return mapOf("status" to "no_trace")
        val list = r.events.filter { !errors || "error" in it }
        return mapOf("trace" to r.id, "startedAtMs" to r.startedAt, "finished" to r.finished, "route" to r.route,
            "omitted" to r.dropped + (list.size - limit).coerceAtLeast(0), "events" to list.takeLast(limit))
    }

    private fun find(owner: String?, id: String?): Run? {
        val candidates = runs.filter { it.owner == owner }.asReversed()
        return when (id) {
            null, "latest" -> candidates.firstOrNull()
            "previous" -> candidates.getOrNull(1)
            else -> candidates.find { it.id == id }
        }
    }
}

/** Installed on primary model calls only, never on unrelated concurrent chat or classifier calls. */
internal class RouteObserver(val record: (Boolean, Boolean) -> Unit) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<RouteObserver>
}

internal class ToolFailure(val code: String, val frames: List<String> = emptyList()) {
    companion object {
        fun from(e: Exception) = ToolFailure(
            when (e) {
                is AgentArgError -> "ARGUMENT_OR_PRECONDITION"
                is SecurityException -> "PERMISSION"
                else -> "EXECUTION"
            },
            e.stackTrace.filter { it.className.startsWith("com.mobiinfer.demo.") }
                .take(4).map { "${it.fileName}:${it.lineNumber} ${it.methodName}" },
        )
    }
}
