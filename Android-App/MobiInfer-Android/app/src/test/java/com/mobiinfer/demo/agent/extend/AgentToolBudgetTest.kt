package com.mobiinfer.demo.agent.extend

import com.mobiinfer.demo.agent.AgentLlmClient
import com.mobiinfer.demo.agent.AgentMessage
import com.mobiinfer.demo.agent.AgentRoles
import com.mobiinfer.demo.agent.AgentTool
import com.mobiinfer.demo.agent.AgentToolEnvironment
import com.mobiinfer.demo.agent.DefaultTools
import com.mobiinfer.demo.agent.JsonSchema
import com.mobiinfer.demo.agent.LoadedTools
import com.mobiinfer.demo.agent.NeuronTools
import com.mobiinfer.demo.agent.SelfKnowledge
import com.mobiinfer.demo.agent.StatusTools
import com.mobiinfer.demo.agent.LoadToolsTool
import com.mobiinfer.demo.agent.SystemPromptBuilder
import com.mobiinfer.demo.agent.ToolCatalog
import com.mobiinfer.demo.agent.ToolGroups
import com.mobiinfer.demo.agent.decision.DecisionGate
import com.mobiinfer.demo.agent.decision.DecisionLedger
import com.mobiinfer.demo.agent.decision.DecisionStore
import com.mobiinfer.demo.agent.decision.DecisionTools
import com.mobiinfer.demo.agent.memory.MemoryStore
import com.mobiinfer.demo.agent.memory.MemoryTools
import com.mobiinfer.demo.agent.device.ContentTools
import com.mobiinfer.demo.agent.device.DeviceTools
import com.mobiinfer.demo.agent.device.FakePreferences
import com.mobiinfer.demo.agent.device.PersonalTools
import com.mobiinfer.demo.agent.device.Workspace
import com.mobiinfer.demo.agent.device.elevatedTools
import com.mobiinfer.demo.agent.ui.PanelTools
import com.mobiinfer.demo.agent.ui.UiTool
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.TimeZone

/**
 * What the agent's tools cost the model on every turn.
 *
 * On the phone the whole set was measured at about 7,000 tokens before a
 * word of the conversation: a 16K context spends close to half of itself
 * on tools, and reads it all again whenever the cache is cold. A tool is
 * never free, so the total has a ceiling: the most a conversation sees
 * before it asks for a group with `load_tools`, and a looser one once
 * every group is in.
 */
class AgentToolBudgetTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun theWholeAgentStaysWithinItsBudgetPerTurn() {
        val guard = guardWith(null)
        val root = tempFolder.root
        val llm = AgentLlmClient { _, _ -> AgentMessage.Assistant() }
        val lookup = DefaultTools.withSubagents(AgentToolEnvironment.create(braveApiKey = { null }), llm, roles = { AgentRoles.load(File(root, "agents")) })
        val plugins = PluginStore(File(root, "plugins"))
        val audit = AuditLog(File(root, "audit.jsonl"))
        val manager = PluginManager(plugins, FakeEngines(), { RecordingBridge(it.capabilities) }, { emptySet() }, audit)
        val extension = ExtensionTools(
            SkillStore(File(root, "skills")), manager, plugins, AgentInstructions(File(root, "AGENTS.md")),
            ExtensionGate(guard), audit, PLAIN_TEXTS,
        ) { 1_700_000_000_000L }
        val decisions = DecisionTools(
            DecisionStore(File(root, "decisions")), DecisionLedger(FakePreferences()), { emptyList() }, { null },
            DecisionGate(guard), audit, DECISION_TEXTS, sends = { "nowhere" },
        ) { 1_700_000_000_000L }
        val device = DeviceTools(NoDeviceActions, guard, Workspace(File(root, "ws"))).all
        val personal = PersonalTools(NoPersonalActions, guard).all
        // Everything the phone can have switched on at once, the agent's ways of looking at its own panels, its rules,
        // and what it can say about itself and ask for.
        val status = StatusTools({ emptyMap() }, { SelfKnowledge.Where.PHONE }, { "" }, { "" }, { _, _ -> false }).all
        val memory = MemoryTools(MemoryStore(File(root, "memory"))).all
        val content = ContentTools(NoContentActions, guard).all
        val neurons = NeuronTools({ null }, { 0L }) { _, _, _ -> error("unused") }.all
        val inspector = com.mobiinfer.demo.agent.RuntimeInspector.definitions { _, _ -> error("unused") }
        val experiment = com.mobiinfer.demo.agent.ControlledExperiments.definition { error("unused") }
        val everything = listOf(experiment) + inspector + neurons + lookup + device + personal + elevatedTools(guard).all + UiTool.create() + PanelTools.all() + extension.all + decisions.all + status + memory + content

