package com.mobiinfer.demo.control

import android.content.Context
import com.mobiinfer.demo.ConversationStore
import com.mobiinfer.demo.LlamaEngine
import com.mobiinfer.demo.ModelPrefsStore
import com.mobiinfer.demo.agent.AppEvent
import com.mobiinfer.demo.agent.AgentRuntimeProvider
import com.mobiinfer.demo.agent.ToolGroups
import com.mobiinfer.demo.agent.device.Capability
import com.mobiinfer.demo.agent.device.CapabilityRefused
import com.mobiinfer.demo.agent.device.CapabilityText
import com.mobiinfer.demo.agent.device.Consent
import com.mobiinfer.demo.agent.device.ConsentStore
import com.mobiinfer.demo.agent.device.Risk
import com.mobiinfer.demo.agent.online.ChatRoute
import kotlinx.coroutines.CancellationException
import java.io.IOException

/**
 * The conversations and what is said in them. A send goes through the screen
 * when the screen shows the conversation, so it is exactly what the user
 * typing it would get: slash commands, the agent or plain chat by the toggle,
 * the online route. Without a screen it is a run of the agent's, kept in the
 * conversation's transcript and drawn into the chat when it is next opened,
 * as the bubble's runs are.
 */
internal class ChatPart(context: Context, audit: ControlAudit) : ControlPart(context, audit), ChatControl {

    override suspend fun conversations(): Map<String, Any?> = io {
        val current = ConversationStore.currentId(app)
        mapOf(
            "current" to current,
            "conversations" to ConversationStore.list(app).map { ControlJson.meta(it, it.id == current) },
        )
    }

    override suspend fun conversation(id: String): Map<String, Any?> = io {
        val name = checked(id)
        val meta = ConversationStore.findMeta(app, name)
            ?: throw Fault(404, "no_such_conversation", "There is no conversation called $name.")
        val messages = ConversationStore.loadOrNull(app, name)
            ?: throw Fault(500, "unreadable", "The conversation could not be read.")
        val runtime = AgentRuntimeProvider.peek()
        mapOf(
            "conversation" to ControlJson.meta(meta, meta.id == ConversationStore.currentId(app)),
            "messages" to messages.mapNotNull(ControlJson::message),
            "runPending" to (runtime?.isRunning == true && runtime.currentSessionId == name),
        )
    }

    override suspend fun conversationCreate(): Map<String, Any?> = io {
        // Made, and not in the list until something is said in it.
        mapOf("conversation" to ControlJson.meta(ConversationStore.create(app), false))
    }

    override suspend fun conversationRename(id: String, title: String): Map<String, Any?> {
        val name = checked(id)
        io {
            ConversationStore.findMeta(app, name) ?: throw Fault(404, "no_such_conversation", "There is no conversation called $name.")
            ConversationStore.rename(app, name, title.trim())
        }
        audit.change("conversation_rename", "conversation" to name)
        return mapOf("conversation" to name, "title" to title.trim())
    }

    override suspend fun conversationDelete(id: String): Map<String, Any?> {
        val name = checked(id)
        val runtime = AgentRuntimeProvider.peek()
        if (runtime?.isRunning == true && runtime.currentSessionId == name) {
            throw Fault(409, "busy", "A run is going in that conversation. Stop it before deleting the conversation.")
        }
        if (main { ScreenBridge.screen?.snapshot()?.conversation == name }) {
            throw Fault(409, "busy", "That conversation is on screen. Open another before deleting it.")
        }
        io {
            ConversationStore.findMeta(app, name) ?: throw Fault(404, "no_such_conversation", "There is no conversation called $name.")
            try {
                ConversationStore.delete(app, name)
            } catch (e: IOException) {
                throw Fault(500, "delete_failed", "The conversation could not be deleted: ${e.message ?: "it is in use"}")
            }
        }
        audit.change("conversation_delete", "conversation" to name)
        return mapOf("deleted" to name)
    }

    override suspend fun conversationOpen(id: String): Map<String, Any?> {
        val name = checked(id)
        io {
            ConversationStore.findMeta(app, name) ?: throw Fault(404, "no_such_conversation", "There is no conversation called $name.")
        }
        ScreenBridge.openConversation(app, name)
        audit.change("conversation_open", "conversation" to name)
        return mapOf("conversation" to name, "asked" to true)
    }

