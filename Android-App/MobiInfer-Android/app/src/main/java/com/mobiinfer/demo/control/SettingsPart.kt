package com.mobiinfer.demo.control

import android.content.Context
import com.mobiinfer.demo.LlamaEngine
import com.mobiinfer.demo.ModelPrefsStore
import com.mobiinfer.demo.agent.AgentRuntimeProvider
import com.mobiinfer.demo.agent.decision.DecisionSettings
import com.mobiinfer.demo.agent.decision.DecisionStore
import com.mobiinfer.demo.agent.online.OnlineSettings
import com.mobiinfer.demo.agent.online.Thinking
import kotlinx.coroutines.CancellationException

/**
 * The settings, by name and typed. What a change does beyond being stored is
 * what the Settings screen does for the same switch. The three keys are named
 * by whether one is saved, and are never read out.
 */
internal class SettingsPart(context: Context, audit: ControlAudit) : ControlPart(context, audit), SettingsControl {

    override fun settings(): Map<String, Any?> {
        val online = OnlineSettings.from(prefs)
        val decision = DecisionSettings.from(prefs)
        val engine = LlamaEngine.getInstanceOrNull()
        return mapOf(
            "runtime" to mapOf(
                "memoryBudgetMb" to LlamaEngine.getMemoryBudgetMb(app),
                "maxMemoryBudgetMb" to LlamaEngine.getMaxMemoryBudgetMb(app),
                "contextSize" to LlamaEngine.getContextSize(app),
                "maxContextSize" to LlamaEngine.getMaxContextSize(app),
                "elasticResize" to LlamaEngine.isElasticResizeEnabled(app),
                "dmaPacing" to ModelPrefsStore.isForegroundDmaPacingEnabled(app),
                "backgroundRun" to ModelPrefsStore.isBackgroundRunEnabled(app),
                "kvSnapshots" to ModelPrefsStore.isKvSnapshotEnabled(app),
            ),
            "chat" to mapOf(
                "agent" to LlamaEngine.isAgentEnabled(app),
                "thinking" to LlamaEngine.getEnableThinking(app),
                "temperature" to LlamaEngine.getSamplingTemperature(app),
                "assistantBubble" to ModelPrefsStore.isAssistantBubbleEnabled(app),
            ),
            "online" to mapOf(
                "endpoint" to online.endpoint,
                "model" to online.model,
                "thinking" to online.thinking.name.lowercase(),
                "maxTokens" to online.maxTokens,
                "contextWindow" to online.contextWindow,
                "keySaved" to saved(ModelPrefsStore.getOnlineApiKey(prefs)),
            ),
            "decisions" to mapOf(
                "classifier" to decision.classifier,
                "model" to decision.model,
                "keySaved" to saved(ModelPrefsStore.getOpenRouterApiKey(prefs)),
            ),
            // What the agent remembers, as the Permissions & access screen shows it: the agent's own notes, never a secret's value.
            "memory" to AgentRuntimeProvider.memoryStore(app).all().map { entry ->
                mapOf("id" to entry.id, "text" to entry.text, "createdMs" to entry.createdMs, "usedMs" to entry.usedMs)
            },
            "search" to mapOf("keySaved" to saved(ModelPrefsStore.getBraveApiKey(prefs))),
            // The names only: a value is never read for a caller of the endpoint.
            "secrets" to mapOf("names" to com.mobiinfer.demo.agent.secrets.Secrets.names(app)),
            "localApi" to mapOf(
                "port" to ModelPrefsStore.getLocalApiPort(app),
                "lan" to ModelPrefsStore.isLocalApiLanEnabled(app),
                "keySet" to !engine?.activeLocalApiKey().isNullOrEmpty(),
            ),
            "imageApi" to mapOf(
                "port" to ModelPrefsStore.getImageApiPort(app),
                "lan" to ModelPrefsStore.isImageApiLanEnabled(app),
            ),
            "control" to mapOf(
                "port" to ControlSettings.port(prefs),
                "running" to ControlController.isRunning,
            ),
            "applies" to mapOf(
                "runtime.memoryBudgetMb" to "next load",
                "runtime.contextSize" to "next load",
                "runtime.elasticResize" to "next load",
                "runtime.kvSnapshots" to "next load",
                "runtime.dmaPacing" to "next load",
                "online.*" to "next turn",
                "decisions.*" to "next verdict",
                "chat.*" to "now",
            ),
        )
    }

    override suspend fun settingsPatch(changes: Map<String, Any?>): Map<String, Any?> {
        val applied = LinkedHashMap<String, Any?>()
        val rejected = LinkedHashMap<String, String>()
        var portChanged = false
        for ((key, value) in changes) {
            try {
                apply(key, value)?.let { applied[key] = it }
                if (key == "control.port") portChanged = true
            } catch (e: Fault) {
                rejected[key] = e.message ?: "refused"
            }
        }
        audit.change("settings", "applied" to applied.keys.toList(), "rejected" to rejected.keys.toList())
        if (portChanged && ControlController.isRunning) ControlController.restart(context)
        return mapOf("applied" to applied, "rejected" to rejected, "settings" to settings())
    }

