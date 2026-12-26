package com.mobiinfer.demo.agent.decision

import com.mobiinfer.demo.agent.AgentJson
import com.mobiinfer.demo.agent.AppEvent
import com.mobiinfer.demo.agent.FrontMatter
import java.io.File
import java.io.IOException

/**
 * A rule the agent wrote, saying what the app does about its own events.
 *
 * Each is a folder under [directory], as the agent's skills are:
 *
 *     decisions/<name>/DECISION.md
 *
 * with a block of fields at the top:
 *
 *     ---
 *     name: tool-failed
 *     description: Lets the user know when one of the agent's tools fails.
 *     on: tool_finished
 *     when: /error|failed|refused/i
 *     labels: failed, fine
 *     confidence: 0.8
 *     classifier: openrouter
 *     actions: failed=notify:Heads up|A tool failed: {event}; fine=log
 *     ---
 *     What counts as a failure, with examples.
 *
 * `on` names the kinds of event the rule is about ([AppEvent.KINDS]); `when`
 * is an optional first cut, a substring or a regular expression between
 * slashes, that the event's text has to match before a model is asked at
 * all. `labels` are what the classifier chooses among and the body tells it
 * what each means. An action is `label=kind:text`: a notification's text is
 * its title, a bar, then its body; a tool's is its name, a colon, and its
 * arguments as a JSON object. `{event}` in a text is the event's own text.
 *
 * A file that cannot be read as a rule is skipped. The agent writes here
 * through [write], once the user has seen it; the user may also put files
 * here by hand.
 */
class DecisionStore(val directory: File) {

    /** What a label makes the app do when the classifier chooses it. */
    data class Action(
        val kind: String,
        /** A notification's "title|body", the text of a prompt, a steer or a log, or a tool's name. */
        val text: String,
        /** The arguments of a tool; empty for the other kinds. */
        val toolArgs: Map<String, Any?> = emptyMap(),
    ) {
        /** The notification's title and body. */
        fun notification(fallbackTitle: String): Pair<String, String> {
            val bar = text.indexOf('|')
            return if (bar < 0) fallbackTitle to text else text.substring(0, bar).trim() to text.substring(bar + 1).trim()
        }

        /** The text with every `{event}` replaced by [event]. */
        fun filled(event: String): String = fill(text, event)

        companion object {
            const val NOTIFY = "notify"
            const val PROMPT = "prompt"
            const val STEER = "steer"
            const val TOOL = "tool"
            const val LOG = "log"
            val KINDS: List<String> = listOf(NOTIFY, PROMPT, STEER, TOOL, LOG)
            const val PLACEHOLDER = "{event}"

            /** [template] with every `{event}` replaced by [event]. */
            fun fill(template: String, event: String): String = template.replace(PLACEHOLDER, event)
        }
    }

    /**
     * The rule's first cut: the event's text has to contain [text] (either
     * way round in case), or match it as a regular expression when it is
     * written between slashes, with letters after the closing one for its
     * flags, as in JavaScript: `i` for either way round in case, `m`, `s`.
     */
    class Filter(text: String) {
        val text: String = text.trim()

        private val regex: Regex? = run {
            val close = this.text.lastIndexOf('/')
            val flags = if (close < 0) "" else this.text.substring(close + 1)
            // Anything else after the closing slash makes it a substring, the slashes included.
            if (this.text.length > 2 && this.text.startsWith('/') && close > 0 && flags.all { it in "ims" }) {
                Regex(this.text.substring(1, close), flags.toOptions())
            } else {
                null
            }
        }

        fun matches(eventText: String): Boolean = regex?.containsMatchIn(eventText) ?: eventText.contains(text, ignoreCase = true)

        private fun String.toOptions(): Set<RegexOption> = buildSet {
            if ('i' in this@toOptions) add(RegexOption.IGNORE_CASE)
            if ('m' in this@toOptions) add(RegexOption.MULTILINE)
            if ('s' in this@toOptions) add(RegexOption.DOT_MATCHES_ALL)
        }
    }

    data class Rule(
        val name: String,
        val description: String,
        /** The kinds of event it is about, in the order [AppEvent.KINDS] has them. */
        val on: List<String>,
        /** The optional first cut, before any model is asked. */
        val filter: Filter?,
        val labels: List<String>,
        /** How sure the classifier has to be before the rule acts. */
        val confidence: Double,
        /** `openrouter` or `local`; null for whatever the settings say. */
        val classifier: String?,
        val actions: Map<String, Action>,
        /** What the labels mean, with examples: all the classifier is told beyond the event. */
        val guidance: String,
    ) {
        val filterText: String get() = filter?.text.orEmpty()
    }