    override suspend fun chatSend(conversation: String?, text: String, via: String): Map<String, Any?> {
        if (via !in VIAS) throw Fault(400, "invalid_field", "via is one of ${VIAS.joinToString(", ")}.", mapOf("field" to "via"))
        val trimmed = text.trim()
        val name = conversation?.let(::checked)
            ?: main { ScreenBridge.screen?.snapshot()?.conversation }
            ?: io { ConversationStore.currentId(app) }
            ?: io { ConversationStore.ensureCurrent(app).id }
        val shown = main { ScreenBridge.screen?.snapshot()?.let { it.resumed && it.conversation == name } == true }
        val result = if (via == "headless" || (via == "auto" && !shown)) {
            headless(name, trimmed)
            mapOf("via" to "headless", "conversation" to name)
        } else {
            val brought = ScreenBridge.send(app, name, trimmed)
            mapOf("via" to "screen", "conversation" to name, "brought" to brought)
        }
        audit.change("chat_send", "via" to result["via"], "conversation" to name, "brought" to result["brought"])
        return result
    }

    /**
     * Starts a run of the agent's on [name] without a screen. It needs what
     * the agent needs: the loopback server, which is to say a model, or the
     * conversation switched to the online model.
     */
    private suspend fun headless(name: String, text: String) {
        if (AgentRuntimeProvider.peek()?.isRunning == true) {
            throw Fault(409, "busy", "A run is already going. Steer it with POST /v1/agent/steer, or wait for it.")
        }
        val online = AgentRuntimeProvider.routeOf(app, name) == ChatRoute.ONLINE
        if (!online && LlamaEngine.getInstanceOrNull()?.hasLoopbackServer != true) {
            throw Fault(409, "no_model", "No model is loaded for the agent. Load one with POST /v1/engine/load, or switch this conversation to the online model.")
        }
        val host = AgentRuntimeProvider.peekHost()
            ?: throw Fault(409, "not_ready", "The agent has not been started. Open the app once.")
        host.startHeadless(name, text)
    }

    override suspend fun stop(): Map<String, Any?> {
        main { ScreenBridge.screen?.cancel() }
        val runtime = AgentRuntimeProvider.peek()
        val runStopped = runtime?.isRunning == true
        if (runStopped) runtime?.abort()
        val engine = LlamaEngine.getInstanceOrNull()
        val generating = engine?.decodeMeter?.reading()?.active == true
        engine?.cancelGeneration()
        audit.change("stop", "run" to runStopped, "generation" to generating)
        return mapOf("run" to runStopped, "generation" to generating)
    }

    companion object {
        val VIAS = listOf("auto", "screen", "headless")
    }
}

/** The agent's run, tools and prompt. A call through here is a call through the guard like any other. */
internal class AgentPart(context: Context, audit: ControlAudit) : ControlPart(context, audit), AgentControl {

    override suspend fun agentRun(): Map<String, Any?> {
        val runtime = AgentRuntimeProvider.peek() ?: return ControlJson.run(null) + mapOf("made" to false)
        return ControlJson.run(runtime.snapshot.value, runtime.resultTaken) + mapOf("made" to true)
    }

    override suspend fun agentEvents(limit: Int, conversation: String?): Map<String, Any?> =
        mapOf(
            "events" to (AgentRuntimeProvider.peek()?.recentEvents(limit, conversation?.let(::checked)) ?: emptyList<AppEvent>())
                .map { ControlJson.event(it) },
        )

    override suspend fun agentContext(conversation: String?, trace: String?): Map<String, Any?> {
        val runtime = AgentRuntimeProvider.peek() ?: return mapOf("status" to "no_trace")
        return runtime.inspector.context(conversation?.let(::checked) ?: runtime.currentSessionId, trace)
    }

    override suspend fun agentTrace(conversation: String?, trace: String?, limit: Int): Map<String, Any?> {
        val runtime = AgentRuntimeProvider.peek() ?: return mapOf("status" to "no_trace")
        return runtime.inspector.read(conversation?.let(::checked) ?: runtime.currentSessionId, trace, limit = limit)
    }

