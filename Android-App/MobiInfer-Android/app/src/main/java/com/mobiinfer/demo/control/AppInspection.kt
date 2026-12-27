package com.mobiinfer.demo.control

import android.content.Context
import kotlinx.coroutines.delay

/** Shared by the agent and GET /v1/inspect. New control fields must opt in. */
internal class AppInspection(
    private val state: StateReads,
    private val screen: ScreenControl,
    private val rules: RuleControl,
    private val agent: AgentControl,
    private val settings: SettingsControl,
) {
    private class Area(val path: String, val source: String, val related: String)

    companion object {
        private val areas = mapOf(
            "engine" to Area("engine", "LlamaEngine", "cache device models"),
            "cache" to Area("engine", "EngineTelemetry", "engine device"),
            "device" to Area("engine", "EngineTelemetry", "cache timeline"),
            "models" to Area("models", "EnginePart", "engine services"),
            "settings" to Area("settings", "SettingsPart", "engine services agent"),
            "permissions" to Area("consents", "ChatPart", "agent rules"),
            "services" to Area("servers", "EnginePart", "models api"),
            "api" to Area("engine", "ControlJson", "services engine"),
            "screen" to Area("screen", "ScreenBridge", "agent timeline"),
            "rules" to Area("decisions", "ChatPart", "agent"),
            "agent" to Area("agent/tools", "ToolCatalog", "context rules screen"),
            "context" to Area("agent/context", "SystemPromptBuilder", "agent engine"),
            "timeline" to Area("timeline", "AppTimeline", "device screen engine"),
        )

        fun local(app: Context): AppInspection {
            val audit = ControlAudit(app)
            return AppInspection(EnginePart(app, audit), ScreenPart(app, audit), RulesPart(app, audit), AgentPart(app, audit), SettingsPart(app, audit))
        }
    }

    private fun Map<*, *>.nested(key: String) = this[key] as? Map<*, *> ?: emptyMap<Any, Any>()
    private fun Map<*, *>.rows(key: String) = (this[key] as? List<*>)?.filterIsInstance<Map<*, *>>().orEmpty()
    private fun Map<*, *>.pick(names: String) = names.split(' ').filter { containsKey(it) }.associateWith { this[it] }

    private suspend fun read(key: String): Map<String, Any?> = when (key) {
        "screen" -> screen.screen().pick("activity inFront busy generating agentRunning drawer shade stage dialogs")
        "services" -> state.servers().let { servers ->
            listOf("local", "image", "control").associateWith {
                servers.nested(it).pick("running busy exposed lan keySet authEnabled")
            }
        }
        "models" -> state.models().let { result ->
            val models = result.rows("models")
            result.pick("backend probed download") + mapOf("catalogCount" to models.size,
                "installedCount" to models.count { it["installed"] == true },
                "models" to models.filter { it["installed"] == true || it["selected"] == true || it["loaded"] == true }
                    .take(20).map { it.pick("id image installed selected loaded") })
        }
        "settings" -> settings.settings().let { values ->
            mapOf("runtime" to values.nested("runtime").pick("memoryBudgetMb maxMemoryBudgetMb contextSize maxContextSize elasticResize dmaPacing backgroundRun kvSnapshots"),
                "chat" to values.nested("chat").pick("agent thinking temperature assistantBubble"),
                "online" to values.nested("online").pick("thinking maxTokens contextWindow"))
        }
        "permissions" -> mapOf("agentConsents" to rules.consents().rows("consents")
            .associate { it["capability"].toString() to it["consent"] })
        "rules" -> rules.decisions().let {
            val list = it.rows("rules")
            mapOf("total" to list.size, "enabled" to list.count { rule -> rule["enabled"] == true },
                "remoteCallsToday" to it["remoteCallsToday"])
        }
        "agent" -> agent.agentTools().let { a ->
            mapOf("made" to a["made"], "offered" to a.rows("tools").size,
                "groups" to a.rows("groups").map { it.pick("key loaded") })
        }
        "context" -> agent.agentContext(null, null).pick("status request route compactions toolCount systemChars toolJsonChars usage configuredWindowTokens")
        "timeline" -> AppTimeline.read(12)
        else -> {
            val engine = state.engine()
            mapOf("engine" to engine.nested("state")["name"]) + when (key) {
                "engine" -> mapOf(
                    "model" to engine.nested("model").pick("id quant backend contextSize requestedContextSize elasticResize memoryBudgetMb kvPaged"),
                    "decode" to engine.nested("decode").pick("active prefilling processed total cached tokens tokensPerSecond firstTokenMs elapsedMs"))
                "cache" -> mapOf(
                    "experts" to engine.nested("moe").pick("ready windowBytes poolBytes uniqueExperts missExperts hitRate pressure kvTrimmedBytes kvOffloadedBytes lastStepUs"),
                    "kv" to engine.nested("kvStore").pick("totalBytes maxBytes entryCount maxEntries"))
                "api" -> engine.nested("api").pick("ready activeExternal activeApp totalRequests totalErrors uptimeSec lastStatusCode lastDurationMs lastPromptTokens lastGenTokens")
                "device" -> engine.nested("memory").pick("availableMb pssMb javaHeapMb nativeHeapMb") +
                    engine.pick("thermalHeadroomC")
                else -> error("Unknown component")
            }
        }
    }

    suspend fun inspect(component: String?, watchMs: Int = 0): Map<String, Any?> {
        if (component == null || component == "map") return mapOf(
            "components" to areas.mapValues { "/v1/" + it.value.path },
            "next" to "Set component to a key. Add watchMs (1-3000) to compare two readings. For this chat use inspect_context or inspect_timeline. See runtime_state for lab readiness.")
        val area = areas[component] ?: throw Fault(400, "invalid_field", "Unknown component. Request the map first.")
        if (watchMs !in 0..3000) throw Fault(400, "invalid_field", "watchMs must be 0 to 3000.")
        val meta = mapOf("component" to component, "control" to "/v1/" + area.path, "source" to area.source + ".kt",
            "related" to area.related)
        val first = read(component)
        val at = System.currentTimeMillis()
        if (watchMs == 0) return meta + mapOf("atMs" to at, "state" to first)
        delay(watchMs.toLong())
        val second = read(component)
        val changed = (first.keys + second.keys).filter { first[it] != second[it] }
        return meta + mapOf("fromMs" to at, "atMs" to System.currentTimeMillis(), "state" to second,
            "previousValues" to changed.associateWith { first[it] })
    }
}
