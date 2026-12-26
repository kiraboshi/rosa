package com.mobiinfer.demo.control

import android.content.Context
import com.mobiinfer.demo.ConversationStore
import com.mobiinfer.demo.CriticalLog
import com.mobiinfer.demo.ImageLocalApiController
import com.mobiinfer.demo.LlamaEngine
import com.mobiinfer.demo.ModelDownloadController
import com.mobiinfer.demo.ModelInfo
import com.mobiinfer.demo.ModelPrefsStore
import com.mobiinfer.demo.RuntimeLogBuffer
import com.mobiinfer.demo.agent.AgentRuntimeProvider
import com.mobiinfer.demo.monitor.EngineTelemetry
import kotlinx.coroutines.CancellationException

/**
 * The model, the models and the two API servers, read and changed. Nothing in
 * here starts the model engine as a side effect: a read that finds none says
 * so, and only an explicit load or start makes one.
 */
internal class EnginePart(context: Context, audit: ControlAudit) : ControlPart(context, audit), StateReads, EngineControl {

    override suspend fun state(): Map<String, Any?> {
        val runtime = AgentRuntimeProvider.peek()
        val run = runtime?.snapshot?.value
        return mapOf(
            "atMs" to System.currentTimeMillis(),
            "engine" to brief(),
            "run" to if (runtime == null) ControlJson.run(null) else ControlJson.run(run, runtime.resultTaken),
            "screen" to main { ScreenBridge.screen?.snapshot() }?.let(ControlJson::screen),
            "servers" to servers(),
            "questions" to PendingQuestions.current.map(ControlJson::question),
            "conversation" to io { ConversationStore.currentId(app) },
        )
    }

    private fun brief(): Map<String, Any?> {
        val engine = LlamaEngine.getInstanceOrNull() ?: return mapOf("made" to false, "state" to mapOf("name" to "none"))
        return mapOf(
            "made" to true,
            "state" to ControlJson.state(engine.state.value),
            "model" to LlamaEngine.loadedModelId,
            "busy" to engine.decodeMeter.reading().active,
        )
    }

    override suspend fun engine(): Map<String, Any?> {
        val engine = LlamaEngine.getInstanceOrNull() ?: return mapOf("made" to false, "state" to mapOf("name" to "none"))
        val telemetry = EngineTelemetry(app, engine).also { made ->
            made.online = { AgentRuntimeProvider.onlineFacts(app, null) }
            made.calls = { AgentRuntimeProvider.recentCalls(app, 10) }
        }
        return mapOf("made" to true) + ControlJson.reading(telemetry.read())
    }

    override suspend fun calls(limit: Int): List<Any?> =
        AgentRuntimeProvider.recentCalls(app, limit).map { ControlJson.call(it) }

    override suspend fun models(): Map<String, Any?> {
        val backend = LlamaEngine.getActiveBackend()
        val selected = LlamaEngine.getSelectedModel(app).id
        val loaded = LlamaEngine.loadedModelId
        val catalog = io {
            ModelInfo.availableModelsFor(backend).map { m ->
                mapOf(
                    "id" to m.id,
                    "name" to m.displayName,
                    "image" to m.isImage,
                    "installed" to LlamaEngine.modelsExist(app, m),
                    "selected" to (m.id == selected),
                    "loaded" to (m.id == loaded),
                )
            }
        }
        return mapOf(
            "backend" to backend.name.lowercase(),
            "probed" to LlamaEngine.isBackendProbed(),
            "models" to catalog,
            "download" to ModelDownloadController.status.value.javaClass.simpleName.lowercase(),
        )
    }

    override suspend fun servers(): Map<String, Any?> {
        val engine = LlamaEngine.getInstanceOrNull()
        val local = engine?.localApiRunningInfoFlow?.value
        val image = ImageLocalApiController.runningInfoFlow.value
        return mapOf(
            "local" to mapOf(
                "running" to (local?.isRunning == true),
                "exposed" to (local?.exposed == true),
                "port" to (local?.port ?: 0),
                "bindHost" to local?.bindHost,
                "lan" to (local?.lanEnabled == true),
                "portSetting" to ModelPrefsStore.getLocalApiPort(app),
                "lanSetting" to ModelPrefsStore.isLocalApiLanEnabled(app),
                "keySet" to !engine?.activeLocalApiKey().isNullOrEmpty(),
            ),
            "image" to mapOf(
                "running" to image.running,
                "port" to image.port,
                "bindHost" to image.bindHost,
                "lan" to image.lanEnabled,
                "busy" to image.busy,
                "authEnabled" to image.authEnabled,
                "portSetting" to ModelPrefsStore.getImageApiPort(app),
                "lanSetting" to ModelPrefsStore.isImageApiLanEnabled(app),
            ),
            "control" to mapOf(
                "running" to ControlController.isRunning,
                "port" to ControlController.info.value.port,
            ),
        )
    }

