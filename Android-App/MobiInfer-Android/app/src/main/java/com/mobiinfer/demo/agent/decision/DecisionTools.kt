package com.mobiinfer.demo.agent.decision

import com.mobiinfer.demo.agent.AgentArgError
import com.mobiinfer.demo.agent.AgentJson
import com.mobiinfer.demo.agent.AgentTool
import com.mobiinfer.demo.agent.AgentToolResult
import com.mobiinfer.demo.agent.AppEvent
import com.mobiinfer.demo.agent.ToolCallContext
import com.mobiinfer.demo.agent.ToolExecutionMode
import com.mobiinfer.demo.agent.decision.DecisionStore.Action
import com.mobiinfer.demo.agent.decision.DecisionStore.Rule
import com.mobiinfer.demo.agent.extend.AuditLog
import java.text.SimpleDateFormat
import java.util.Date

/**
 * The tools by which the agent writes and tries the rules that act on what
 * it does. Every rule is shown to the user before it is saved, with what it
 * listens for, where that is sent and what it does; there is no allowing
 * that for good. Only reading what happened, and trying a rule, go without
 * a word once the user has not switched decisions off.
 */
class DecisionTools(
    private val store: DecisionStore,
    private val ledger: DecisionLedger,
    /** The last events, of the conversation making the call. */
    private val recent: (Int) -> List<AppEvent>,
    private val engine: () -> DecisionEngine?,
    private val gate: DecisionGate,
    private val audit: AuditLog,
    private val texts: Texts,
    /** Where a rule is judged, for the user: a model online with its name, or the phone's own. */
    private val sends: (Rule) -> String,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /** What the approval dialogs say. */
    class Texts(
        val save: String,
        val change: String,
        val delete: String,
        val what: String,
        val listens: String,
        /** The word before a rule's first cut, such as "only when". */
        val onlyWhen: String,
        val sends: String,
        val acts: String,
        val source: String,
    )

    private val listDecisions = tool(
        name = "list_decisions",
        description = "Lists the rules that act on what happens in the app: for each, whether it is on, what it listens for, " +
            "where it is judged and what it does. With a name, shows that rule whole.",
        schema = mapOf("name" to arg("A rule's name, to read it whole.", optional = true)),
        required = emptyList(),
    ) {
        gate.require()
        val name = args.optionalString("name")?.trim()
        val rules = store.list()
        if (name != null) return@tool describe(store.read(name), whole = true)
        buildString {
            append("Kinds of event: ").append(KINDS).append('\n')
            append("Rules are judged by ").append(sends(DEFAULT)).append(".\n")
            if (rules.isEmpty()) {
                append("There are no rules yet.")
                return@buildString
            }
            append("Rules:\n")
            for (rule in rules) append(describe(rule, whole = false)).append('\n')
        }
    }

    private val writeDecision = tool(
        name = "write_decision",
        description = "Saves a rule that watches the app's own events and acts when a model finds a label sure enough. " +
            "The user sees it and has to approve it; a new rule is switched on once it is.",
        schema = mapOf(
            "name" to arg("A short name, in lower-case words joined with '-'."),
            "description" to arg("One line: what it is for.", maxLength = 500),
            "on" to mapOf(
                "type" to "array",
                "items" to mapOf("type" to "string", "enum" to AppEvent.KINDS),
                "description" to "The kinds of event it is about.",
            ),
            "labels" to mapOf(
                "type" to "array",
                "items" to arg("A label, in lower-case."),
                "description" to "Two or more, that the model chooses among.",
            ),
            "guidance" to arg("For the model that judges: what each label means, with examples. Markdown.", maxLength = DecisionStore.MAX_BODY_BYTES / 2),
            "actions" to mapOf(
                "type" to "object",
                "description" to "One per label that should act: \"notify:title|body\", \"prompt:text\", \"steer:text\", " +
                    "\"tool:name:{arguments}\" or \"log:text\". {event} is the event's own text.",
            ),
            "when" to arg("A substring, or /regex/, the event's text must match first; leave out to see every event.", optional = true, maxLength = 500),
            "confidence" to mapOf("type" to "number", "description" to "How sure the model has to be to act; 0.7 by default."),
            "classifier" to mapOf(
                "type" to "string",
                "enum" to DecisionStore.CLASSIFIERS,
                "description" to "openrouter, a model on the internet; or local, the phone's own, once a run has ended. The setting's by default.",
            ),
        ),
        required = listOf("name", "description", "on", "labels", "guidance", "actions"),
        sequential = true,
    ) {
        gate.require()
        val name = args.string("name").trim()
        val kinds = args.stringList("on")
        require(kinds.all { it in AppEvent.KINDS }) { "The kinds of event are: ${AppEvent.KINDS.joinToString(", ")}" }
        val written = args["actions"] as? Map<*, *> ?: throw AgentArgError("Argument \"actions\" must be an object from a label to its action")
        val rule = Rule(
            name = name,
            description = args.string("description").trim(),
            on = AppEvent.KINDS.filter { it in kinds },
            filter = args.optionalString("when")?.trim()?.takeIf { it.isNotEmpty() }?.let { DecisionStore.Filter(it) },
            labels = args.stringList("labels"),
            confidence = args.optionalDouble("confidence") ?: DecisionStore.DEFAULT_CONFIDENCE,
            classifier = args.optionalString("classifier"),
            actions = written.entries.associate { (label, action) -> label.toString() to DecisionStore.action(action?.toString().orEmpty()) },
            guidance = args.string("guidance"),
        )
        DecisionStore.check(rule)
        val existing = runCatching { store.read(name) }.getOrNull()
        val file = store.render(rule)
        gate.approve(
            (if (existing == null) texts.save else texts.change).format(name),
            listOf(
                texts.what to rule.description,
                texts.listens to rule.on.joinToString(", ") +
                    rule.filterText.takeIf { it.isNotEmpty() }?.let { " (${texts.onlyWhen} $it)" }.orEmpty(),
                texts.sends to sends(rule),
                texts.acts to acts(rule),
                texts.source to "${file.length} characters",
            ),
            file,
        )
        store.write(rule)
        // The user has just seen and allowed a new rule: it runs from now on. One changed keeps its switch.
        if (existing == null) ledger.setEnabled(name, true)
        val on = ledger.isEnabled(name)
        audit.record("write_decision", clock(), mapOf("rule" to name, "kinds" to rule.on, "actions" to acts(rule), "new" to (existing == null), "on" to on))
        if (existing == null) {
            "Rule \"$name\" is saved and switched on. From now on it judges every ${rule.on.joinToString(" and ")} event."
        } else {
            "Rule \"$name\" is changed." + (if (on) " It is switched on." else " It is switched off, as it was.")
        }
    }

    private val deleteDecision = tool(
        name = "delete_decision",
        description = "Removes a rule. The user sees which and has to approve it.",
        schema = mapOf("name" to arg("The rule's name.")),
        required = listOf("name"),
        sequential = true,
    ) {
        gate.require()
        val name = args.string("name").trim()
        val rule = store.read(name)
        gate.approve(
            texts.delete.format(name),
            listOf(texts.what to rule.description, texts.listens to rule.on.joinToString(", "), texts.acts to acts(rule)),
            store.render(rule),
        )
        store.delete(name)
        ledger.forget(name)
        audit.record("delete_decision", clock(), mapOf("rule" to name))
        "Rule \"$name\" is removed."
    }

    private val recentEvents = tool(
        name = "recent_events",
        description = "The last things that happened in this conversation, newest last, as a rule sees them: " +
            "the kind of event and its text.",
        schema = mapOf("limit" to mapOf("type" to "integer", "minimum" to 1, "maximum" to 50, "description" to "How many; 20 by default.")),
        required = emptyList(),
    ) {
        gate.require()
        val events = recent(args.optionalInt("limit") ?: DEFAULT_LIMIT)
        if (events.isEmpty()) {
            "Nothing has happened in this conversation yet."
        } else {
            events.joinToString("\n") { event -> "- ${ClassifierPrompt.head(event)} ${event.text.replace('\n', ' ').take(MAX_SHOWN)}" }
        }
    }

    private val tryDecision = tool(
        name = "try_decision",
        description = "Runs one rule on sample text, as if it were an event of that kind, and says what it found. Nothing is done about it.",
        schema = mapOf(
            "name" to arg("The rule's name."),
            "text" to arg("The text to judge, as the event would hold it.", maxLength = AppEvent.MAX_TEXT),
            "kind" to mapOf(
                "type" to "string",
                "enum" to AppEvent.KINDS,
                "description" to "The kind of event to take the text as; one the rule listens for, its first by default.",
            ),
        ),
        required = listOf("name", "text"),
        sequential = true,
    ) {
        gate.require()
        val rule = store.read(args.string("name").trim())
        val kind = args.optionalString("kind")?.trim() ?: rule.on.first()
        require(kind in rule.on) { "The rule does not listen for $kind: it listens for ${rule.on.joinToString(", ")}" }
        val judge = engine() ?: throw IllegalStateException("Decisions are not running yet; try again in a moment")
        val trial = judge.tryRule(rule, kind, args.string("text"), byUser = false)
        val verdict = trial.verdict
        if (verdict is Verdict.Decided) {
            val action = trial.action
            if (action == null) {
                "Label: ${verdict.label}, ${verdict.confidence}. The rule acts from ${rule.confidence}, so it would do nothing. ${verdict.reason}"
            } else {
                "Label: ${verdict.label}, ${verdict.confidence}. The rule would: ${oneLine(action)}. ${verdict.reason}"
            }
        } else {
            "No verdict: ${(verdict as Verdict.None).why}"
        }
    }

    /** Every tool, in the order they are offered to the model. */
    val all: List<AgentTool> by lazy { listOf(listDecisions, writeDecision, deleteDecision, recentEvents, tryDecision) }

    /** A rule for the model: as a list has it, or whole with its file and how it stands. */
    private fun describe(rule: Rule, whole: Boolean): String = buildString {
        val on = ledger.isEnabled(rule.name)
        append("- ${rule.name} (").append(if (on) "on" else "off").append("): ").append(rule.description).append('\n')
        append("  Listens for: ").append(rule.on.joinToString(", "))
        if (rule.filterText.isNotEmpty()) append("; when: ").append(rule.filterText)
        append('\n')
        append("  Judged by: ").append(sends(rule)).append('\n')
        append("  Labels: ").append(rule.labels.joinToString(", ")).append("; acts at ").append(rule.confidence).append('\n')
        append("  Acts: ").append(acts(rule)).append('\n')
        val fired = ledger.lastFired(rule.name)
        append("  Last acted: ").append(if (fired == null) "never" else "${time(fired)}, ${ledger.timesFired(rule.name)} times").append('\n')
        if (whole) {
            append("Calls to the model online today: ").append(ledger.remoteCalls()).append(" of ").append(DecisionEngine.DAILY_REMOTE_CALLS).append("\n\n")
            append("The rule as it stands, ").append(DecisionStore.FILE).append(":\n\n").append(store.render(rule))
        }
    }

    /** The actions as they are written, a line each at most. */
    private fun acts(rule: Rule): String =
        rule.actions.entries.joinToString("; ") { (label, action) -> "$label=${oneLine(action)}" }

    private fun oneLine(action: Action): String = action.text.replace('\n', ' ').let { text ->
        if (action.kind == Action.TOOL) "tool ${action.text} ${AgentJson.write(action.toolArgs)}" else "${action.kind}:${text.take(MAX_SHOWN)}"
    }

    private fun time(millis: Long): String = SimpleDateFormat("yyyy-MM-dd HH:mm").format(Date(millis))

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

    private companion object {
        const val DEFAULT_LIMIT = 20
        private const val MAX_SHOWN = 300
        private val DEFAULT = Rule(
            name = "default",
            description = "",
            on = listOf(AppEvent.KIND_REPLY),
            filter = null,
            labels = listOf("a", "b"),
            confidence = DecisionStore.DEFAULT_CONFIDENCE,
            classifier = null,
            actions = emptyMap(),
            guidance = "",
        )

        /** What each kind of event is, for the model writing a rule. */
        private const val KINDS =
            "run_started (a run began), prompt (text of the user's, as the run takes it), reply (a reply the user is shown), " +
                "tool_called (a tool's arguments), tool_finished (a tool's result, [failed] in front when it failed), " +
                "run_finished (how the run ended, empty when well)."
    }
}
