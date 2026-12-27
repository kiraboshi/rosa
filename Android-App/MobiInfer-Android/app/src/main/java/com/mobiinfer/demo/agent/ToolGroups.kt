package com.mobiinfer.demo.agent

import java.util.concurrent.ConcurrentHashMap

/**
 * Tools the agent asks for before they are offered.
 *
 * What a tool does travels with every request, and the whole set was within
 * about a hundred characters of what a small context can spend on a turn. A
 * group that is seldom needed, such as writing plugins, is therefore left out
 * until the agent calls `load_tools`; it is then on offer for the rest of
 * that conversation. The cost is one step before the first use, and one cold
 * re-read of the prompt right after, because the tools change what it holds.
 */
object ToolGroups {
    /** Tools brought in together, and what they are for, in a line for the model. */
    class Group(val key: String, val tools: Set<String>, val what: String)

    /** Writing and installing plugins and skills. */
    val PLUGINS = Group(
        key = "plugins",
        tools = setOf("list_plugins", "create_plugin", "update_plugin", "disable_plugin", "undo_plugin", "create_skill", "delete_skill"),
        what = "writing and installing plugins and skills",
    )

    /** Rules that watch what the agent does and act on it. */
    val DECISIONS = Group(
        key = "decisions",
        tools = setOf("list_decisions", "write_decision", "delete_decision", "recent_events", "try_decision"),
        what = "rules that act on what happens in the app",
    )

    /** Reading what the phone kept: few chats need it, and it is the user's own correspondence. */
    val CONTENT = Group(
        key = "content",
        tools = setOf("read_sms", "read_call_log", "read_notifications"),
        what = "reading text messages, the call log and notifications",
    )

    val INTROSPECTION = Group(
        key = "introspection",
        tools = setOf("inspect_app", "inspect_timeline", "inspect_context", "runtime_state", "compare_runs", "inspect_config", "inspect_capability", "inspect_request", "inspect_error", "inspect_source"),
        what = "Runtime Inspector: app map, context, timeline, state, source",
    )

    val NEURONS = Group(
        key = "neurons",
        tools = setOf("inspect_neurons", "compare_neurons", "neuron_lab", "prepare_neuron_lab"),
        what = "Neuron Lab on local target, even online. Never switch route for lab",
    )

    val EXPERIMENTS = Group("experiments", setOf("run_experiment"), "controlled A/B tests with rollback")

    val ALL: List<Group> = listOf(PLUGINS, DECISIONS, CONTENT, NEURONS, INTROSPECTION, EXPERIMENTS)

    fun byKey(key: String): Group? = ALL.firstOrNull { it.key == key }

    /** The group [tool] belongs to, or null for one that is always on offer. */
    fun groupOf(tool: String): Group? = ALL.firstOrNull { tool in it.tools }

    /** What there is to load, for a line to the model; empty when all of it is on offer. */
    fun describe(groups: List<Group>): String = groups.joinToString(", ") { "${it.key} (${it.what})" }
}

/**
 * Which groups are on offer in which conversation. Kept in memory: a group
 * stays loaded for as long as the app runs, and only where it was asked for.
 */
class LoadedTools(private val groups: List<ToolGroups.Group> = ToolGroups.ALL) {
    private val loaded = ConcurrentHashMap<String, MutableSet<String>>()

    /** True when [tool] may be offered in [sessionId]: it belongs to no group, or its group is loaded there. */
    fun offers(sessionId: String?, tool: String): Boolean {
        val group = ToolGroups.groupOf(tool) ?: return true
        return isLoaded(sessionId, group.key)
    }

    fun isLoaded(sessionId: String?, key: String): Boolean =
        sessionId != null && key in loaded.getOrPut(sessionId) { ConcurrentHashMap.newKeySet() }

    /** Loads the group [key] for [sessionId]; false when there is no such group. */
    fun load(sessionId: String, key: String): Boolean {
        val group = groups.firstOrNull { it.key == key } ?: return false
        loaded.getOrPut(sessionId) { ConcurrentHashMap.newKeySet() }.add(group.key)
        return true
    }

    /** The groups not on offer in [sessionId]: all of them when there is none. */
    fun unloaded(sessionId: String?): List<ToolGroups.Group> =
        groups.filter { !isLoaded(sessionId, it.key) }
}
