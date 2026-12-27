package com.mobiinfer.demo.agent

import android.content.Context
import com.mobiinfer.demo.LlamaEngine
import com.mobiinfer.demo.control.ControlJson
import com.mobiinfer.demo.control.AppInspection
import com.mobiinfer.demo.control.AppTimeline
import com.mobiinfer.demo.control.Fault
import com.mobiinfer.demo.monitor.NeuronProbe
import com.mobiinfer.demo.agent.online.ChatRoute
import com.mobiinfer.demo.agent.online.ModelRoute
import com.mobiinfer.demo.agent.online.OnlineSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal enum class LabReady(val recovery: String) {
    READY("Run neuron_lab with op=info, then probe or compare."),
    ENGINE_UNAVAILABLE("Open Rosa and initialize the engine."),
    MODEL_NOT_INSTALLED("Download the selected language model in Model Management."),
    LOCAL_MODEL_NOT_LOADED("Call prepare_neuron_lab in the neurons group. Keep the chat route unchanged."),
    ENGINE_BUSY("Wait for the current operation to finish and check again."),
    LAB_UNAVAILABLE("The native lab did not accept info. Call prepare_neuron_lab to request a reload. Keep the chat route unchanged."),
    NO_LAB_SESSION("The loaded engine has no capture session. Check native lab support."),
    ENGINE_ERROR("Check engine status and reload the model in Rosa.");

    // A session can outlive a working server reader. Confirm that the same
    // native bridge a probe would use accepts a read-only operation.
    suspend fun verify(info: suspend () -> Unit): LabReady {
        if (this != READY) return this
        return try {
            info()
            READY
        } catch (e: CancellationException) {
            throw e
        } catch (_: UnsatisfiedLinkError) {
            NO_LAB_SESSION
        } catch (e: IllegalStateException) {
            if (e.message == "busy") ENGINE_BUSY else LAB_UNAVAILABLE
        }
    }

    companion object {
        fun check(state: String, loaded: Boolean, installed: Boolean, session: () -> Long): LabReady = when {
            state == "error" -> ENGINE_ERROR
            state == "none" || state == "uninitialized" -> ENGINE_UNAVAILABLE
            state !in setOf("initialized", "ready") -> ENGINE_BUSY
            !loaded && !installed -> MODEL_NOT_INSTALLED
            !loaded -> LOCAL_MODEL_NOT_LOADED
            state != "ready" -> ENGINE_BUSY
            session() == 0L -> NO_LAB_SESSION
            else -> READY
        }
    }
}

