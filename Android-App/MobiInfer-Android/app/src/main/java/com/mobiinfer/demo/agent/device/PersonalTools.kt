package com.mobiinfer.demo.agent.device

import com.mobiinfer.demo.agent.AgentArgError
import com.mobiinfer.demo.agent.AgentJson
import com.mobiinfer.demo.agent.AgentTool
import com.mobiinfer.demo.agent.AgentToolResult
import com.mobiinfer.demo.agent.ContentBlock
import com.mobiinfer.demo.agent.ToolCallContext
import com.mobiinfer.demo.agent.ToolExecutionMode
import java.text.ParsePosition
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/**
 * The phone's personal side: where it is, who the user knows, their calendar
 * and messages, the camera and the microphone. The app wires it to Android;
 * tests fake it.
 */
interface PersonalActions {
    /** Where the phone is: latitude, longitude and how exact that is, and an address when the phone can name one. */
    suspend fun location(): String

    /** Up to five contacts matching the query, each with their numbers. */
    suspend fun findContact(query: String): String

    /** The calendar's events between two moments, oldest first. */
    suspend fun calendarEvents(from: Long, to: Long): String

    /** Adds an event and says when it is; [CalendarEvent.end] is null for an all-day one. */
    suspend fun addCalendarEvent(event: CalendarEvent): String

    /** Sends the text as one or more messages and says how many. */
    suspend fun sendSms(to: String, text: String): String

    /** A photo as the camera app took it; null when the user backed out. */
    suspend fun takePhoto(front: Boolean): Photo?

    /** Says the text out loud, and returns once it has been spoken. */
    suspend fun speak(text: String)

    /** What was made out of what was said nearby; null when nothing was. */
    suspend fun listen(seconds: Int): String?
}

class CalendarEvent(
    val title: String,
    /** Milliseconds since the epoch. */
    val start: Long,
    /** Milliseconds since the epoch; null for an all-day event. */
    val end: Long?,
    val allDay: Boolean,
    val description: String?,
    val location: String?,
)

/** A photo: the image as the model sees it, and where a copy is kept. */
class Photo(val image: ContentBlock.Image, val path: String?)

/**
 * Tools for the phone's personal side. Each names what it needs and asks
 * [CapabilityGuard] first, so nothing runs that the user has not allowed, and
 * each keeps what it returns short enough for a small context.
 */
