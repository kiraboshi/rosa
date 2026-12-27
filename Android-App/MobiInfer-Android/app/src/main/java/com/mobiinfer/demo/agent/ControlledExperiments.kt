package com.mobiinfer.demo.agent

import com.mobiinfer.demo.LocalServerChatClient.ChatCompletionRequest
import com.mobiinfer.demo.LocalServerChatClient.ChatMessage
import com.mobiinfer.demo.LocalServerChatClient.SamplingOptions
import com.mobiinfer.demo.LocalServerChatClient.StreamEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * A one-variable crossover on a private request. No preferences, tool registry,
 * history, or routing changes. The only mutable overlay is scoped to B, so an
 * interrupted process cannot leave a pending change for another conversation.
 */
internal class ControlledExperiments(
    private val owner: () -> String?,
    private val tools: () -> List<AgentTool>,
    private val target: (String) -> Target,
    private val confirm: suspend (String, List<Pair<String, String>>) -> Boolean,
    private val trace: RuntimeTrace,
    private val timeoutMs: Long = 180_000,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    class Target(
        val route: String,
        val model: String,
        val source: ChatCompletionSource,
        val valid: () -> Boolean,
    )

    private val lock = Mutex()

    val tool = definition { args -> withContext(Dispatchers.IO) { run(args) } }

    private class Trial(val baseline: ChatCompletionRequest) {
        var request = baseline
            private set

        suspend fun <T> vary(variant: ChatCompletionRequest, block: suspend () -> T): T {
            request = variant
            return try { block() } finally { request = baseline }
        }
    }

    private data class Reading(val input: Int?, val data: Map<String, Any?>)

    internal suspend fun run(args: AgentArgs): Map<String, Any?> {
        if (!lock.tryLock()) throw AgentArgError("An experiment is already running")
        try {
            val chat = owner() ?: throw AgentArgError("Open an agent conversation first")
            val kind = args.optionalString("kind") ?: "tool_overhead"
            val group = args.optionalString("group") ?: ToolGroups.INTROSPECTION.key
            val mode = args.optionalString("mode") ?: "preview"
            if (mode != "live" && mode != "preview") throw AgentArgError("Use preview or live")
            val offered = tools()
            val base = ChatCompletionRequest(model = "experiment", messages = listOf(ChatMessage.User(PROMPT)),
                maxTokens = 8, enableThinking = false, sampling = SamplingOptions(temperature = 0f),
                toolsRawJson = JsonSchema.toolDefinitionsJson(offered))
            val variant = when (kind) {
                "tool_overhead" -> {
                    val omit = ToolGroups.byKey(group) ?: throw AgentArgError("Specify a known optional tool group")
                    val kept = offered.filterNot { it.name in omit.tools }
                    if (kept.size == offered.size) throw AgentArgError("No tools offered from $group. Call load_tools first.")
                    base.copy(toolsRawJson = if (kept.isEmpty()) null else JsonSchema.toolDefinitionsJson(kept))
                }
                "prompt_size" -> {
                    if (args.contains("group")) throw AgentArgError("group applies only to tool_overhead")
                    base.copy(messages = listOf(ChatMessage.User("sample ".repeat(128) + PROMPT)))
                }
                else -> throw AgentArgError("Unknown experiment")
            }
            val description = if (kind == "tool_overhead") "Omit $group schemas" else "Add 896 synthetic prompt characters"
            val plan = mapOf("kind" to kind, "mode" to mode, "variant" to description,
                "baselineToolChars" to base.toolsRawJson.orEmpty().length,
                "variantToolChars" to variant.toolsRawJson.orEmpty().length)
            if (mode == "preview") return plan + mapOf("calls" to 0, "next" to "Use mode=live for three measured calls.")
            if (base.toolsRawJson.orEmpty().length > 64_000) throw AgentArgError("Tool definitions exceed the experiment budget")
            val pinned = target(chat)
            val route = pinned.route
            val lines = listOf(
                "Target" to "$route / ${pinned.model}",
                "Change" to "$description only for the middle request. Restore before the final request.",
                "Input" to "Current tool definitions and synthetic text only. No chat messages or tool execution.",
                "Cost" to "3 calls, up to 8 output tokens each. Online charges may apply. Caches and usage counters can change.",
            )
            if (!confirm("Run controlled experiment?", lines)) throw AgentArgError("Experiment declined. No calls made.")
            fun verify() {
                if (owner() != chat || !pinned.valid() || JsonSchema.toolDefinitionsJson(tools()) != base.toolsRawJson)
                    throw AgentArgError("Session, model, route or offered tools changed. Experiment stopped.")
            }
            val trial = Trial(base.copy(model = pinned.model))
            var phase = "baseline"
            var outcome = "failed"
            suspend fun sample(label: String): Reading {
                phase = label
                currentCoroutineContext().ensureActive()
                verify()
                val request = trial.request
                trace.experiment(chat, label, request.toolsRawJson.orEmpty().length)
                val start = clock()
                var firstMs: Long? = null
                var done: StreamEvent.Completed? = null
                pinned.source.stream(request).collect { event ->
                    when (event) {
                        is StreamEvent.Completed -> done = event
                        is StreamEvent.PrefillProgress -> Unit
                        else -> if (firstMs == null) firstMs = clock() - start
                    }
                }
                val finish = done ?: throw AgentArgError("Incomplete experiment request")
                if (finish.finishReason == "error" || finish.note == AgentMessage.NOTE_FELL_BACK)
                    throw AgentArgError("Failed or rerouted experiment request")
                val usage = finish.usage
                val input = usage?.promptTokens?.takeIf { it > 0 }
                val elapsed = clock() - start
                trace.experiment(chat, label + "_done", tokens = input, durationMs = elapsed)
                return Reading(input, mapOf("phase" to label, "inputTokens" to input,
                    "cachedTokens" to usage?.cachedTokens, "outputTokens" to usage?.completionTokens,
                    "firstDeltaMs" to firstMs, "elapsedMs" to elapsed))
            }
            try {
                val result = withTimeoutOrNull(timeoutMs) {
                    val a = sample("baseline")
                    val b = try {
                        trial.vary(variant.copy(model = pinned.model)) { sample("variant") }
                    } finally {
                        trace.experiment(chat, "rollback", trial.request.toolsRawJson.orEmpty().length)
                    }
                    check(trial.request === trial.baseline)
                    val restored = sample("restored")
                    verify()
                    val stable = a.input != null && a.input == restored.input
                    plan + mapOf("route" to route, "model" to pinned.model, "rollback" to "verified",
                        "samples" to listOf(a.data, b.data, restored.data),
                        "matchingBaselineTokens" to if (a.input == null || restored.input == null) null else stable,
                        "variantMinusBaselineTokens" to if (stable && b.input != null) b.input - checkNotNull(a.input) else null,
                        "note" to "One sample per phase. Cache warmth affects elapsed time.")
                } ?: throw AgentArgError("Experiment timed out during $phase. Overrides cleared.")
                outcome = "verified"
                return result
            } catch (e: CancellationException) {
                outcome = "cancelled"
                throw e
            } catch (e: AgentArgError) {
                throw e
            } catch (_: Exception) {
                throw AgentArgError("Experiment failed during $phase. Overrides cleared.")
            } finally {
                trace.experiment(chat, outcome)
            }
        } finally {
            lock.unlock()
        }
    }

    companion object {
        private const val PROMPT = "Reply only OK. Do not call tools."
        fun definition(run: suspend (AgentArgs) -> Map<String, Any?>) = AgentTool(
            "run_experiment", "Controlled experiment",
            "Preview or run A/B/A with rollback. Omit a loaded group (default introspection) or expand synthetic text.",
            """{"type":"object","additionalProperties":false,"properties":{"kind":{"type":"string","enum":["tool_overhead","prompt_size"]},"group":{"type":"string"},"mode":{"type":"string","enum":["preview","live"]}}}""",
            ToolExecutionMode.SEQUENTIAL,
        ) {
            val result = run(args)
            AgentToolResult.text(AgentJson.write(result), result)
        }
    }
}
