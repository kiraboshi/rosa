package com.mobiinfer.demo.agent.device

import com.mobiinfer.demo.agent.AgentArgs
import com.mobiinfer.demo.agent.AgentTool
import com.mobiinfer.demo.agent.ContentBlock
import com.mobiinfer.demo.agent.ToolCallContext
import com.mobiinfer.demo.agent.ToolExecutionMode
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

class PersonalToolsTest {

    /** Remembers every call and answers with what it was asked to do. */
    private class Phone : PersonalActions {
        val calls = ArrayList<String>()
        var photo: Photo? = Photo(ContentBlock.Image("PICTURE", "image/jpeg"), "/data/agent/captures/photo-1.jpg")
        var heard: String? = "hello there"

        private fun took(what: String): String {
            calls += what
            return "Done on the phone."
        }

        override suspend fun location() = took("location")
        override suspend fun findContact(query: String) = took("findContact $query")
        override suspend fun calendarEvents(from: Long, to: Long) = took("calendarEvents $from $to")
        override suspend fun addCalendarEvent(event: CalendarEvent) =
            took("addCalendarEvent ${event.title} ${event.start} ${event.end} ${event.allDay} ${event.description} ${event.location}")
        override suspend fun sendSms(to: String, text: String) = took("sendSms $to $text")
        override suspend fun takePhoto(front: Boolean): Photo? {
            calls += "takePhoto $front"
            return photo
        }
        override suspend fun speak(text: String) {
            took("speak $text")
        }
        override suspend fun listen(seconds: Int): String? {
            calls += "listen $seconds"
            return heard
        }
    }

    /** Plays the user: answers in order, then lets Android decide with [androidAllows]. */
    private class Screen(vararg answers: AccessPrompter.Answer?) : AccessPrompter {
        private val next = ArrayDeque(answers.toList())
        val asked = ArrayList<Capability>()
        val confirmed = ArrayList<Pair<String, List<Pair<String, String>>>>()
        var saysYes = true
        var androidAllows = false

        override suspend fun ask(capability: Capability): AccessPrompter.Answer? {
            asked += capability
            return next.removeFirstOrNull()
        }

        override suspend fun requestPermissions(capability: Capability): Boolean = androidAllows

        override suspend fun confirm(title: String, lines: List<Pair<String, String>>): Boolean {
            confirmed += title to lines
            return saysYes
        }

        override suspend fun askQuestion(question: String, options: List<String>): String? = null
    }

    private val consent = ConsentStore(FakePreferences())
    private val phone = Phone()
    private lateinit var screen: Screen
    private val utc = TimeZone.getTimeZone("UTC")

    /** Tools whose user answers with [answers] in order; Android grants everything unless [grants] says otherwise. */
    private fun tools(
        vararg answers: AccessPrompter.Answer?,
        grants: (Capability) -> Boolean = { true },
    ): PersonalTools {
        screen = Screen(*answers)
        return PersonalTools(phone, CapabilityGuard(consent, grants, screen), PersonalTools.Texts(), { 1_700_000_000_000L }, { utc })
    }

    private fun PersonalTools.tool(name: String): AgentTool = all.first { it.name == name }

    private suspend fun call(tool: AgentTool, vararg args: Pair<String, Any?>): String =
        tool.execute(ToolCallContext("call", AgentArgs(args.toMap())) {}).text

    private val onces = Array(8) { AccessPrompter.Answer.ONCE }

    private fun wallClock(text: String): Long =
        SimpleDateFormat("yyyy-M-d H:mm", Locale.US).apply { timeZone = utc }.parse(text)!!.time

    @Test
    fun everyToolIsWellFormedAndGated() {
        val tools = tools()

        assertEquals(
            listOf("get_location", "find_contact", "calendar_list", "calendar_add", "send_sms", "take_photo", "speak", "listen"),
            tools.all.map { it.name },
        )
        for (tool in tools.all) {
            assertEquals(tool.name, false, tool.schema["additionalProperties"])
            assertEquals(tool.name, "object", tool.schema["type"])
            assertTrue(tool.name, tool.description.isNotBlank())
        }
        // Each of these needs the user to themselves, one at a time: a second one
        // could double-book, double-send, or open a second camera.
        for (name in listOf("calendar_add", "send_sms", "take_photo", "listen")) {
            assertEquals(name, ToolExecutionMode.SEQUENTIAL, tools.tool(name).executionMode)
        }
    }