    /** Every readable rule, by name. */
    fun list(): List<Rule> {
        val files = directory.takeIf { it.isDirectory }
            ?.listFiles { file -> file.isDirectory && !file.name.startsWith(".") }
            ?.map { File(it, FILE) }?.filter { it.isFile }.orEmpty()
        return files.mapNotNull { file -> readText(file)?.let(::parse) }.sortedBy { it.name }
    }

    /** The rule called [name]; throws when there is none. */
    fun read(name: String): Rule {
        val rule = readText(file(name))?.let(::parse)
        requireNotNull(rule) { "There is no rule named \"${checked(name)}\"" }
        return rule
    }

    /** Writes [rule], over one of the same name if there is one. */
    fun write(rule: Rule): Rule {
        check(rule)
        val file = file(rule.name)
        if (!file.parentFile!!.isDirectory && !file.parentFile!!.mkdirs()) throw IOException("The folder for \"${rule.name}\" could not be made")
        file.writeText(render(rule), Charsets.UTF_8)
        return rule
    }

    /** The rule as its file holds it, for the user to see before it is written. */
    fun render(rule: Rule): String = FrontMatter.write(
        buildList {
            add("name" to rule.name)
            add("description" to rule.description.trim())
            add("on" to rule.on.joinToString(" "))
            if (rule.filterText.isNotEmpty()) add("when" to rule.filterText)
            add("labels" to rule.labels.joinToString(", "))
            add("confidence" to rule.confidence.toString())
            rule.classifier?.let { add("classifier" to it) }
            add("actions" to actionLine(rule.actions))
        },
        rule.guidance,
    )

    /** Removes the rule and its folder. Returns false when there is none. */
    fun delete(name: String): Boolean {
        val folder = file(name).parentFile!!
        if (!folder.isDirectory) return false
        folder.deleteRecursively()
        return !folder.exists()
    }

    private fun file(name: String): File {
        val folder = File(directory, checked(name))
        // A link inside the decisions folder must not lead out of it.
        if (!folder.canonicalPath.startsWith(directory.canonicalPath + File.separator)) {
            throw IllegalArgumentException("\"$name\" is not a rule name")
        }
        return File(folder, FILE)
    }

    private fun checked(name: String): String {
        checkName(name)
        return name
    }

    private fun readText(file: File): String? = runCatching {
        file.takeIf { it.isFile && it.length() in 1..(MAX_FILE_BYTES) }?.readText(Charsets.UTF_8)?.take(MAX_FILE_CHARS)
    }.getOrNull()