    override suspend fun logs(source: String, limit: Int, query: String?): Map<String, Any?> = io {
        val lines = when (source.lowercase()) {
            "runtime" -> RuntimeLogBuffer.snapshotLines()
            "pipeline" -> CriticalLog.text(app).lines()
            else -> throw Fault(400, "invalid_field", "source is runtime or pipeline.", mapOf("field" to "source"))
        }
        val needle = query?.trim()?.takeIf { it.isNotEmpty() }?.lowercase()
        mapOf(
            "source" to source.lowercase(),
            "lines" to lines.filter { it.isNotBlank() && (needle == null || it.lowercase().contains(needle)) }.takeLast(limit),
        )
    }

    override suspend fun engineLoad(modelId: String?): Map<String, Any?> {
        refuseBusy("loading a model")
        val engine = LlamaEngine.getInstanceOrNull()
            ?: throw Fault(409, "not_ready", "The model engine has not been started. Open the app once.")
        if (modelId != null) select(modelId)
        LlamaEngine.awaitBackendProbed()
        val model = LlamaEngine.getSelectedModel(app)
        if (!io { LlamaEngine.modelsExist(app, model) }) {
            throw Fault(409, "no_model", "${model.displayName} is not on the phone.")
        }
        try {
            engine.prepareLocalApiModel(model)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            audit.change("engine_load_failed", "model" to model.id)
            throw Fault(500, "load_failed", "The model could not be loaded: ${e.message ?: e.javaClass.simpleName}")
        }
        audit.change("engine_load", "model" to model.id)
        return mapOf("state" to ControlJson.state(engine.state.value), "model" to model.id)
    }

    override suspend fun engineUnload(): Map<String, Any?> {
        refuseBusy("unloading the model")
        val engine = LlamaEngine.getInstanceOrNull()
            ?: throw Fault(409, "not_ready", "The model engine has not been started. Open the app once.")
        if (LlamaEngine.loadedModelId == null) return mapOf("state" to ControlJson.state(engine.state.value), "changed" to false)
        try {
            engine.unloadModel()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw Fault(500, "unload_failed", "The model could not be unloaded: ${e.message ?: e.javaClass.simpleName}")
        }
        audit.change("engine_unload")
        return mapOf("state" to ControlJson.state(engine.state.value), "changed" to true)
    }

    override suspend fun engineCancel(): Map<String, Any?> {
        val engine = LlamaEngine.getInstanceOrNull()
            ?: throw Fault(409, "not_ready", "The model engine has not been started. Open the app once.")
        val generating = engine.decodeMeter.reading().active
        engine.cancelGeneration()
        audit.change("engine_cancel", "generating" to generating)
        return mapOf("cancelled" to generating)
    }

    override suspend fun engineClearContext(): Map<String, Any?> {
        refuseBusy("clearing the context")
        val engine = LlamaEngine.getInstanceOrNull()
            ?: throw Fault(409, "not_ready", "The model engine has not been started. Open the app once.")
        if (!engine.isReady) throw Fault(409, "no_model", "No model is loaded.")
        engine.clearContext()
        audit.change("engine_clear")
        return mapOf("cleared" to true)
    }

    override suspend fun modelSelect(modelId: String): Map<String, Any?> {
        refuseBusy("selecting a model")
        select(modelId)
        return mapOf("selected" to LlamaEngine.getSelectedModel(app).id, "loaded" to LlamaEngine.loadedModelId)
    }

    /**
     * Makes [modelId] the selected model, as the model menu does: what is on
     * the phone is checked, the local API server on the old model is stopped
     * so that it comes back on the new one, and the screen learns of the
     * change when it next resumes.
     */
    private suspend fun select(modelId: String) {
        val backend = LlamaEngine.getActiveBackend()
        val model = ModelInfo.findModelFor(modelId, backend, includeRetired = false)
            ?: ModelInfo.findModelFor(modelId, backend, includeRetired = true)
            ?: throw Fault(404, "no_such_model", "No model is called $modelId.")
        if (!io { LlamaEngine.modelsExist(app, model) }) throw Fault(409, "no_model", "${model.displayName} is not on the phone.")
        LlamaEngine.setSelectedModel(app, model.id)
        LlamaEngine.markModelSwitched(app)
        LlamaEngine.getInstanceOrNull()?.takeIf { it.hasLoopbackServer }?.stopLocalApi()
        audit.change("model_select", "model" to model.id)
    }