    override suspend fun agentTools(): Map<String, Any?> {
        val runtime = AgentRuntimeProvider.peek() ?: return mapOf("made" to false, "tools" to emptyList<Any?>(), "groups" to emptyList<Any?>())
        return mapOf(
            "made" to true,
            "tools" to runtime.describeTools().map { (name, description) -> mapOf("name" to name, "description" to description) },
            "groups" to AgentRuntimeProvider.toolGroupsIfMade(runtime.currentSessionId).map { (group, loaded) ->
                mapOf("key" to group.key, "what" to group.what, "loaded" to loaded, "tools" to group.tools)
            },
        )
    }

    override suspend fun agentLoadToolGroup(group: String): Map<String, Any?> {
        val key = ToolGroups.byKey(group)?.key ?: throw Fault(404, "no_such_group", "There is no group of tools called $group. GET /v1/agent/tools lists them.")
        val runtime = AgentRuntimeProvider.peek() ?: throw Fault(409, "not_ready", "The agent has not been started. Open the app once.")
        if (!AgentRuntimeProvider.loadToolGroupIfMade(runtime.currentSessionId, key)) {
            throw Fault(409, "not_loaded", "The group $key could not be loaded now.")
        }
        audit.change("tool_group", "group" to key)
        return mapOf("group" to key, "groups" to agentTools()["groups"])
    }

    override suspend fun agentPrompt(): Map<String, Any?> = io {
        val prompt = AgentRuntimeProvider.agentPrompt(app)
        mapOf(
            "builtin" to prompt.isBuiltin,
            "text" to prompt.current(),
            "history" to prompt.history().map { mapOf("atMs" to it.atMs) },
        )
    }

    override suspend fun agentSetPrompt(text: String, append: Boolean): Map<String, Any?> = io {
        val prompt = AgentRuntimeProvider.agentPrompt(app)
        try {
            prompt.write(text, append)
        } catch (e: IllegalArgumentException) {
            throw Fault(400, "refused", e.message ?: "The prompt could not be written.")
        }
        audit.change("prompt", "append" to append)
        mapOf("text" to prompt.current())
    }

    override suspend fun agentSteer(text: String): Map<String, Any?> {
        val runtime = AgentRuntimeProvider.peek()
        if (runtime?.steer(text) != true) throw Fault(409, "no_run", "No run is going to steer. Start one with POST /v1/chat.")
        audit.change("steer")
        return mapOf("steered" to true)
    }

    override suspend fun agentAbort(): Map<String, Any?> {
        val runtime = AgentRuntimeProvider.peek()
        val was = runtime?.isRunning == true
        runtime?.abort()
        audit.change("agent_abort", "wasRunning" to was)
        return mapOf("wasRunning" to was)
    }

    override suspend fun agentCall(tool: String, args: Map<String, Any?>): Map<String, Any?> {
        val runtime = AgentRuntimeProvider.peek()
            ?: throw Fault(409, "not_ready", "The agent has not been started. Open the app once.")
        val result = try {
            runtime.call(tool, args)
        } catch (e: CapabilityRefused) {
            throw Fault(403, "refused", e.message ?: "The user did not allow it.")
        } catch (e: CancellationException) {
            throw e
        } catch (e: IllegalArgumentException) {
            throw Fault(400, "bad_call", e.message ?: "The tool did not take those arguments.")
        }
        if (result == null) throw Fault(404, "no_such_tool", "There is no tool called $tool. GET /v1/agent/tools lists them.")
        audit.change("agent_call", "tool" to tool)
        return mapOf("tool" to tool, "text" to result.text.take(16_000), "hasDetails" to (result.details != null))
    }
}

/** The rules, what the agent is allowed, and the questions waiting for an answer. */
internal class RulesPart(context: Context, audit: ControlAudit) : ControlPart(context, audit), RuleControl {

    override suspend fun decisions(): Map<String, Any?> {
        val store = AgentRuntimeProvider.decisionStore(app)
        val ledger = AgentRuntimeProvider.decisionLedger(app)
        val settings = com.mobiinfer.demo.agent.decision.DecisionSettings.from(prefs)
        return io {
            mapOf(
                "settings" to mapOf(
                    "classifier" to settings.classifier,
                    "model" to settings.model,
                    "keySaved" to hasKey(ModelPrefsStore.getOpenRouterApiKey(prefs)),
                ),
                "remoteCallsToday" to ledger.remoteCalls(),
                "rules" to store.list().map { rule ->
                    ControlJson.rule(rule, ledger.isEnabled(rule.name), ledger.lastFired(rule.name), ledger.timesFired(rule.name))
                },
            )
        }
    }