class PersonalTools(
    private val actions: PersonalActions,
    private val guard: CapabilityGuard,
    private val texts: Texts = Texts(),
    private val clock: () -> Long = System::currentTimeMillis,
    private val zone: () -> TimeZone = TimeZone::getDefault,
) {
    /** What the tools say that is not an answer; the app passes the user's language. */
    class Texts(
        val smsTitle: String = "Send this text message?",
        val smsTo: String = "To",
        val smsText: String = "Message",
        val smsNotConfirmed: String = "Not sent: the user did not confirm it.",
        val smsNotAllowed: String = "Not sent: Android has not allowed this app to send text messages.",
        val photoTaken: String = "Took a photo",
        val photoSaved: String = "saved to",
        val photoCancelled: String = "No photo was taken: the camera was closed without one.",
        val spoken: String = "Said it out loud.",
        val nothingHeard: String = "Nothing was made out of what was said nearby.",
    )

    private val location = tool(
        name = "get_location",
        description = "Where the phone is: latitude, longitude, how exact that is, and an address when one can be found.",
        schema = emptyMap(),
        required = emptyList(),
        capability = Capability.LOCATION,
    ) { AgentToolResult.text(actions.location()) }

    private val findContact = tool(
        name = "find_contact",
        description = "Finds contacts by name or by part of a number, and lists up to five matches with their phone numbers.",
        schema = mapOf("query" to arg("Part of a name or of a number.")),
        required = listOf("query"),
        capability = Capability.CONTACTS,
    ) { AgentToolResult.text(actions.findContact(args.string("query").trim())) }

    private val calendarList = tool(
        name = "calendar_list",
        description = "Lists the calendar's events from now until a few days on.",
        schema = mapOf("days_ahead" to int("How many days ahead to look; default 7, at most 60.", 1..60)),
        required = emptyList(),
        capability = Capability.CALENDAR,
    ) {
        val from = clock()
        AgentToolResult.text(actions.calendarEvents(from, from + DAY_MILLIS * (args.optionalInt("days_ahead") ?: 7)))
    }

    private val calendarAdd = tool(
        name = "calendar_add",
        description = "Adds an event to the calendar.",
        schema = mapOf(
            "title" to arg("A short title.", maxLength = 200),
            "start" to arg("When it starts, as year-month-day hour:minute, for example 2026-12-26 14:30."),
            "minutes" to int("How long it lasts, in minutes; 60 by default.", 1..10_080),
            "all_day" to bool("True for an all-day event; the start is then just the date."),
            "description" to arg("More about it.", optional = true, maxLength = 2_000),
            "location" to arg("Where it is.", optional = true, maxLength = 200),
        ),
        required = listOf("title", "start"),
        capability = Capability.CALENDAR,
        // Two at once could double-book the same moment.
        sequential = true,
    ) {
        val title = args.string("title").trim()
        val start = Moment.parse(args.string("start"), zone())
            ?: throw AgentArgError("Start must be a date and time like 2026-12-26 14:30, or just a date for an all-day event")
        val allDay = args.optionalBoolean("all_day") ?: false
        val minutes = args.optionalInt("minutes") ?: 60
        AgentToolResult.text(
            actions.addCalendarEvent(
                CalendarEvent(
                    title = title,
                    start = start,
                    end = if (allDay) null else start + minutes * 60_000L,
                    allDay = allDay,
                    description = args.optionalString("description")?.trim(),
                    location = args.optionalString("location")?.trim(),
                ),
            ),
        )
    }

    private val sendSms = tool(
        name = "send_sms",
        description = "Sends a text message. The user is shown exactly who it goes to and what it says, " +
            "and it only goes once they agree.",
        schema = mapOf(
            "to" to arg("A phone number, or the name of a contact."),
            "text" to arg("The message.", maxLength = 1_000),
        ),
        required = listOf("to", "text"),
        capability = Capability.MESSAGES,
        sequential = true,
        // It shows the message itself, which is the better question; the
        // general one would only be asked right before it.
        asksItself = true,
    ) {
        val to = args.string("to").trim()
        val text = args.string("text").trim()
        // A "never" from before stands without asking again.
        if (guard.denied(Capability.MESSAGES)) guard.require(Capability.MESSAGES)
        // Exactly what will be sent, and to whom, goes in front of the user first.
        if (!guard.confirm(texts.smsTitle, listOf(texts.smsTo to to, texts.smsText to text))) {
            throw CapabilityRefused(texts.smsNotConfirmed)
        }
        // Their yes to this message is their yes to messaging; only Android's own grant is seen to.
        if (!guard.admitConfirmed(Capability.MESSAGES)) throw CapabilityRefused(texts.smsNotAllowed)
        AgentToolResult.text(actions.sendSms(to, text))
    }

    private val takePhoto = tool(
        name = "take_photo",
        description = "Opens the camera app for one picture and returns it, so you can look at it.",
        schema = mapOf("front" to bool("True to use the front camera.")),
        required = emptyList(),
        capability = Capability.CAMERA,
        sequential = true,
    ) {
        val photo = actions.takePhoto(args.optionalBoolean("front") ?: false)
            ?: throw CapabilityRefused(texts.photoCancelled)
        AgentToolResult(
            listOf(
                ContentBlock.Text(listOfNotNull(texts.photoTaken, photo.path?.let { texts.photoSaved + " " + it }).joinToString(", ") + "."),
                photo.image,
            ),
        )
    }

    private val speak = tool(
        name = "speak",
        description = "Says the text out loud through the phone's speaker.",
        schema = mapOf("text" to arg("What to say.", maxLength = 2_000)),
        required = listOf("text"),
        capability = Capability.SPEECH,
    ) {
        actions.speak(args.string("text").trim())
        AgentToolResult.text(texts.spoken)
    }

    private val listen = tool(
        name = "listen",
        description = "Listens to what is said near the phone for a few seconds and returns it as text.",
        schema = mapOf("seconds" to int("How long to listen; default 8, at most 30.", 1..30)),
        required = emptyList(),
        capability = Capability.MICROPHONE,
        sequential = true,
    ) { AgentToolResult.text(actions.listen(args.optionalInt("seconds") ?: 8) ?: texts.nothingHeard) }

    /** Every personal tool, in the order they are offered to the model. */
    val all: List<AgentTool> = listOf(location, findContact, calendarList, calendarAdd, sendSms, takePhoto, speak, listen)

    private fun tool(
        name: String,
        description: String,
        schema: Map<String, Any?>,
        required: List<String>,
        capability: Capability,
        sequential: Boolean = false,
        asksItself: Boolean = false,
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
            executionMode = if (sequential) ToolExecutionMode.SEQUENTIAL else ToolExecutionMode.PARALLEL,
        ) {
            if (!asksItself) guard.require(capability)
            run()
        }
    }

    private fun arg(description: String, optional: Boolean = false, maxLength: Int = 0): Map<String, Any?> = buildMap {
        put("type", "string")
        put("description", description)
        if (maxLength > 0) put("maxLength", maxLength)
        if (!optional) put("minLength", 1)
    }

    private fun int(description: String, range: IntRange): Map<String, Any?> = buildMap {
        put("type", "integer")
        put("description", description)
        put("minimum", range.first)
        put("maximum", range.last)
    }

    private fun bool(description: String): Map<String, Any?> = mapOf("type" to "boolean", "description" to description)

    private companion object {
        const val DAY_MILLIS = 24L * 60 * 60 * 1000
    }
}

/**
 * Reads a moment as the model writes it: `2026-12-26 14:30`, the same with a
 * `T` or with seconds, just a date, or milliseconds since the epoch. Strict,
 * so `2026-02-30` is refused rather than rolled over.
 */
internal object Moment {
    private val PATTERNS = listOf("yyyy-M-d H:m:s", "yyyy-M-d H:m", "yyyy-M-d'T'H:m:s", "yyyy-M-d'T'H:m", "yyyy-M-d")

    fun parse(text: String, zone: TimeZone): Long? {
        val cleaned = text.trim()
        if (cleaned.length >= 12 && cleaned.all { it.isDigit() }) return cleaned.toLongOrNull()
        for (pattern in PATTERNS) {
            val format = SimpleDateFormat(pattern, Locale.US).apply {
                isLenient = false
                timeZone = zone
            }
            val position = ParsePosition(0)
            val date = format.parse(cleaned, position)
            // The whole text has to be the moment; a trailing "tomorrow" is not a moment.
            if (date != null && position.index == cleaned.length) return date.time
        }
        return null
    }
}