    /** Stores one setting and returns what was stored. */
    private suspend fun apply(key: String, value: Any?): Any? {
        val online = OnlineSettings.from(prefs)
        val decision = DecisionSettings.from(prefs)
        return when (key) {
            "chat.agent" -> bool(key, value).also { LlamaEngine.setAgentEnabled(app, it) }
            "chat.thinking" -> bool(key, value).also { on ->
                // The switch in Settings sets it for the next turn, and for the model now when one is loaded.
                val engine = LlamaEngine.getInstanceOrNull()
                if (engine != null && engine.isModelLoaded) engine.setEnableThinking(on) else LlamaEngine.setEnableThinkingPref(app, on)
            }
            "chat.temperature" -> LlamaEngine.setSamplingTemperature(app, number(key, value, 0.0, 4.0).toFloat())
            "chat.assistantBubble" -> bool(key, value).also { on ->
                ModelPrefsStore.setAssistantBubbleEnabled(app, on)
                main { com.mobiinfer.demo.AssistantBubbleService.sync(app) }
            }
            "runtime.memoryBudgetMb" -> number(key, value, 256.0, 65_536.0).toInt().also { ModelPrefsStore.setMemoryBudgetMb(app, it) }
                .let { ModelPrefsStore.getMemoryBudgetMb(app) }
            "runtime.contextSize" -> number(key, value, 512.0, 4_194_304.0).toInt().also { LlamaEngine.setContextSize(app, it) }
                .let { LlamaEngine.getContextSize(app) }
            "runtime.elasticResize" -> bool(key, value).also { LlamaEngine.setElasticResizeEnabled(app, it) }
            "runtime.dmaPacing" -> bool(key, value).also { ModelPrefsStore.setForegroundDmaPacingEnabled(app, it) }
            "runtime.backgroundRun" -> bool(key, value).also { ModelPrefsStore.setBackgroundRunEnabled(app, it) }
            "runtime.kvSnapshots" -> bool(key, value).also { ModelPrefsStore.setKvSnapshotEnabled(app, it) }
            "online.endpoint" -> run { online.copy(endpoint = text(key, value, 500)).save(prefs); text(key, value, 500) }
            "online.model" -> run { online.copy(model = text(key, value, 200)).save(prefs); text(key, value, 200) }
            "online.thinking" -> choice(key, value, Thinking.entries).also { online.copy(thinking = it).save(prefs) }.name.lowercase()
            "online.maxTokens" -> number(key, value, 64.0, 262_144.0).toInt().also { online.copy(maxTokens = it).save(prefs) }
            "online.contextWindow" -> number(key, value, 1_024.0, 4_194_304.0).toInt().also { online.copy(contextWindow = it).save(prefs) }
            "decisions.classifier" -> text(key, value, 40).also { written ->
                // Anything else is quietly the default when read back, so only a real one is taken.
                if (written !in DecisionStore.CLASSIFIERS) throw Fault(400, "invalid_value", "$key is one of ${DecisionStore.CLASSIFIERS.joinToString(", ")}.", mapOf("field" to key))
                decision.copy(classifier = written).save(prefs)
            }
            "decisions.model" -> run { decision.copy(model = text(key, value, 200)).save(prefs); text(key, value, 200) }
            "control.port" -> number(key, value, 1_024.0, 65_535.0).toInt().also { port ->
                val problem = ControlSettings.problem(port, ModelPrefsStore.getLocalApiPort(app), ModelPrefsStore.getImageApiPort(app))
                if (problem != null) {
                    throw Fault(409, "port_refused", "Port $port cannot be the control endpoint's: ${problem.name.lowercase().replace('_', ' ')}.")
                }
                ControlSettings.setPort(prefs, port)
            }
            else -> throw Fault(400, "unknown_setting", "No setting is called $key. GET /v1/settings names them.")
        }
    }

    private fun bool(key: String, value: Any?): Boolean = value as? Boolean ?: bad(key, value, "true or false")

    private fun text(key: String, value: Any?, max: Int): String {
        val text = value as? String ?: bad(key, value, "text")
        if (text.isBlank()) throw Fault(400, "invalid_value", "$key cannot be empty.", mapOf("field" to key))
        return text.trim().take(max)
    }

    private fun number(key: String, value: Any?, min: Double, max: Double): Double {
        val number = when (value) {
            is Long -> value.toDouble()
            is Int -> value.toDouble()
            is Double -> value
            else -> null
        } ?: bad(key, value, "a number")
        if (number < min || number > max) throw Fault(400, "invalid_value", "$key must be between $min and $max.", mapOf("field" to key))
        return number
    }

    private fun <T : Enum<T>> choice(key: String, value: Any?, all: List<T>): T =
        all.firstOrNull { it.name.equals(value?.toString(), ignoreCase = true) }
            ?: bad(key, value, "one of ${all.joinToString(", ") { it.name.lowercase() }}")

    private fun bad(key: String, value: Any?, what: String): Nothing =
        throw Fault(400, "invalid_value", "$key must be $what.", mapOf("field" to key))

    private fun saved(key: Any?): Boolean = key?.toString()?.isNotBlank() == true
}
