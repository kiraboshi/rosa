package com.mobiinfer.demo.agent.device

import com.mobiinfer.demo.agent.AgentArgError
import com.mobiinfer.demo.agent.AgentArgs
import com.mobiinfer.demo.agent.AgentJson
import com.mobiinfer.demo.agent.ToolCallContext
import com.mobiinfer.demo.agent.ToolGroups
import com.mobiinfer.demo.agent.ui.UiPanelPolicy
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar
import java.util.TimeZone

/** The three tools that read what the phone kept, as the model and a panel see their answers, and what they never do. */
class ContentToolsTest {

    /** What a phone holds; the tools say how much of it they asked for. Newest first, as the app reads it. */
    private class Phone : ContentActions {
        var on = false
        var read = 0
        var lastLimit = 0
        var lastNarrowed: String? = null

        val messages = listOf(
            Message(TEN + 60_000, "Bob", "On my way", mine = true),
            Message(TEN, "Alice", "Are you still coming?\nTrain at 6.", mine = false),
        )
        val callLog = listOf(
            Call(TEN + 180_000, "Mum", "missed", 0),
            Call(TEN + 120_000, "Alice", "incoming", 185),
            Call(TEN + 60_000, "Bob", "outgoing", 0),
        )
        val posted = listOf(
            Posted(TEN + 240_000, "com.whatsapp", "Alice", "See you at 6", "WhatsApp"),
            Posted(TEN + 200_000, "org.thoughtcrime.securesms", "Bob", "", "Signal"),
        )

        override suspend fun sms(limit: Int, with: String?): List<Message> {
            read++
            lastLimit = limit
            lastNarrowed = with
            return messages.filter { with == null || it.who.contains(with, ignoreCase = true) }
        }

        override suspend fun calls(limit: Int): List<Call> {
            read++
            lastLimit = limit
            return callLog.take(limit)
        }

        override suspend fun listenerOn(): Boolean {
            read++
            return on
        }

        override suspend fun notifications(limit: Int, of: String?): List<Posted> {
            read++
            lastLimit = limit
            lastNarrowed = of
            return posted.filter { of == null || (it.label ?: it.app).contains(of, ignoreCase = true) }
        }
    }

    private val phone = Phone()
    private val consent = ConsentStore(FakePreferences())
    private val tools = ContentTools(phone, CapabilityGuard(consent, { true }, null)) { TimeZone.getTimeZone("UTC") }.all

    private suspend fun result(name: String, vararg arguments: Pair<String, Any?>) =
        tools.first { it.name == name }.execute(ToolCallContext("c", AgentArgs(mapOf(*arguments))) {})

    private fun allowEverything() {
        for (reading in listOf(Capability.SMS, Capability.CALL_LOG, Capability.NOTIFICATIONS)) consent.set(reading, Consent.ALLOW)
    }

    @Test
    fun theToolsAreThreeThatOnlyReadAndNarrowByNumbersAndWords() {
        allowEverything()
        assertEquals(listOf("read_sms", "read_call_log", "read_notifications"), tools.map { it.name })
        val properties = tools.associate { it.name to (AgentJson.parseObject(it.parameters)["properties"] as Map<*, *>).keys }
        assertEquals(mapOf("read_sms" to setOf("limit", "from"), "read_call_log" to setOf("limit"), "read_notifications" to setOf("limit", "app")), properties.mapValues { it.value.toSet() })
        // None is on offer until the agent asks for the group.
        assertEquals(setOf("read_sms", "read_call_log", "read_notifications"), ToolGroups.CONTENT.tools)
        assertEquals(listOf(ToolGroups.CONTENT), tools.map { ToolGroups.groupOf(it.name) }.distinct())
    }

    @Test
    fun messagesAreNewestFirstWithWhoAndWhatWasSaid() = runBlocking {
        allowEverything()
        val result = result("read_sms")

        assertEquals("- 26 Dec 10:01, to Bob: On my way\n- 26 Dec 10:00, Alice: Are you still coming? Train at 6.\n(2 messages, newest first)", result.text)
        assertEquals(10, phone.lastLimit)
        // A panel gets the same as data, with the line breaks as they were.
        assertEquals(
            """[{"at":${TEN + 60_000},"who":"Bob","text":"On my way","mine":true},{"at":$TEN,"who":"Alice","text":"Are you still coming?\nTrain at 6.","mine":false}]""",
            UiPanelPolicy.forPanel(result),
        )
        result("read_sms", "from" to "alice", "limit" to 3)
        assertEquals("alice", phone.lastNarrowed)
        assertEquals(3, phone.lastLimit)
    }

