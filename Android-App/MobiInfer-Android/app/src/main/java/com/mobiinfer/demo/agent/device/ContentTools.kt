package com.mobiinfer.demo.agent.device

import com.mobiinfer.demo.agent.AgentJson
import com.mobiinfer.demo.agent.AgentTool
import com.mobiinfer.demo.agent.AgentToolResult
import com.mobiinfer.demo.agent.ToolCallContext
import com.mobiinfer.demo.agent.ToolExecutionMode
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * What the phone kept for the user: text messages, calls and the
 * notifications other apps posted. Each tool only reads (nothing here ever
 * sends), each asks [CapabilityGuard] first, and each keeps to a page of a
 * small context. They are not on offer until the agent asks for the group
 * "content" with `load_tools`, since few chats need them.
 *
 * The app wires it to Android; tests fake it.
 */
interface ContentActions {
    /** The text messages, newest first, at most [limit]; only those whose number or contact name contains [with] when it is given. */
    suspend fun sms(limit: Int, with: String?): List<Message>

    /** The calls, newest first, at most [limit]. */
    suspend fun calls(limit: Int): List<Call>

    /** True when the user has allowed the app to see what other apps notify. */
    suspend fun listenerOn(): Boolean

    /** The notifications the app kept, newest first, at most [limit]; only those of the app named by [of] when it is given. */
    suspend fun notifications(limit: Int, of: String?): List<Posted>
}

/** One text message. [mine] is true of one the user sent. */
class Message(val at: Long, val who: String, val text: String, val mine: Boolean)

/** One call: [kind] is incoming, outgoing or missed; [seconds] is how long it lasted, 0 when it was not answered. */
class Call(val at: Long, val who: String, val kind: String, val seconds: Int)

/** One notification another app posted: its package [app], the name the user knows it by, the title and the text. */
class Posted(val at: Long, val app: String, val title: String, val text: String, val label: String? = null)

/** The tools that read what the phone kept. */
class ContentTools(
    private val actions: ContentActions,
    private val guard: CapabilityGuard,
    private val zone: () -> TimeZone = TimeZone::getDefault,
) {
    private val readSms = tool(
        name = "read_sms",
        description = "Lists text messages on the phone, newest first: when, who and what was said. " +
            "For a code, an address or what was agreed. Nothing is ever sent from here.",
        schema = mapOf(
            "limit" to int("How many, at most; 10 unless you say, and 20 at most.", 1..20),
            "from" to arg("Only messages whose number or contact name contains this."),
        ),
        required = emptyList(),
        capability = Capability.SMS,
    ) {
        shown(
            "message", "No messages.",
            actions.sms(limit(), args.optionalString("from")),
            { "${stamp(it.at)}, ${if (it.mine) "to ${it.who}" else it.who}: ${cut(it.text)}" },
            { mapOf("at" to it.at, "who" to it.who, "text" to it.text.take(MAX_DATA_TEXT), "mine" to it.mine) },
        )
    }

    private val readCallLog = tool(
        name = "read_call_log",
        description = "Lists phone calls, newest first: who, whether it came in, went out or was missed, and how long it lasted.",
        schema = mapOf("limit" to int("How many, at most; 10 unless you say, and 20 at most.", 1..20)),
        required = emptyList(),
        capability = Capability.CALL_LOG,
    ) {
        shown(
            "call", "No calls.",
            actions.calls(limit()),
            { "${stamp(it.at)}, ${it.who}, ${it.kind}" + if (it.kind == MISSED || it.seconds == 0) "" else ", ${lasted(it.seconds)}" },
            { mapOf("at" to it.at, "who" to it.who, "kind" to it.kind, "seconds" to it.seconds) },
        )
    }

    private val readNotifications = tool(
        name = "read_notifications",
        description = "Lists the notifications other apps posted since the app was allowed to see them, newest first: " +
            "which app, its title and its text.",
        schema = mapOf(
            "limit" to int("How many, at most; 10 unless you say, and 20 at most.", 1..20),
            "app" to arg("Only notifications of this app, by its name or part of its package name."),
        ),
        required = emptyList(),
        capability = Capability.NOTIFICATIONS,
    ) {
        val of = args.optionalString("app")
        // Said plainly, with the way in, rather than as an empty list.
        if (!actions.listenerOn()) AgentToolResult.text(NO_LISTENER) else shown(
            "notification", "No notifications kept.",
            actions.notifications(limit(), of),
            { "${stamp(it.at)}, ${it.label ?: it.app}: ${cut(it.title)}" + if (it.text.isBlank()) "" else " — ${cut(it.text)}" },
            { mapOf("at" to it.at, "app" to (it.label ?: it.app), "title" to it.title, "text" to it.text) },
        )
    }

    val all: List<AgentTool> = listOf(readSms, readCallLog, readNotifications)

    /** The lines for the model, and the same rows as data for a panel that asks. */
    private fun <T> shown(noun: String, none: String, rows: List<T>, line: (T) -> String, data: (T) -> Map<String, Any?>): AgentToolResult =
        if (rows.isEmpty()) {
            AgentToolResult.text(none, emptyList<Any>())
        } else {
            AgentToolResult.text(
                rows.joinToString("\n") { "- " + line(it) } + "\n(${rows.size} $noun${if (rows.size == 1) "" else "s"}, newest first)",
                rows.map(data),
            )
        }

    // A panel's call is not checked against the schema, as the model's is; the bound holds either way.
    private fun ToolCallContext.limit(): Int = (args.optionalInt("limit") ?: 10).coerceIn(1, 20)

    private fun stamp(at: Long): String = SimpleDateFormat("d MMM HH:mm", Locale.US).apply { timeZone = zone() }.format(Date(at))

    private fun lasted(seconds: Int): String =
        if (seconds < 60) "$seconds s" else "${seconds / 60} min" + (if (seconds % 60 == 0) "" else " ${seconds % 60} s")

    private fun cut(text: String): String = text.replace(Regex("\\s+"), " ").trim().take(MAX_LINE)

    private fun tool(
        name: String,
        description: String,
        schema: Map<String, Any?>,
        required: List<String>,
        capability: Capability,
        run: suspend ToolCallContext.() -> AgentToolResult,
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
            executionMode = ToolExecutionMode.PARALLEL,
        ) {
            guard.require(capability)
            run()
        }
    }

    private fun arg(description: String): Map<String, Any?> = mapOf("type" to "string", "description" to description, "minLength" to 1)

    private fun int(description: String, range: IntRange): Map<String, Any?> = mapOf(
        "type" to "integer", "description" to description, "minimum" to range.first, "maximum" to range.last,
    )

    companion object {
        const val NO_LISTENER = "No notifications are being kept: the app has no Notification access yet. " +
            "request_access with for \"notifications\" opens that setting for the user; try again once it is allowed."
        private const val MISSED = "missed"
        private const val MAX_LINE = 400

        /** The most of a message's text a panel is given: one that was stitched together can be long. */
        private const val MAX_DATA_TEXT = 2000
    }
}