internal class RuntimeInspector(
    private val app: Context,
    private val trace: RuntimeTrace,
    private val catalog: () -> ToolCatalog,
    private val confirm: suspend (String, List<Pair<String, String>>) -> Boolean,
) {
    private val inspection by lazy { AppInspection.local(app) }
    private val source = SourceIndex { app.assets.open("runtime-src/$it.txt") }
    private val owner get() = catalog().sessionId()
    private fun engineState() = LlamaEngine.getInstanceOrNull()?.state?.value?.let {
        ControlJson.state(it)["name"].toString()
    } ?: "none"

    private suspend fun readiness(verify: Boolean = true): LabReady {
        val loaded = LlamaEngine.loadedModelId != null
        val status = LabReady.check(engineState(), loaded,
            loaded || LlamaEngine.modelsExist(app, LlamaEngine.getSelectedModel(app)), NeuronProbe::session)
        if (!verify) return status
        return status.verify {
            val engine = LlamaEngine.getInstanceOrNull() ?: error("unavailable")
            engine.runNeuronLabJson(NeuronProbe.session(), "info")
        }
    }

    suspend fun checkLab(op: String, payload: Map<*, *>? = null) = withContext(Dispatchers.IO) {
        if (op != "reset") {
            val status = readiness(verify = op != "inspect" && op != "legacy_compare")
            trace.lab(owner, status, op)
            if (status != LabReady.READY) throw AgentArgError("${status.name}. ${status.recovery}")
        }
        // Longer prompts or formatted chat can exceed the native scratch context.
        val large = op in setOf("probe", "compare", "sweep") && payload != null &&
            (payload.containsKey("messages") || payload["prompt"] !is String ||
                (payload["prompt"] as? String).orEmpty().toByteArray().size > 220)
        if (large || op in setOf("reset", "directions", "interventions") ||
            payload?.get("auto_restore") == false || payload?.get("preserve_chat_kv") == false) {
            if (!confirm("Change the live neuron lab?", listOf("Operation" to op,
                    "Effect" to "May interrupt generation, clear context or change later replies."))) {
                throw AgentArgError("Lab change declined")
            }
        }
    }

    private fun labFields(status: LabReady) = mapOf(
        "ready" to (status == LabReady.READY), "status" to status.name,
        "next" to status.recovery, "requiresRouteChange" to false,
    )

    private fun config(): Map<String, Any?> {
        val online = OnlineSettings.from(app)
        return mapOf("version" to app.packageManager.getPackageInfo(app.packageName, 0).versionName,
            "backend" to LlamaEngine.getActiveBackend().name, "contextRequested" to LlamaEngine.getContextSize(app),
            "contextLoaded" to LlamaEngine.getInstanceOrNull()?.getLoadedContextSize(),
            "memoryBudgetMb" to LlamaEngine.getEffectiveMemoryBudgetMb(app),
            "elastic" to LlamaEngine.isElasticResizeEnabled(app), "onlineContext" to online.contextWindow,
            "groups" to ToolGroups.ALL.associate { it.key to catalog().isLoaded(it.key) })
    }

    suspend fun state(): Map<String, Any?> = withContext(Dispatchers.IO) {
        val selected = LlamaEngine.getSelectedModel(app)
        val engine = LlamaEngine.getInstanceOrNull()
        val moe = engine?.readMoeWindowStats()
        val chat = owner
        val routed = AgentRuntimeProvider.routeOf(app, chat)
        val current = trace.executing(chat)
        mapOf("executingRoute" to current,
            "executingModel" to when (current) {
                "online" -> OnlineSettings.from(app).model
                "phone" -> LlamaEngine.loadedModelId
                else -> null
            },
            "requestedRoute" to ModelRoute.of(app, chat).name,
            "effectiveRoute" to if (routed == ChatRoute.ONLINE) "online" else "phone",
            "selected" to selected.id, "installed" to LlamaEngine.modelsExist(app, selected),
            "loaded" to LlamaEngine.loadedModelId, "engine" to engineState(),
            "loopback" to engine?.hasLoopbackServer, "neuronLab" to labFields(readiness()),
            "moe" to moe?.let { mapOf("hitRate" to it.hitRate, "pressure" to it.pressure.name,
                "kvOffloadedBytes" to it.kvOffloadedBytes, "kvTrimmedBytes" to it.kvTrimmedBytes) },
            "history" to trace.lifecycle())
    }

    private suspend fun prepare(): Map<String, Any?> {
        val selected = LlamaEngine.getSelectedModel(app)
        val before = readiness()
        if (before == LabReady.READY) return labFields(before)
        val reload = before == LabReady.LAB_UNAVAILABLE
        if (reload && LlamaEngine.loadedModelId != selected.id) throw AgentArgError("Select the loaded model in Rosa first")
        if (!reload && before != LabReady.LOCAL_MODEL_NOT_LOADED) throw AgentArgError("${before.name}. ${before.recovery}")
        val title = if (reload) "Reload the local model for Neuron Laboratory?" else "Load local model for Neuron Laboratory?"
        val effect = if (reload) "Clears live local context and lab changes. The chat route stays the same."
            else "Uses phone memory. The chat stays on its current route."
        if (!confirm(title, listOf("Model" to selected.id, "Effect" to effect))) {
            throw AgentArgError("Model load declined")
        }
        LlamaEngine.awaitBackendProbed()
        val engine = LlamaEngine.getInstanceOrNull() ?: throw AgentArgError("Engine unavailable")
        if (LlamaEngine.getSelectedModel(app).id != selected.id || readiness() != before) {
            throw AgentArgError("State changed. Check runtime_state again.")
        }
        if (reload) {
            if (!engine.isReady || LlamaEngine.loadedModelId != selected.id || !LlamaEngine.modelsExist(app, selected)) {
                throw AgentArgError("Cannot safely reload this model")
            }
            engine.unloadModel()
        }
        engine.prepareLocalApiModel(selected)
        val after = readiness()
        trace.lab(owner, after, "prepare")
        if (after != LabReady.READY) throw AgentArgError("${after.name}. ${after.recovery}")
        return labFields(after)
    }

    val tools = definitions { name, args ->
        withContext(Dispatchers.IO) {
            when (name) {
                "inspect_app" -> try {
                    inspection.inspect(args.optionalString("component"), args.optionalInt("watchMs") ?: 0)
                } catch (e: Fault) {
                    throw AgentArgError(e.message)
                }
                "inspect_context" -> trace.context(owner, args.optionalString("trace"))
                "inspect_timeline" -> {
                    val limit = (args.optionalInt("limit") ?: 12).coerceIn(1, 40)
                    mapOf("app" to AppTimeline.read(limit)["events"],
                        "run" to trace.read(owner, args.optionalString("trace"), limit = limit),
                        "time" to "Run ms are relative to startedAtMs. App atMs is wall time and may include unrelated activity.")
                }
                "runtime_state" -> state()
                "compare_runs" -> trace.compare(owner)
                "inspect_config" -> config()
                "inspect_capability" -> {
                    val target = args.string("tool")
                    catalog().explain(target) + if (target in ToolGroups.NEURONS.tools)
                        mapOf("neuronLab" to labFields(readiness())) else emptyMap()
                }
                "inspect_request", "inspect_error" -> trace.read(owner, args.optionalString("trace"),
                    name == "inspect_error", (args.optionalInt("limit") ?: 16).coerceIn(1, 40))
                "inspect_source" -> source.query(args.string("mode"), args.optionalString("file"),
                    args.optionalString("query"), (args.optionalInt("line") ?: 1).coerceAtLeast(1))
                "prepare_neuron_lab" -> prepare()
                else -> throw AgentArgError("Unknown inspection")
            }
        }
    }

    companion object {
        fun definitions(run: suspend (String, AgentArgs) -> Any): List<AgentTool> {
            fun tool(name: String, description: String, fields: String = "", required: String? = null): AgentTool {
                val need = required?.let { ""","required":["$it"]""" }.orEmpty()
                return AgentTool(name, name.replace('_', ' '), description,
                    """{"type":"object","additionalProperties":false,"properties":{$fields}$need}""",
                    ToolExecutionMode.SEQUENTIAL) {
                    val data = run(name, args)
                    AgentToolResult.text(if (data is String) data else AgentJson.write(data), data)
                }
            }
            val trace = """"trace":{"type":"string"},"limit":{"type":"integer"}"""
            return listOf(
                tool("inspect_app", "App map or live area.",
                    """"component":{"type":"string"},"watchMs":{"type":"integer"}"""),
                tool("inspect_context", "Request costs.",
                    """"trace":{"type":"string"}"""),
                tool("inspect_timeline", "App and run events.", trace),
                tool("runtime_state", "Route and lab state."),
                tool("compare_runs", "Last two runs."),
                tool("inspect_config", "Settings."),
                tool("inspect_capability", "Tool readiness.", """"tool":{"type":"string"}""", "tool"),
                tool("inspect_request", "Run trace (latest, previous or id).", trace),
                tool("inspect_error", "Failures.", trace),
                tool("inspect_source", "Packaged source.",
                    """"mode":{"type":"string","enum":["list","read","search","symbol","callers"]},"file":{"type":"string"},"query":{"type":"string","maxLength":100},"line":{"type":"integer"}""", "mode"),
                tool("prepare_neuron_lab", "Ask permission to load the selected local model without changing the chat route."),
            )
        }
    }
}
