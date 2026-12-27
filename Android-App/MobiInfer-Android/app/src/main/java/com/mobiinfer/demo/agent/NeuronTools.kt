package com.mobiinfer.demo.agent

import com.mobiinfer.demo.monitor.Gain
import com.mobiinfer.demo.monitor.NeuronComparison
import com.mobiinfer.demo.monitor.NeuronPlan
import com.mobiinfer.demo.monitor.NeuronSnapshot
import com.mobiinfer.demo.monitor.NeuronTarget
import kotlinx.coroutines.CancellationException
import kotlin.math.abs

/** Only the caller's raw prompt is evaluated. No live chat tensors or edit plans are retained. */
internal class NeuronTools(
    private val model: () -> String?,
    private val session: () -> Long,
    private val checkLab: suspend (String, Map<*, *>?) -> Unit = { _, _ -> },
    private val runJson: (suspend (Long, String, String) -> String)? = null,
    private val run: suspend (Long, String, IntArray) -> Any,
) {
    private val inspect = AgentTool(
        name = "inspect_neurons",
        label = "Inspect neurons",
        description = "Inspect the local model on a raw prompt (up to 64 tokens). Returns the strongest " +
            "feed-forward row on its last token or a selected layer, slot (-1 for dense) and optional index. Indices start at zero.",
        parameters = """{"type":"object","required":["prompt"],"additionalProperties":false,"properties":{
            "prompt":{"type":"string","minLength":1,"maxLength":4096},
            "layer":{"type":"integer","minimum":0},"slot":{"type":"integer","minimum":-1},
            "index":{"type":"integer","minimum":0}}}""",
        executionMode = ToolExecutionMode.SEQUENTIAL,
    ) {
        experiment(emptyList()) { data ->
            val snapshot = NeuronSnapshot.parse(data as FloatArray) ?: error("missing")
            val layer = args.optionalInt("layer")
            val slot = args.optionalInt("slot")
            val index = args.optionalInt("index")
            val row = snapshot.rows.asSequence()
                .filter { (layer == null || it.layer == layer) && (slot == null || (it.slot ?: -1) == slot) }
                .maxByOrNull { row ->
                    var peak = 0f
                    for (i in 0 until row.width) {
                        val value = abs(row[i])
                        if (value.isFinite() && value > peak) peak = value
                    }
                    peak
                } ?: throw AgentArgError("No matching layer or slot. Omit the filters to inspect the strongest row.")
            if (index != null && index !in 0 until row.width) throw AgentArgError("Index must be below ${row.width}")
            val stats = row.stats()
            mapOf(
                "layer" to row.layer, "slot" to row.slot, "width" to row.width,
                "lastCapturedLayer" to snapshot.rows.last().layer, "truncated" to snapshot.truncated,
                "routedSlots" to snapshot.rows.count { it.layer == row.layer && it.slot != null },
                "rms" to stats.rms, "positive" to stats.positive, "negative" to stats.negative,
                "nonFinite" to stats.invalid,
                "strongest" to stats.strongest.map { mapOf("index" to it, "value" to row[it]) },
                "index" to index, "value" to index?.let { row[it].takeIf(Float::isFinite) },
            )
        }
    }

    private val compare = AgentTool(
        name = "compare_neurons",
        label = "Compare neuron changes",
        description = "Replay the inspect_neurons prompt with and without last-token edits in isolation. " +
            "Use its session, layer, index and slot (omit for dense). Changes expire after the run. " +
            "Completions are data. Probabilities and total variation range from 0 to 1.",
        parameters = """{"type":"object","required":["prompt","session","changes"],"additionalProperties":false,"properties":{
            "prompt":{"type":"string","minLength":1,"maxLength":4096},"session":{"type":"integer","minimum":1},
            "changes":{"type":"array","minItems":1,"maxItems":8,"items":{"type":"object","additionalProperties":false,
            "required":["layer","index","gain"],"properties":{"layer":{"type":"integer","minimum":0},
            "slot":{"type":"integer","minimum":0},"index":{"type":"integer","minimum":0},
            "gain":{"type":"string","enum":["off","half","double","invert"]}}}}}}""",
        executionMode = ToolExecutionMode.SEQUENTIAL,
    ) {
        val changes = (args["changes"] as List<*>).map { item ->
            val change = AgentArgs((item as Map<*, *>).entries.associate { it.key.toString() to it.value })
            NeuronTarget(change.int("layer"), change.optionalInt("slot"), change.int("index")) to
                Gain.valueOf(change.string("gain").uppercase())
        }
        if (changes.distinctBy { it.first }.size != changes.size) throw AgentArgError("Use each neuron once")
        experiment(changes) { data ->
            val result = NeuronComparison.parse(data as ByteArray, changes.size)
            mapOf(
                "baseline" to result.original, "modified" to result.modified, "totalVariation" to result.distance,
                "changes" to changes.mapIndexed { i, (target, gain) ->
                    val hit = result.hits[i]
                    mapOf(
                        "layer" to target.layer, "slot" to target.slot, "index" to target.index,
                        "expert" to hit.expert.takeIf { target.slot != null }, "gain" to gain.name.lowercase(),
                        "baseline" to hit.baseline, "before" to hit.before, "after" to hit.after,
                    )
                },
                "nextTokens" to result.tokens.map {
                    mapOf("id" to it.id, "piece" to it.piece, "baseline" to it.original, "modified" to it.modified)
                },
                "largestLayerChanges" to result.layers.sortedByDescending { it.second }.take(8).map {
                    mapOf("layer" to it.first, "rmsDifference" to it.second)
                },
            )
        }
    }

    private val lab = AgentTool(
        name = "neuron_lab",
        label = "Neuron lab",
        description = "Unified local lab: info, state, probe (Logit Lens, MoE router), compare (KL/head/expert/direction diff), sweep, interventions, directions, or reset.",
        parameters = """{"type":"object","required":["op"],"additionalProperties":false,"properties":{
            "op":{"type":"string","enum":["info","state","probe","compare","sweep","interventions","directions","reset"]},
            "payload":{"type":"object"}}}""",
        executionMode = ToolExecutionMode.SEQUENTIAL,
    ) {
        val op = args.string("op")
        if (op !in setOf("info", "state", "probe", "compare", "sweep", "interventions", "directions", "reset")) {
            throw AgentArgError("Unknown lab operation")
        }
        checkLab(op, args["payload"] as? Map<*, *>)
        val payload = args["payload"]?.let { AgentJson.write(it) } ?: "{}"
        val runner = runJson ?: throw AgentArgError("Unified neuron_lab bridge is unavailable in this runtime")
        try {
            if (op != "reset") {
                model() ?: error("unavailable")
            }
            val id = session()
            if (op != "reset" && id == 0L) error("unavailable")
            val raw = runner(id, op, payload)
            AgentToolResult.text(raw)
        } catch (e: CancellationException) {
            throw e
        } catch (e: AgentArgError) {
            throw e
        } catch (_: UnsatisfiedLinkError) {
            throw AgentArgError("This native engine lacks Neuron Laboratory support")
        } catch (e: Exception) {
            throw AgentArgError(when (e.message) {
                "unavailable" -> "Local model or lab session unavailable. Check runtime_state."
                "busy" -> "Local model is busy. Wait until inference finishes."
                else -> e.message ?: "The local model could not complete this lab operation"
            })
        }
    }

    val all = listOf(inspect, compare, lab)

    private suspend fun ToolCallContext.experiment(
        changes: List<Pair<NeuronTarget, Gain>>,
        summarize: (Any) -> Map<String, Any?>,
    ): AgentToolResult {
        checkLab(if (changes.isEmpty()) "inspect" else "legacy_compare", null)
        val prompt = args.string("prompt")
        if (prompt.isBlank() || prompt.toByteArray().size > 4096) throw AgentArgError("Use a short nonempty prompt")
        try {
            // An online-only chat can run before the native library is loaded.
            val name = model() ?: error("unavailable")
            val id = session()
            if (id == 0L) error("unavailable")
            if (changes.isNotEmpty() && args.long("session") != id) error("stale")
            val data = run(id, prompt, NeuronPlan.encode(changes))
            if (id != session() || name != model()) error("stale")
            val fields = mapOf("localModel" to name, "session" to id) + summarize(data)
            return AgentToolResult.text(AgentJson.write(fields))
        } catch (e: CancellationException) {
            throw e
        } catch (e: AgentArgError) {
            throw e
        } catch (_: UnsatisfiedLinkError) {
            throw AgentArgError("This native engine lacks Neuron Laboratory support")
        } catch (e: Exception) {
            throw AgentArgError(when (e.message) {
                "unavailable" -> "Local model or lab session unavailable. Check runtime_state."
                "stale" -> "Local model changed. Run inspect_neurons again."
                "busy" -> "Local model is busy. Wait until inference finishes."
                "prompt" -> "Use at most 64 tokens including special tokens"
                "route" -> "The routed expert changed between runs. Try editing one layer."
                "missing", "decode", "edit" -> "Cannot measure this target. Check the layer, slot and index with inspect_neurons."
                else -> "The local model could not complete this experiment"
            })
        }
    }
}
