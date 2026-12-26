package com.mobiinfer.demo.agent.decision

import com.mobiinfer.demo.agent.AgentChatHost
import com.mobiinfer.demo.agent.AgentRuntime
import com.mobiinfer.demo.agent.device.CapabilityRefused
import kotlinx.coroutines.CancellationException

/**
 * What a rule can make the app do, each the way the agent's own tools go: a
 * notification is the agent's `notify` and a called tool one of its tools,
 * with the user's leave asked as it is for the agent; a prompt goes where
 * the bubble's text goes.
 */
internal class RuntimeActions(
    private val runtime: AgentRuntime,
    private val host: () -> AgentChatHost,
    private val write: (String) -> Unit,
) : DecisionEngine.Actions {

    override suspend fun notify(title: String, text: String): String = call("notify", mapOf("title" to title, "text" to text))

    override suspend fun prompt(text: String): String {
        // A run going is steered: the agent reads it after its current step.
        if (runtime.isRunning) return steer(text)
        return when (val result = host().send(text, byDecision = true)) {
            AgentChatHost.Result.Started, AgentChatHost.Result.Steered -> "sent to the assistant"
            AgentChatHost.Result.Queued -> "queued for the assistant until the run elsewhere ends"
            is AgentChatHost.Result.HandedOver -> "handed to the app: nothing is loaded for the assistant to run on"
            AgentChatHost.Result.Busy -> "the assistant could not take it just now"
            AgentChatHost.Result.Ignored -> "there was no text to send"
            // The bubble takes a leading slash as a command, as the chat does.
            AgentChatHost.Result.NewThread, AgentChatHost.Result.Compact -> "the assistant took it as a command"
        }
    }

    override suspend fun steer(text: String): String =
        if (runtime.steer(text, byDecision = true)) "queued for the run in progress" else "nothing is running to steer"

    override suspend fun tool(name: String, args: Map<String, Any?>): String = call(name, args)

    override fun log(text: String) = write(text)

    /** One of the agent's tools, as a panel calls one; what came of it in a line. */
    private suspend fun call(name: String, args: Map<String, Any?>): String = try {
        runtime.call(name, args)?.text?.take(300) ?: "there is no tool named \"$name\""
    } catch (e: CapabilityRefused) {
        e.message ?: "the user did not allow it"
    } catch (e: IllegalArgumentException) {
        e.message ?: "the tool refused"
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        "the tool failed: ${e.message ?: e.javaClass.simpleName}"
    }
}