    @Test
    fun callsSayWhoWhichWayAndHowLong() = runBlocking {
        allowEverything()
        val result = result("read_call_log", "limit" to 3)

        assertEquals("- 26 Dec 10:03, Mum, missed\n- 26 Dec 10:02, Alice, incoming, 3 min 5 s\n- 26 Dec 10:01, Bob, outgoing\n(3 calls, newest first)", result.text)
        assertEquals("""[{"at":${TEN + 180_000},"who":"Mum","kind":"missed","seconds":0},{"at":${TEN + 120_000},"who":"Alice","kind":"incoming","seconds":185},{"at":${TEN + 60_000},"who":"Bob","kind":"outgoing","seconds":0}]""", UiPanelPolicy.forPanel(result))
    }

    @Test
    fun notificationsAreNamedByTheAppTheUserKnowsAndNeedTheListener() = runBlocking {
        allowEverything()
        // Said plainly, with the way in, rather than as an empty list.
        assertEquals(ContentTools.NO_LISTENER, result("read_notifications").text)
        assertEquals(0, phone.lastLimit)

        phone.on = true
        val result = result("read_notifications")
        assertEquals("- 26 Dec 10:04, WhatsApp: Alice — See you at 6\n- 26 Dec 10:03, Signal: Bob\n(2 notifications, newest first)", result.text)
        assertEquals("""[{"at":${TEN + 240_000},"app":"WhatsApp","title":"Alice","text":"See you at 6"},{"at":${TEN + 200_000},"app":"Signal","title":"Bob","text":""}]""", UiPanelPolicy.forPanel(result))
        result("read_notifications", "app" to "signal")
        assertEquals("signal", phone.lastNarrowed)
    }

    @Test
    fun howManyIsBoundedHoweverItIsAsked() = runBlocking {
        allowEverything()
        result("read_sms", "limit" to 100)
        assertEquals(20, phone.lastLimit)
        result("read_sms", "limit" to 0)
        assertEquals(1, phone.lastLimit)
        // A word for a number is refused as an argument, not read as nothing: the model corrects it, a panel is told.
        val word = assertThrows(AgentArgError::class.java) { runBlocking { result("read_sms", "limit" to "ten") } }
        assertEquals("Argument \"limit\" must be an integer", word.message)
        assertEquals("No messages.", result("read_sms", "from" to "nobody").text)
    }

    @Test
    fun nothingThereIsSaidToBeNothing() = runBlocking {
        allowEverything()
        val tools = ContentTools(object : ContentActions {
            override suspend fun sms(limit: Int, with: String?) = emptyList<Message>()
            override suspend fun calls(limit: Int) = emptyList<Call>()
            override suspend fun listenerOn() = true
            override suspend fun notifications(limit: Int, of: String?) = emptyList<Posted>()
        }, CapabilityGuard(consent, { true }, null)).all

        for ((name, said) in listOf("read_sms" to "No messages.", "read_call_log" to "No calls.", "read_notifications" to "No notifications kept.")) {
            val result = tools.first { it.name == name }.execute(ToolCallContext("c", AgentArgs(emptyMap())) {})
            assertEquals(said, result.text)
            assertEquals("[]", UiPanelPolicy.forPanel(result))
        }
    }

    @Test
    fun nothingIsReadWithoutTheUsersYes() {
        for (answer in listOf(Consent.ASK, Consent.DENY)) {
            consent.set(Capability.SMS, answer)
            val refused = assertThrows(CapabilityRefused::class.java) { runBlocking { result("read_sms") } }
            assertEquals("The user did not let the agent use sms. Do not try again on your own; ask the user if it matters.", refused.message)
        }
        assertEquals(0, phone.read)
    }

    private companion object {
        /** 26 December 2026, ten in the morning, UTC. */
        val TEN: Long = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply { clear(); set(2026, Calendar.DECEMBER, 26, 10, 0, 0) }.timeInMillis
    }
}
