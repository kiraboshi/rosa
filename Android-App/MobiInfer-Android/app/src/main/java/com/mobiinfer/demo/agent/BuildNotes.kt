package com.mobiinfer.demo.agent

/**
 * What this app tells the agent about its own builds, kept as `CHANGELOG.md`
 * in the agent's workspace. Asked for a version history on 2026-12-26, the
 * agent found the upstream engine's releases and had to be told that was not
 * its code base; it had nothing of its own to read.
 *
 * Pure, so the merging is tried on the JVM.
 */
object BuildNotes {

    /** One build: the mark its heading carries, and what it changed. */
    class Build(val mark: String, val title: String, val lines: List<String>)

    val BUILDS: List<Build> = listOf(
        Build("controlled-experiments", "Controlled experiments", listOf(
            "Use load_tools for experiments and introspection. Call run_experiment with kind=tool_overhead, group=introspection and mode=live. Preview is free. Live runs require approval for three isolated calls on the current model with automatic rollback.",
            "Use kind=prompt_size to measure adding synthetic text instead. Verify the original tools on your next request with inspect_context. Caches and billed calls persist.",
        )),
        Build("app-inspection", "Live app inspection", listOf(
            "Load the introspection group. Start with inspect_app for the Control API map, inspect_app component=device for memory, inspect_timeline for app events and inspect_context for request costs.",
            "Pass watchMs from 1 to 3000 with a component to compare two samples. The inspect_context tool reports character counts separately from actual token usage. Check fresh trace IDs before relying on previous observations.",
        )),
        Build("runtime-inspector", "Runtime Inspector", listOf(
            "Use load_tools group introspection for runtime_state, inspect_config, inspect_capability, inspect_request, compare_runs, inspect_error and inspect_source. Traces cover this chat in this process. Use trace=previous for the last run.",
            "Online and local agents can study the phone model with load_tools group neurons. Use prepare_neuron_lab to request loading it, then neuron_lab op=info or probe with payload.prompt. Keep the conversation route unchanged.",
        )),
        Build(
            "build-4",
            "Build 4, 2026-12-26",
            listOf(
                "With `load_tools` for \"content\" three tools that only read: `read_sms` for the phone's text messages, `read_call_log` for its calls, " +
                    "and `read_notifications` for what other apps notified, once the user allows the app under Notification access. Each needs the user's yes.",
                "`render_ui` takes a `spec`: say what the panel should show, and the online model writes the page when one is saved. " +
                    "It answers with the panel's id; call it again with `replaces` and that id to change a panel in place, so the chat keeps one.",
                "A panel can ask with `mobi.subscribe` and is given what the engine is doing, and whether a run is going, about every two seconds.",
            ),
        ),
        Build(
            "build-3",
            "Build 3, 2026-12-26",
            listOf(
                "Memory: `remember` saves one thing worth knowing in later chats, `recall` searches it by words and `forget` removes one by its id. " +
                    "The newest few are carried in every prompt, with their ids; the user sees and removes them under Permissions & access, Memory. " +
                    "The facts in `memory.json` were read into it once, and the file is left where it is. A key is never saved as a memory.",
                "Panels: every panel comes with a small style kit that follows the phone's theme (`card`, `row`, `btn`, `big`, `muted`, `good`, `bad`, `num`, `bar`, `grid`). " +
                    "`mobi.callTool` may also call `model_status`, `get_device_info`, `recall` and `web_search`, and answers with data where the tool has any. " +
                    "Read the building-panels skill first, as before.",
            ),
        ),
        Build(
            "build-2.1",
            "Build 2.1, 2026-12-26",
            listOf(
                "The shell is on offer only when Shizuku's server itself allows the app. Until now the permission its manager " +
                    "gives Android was taken for the user's yes, and every command was refused with Shizuku's own raw message.",
                "This file, and a line about the app's version in `model_status` and in the prompt.",
            ),
        ),
        Build(
            "build-2",
            "Build 2, 2026-12-26",
            listOf(
                "Secrets: keys for plugins are saved in Settings, sealed with a key in the phone's keystore, and never shown again.",
                "A plugin with the `http` capability calls `mobi.http.request`; a header of its request may refer to a saved secret " +
                    "as `\${secret:name}`, which the app fills in, so neither the plugin nor the agent ever sees the value.",
                "A key pasted into the chat is offered a place in Secrets instead of being sent to the model and kept in the conversation.",
            ),
        ),
        Build(
            "build-1",
            "Build 1, 2026-12-26",
            listOf(
                "`request_access` asks the user and opens the screen or dialog that lets the agent in; `model_status` says what the " +
                    "agent runs on; `set_model_route` switches a conversation between the phone's model and the online one.",
                "The prompt says which model answers, where it runs, how chats are stored, and what the phone is.",
                "Web search works: its answers came compressed and were read wrongly, and every search failed. Its errors now say what came back.",
                "`read_logs` reads the app's own log without a grant; the settings tools refuse secret-looking names and values; chat titles " +
                    "skip greetings; a tool that fails the same way three times is said to be hopeless; text typed while a question is open answers it.",
            ),
        ),
        Build(
            "build-0",
            "Before, up to 2026-12-26 in the morning",
            listOf(
                "An agent harness in the Pi style: tools, plugins in JavaScript, skills, the agent's own system prompt, decision rules, " +
                    "panels drawn in the chat, an assistant bubble, an online model route, a dashboard shade and a stage beside the chat, " +
                    "and a control endpoint for a caller that holds the token.",
            ),
        ),
    )

    /** The builds whose heading [current], the file as it is, does not carry yet; newest first. */
    fun missing(current: String?): List<Build> = BUILDS.filter { current?.contains(heading(it)) != true }

    /** The file as it should be: the builds of [added] on top, then what was there, under one title. */
    fun merged(current: String?, added: List<Build>): String {
        // The old title goes; everything else stays as it was, the marks of earlier builds included, so that
        // the next start finds them and adds nothing twice.
        val kept = current.orEmpty().lineSequence().filterNot { it.startsWith("# ") }.joinToString("\n").trim()
        val fresh = added.joinToString("\n\n") { section(it) }.trimEnd('\n')
        return TITLE + "\n\n" + fresh + if (kept.isEmpty()) "\n" else "\n\n" + kept + "\n"
    }

    fun heading(build: Build): String = "<!-- ${build.mark} -->"

    private fun section(build: Build): String =
        "## ${build.title}\n${heading(build)}\n" + build.lines.joinToString("") { "- $it\n" }

    private const val TITLE = "# What changed in this app"
}