    @Test
    fun eachToolAsksForWhatItNeedsBeforeItRuns() = runBlocking {
        val tools = tools(*onces)

        call(tools.tool("get_location"))
        call(tools.tool("find_contact"), "query" to "ali")
        call(tools.tool("calendar_list"))
        call(tools.tool("calendar_add"), "title" to "Dentist", "start" to "2026-12-26 14:30")
        call(tools.tool("send_sms"), "to" to "+44 7700 900123", "text" to "On my way")
        call(tools.tool("take_photo"))
        call(tools.tool("speak"), "text" to "Hello")
        call(tools.tool("listen"))

        // Speech asks nothing, and a message is confirmed by its content rather than asked in general.
        assertEquals(
            listOf(
                Capability.LOCATION, Capability.CONTACTS, Capability.CALENDAR, Capability.CALENDAR,
                Capability.CAMERA, Capability.MICROPHONE,
            ),
            screen.asked,
        )
        assertEquals(8, phone.calls.size)
    }

    @Test
    fun aTextMessageIsShownBeforeItIsSentAndOnlyGoesOnAYes() = runBlocking {
        val send = tools(grants = { capability -> capability != Capability.MESSAGES || screen.androidAllows }).tool("send_sms")
        screen.androidAllows = true

        screen.saysYes = false
        val refused = assertThrows(CapabilityRefused::class.java) {
            runBlocking { call(send, "to" to "+44 7700 900123", "text" to "On my way") }
        }
        assertEquals("Not sent: the user did not confirm it.", refused.message)
        assertFalse(phone.calls.any { it.startsWith("sendSms") })

        screen.saysYes = true
        assertEquals("Done on the phone.", call(send, "to" to "+44 7700 900123", "text" to "On my way"))

        // Exactly who it goes to and what it says went in front of the user, both
        // times, and nothing else was asked: one yes is enough.
        val shown = listOf("To" to "+44 7700 900123", "Message" to "On my way")
        assertEquals(listOf("Send this text message?" to shown, "Send this text message?" to shown), screen.confirmed)
        assertTrue(screen.asked.isEmpty())
        assertEquals(1, phone.calls.count { it == "sendSms +44 7700 900123 On my way" })
    }

    @Test
    fun aStoredNeverStopsAMessageWithoutBotheringTheUser() = runBlocking {
        consent.set(Capability.MESSAGES, Consent.DENY)
        val send = tools().tool("send_sms")

        val refused = assertThrows(CapabilityRefused::class.java) {
            runBlocking { call(send, "to" to "+44 7700 900123", "text" to "On my way") }
        }

        assertEquals(
            "The user did not let the agent use messages. Do not try again on your own; ask the user if it matters.",
            refused.message,
        )
        assertTrue(screen.confirmed.isEmpty())
        assertFalse(phone.calls.any { it.startsWith("sendSms") })
    }

    @Test
    fun androidsOwnNoStillStopsTheMessageAfterTheUsersYes() = runBlocking {
        val send = tools(grants = { capability -> capability != Capability.MESSAGES || screen.androidAllows }).tool("send_sms")

        val refused = assertThrows(CapabilityRefused::class.java) {
            runBlocking { call(send, "to" to "+44 7700 900123", "text" to "On my way") }
        }

        assertEquals("Not sent: Android has not allowed this app to send text messages.", refused.message)
        assertEquals(1, screen.confirmed.size)
        assertFalse(phone.calls.any { it.startsWith("sendSms") })
    }

