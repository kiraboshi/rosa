package com.mobiinfer.demo.agent.extend

import com.mobiinfer.demo.agent.AgentJson
import com.mobiinfer.demo.agent.AgentTool
import com.mobiinfer.demo.agent.AgentToolResult
import com.mobiinfer.demo.agent.ToolCallContext
import com.mobiinfer.demo.agent.ToolExecutionMode
import com.mobiinfer.demo.agent.device.Capability
import java.io.File

/**
 * The tools by which the agent extends itself: plugins whose scripts add
 * tools, skills it can load, its own system prompt and the user's standing
 * instructions. Every change passes [gate], so the user sees it first unless
 * they said not to; its own prompt they always see.
 */
class ExtensionTools(
    private val skills: SkillStore,
    private val plugins: PluginManager,
    private val store: PluginStore,
    private val instructions: AgentInstructions,
    private val gate: ExtensionGate,
    private val audit: AuditLog,
    private val texts: Texts,
    /** The agent's own system prompt; beside the instructions by default. */
    private val prompt: AgentPrompt = AgentPrompt(File(instructions.file.absoluteFile.parentFile, AgentPrompt.FILE_NAME)),
    /** The names of the secrets saved in the app's Settings; a plugin is told when one it names is not there. */
    private val secretNames: () -> List<String> = { emptyList() },
    // Last, so that a construction can end with the clock as a trailing lambda, as the tests do.
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /** What the approval dialogs say. */
    class Texts(
        val installPlugin: String,
        val changePlugin: String,
        val enablePlugin: String,
        val saveSkill: String,
        val deleteSkill: String,
        val writeInstructions: String,
        val writePrompt: String,
        val version: String,
        val whatItDoes: String,
        val capabilities: String,
        val source: String,
        val replace: String,
        val append: String,
        /** The row of the approval dialog that names the secrets a plugin may use. */
        val secrets: String = "",
    )

    private val listPlugins = tool(
        name = "list_plugins",
        description = "Lists the plugins that are installed, with the tools each one adds, and any that could not run, with why.",
        schema = emptyMap(),
        required = emptyList(),
    ) {
        plugins.ensureLoaded()
        describePlugins()
    }

    private val createPlugin = tool(
        name = "create_plugin",
        description = "Writes and installs a plugin: a JavaScript file that registers new tools. " +
            "Load the writing-plugins skill first. The user sees the code and has to approve it; its tools are there from your next step.",
        schema = mapOf(
            "name" to arg("A short lower-case name for it, such as \"weather\"."),
            "description" to arg("What it is for, in a sentence.", maxLength = 500),
            "capabilities" to mapOf(
                "type" to "array",
                "items" to mapOf("type" to "string"),
                "description" to "What it needs on the phone, such as [\"apps\", \"location\", \"reflection\"]; an empty list for none.",
            ),
            "secrets" to mapOf(
                "type" to "array",
                "items" to mapOf("type" to "string"),
                "description" to "Names of secrets saved in the app's Settings that it may send in request headers; leave out for none.",
            ),
            "source" to arg("The whole JavaScript file.", maxLength = PluginManifests.MAX_SOURCE_CHARS),
            "version" to arg("A version label; \"1.0\" by default.", optional = true, maxLength = 32),
        ),
        required = listOf("name", "description", "capabilities", "source"),
        sequential = true,
    ) {
        plugins.ensureLoaded()
        val source = args.string("source")
        require(source.isNotBlank()) { "The plugin needs its JavaScript in \"source\"" }
        val manifest = PluginManifests.parse(
            AgentJson.write(
                mapOf(
                    "name" to args.string("name").trim(),
                    "version" to (args.optionalString("version") ?: "1.0"),
                    "description" to args.string("description").trim(),
                    "capabilities" to args.stringList("capabilities"),
                    "secrets" to listed("secrets"),
                ),
            ),
            taken = store.names().toSet(),
        )
        gate.approve(
            texts.installPlugin.format(manifest.name),
            listOf(texts.version to manifest.version, texts.whatItDoes to manifest.description, texts.capabilities to shown(manifest.capabilities)) +
                secretsLine(manifest) + listOf(texts.source to size(source)),
            source,
        )
        store.install(manifest.name, PluginManifests.write(manifest), source)
        note("install_plugin", manifest)
        installed(manifest.name, created = true)
    }

    private val updatePlugin = tool(
        name = "update_plugin",
        description = "Changes an installed plugin: its code, its description or the capabilities it declares. Give what should change. " +
            "The user sees the change and has to approve it.",
        schema = mapOf(
            "name" to arg("The plugin's name."),
            "source" to arg("The whole new JavaScript file.", optional = true, maxLength = PluginManifests.MAX_SOURCE_CHARS),
            "capabilities" to mapOf(
                "type" to "array",
                "items" to mapOf("type" to "string"),
                "description" to "What it may use on the phone from now on, as a whole list.",
            ),
            "secrets" to mapOf(
                "type" to "array",
                "items" to mapOf("type" to "string"),
                "description" to "The secrets it may use from now on, as a whole list, by the names saved in the app's Settings.",
            ),
            "description" to arg("What it is for, in a sentence.", optional = true, maxLength = 500),
        ),
        required = listOf("name"),
        sequential = true,
    ) {
        plugins.ensureLoaded()
        val name = args.string("name").trim()
        val stored = store.read(name) ?: throw IllegalArgumentException("There is no plugin named \"$name\"; list_plugins shows the ones there are")
        val source = args.optionalString("source") ?: stored.source
        val description = args.optionalString("description")
        val capabilities = if (args.contains("capabilities")) args.stringList("capabilities") else null
        val secrets = if (args.contains("secrets")) args.stringList("secrets") else null
        require(args.contains("source") || description != null || capabilities != null || secrets != null) {
            "Say what to change: source, capabilities, secrets or description"
        }
        val old = runCatching { PluginManifests.parse(stored.manifest) }.getOrNull()
        require(old != null || (description != null && capabilities != null)) {
            "The plugin's manifest is broken, so give both its description and its capabilities"
        }
        val manifest = PluginManifests.parse(
            AgentJson.write(
                mapOf(
                    "name" to name,
                    "version" to (old?.version ?: "1.0"),
                    "description" to (description ?: old?.description.orEmpty()).trim(),
                    "capabilities" to (capabilities ?: old?.capabilities?.map { it.name.lowercase() }),
                    "secrets" to (secrets ?: old?.secrets),
                ),
            ),
        )
        val changed = stored.source != source
        val restated = stored.manifest != PluginManifests.write(manifest)
        require(changed || restated) { "That is what the plugin already has" }
        gate.approve(
            texts.changePlugin.format(name),
            listOf(texts.whatItDoes to manifest.description, texts.capabilities to shown(manifest.capabilities)) +
                secretsLine(manifest) +
                listOf(texts.source to if (changed) "${size(source)} (was ${size(stored.source)})" else size(source)),
            source,
        )
        if (changed) store.update(name, source)
        if (restated) store.writeManifest(name, PluginManifests.write(manifest))
        note("update_plugin", manifest)
        installed(name, created = false)
    }

    private val disablePlugin = tool(
        name = "disable_plugin",
        description = "Switches a plugin off, so its tools are no longer offered, or back on.",
        schema = mapOf(
            "name" to arg("The plugin's name."),
            "disabled" to mapOf("type" to "boolean", "description" to "True, or left out, to switch it off; false to switch it on."),
        ),
        required = listOf("name"),
        sequential = true,
    ) {
        plugins.ensureLoaded()
        val name = args.string("name").trim()
        val stored = store.read(name) ?: throw IllegalArgumentException("There is no plugin named \"$name\"; list_plugins shows the ones there are")
        val disabled = args.optionalBoolean("disabled") ?: true
        gate.require()
        if (disabled == stored.disabled) return@tool "Plugin \"$name\" is already ${if (disabled) "off" else "on"}."
        // Switching off needs nobody's leave beyond that; switching on runs code again, so it is shown.
        if (!disabled) {
            val manifest = runCatching { PluginManifests.parse(stored.manifest) }.getOrNull()
            gate.approve(
                texts.enablePlugin.format(name),
                listOf(texts.whatItDoes to manifest?.description.orEmpty(), texts.capabilities to shown(manifest?.capabilities.orEmpty())) +
                    (manifest?.let { secretsLine(it) }.orEmpty()),
                stored.source,
            )
        }
        store.setDisabled(name, disabled)
        audit.record(if (disabled) "disable_plugin" else "enable_plugin", clock(), mapOf("plugin" to name))
        if (disabled) {
            plugins.reload()
            "Plugin \"$name\" is switched off. Its tools are gone from your next step."
        } else {
            installed(name, created = false)
        }
    }

    private val undoPlugin = tool(
        name = "undo_plugin",
        description = "Puts a plugin's code back to what it was before its last change. Calling it again brings the newer code back.",
        schema = mapOf("name" to arg("The plugin's name.")),
        required = listOf("name"),
        sequential = true,
    ) {
        plugins.ensureLoaded()
        val name = args.string("name").trim()
        gate.require()
        if (store.undo(name)) installed(name, created = false, undone = true) else "Plugin \"$name\" has no earlier code to go back to."
    }

    private val loadSkill = tool(
        name = "load_skill",
        // When to read one is said next to the list of skills in the prompt.
        description = "Reads a skill in full, by the name it is listed under in your instructions.",
        schema = mapOf("name" to arg("The skill's name, as listed.")),
        required = listOf("name"),
    ) {
        val name = args.string("name").trim()
        val skill = BuiltinSkills.read(name) ?: skills.read(name)
        "# ${skill.name}\n\n${skill.body}"
    }

    private val createSkill = tool(
        name = "create_skill",
        description = "Saves a skill: a guide the agent loads with load_skill when its description fits a task. " +
            "The user sees it and has to approve it.",
        schema = mapOf(
            "name" to arg("A short name for it, in lower-case words joined with '-'."),
            "description" to arg("One line saying when to use it.", maxLength = 500),
            "content" to arg("The guide itself, in Markdown.", maxLength = SkillStore.MAX_BODY_BYTES / 2),
        ),
        required = listOf("name", "description", "content"),
        sequential = true,
    ) {
        val name = args.string("name").trim()
        val description = args.string("description").trim()
        val content = args.string("content")
        SkillStore.check(name, description, content)
        require(name.lowercase() !in BuiltinSkills.names()) { "\"$name\" is one of the app's own skills; give this one another name" }
        gate.approve(texts.saveSkill.format(name), listOf(texts.whatItDoes to description, texts.source to size(content)), content)
        skills.write(name, description, content)
        audit.record("install_skill", clock(), mapOf("skill" to name))
        "Skill \"$name\" is saved and listed from your next reply."
    }

    private val deleteSkill = tool(
        name = "delete_skill",
        description = "Removes a skill. The user sees which and has to approve it.",
        schema = mapOf("name" to arg("The skill's name.")),
        required = listOf("name"),
        sequential = true,
    ) {
        val name = args.string("name").trim()
        val skill = skills.read(name)
        gate.approve(texts.deleteSkill.format(name), listOf(texts.whatItDoes to skill.description), skill.body)
        skills.delete(name)
        audit.record("delete_skill", clock(), mapOf("skill" to name))
        "Skill \"$name\" is removed."
    }

    private val writeInstructions = tool(
        name = "write_instructions",
        description = "Changes what every conversation starts with: the agent's own system prompt (scope \"system\") " +
            "or the user's AGENTS.md. With no text, shows what is there. The user approves every change.",
        schema = mapOf(
            "text" to arg("The new text, in Markdown.", optional = true, maxLength = AgentPrompt.MAX_CHARS),
            "scope" to mapOf(
                "type" to "string",
                "enum" to listOf(SCOPE_AGENTS, SCOPE_SYSTEM),
                "description" to "\"system\" for the agent's own prompt; otherwise the user's AGENTS.md.",
            ),
            "append" to mapOf("type" to "boolean", "description" to "True to add the text after what is there; false to replace it."),
        ),
        required = emptyList(),
        sequential = true,
    ) {
        val scope = args.optionalString("scope") ?: SCOPE_AGENTS
        require(scope == SCOPE_AGENTS || scope == SCOPE_SYSTEM) { "scope is \"$SCOPE_AGENTS\" or \"$SCOPE_SYSTEM\"" }
        val text = args.optionalString("text")?.takeIf { it.isNotBlank() }
        val append = args.optionalBoolean("append") ?: false
        if (scope == SCOPE_SYSTEM) {
            // What will be in force is shown, not only what is added: it is the whole prompt the user agrees to.
            val combined = prompt.preview(text ?: return@tool describePrompt(), append)
            gate.approve(texts.writePrompt, listOf((if (append) texts.append else texts.replace) to size(combined)), combined, alwaysAsk = true)
            prompt.write(text, append)
            audit.record("write_system_prompt", clock(), mapOf("characters" to combined.length, "append" to append))
            // Read again at the start of a run, so this reply goes on with the prompt it began with.
            "Your system prompt is saved. It is read at the start of your next reply, not during this one."
        } else {
            val combined = instructions.preview(text ?: return@tool describeInstructions(), append)
            gate.approve(texts.writeInstructions, listOf((if (append) texts.append else texts.replace) to size(text)), text)
            instructions.write(text, append)
            audit.record("write_instructions", clock(), mapOf("characters" to combined.length, "append" to append))
            "The instructions are saved. They are read at the start of your next reply, not during this one."
        }
    }

    /** The agent's prompt as it stands, for the model that is about to change it. */
    private fun describePrompt(): String {
        val current = prompt.current()
        val earlier = prompt.history().size
        return "Your system prompt as it stands, ${current.length} characters:\n\n$current\n\n" +
            "Every conversation also has, after it, the lines the app keeps, the tools, the user's AGENTS.md, the skills and the date. " +
            "A change takes effect at the start of your next reply, not during this one." +
            if (earlier > 0) " $earlier earlier texts are kept; the user can put one back in Settings." else ""
    }

    private fun describeInstructions(): String =
        "AGENTS.md, the user's instructions, as it stands:\n\n" + (instructions.read()?.content ?: "(nothing is written yet)")

    /** Every tool, in the order they are offered to the model. */
    val all: List<AgentTool> by lazy {
        listOf(
            listPlugins, createPlugin, updatePlugin, disablePlugin, undoPlugin,
            loadSkill, createSkill, deleteSkill, writeInstructions,
        )
    }

    /** What `list_plugins` says; a screen shows the same. */
    fun describePlugins(): String {
        val live = plugins.running()
        val failures = plugins.failures()
        val disabled = store.names().filter { store.read(it)?.disabled == true }
        if (live.isEmpty() && failures.isEmpty() && disabled.isEmpty()) {
            return "No plugins are installed. load_skill writing-plugins says how to write one."
        }
        return buildString {
            if (live.isNotEmpty()) {
                append("Plugins:\n")
                for (plugin in live) {
                    val capabilities = shown(plugin.manifest.capabilities)
                    append("- ${plugin.manifest.name} ${plugin.manifest.version}")
                    if (capabilities != "none") append(" ($capabilities)")
                    append(": ${plugin.manifest.description}\n  Tools: ")
                    append(plugin.tools.joinToString(", ") { it.name }.ifEmpty { "none" })
                    append('\n')
                    if (plugin.manifest.secrets.isNotEmpty()) append("  Secrets: ${plugin.manifest.secrets.joinToString(", ")}\n")
                    for (note in plugin.notes) append("  ${note.replaceFirstChar { it.uppercase() }}\n")
                }
            }
            if (failures.isNotEmpty()) append("Could not run:\n" + failures.joinToString("") { "- ${it.name}: ${it.problem}\n" })
            if (disabled.isNotEmpty()) append("Switched off: " + disabled.joinToString(", ") + "\n")
        }.trim()
    }

    /** Says what became of a plugin after the reload that followed a change to it. */
    private suspend fun installed(name: String, created: Boolean, undone: Boolean = false): String {
        val report = plugins.reload()
        val plugin = report.plugins.firstOrNull { it.manifest.name == name }
            ?: return "Plugin \"$name\" was saved but does not run: " +
                (report.failures.firstOrNull { it.name == name }?.problem ?: "it is switched off") +
                ". update_plugin can fix that."
        val verb = when {
            undone -> "is back to its earlier code"
            created -> "is installed"
            else -> "is changed"
        }
        val tools = plugin.tools.joinToString(", ") { it.name }
        val head = if (tools.isEmpty()) {
            "Plugin \"$name\" $verb, but registered no tools: check that registerTool is called at the top level of the file."
        } else {
            "Plugin \"$name\" $verb. Its tools are there from your next step: $tools."
        }
        val missing = plugin.manifest.secrets.filter { it !in secretNames() }
        val unsaved = if (missing.isEmpty()) "" else
            " There is no secret named ${missing.joinToString(", ") { "\"$it\"" }} saved yet, so its requests with it will fail until the user saves it in Settings, under Secrets for plugins."
        return head + plugin.notes.joinToString("") { " ${it.replaceFirstChar { it.uppercase() }}." } + unsaved
    }

    private fun note(action: String, manifest: PluginManifest) {
        audit.record(
            action,
            clock(),
            buildMap {
                put("plugin", manifest.name)
                put("version", manifest.version)
                put("capabilities", manifest.capabilities.map { it.name.lowercase() })
                // Named only when there are any, so that a record written before secrets existed reads as before.
                if (manifest.secrets.isNotEmpty()) put("secrets", manifest.secrets)
            },
        )
    }

    private fun shown(capabilities: Collection<Capability>): String =
        capabilities.map { it.name.lowercase() }.sorted().joinToString(", ").ifEmpty { "none" }

    private fun size(text: String): String = "${text.length} characters"

    /** The secrets a plugin may use, as the line the approval shows for them; nothing when there are none. */
    private fun secretsLine(manifest: PluginManifest): List<Pair<String, String>> =
        manifest.secrets.takeIf { it.isNotEmpty() }?.let { listOf(texts.secrets to it.joinToString(", ")) }.orEmpty()

    /** A list of names given for [key], and an empty one when it was left out. */
    private fun ToolCallContext.listed(key: String): List<String> =
        if (args.contains(key)) args.stringList(key).map { it.trim().lowercase() }.distinct() else emptyList()

    private fun tool(
        name: String,
        description: String,
        schema: Map<String, Any?>,
        required: List<String>,
        sequential: Boolean = false,
        run: suspend ToolCallContext.() -> String,
    ): AgentTool {
        val body: Map<String, Any?> = buildMap {
            put("type", "object")
            put("properties", schema)
            put("required", required)
            put("additionalProperties", false)
        }
        return AgentTool(
            name = name,
            label = name,
            description = description,
            parameters = AgentJson.write(body),
            executionMode = if (sequential) ToolExecutionMode.SEQUENTIAL else ToolExecutionMode.PARALLEL,
        ) {
            val text = run().trim()
            AgentToolResult.text(text.ifEmpty { "Done." })
        }
    }

    private fun arg(description: String, optional: Boolean = false, maxLength: Int = 0): Map<String, Any?> = buildMap {
        put("type", "string")
        put("description", description)
        if (maxLength > 0) put("maxLength", maxLength)
        if (!optional) put("minLength", 1)
    }

    companion object {
        /** What `write_instructions` may change: the user's file, or the agent's own prompt. */
        const val SCOPE_AGENTS = "agents"
        const val SCOPE_SYSTEM = "system"
    }
}