    /** The file as a rule; null when it is not one that could be written, whatever it says. */
    private fun parse(text: String): Rule? = runCatching {
        val parsed = FrontMatter.parse(text) ?: return null
        val fields = parsed.fields
        val rule = Rule(
            name = fields["name"] ?: return null,
            description = fields["description"].orEmpty(),
            on = fields["on"]?.let(::kinds) ?: return null,
            filter = fields["when"]?.trim()?.takeIf { it.isNotEmpty() }?.let(::Filter),
            labels = fields["labels"]?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() } ?: return null,
            confidence = fields["confidence"]?.trim()?.toDoubleOrNull() ?: DEFAULT_CONFIDENCE,
            classifier = fields["classifier"]?.trim()?.takeIf { it.isNotEmpty() },
            actions = fields["actions"]?.let(::actions) ?: return null,
            guidance = parsed.body,
        )
        check(rule)
        rule
    }.getOrNull()

    companion object {
        const val FILE = "DECISION.md"
        const val MAX_BODY_BYTES = 8 * 1024
        const val DEFAULT_CONFIDENCE = 0.7

        /** Where a rule's verdicts come from when it says nothing. */
        const val OPENROUTER = "openrouter"
        const val LOCAL = "local"
        val CLASSIFIERS: List<String> = listOf(OPENROUTER, LOCAL)

        private const val MAX_DESCRIPTION = 500
        private const val MAX_FILTER = 500
        private const val MAX_LABELS = 8
        private const val MAX_FILE_BYTES = 256L * 1024
        private const val MAX_FILE_CHARS = 48 * 1024
        private val NAME = Regex("^[A-Za-z0-9][A-Za-z0-9_-]{0,63}$")
        private val LABEL = Regex("^[a-z0-9][a-z0-9_-]{0,31}$")

        /**
         * True when [rule] makes sense as written: there is something to
         * listen for, to choose among and to do. [check] says what is wrong.
         */
        fun valid(rule: Rule): Boolean = runCatching { check(rule) }.isSuccess

        /** Throws, with a message the model can act on, unless these make a rule. */
        fun check(rule: Rule) {
            checkName(rule.name)
            require(rule.description.isNotBlank() && !rule.description.contains('\n')) {
                "Give the rule a one-line description of what it is for"
            }
            require(rule.description.length <= MAX_DESCRIPTION) { "The description is at most $MAX_DESCRIPTION characters" }
            require(rule.on.isNotEmpty() && rule.on.all { it in AppEvent.KINDS }) {
                "Say which kinds of event the rule is about in \"on\": ${AppEvent.KINDS.joinToString(", ")}"
            }
            require(rule.filterText.length <= MAX_FILTER) { "\"when\" is at most $MAX_FILTER characters" }
            require(rule.labels.size in 2..MAX_LABELS) { "A rule chooses among 2 to $MAX_LABELS labels" }
            require(rule.labels.all { LABEL.matches(it) }) { "A label is 1 to 32 lower-case letters, digits, '_' or '-'" }
            require(rule.labels.distinct().size == rule.labels.size) { "The labels have to be different from each other" }
            require(rule.confidence.isFinite() && rule.confidence > 0.0 && rule.confidence <= 1.0) { "The confidence is a number above 0 and at most 1" }
            require(rule.classifier == null || rule.classifier in CLASSIFIERS) { "The classifier is \"${OPENROUTER}\" or \"${LOCAL}\"" }
            require(rule.actions.isNotEmpty()) { "Say what at least one label does in \"actions\"" }
            require(rule.actions.keys.all { it in rule.labels }) { "An action is written for a label the rule has: ${rule.labels.joinToString(", ")}" }
            // The actions are one line of the file, semicolons between them: what would break that is refused, not written.
            require(rule.actions.values.all { '\n' !in it.text && '\r' !in it.text }) { "An action's text is one line" }
            require(runCatching { actions(actionLine(rule.actions)) }.getOrNull() == rule.actions) { "An action's text cannot hold a semicolon" }
            require(rule.guidance.isNotBlank()) { "The rule needs a body: what each label means, with examples" }
            require(rule.guidance.toByteArray(Charsets.UTF_8).size <= MAX_BODY_BYTES) { "The rule is at most ${MAX_BODY_BYTES / 1024} KB" }
        }

        /** The `actions` line as it is written: `label=kind:text` for each, a tool's arguments after a colon. */
        private fun actionLine(actions: Map<String, Action>): String = actions.entries.joinToString("; ") { (label, action) ->
            label + "=" + action.kind + ":" + action.text + if (action.kind == Action.TOOL) ":" + AgentJson.write(action.toolArgs) else ""
        }

        /** The `on` field: `all`, or kinds separated by spaces or commas. */
        fun kinds(text: String): List<String> {
            val words = text.split(' ', ',').map { it.trim().lowercase() }.filter { it.isNotEmpty() }
            if (words == listOf("all")) return AppEvent.KINDS
            require(words.isNotEmpty() && words.all { it in AppEvent.KINDS }) {
                "The kinds of event are: ${AppEvent.KINDS.joinToString(", ")}"
            }
            return AppEvent.KINDS.filter { it in words }
        }

        /** The `actions` field: `label=kind:text` for each label, separated by semicolons. */
        fun actions(text: String): Map<String, Action> {
            val entries = text.split(';').map { it.trim() }.filter { it.isNotEmpty() }
            require(entries.isNotEmpty()) { "Say what at least one label does in \"actions\"" }
            val actions = LinkedHashMap<String, Action>()
            for (entry in entries) {
                val equals = entry.indexOf('=')
                require(equals > 0) { "An action is written \"label=kind:text\": $entry" }
                actions[entry.substring(0, equals).trim()] = action(entry.substring(equals + 1).trim())
            }
            return actions
        }

        /** One action as written after the label: `kind:text`. Throws unless it is one. */
        fun action(text: String): Action {
            val body = text.trim()
            val colon = body.indexOf(':')
            require(colon > 0) { "An action names what it does and its text: \"notify:title|body\"" }
        val kind = body.substring(0, colon).trim().lowercase()
            require(kind in Action.KINDS) { "An action is one of ${Action.KINDS.joinToString(", ")}" }
            val value = body.substring(colon + 1).trim()
            if (kind == Action.TOOL) {
                // The name up to the first colon, the arguments after it.
                val split = value.indexOf(':')
                val name = (if (split < 0) value else value.substring(0, split)).trim()
                val args = if (split < 0) "{}" else value.substring(split + 1).trim()
                require(name.isNotEmpty()) { "A tool action names the tool: \"tool:name:{...}\"" }
                val parsed = runCatching { AgentJson.parseObject(args) }.getOrNull()
                require(parsed != null) { "A tool action's arguments are a JSON object" }
                return Action(kind, name, parsed)
            }
            require(value.isNotEmpty()) { "An action says what it does: \"prompt:what to ask\"" }
            return Action(kind, value)
        }

        private fun checkName(name: String) {
            require(NAME.matches(name)) { "A rule's name is 1 to 64 letters, digits, '_' or '-', and starts with a letter or digit" }
        }
    }
}