    @Test
    fun anEventIsReadFromWhatTheModelWrites() = runBlocking {
        val add = tools(*onces).tool("calendar_add")
        val halfPastTwo = wallClock("2026-12-26 14:30")

        assertEquals("Done on the phone.", call(add, "title" to "Dentist", "start" to "2026-12-26 14:30", "minutes" to 45, "location" to "High Street"))
        assertEquals("addCalendarEvent Dentist $halfPastTwo ${halfPastTwo + 45 * 60_000L} false null High Street", phone.calls.last())

        // The same moment written the other way, and an hour by default.
        assertEquals("Done on the phone.", call(add, "title" to "Lunch", "start" to "2026-12-26T14:30"))
        assertEquals("addCalendarEvent Lunch $halfPastTwo ${halfPastTwo + 3_600_000L} false null null", phone.calls.last())

        // A date alone makes an event that lasts the whole day.
        val newYear = SimpleDateFormat("yyyy-M-d", Locale.US).apply { timeZone = utc }.parse("2027-01-01")!!.time
        assertEquals("Done on the phone.", call(add, "title" to "Holiday", "start" to "2027-01-01", "all_day" to true))
        assertEquals("addCalendarEvent Holiday $newYear null true null null", phone.calls.last())

        // Something that is not a moment never reaches the calendar.
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { call(add, "title" to "Dentist", "start" to "tomorrow afternoon") }
        }
        assertEquals(3, phone.calls.size)
    }

    @Test
    fun momentsAreReadStrictly() {
        val evening = wallClock("2026-12-26 14:30")
        assertEquals(evening, Moment.parse("2026-12-26T14:30", utc))
        assertEquals(evening, Moment.parse("2026-12-26 14:30:00", utc))
        assertEquals(evening, Moment.parse(" 2026-12-26 14:30 ", utc))
        assertEquals(evening, Moment.parse(evening.toString(), utc))
        assertEquals(wallClock("2026-01-01 00:00"), Moment.parse("2026-01-01", utc))

        for (bad in listOf("2026-02-30", "2026-13-01", "2026-12-26 25:00", "tomorrow", "2026-12-26 14:30 tomorrow", "", "2026")) {
            assertNull(bad, Moment.parse(bad, utc))
        }

        // The same wall-clock time in another zone is another moment.
        val sydney = TimeZone.getTimeZone("Australia/Sydney")
        assertTrue(Moment.parse("2026-12-26 14:30", sydney)!! < evening)
    }

    @Test
    fun aPhotoComesBackAsAPictureAndSaysSoWhenTheCameraIsClosed() = runBlocking {
        val tools = tools(*onces)
        phone.heard = null

        val picture = tools.tool("take_photo").execute(ToolCallContext("c", AgentArgs(mapOf("front" to true))) {})
        assertEquals(
            listOf(ContentBlock.Text("Took a photo, saved to /data/agent/captures/photo-1.jpg."), ContentBlock.Image("PICTURE", "image/jpeg")),
            picture.content,
        )
        assertEquals("takePhoto true", phone.calls.single())

        phone.photo = null
        val closed = assertThrows(CapabilityRefused::class.java) {
            runBlocking { tools.tool("take_photo").execute(ToolCallContext("c", AgentArgs(emptyMap<String, Any?>())) {}) }
        }
        assertEquals("No photo was taken: the camera was closed without one.", closed.message)

        // Nothing made out of the microphone is said as much, rather than guessed at.
        assertEquals("Nothing was made out of what was said nearby.", call(tools.tool("listen"), "seconds" to 5))
        assertEquals("listen 5", phone.calls.last())
    }

    @Test
    fun nothingRunsWithoutTheUsersYes() = runBlocking {
        val tools = tools()

        for ((name, args) in listOf(
            "get_location" to emptyList(),
            "find_contact" to listOf("query" to "ali"),
            "calendar_list" to emptyList(),
            "calendar_add" to listOf("title" to "Dentist", "start" to "2026-12-26 14:30"),
            "take_photo" to emptyList(),
            "listen" to emptyList(),
        )) {
            assertThrows(name, CapabilityRefused::class.java) {
                runBlocking { tools.tool(name).execute(ToolCallContext("c", AgentArgs(args.toMap())) {}) }
            }
        }
        // Saying something out loud needs nobody's leave.
        assertEquals("Said it out loud.", call(tools.tool("speak"), "text" to "Hello"))
        assertEquals(listOf("speak Hello"), phone.calls)
    }
}