    override suspend fun decisionSetEnabled(name: String, on: Boolean): Map<String, Any?> {
        val rule = io { AgentRuntimeProvider.decisionStore(app).list().firstOrNull { it.name == name } }
            ?: throw Fault(404, "no_such_rule", "There is no rule called $name.")
        AgentRuntimeProvider.setRuleEnabled(app, rule.name, on)
        audit.change("rule_switch", "rule" to rule.name, "on" to on)
        return mapOf("rule" to rule.name, "enabled" to on)
    }

    override suspend fun decisionTry(name: String, kind: String, text: String): Map<String, Any?> {
        val rule = io { AgentRuntimeProvider.decisionStore(app).list().firstOrNull { it.name == name } }
            ?: throw Fault(404, "no_such_rule", "There is no rule called $name.")
        if (kind !in AppEvent.KINDS) throw Fault(400, "invalid_field", "kind is one of ${AppEvent.KINDS.joinToString(", ")}.", mapOf("field" to "kind"))
        // Judged and nothing done, as the box on Permissions & access does; a local rule waits for a run that is going.
        val trial = AgentRuntimeProvider.decisions(app).tryRule(rule, kind, text, byUser = true)
        audit.change("rule_try", "rule" to rule.name, "kind" to kind)
        return mapOf(
            "rule" to rule.name,
            "verdict" to ControlJson.verdict(trial.verdict),
            "action" to trial.action?.let { ControlJson.action(it) },
        )
    }

    private fun hasKey(value: Any?): Boolean = value?.toString()?.isNotBlank() == true

    override fun consents(): Map<String, Any?> = mapOf(
        "consents" to Capability.entries.map { capability ->
            mapOf(
                "capability" to capability.name.lowercase(),
                "label" to CapabilityText.label(app, capability),
                "risk" to capability.risk.name.lowercase(),
                "grant" to capability.grant.name.lowercase(),
                "consent" to ConsentStore(prefs).choice(capability).name.lowercase(),
            )
        },
    )

    override suspend fun consentSet(capability: String, consent: String): Map<String, Any?> {
        val cap = Capability.entries.firstOrNull { it.name.equals(capability, ignoreCase = true) }
            ?: throw Fault(404, "no_such_capability", "There is no capability called $capability. GET /v1/consents lists them.")
        val choice = Consent.entries.firstOrNull { it.name.equals(consent, ignoreCase = true) }
            ?: throw Fault(400, "invalid_field", "consent is ask, allow or deny.", mapOf("field" to "consent"))
        // The guard's own rule: what reaches other people or the system is never allowed for good, however it is asked.
        if (cap.risk == Risk.CRITICAL && choice == Consent.ALLOW) {
            throw Fault(409, "never_for_good", "${CapabilityText.label(app, cap)} is confirmed every time; it can be set to ask or deny.")
        }
        ConsentStore(prefs).set(cap, choice)
        if (cap == Capability.DECISIONS && choice == Consent.DENY) AgentRuntimeProvider.peek()?.recovery?.invalidate()
        audit.change("consent", "capability" to cap.name, "consent" to choice.name)
        return mapOf("capability" to cap.name.lowercase(), "consent" to choice.name.lowercase())
    }

    override fun questions(): Map<String, Any?> = mapOf("questions" to PendingQuestions.current.map(ControlJson::question))

    override suspend fun questionAnswer(id: String, choice: String): Map<String, Any?> {
        val question = PendingQuestions.find(id) ?: throw Fault(404, "no_such_question", "No question $id is waiting. GET /v1/questions lists them.")
        when (PendingQuestions.answer(question, choice)) {
            PendingQuestions.Answer.OK -> Unit
            PendingQuestions.Answer.BAD_CHOICE -> throw Fault(400, "invalid_choice", "The answer is one of ${question.choices.joinToString(", ")}.", mapOf("field" to "choice"))
            PendingQuestions.Answer.CLOSED, PendingQuestions.Answer.NO_SUCH ->
                throw Fault(409, "closed", "That question was answered or dismissed in the meantime.")
        }
        audit.answered(question.id, question.kind, choice)
        return mapOf("answered" to question.id, "kind" to question.kind, "choice" to choice.take(200))
    }
}