    override suspend fun serverSet(which: String, on: Boolean?, port: Int?, lan: Boolean?, key: String?, open: Boolean): Map<String, Any?> {
        val chosen = key?.trim()?.takeIf { it.isNotEmpty() }
        when (which.lowercase()) {
            "local" -> localServer(on, port, lan, chosen, open)
            "image" -> imageServer(on, port, lan, chosen, open)
            else -> throw Fault(404, "no_such_server", "The servers are local and image.")
        }
        audit.change("server", "which" to which.lowercase(), "on" to on, "port" to port, "lan" to lan, "keyChanged" to (chosen != null))
        return mapOf("server" to which.lowercase(), "servers" to servers())
    }

    private suspend fun localServer(on: Boolean?, port: Int?, lan: Boolean?, key: String?, open: Boolean) {
        refuseBusy("changing the local API server")
        val engine = LlamaEngine.getInstanceOrNull()
            ?: throw Fault(409, "not_ready", "The model engine has not been started. Open the app once.")
        if (port != null && port != ModelPrefsStore.getLocalApiPort(app)) {
            val problem = ModelPrefsStore.isValidLocalApiPort(port) &&
                port != ModelPrefsStore.getImageApiPort(app) &&
                port != ControlSettings.port(prefs)
            if (!problem) throw Fault(409, "port_refused", "Port $port cannot be the local API's.")
            LlamaEngine.setLocalApiPort(app, port)
        }
        if (lan != null) LlamaEngine.setLocalApiLanEnabled(app, lan)
        val lanNow = LlamaEngine.isLocalApiLanEnabled(app)
        val portNow = ModelPrefsStore.getLocalApiPort(app)
        val running = engine.localApiPort() > 0
        when {
            on == false && running -> engine.stopLocalApi()
            on == false -> Unit
            running -> engine.rebindLocalApi(lanNow, portNow, key ?: engine.activeLocalApiKey())
            else -> {
                // An open server is what Settings starts with an empty key field; from outside it is asked for in so many words, and never on the LAN.
                if (key == null && !open) {
                    throw Fault(400, "key_required", "Send key, which the server will then ask for, or open: true to start it without one.")
                }
                if (key == null && lanNow) throw Fault(409, "open_on_lan", "The server needs a key before the LAN may reach it.")
                startLocal(engine, portNow, key ?: "", lanNow)
            }
        }
    }

    private suspend fun startLocal(engine: LlamaEngine, port: Int, key: String, lan: Boolean) {
        LlamaEngine.awaitBackendProbed()
        val model = LlamaEngine.getSelectedModel(app)
        if (model.expertsDirectory == null || !LlamaEngine.getActiveBackend().isHexagonNpu) {
            throw Fault(409, "unsupported", "This model cannot serve the API on this phone.")
        }
        if (!io { LlamaEngine.modelsExist(app, model) }) throw Fault(409, "no_model", "${model.displayName} is not on the phone.")
        try {
            engine.prepareLocalApiModel(model)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw Fault(500, "load_failed", "The model could not be loaded: ${e.message ?: e.javaClass.simpleName}")
        }
        val bound = engine.startLocalApi(port, key, lanEnabled = lan)
        if (bound < 0) {
            val why = if (bound == LlamaEngine.LOCAL_API_ERR_UNSUPPORTED) "unsupported" else "port_refused"
            throw Fault(409, why, "The local API could not be started on port $port.")
        }
    }

    private suspend fun imageServer(on: Boolean?, port: Int?, lan: Boolean?, key: String?, open: Boolean) {
        if (port != null) {
            if (port == ControlSettings.port(prefs)) throw Fault(409, "port_refused", "Port $port is the control endpoint's.")
            if (!ModelPrefsStore.setImageApiPort(app, port)) throw Fault(409, "port_refused", "Port $port cannot be the image API's.")
        }
        if (lan != null) ModelPrefsStore.setImageApiLanEnabled(app, lan)
        val info = ImageLocalApiController.runningInfoFlow.value
        val portNow = ModelPrefsStore.getImageApiPort(app)
        val lanNow = ModelPrefsStore.isImageApiLanEnabled(app)
        when {
            on == false && info.running -> ImageLocalApiController.stop(app, releaseEngine = true)
            on != false && (!info.running || info.port != portNow || info.lanEnabled != lanNow) -> {
                if (key == null && !open) {
                    throw Fault(400, "key_required", "Send key, which the server will then ask for, or open: true to start it without one.")
                }
                if (key == null && lanNow) throw Fault(409, "open_on_lan", "The server needs a key before the LAN may reach it.")
                when (val result = ImageLocalApiController.start(app, portNow, apiKey = key ?: "", lanEnabled = lanNow)) {
                    is ImageLocalApiController.StartResult.Failed ->
                        throw Fault(409, "start_failed", "The image API could not be started: ${result.reason.name.lowercase()}.")
                    is ImageLocalApiController.StartResult.Started -> Unit
                }
            }
        }
    }
}