        // What the runtime offers at the start of every conversation: no group loaded.
        val loaded = LoadedTools()
        lateinit var catalog: ToolCatalog
        val loadTools = LoadToolsTool({ catalog }, loaded)
        catalog = ToolCatalog(all = { everything + loadTools.create() }, canRun = { true }, loaded = loaded)
        val core = catalog.current()
        val cost = spend(core)
        println("The agent's tools and prompt come to $cost characters over ${core.size} tools with no group loaded (at most $MAX_CHARACTERS)")
        // Each tool's share, largest first, for whoever has to make room next.
        println(table(core))
        assertTrue(
            "the agent's tools and prompt come to $cost characters over ${core.size} tools:\n" + table(core),
            cost <= MAX_CHARACTERS,
        )

        // And with every group loaded, which one conversation at a time asks for.
        catalog.sessionId = { "chat" }
        for (group in ToolGroups.ALL) loaded.load("chat", group.key)
        val full = catalog.current()
        // Preserve the existing limits and measure the optional lab separately.
        val withoutLab = spend(full.filterNot { it.name in ToolGroups.NEURONS.tools || it.name in ToolGroups.INTROSPECTION.tools || it.name in ToolGroups.EXPERIMENTS.tools })
        val experimentCost = spend(full) - spend(full.filterNot { it.name in ToolGroups.EXPERIMENTS.tools })
        assertTrue("Experiments cost $experimentCost", experimentCost in 1..550)
        val inspectorCost = spend(full) - spend(full.filterNot { it.name in ToolGroups.INTROSPECTION.tools })
        assertTrue("Inspector costs $inspectorCost", inspectorCost in 1..2500)
        assertTrue("Non-lab tools cost $withoutLab characters", withoutLab <= MAX_CHARACTERS_LOADED)
        val fullCost = spend(full)
        val labCost = fullCost - withoutLab - inspectorCost - experimentCost
        println("With every group loaded: $fullCost characters over ${full.size} tools ($labCost for neurons)")
        assertTrue(
            "with every group loaded the agent's tools and prompt come to $fullCost characters over ${full.size} tools:\n" + table(full),
            labCost in 1..2_400,
        )
    }

    private fun spend(tools: List<AgentTool>): Int = JsonSchema.toolDefinitionsJson(tools).length +
        SystemPromptBuilder.build(
            SystemPromptBuilder.Options(
                tools = tools, now = 1_700_000_000_000L, timeZone = TimeZone.getTimeZone("UTC"), skills = BuiltinSkills.all, memory = REMEMBERED,
            ),
        ).length

    /** A prompt's worth of memory, as full as it is ever carried. */
    private val REMEMBERED: List<String> = List(15) { "- m$it: " + "x".repeat(53) }

    private fun table(tools: List<AgentTool>): String =
        tools.map { JsonSchema.toolDefinitionsJson(listOf(it)).length to it.name }.sortedByDescending { it.first }
            .joinToString("\n") { "${it.first}\t${it.second}" }

    private companion object {
        /**
         * About 7,300 tokens by the phone's own count. Until Build 3 it was 26,000; the three tools of
         * the agent's memory and a prompt's worth of what it remembers are on offer in every conversation,
         * and since Build 4 `render_ui` says how to have a page written from a spec.
         */
        const val MAX_CHARACTERS = 27_500

        /**
         * About 9,600 tokens: one conversation that asked for every group, with the tools about the agent
         * itself always there. Raised with each group: Build 3's memory (35,000), Build 4's content tools.
         */
        const val MAX_CHARACTERS_LOADED = 36_500

        val DECISION_TEXTS = DecisionTools.Texts(
            save = "Save rule \"%s\"?", change = "Change rule \"%s\"?", delete = "Delete rule \"%s\"?", what = "What it does",
            listens = "Listens for", onlyWhen = "only when", sends = "Judged by", acts = "Acts", source = "Source",
        )
    }
}
