package com.mobiinfer.demo.agent.device

import com.mobiinfer.demo.agent.AgentArgs
import com.mobiinfer.demo.agent.AgentContext
import com.mobiinfer.demo.agent.AgentEvent
import com.mobiinfer.demo.agent.AgentLlmClient
import com.mobiinfer.demo.agent.AgentLlmRequest
import com.mobiinfer.demo.agent.AgentLoop
import com.mobiinfer.demo.agent.AgentMessage
import com.mobiinfer.demo.agent.AgentTool
import com.mobiinfer.demo.agent.AssistantDelta
import com.mobiinfer.demo.agent.ContentBlock
import com.mobiinfer.demo.agent.StopReason
import com.mobiinfer.demo.agent.ToolCallContext
import com.mobiinfer.demo.agent.ToolExecutionMode
import com.mobiinfer.demo.agent.userMessage
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Collections

class DeviceToolsTest {

    /** Remembers every call and answers with what it was asked to do. */
    private class Phone : DeviceActions {
        val calls = ArrayList<String>()

        private fun took(what: String): String {
            calls += what
            return "Done on the phone."
        }

        override suspend fun openApp(query: String) = took("openApp $query")
        override suspend fun openUrl(url: String) = took("openUrl $url")
        override suspend fun share(text: String, subject: String?) = took("share $subject $text")
        override suspend fun setAlarm(hour: Int, minute: Int, message: String?) = took("setAlarm $hour:$minute $message")
        override suspend fun startTimer(seconds: Int, label: String?) = took("startTimer $seconds $label")
        override suspend fun notify(title: String, text: String) = took("notify $title $text")
        override suspend fun clipboardRead() = took("clipboardRead")
        override suspend fun clipboardWrite(text: String) = took("clipboardWrite $text")
        override suspend fun setTorch(on: Boolean) = took("setTorch $on")
        override suspend fun vibrate(milliseconds: Int) = took("vibrate $milliseconds")
        override suspend fun deviceInfo() = took("deviceInfo")
    }

    /** Plays the user: answers in order, then lets everything through. */
    private class Screen(vararg answers: AccessPrompter.Answer?) : AccessPrompter {
        private val next = ArrayDeque(answers.toList())
        val asked = ArrayList<Capability>()
        val questions = ArrayList<Pair<String, List<String>>>()
        var reply: String? = "Yes"

        override suspend fun ask(capability: Capability): AccessPrompter.Answer? {
            asked += capability
            return next.removeFirstOrNull()
        }

        override suspend fun requestPermissions(capability: Capability) = false

        override suspend fun confirm(title: String, lines: List<Pair<String, String>>) = false

        override suspend fun askQuestion(question: String, options: List<String>): String? {
            questions += question to options
            return reply
        }
    }

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val phone = Phone()

    private fun tools(screen: AccessPrompter?): DeviceTools =
        DeviceTools(phone, CapabilityGuard(ConsentStore(FakePreferences()), { true }, screen), Workspace(File(tempFolder.root, "workspace")))

    private fun DeviceTools.tool(name: String): AgentTool = all.first { it.name == name }

    private suspend fun run(tool: AgentTool, vararg args: Pair<String, Any?>): String =
        tool.execute(ToolCallContext("c1", AgentArgs(mapOf(*args))) {}).text

    private fun call(id: String, name: String, arguments: String) = ContentBlock.ToolCall(id, name, arguments)

    @Test
    fun aToolRunsOnlyOnceItsCapabilityIsAllowed() = runBlocking {
        // The first question is never answered; the second gets a yes for this once.
        val screen = Screen(null, AccessPrompter.Answer.ONCE)
        val tools = tools(screen)

        val refused = assertThrows(CapabilityRefused::class.java) {
            runBlocking { run(tools.tool("open_app"), "app" to "Maps") }
        }

        assertEquals(
            "The user did not let the agent use apps. Do not try again on your own; ask the user if it matters.",
            refused.message,
        )
        assertTrue(phone.calls.isEmpty())

        assertEquals("Done on the phone.", run(tools.tool("open_app"), "app" to "Maps"))
        assertEquals(listOf("openApp Maps"), phone.calls)
        assertEquals(listOf(Capability.APPS, Capability.APPS), screen.asked)
    }

    @Test
    fun withNoScreenTheLowRiskToolsStayClosedAndTheHarmlessOnesWork() = runBlocking {
        val tools = tools(null)

        assertThrows(CapabilityRefused::class.java) { runBlocking { run(tools.tool("open_url"), "url" to "https://example.com") } }
        assertThrows(CapabilityRefused::class.java) { runBlocking { run(tools.tool("read_file"), "path" to "a.txt") } }
        assertEquals("Done on the phone.", run(tools.tool("vibrate")))
        assertEquals("vibrate 300", phone.calls.last())
        assertEquals("Done on the phone.", run(tools.tool("get_device_info")))
    }

    @Test
    fun onlyWebLinksReachTheBrowser() = runBlocking {
        val tools = tools(Screen(AccessPrompter.Answer.ALWAYS))

        for (bad in listOf("javascript:alert(1)", "ftp://example.com/a", "example.com", "https://", "mailto:a@b.c")) {
            val error = assertThrows(IllegalArgumentException::class.java) { runBlocking { run(tools.tool("open_url"), "url" to bad) } }
            assertEquals("Only full http:// and https:// links can be opened", error.message)
        }
        assertTrue(phone.calls.isEmpty())

        run(tools.tool("open_url"), "url" to " https://example.com/a?b=1 ")
        assertEquals(listOf("openUrl https://example.com/a?b=1"), phone.calls)
    }

    @Test
    fun filesGoThroughTheWorkspaceAndStayInsideIt() = runBlocking {
        val tools = tools(Screen(AccessPrompter.Answer.ALWAYS))
        val write = tools.tool("write_file")
        val read = tools.tool("read_file")

        assertEquals("Wrote 5 characters to \"notes.txt\".", run(write, "path" to "notes.txt", "content" to "hello"))
        assertEquals("Added 1 character to \"notes.txt\".", run(write, "path" to "notes.txt", "content" to "!", "append" to true))
        assertEquals("Contents of \"/\":\nnotes.txt  (6 bytes)", run(tools.tool("list_files")))
        assertEquals("hello!", run(read, "path" to "notes.txt"))
        assertEquals("llo!\n\n[The end of the file, from character 3.]", run(read, "path" to "notes.txt", "offset" to 2))
        assertEquals(
            "he\n\n[Characters 1 to 2 of 6. Call read_file again with offset=2 to read on.]",
            run(read, "path" to "notes.txt", "max_chars" to 2),
        )
        val escape = assertThrows(IllegalArgumentException::class.java) {
            runBlocking { run(read, "path" to "../../shared_prefs/x.xml") }
        }
        assertEquals("Paths stay inside the workspace", escape.message)
    }

    @Test
    fun aQuestionIsPassedToTheUserAndSilenceIsReported() = runBlocking {
        val screen = Screen()
        val ask = tools(screen).tool("ask_user")

        assertEquals("Yes", run(ask, "question" to "Which one?", "options" to listOf("A", "B")))
        assertEquals(listOf("Which one?" to listOf("A", "B")), screen.questions)

        screen.reply = null
        assertEquals("(The user did not answer.)", run(ask, "question" to "Anything else?"))

        assertThrows(IllegalArgumentException::class.java) { runBlocking { run(ask, "question" to "Q?", "options" to listOf("only one")) } }
        assertThrows(IllegalArgumentException::class.java) { runBlocking { run(ask, "question" to "Q?", "options" to listOf("1", "2", "3", "4", "5")) } }
        assertEquals(2, screen.questions.size)
    }

    @Test
    fun everyToolIsWellFormedAndGated() {
        val tools = tools(null)

        assertEquals(
            listOf(
                "open_app", "open_url", "share", "set_alarm", "start_timer", "notify", "clipboard_get", "clipboard_set",
                "flashlight", "vibrate", "list_files", "read_file", "write_file", "get_device_info", "ask_user",
            ),
            tools.all.map { it.name },
        )
        for (tool in tools.all) {
            assertEquals(tool.name, false, tool.schema["additionalProperties"])
            assertEquals(tool.name, "object", tool.schema["type"])
            assertTrue(tool.name, tool.description.isNotBlank())
        }
        // Two questions on screen at once would be answered blindly.
        assertEquals(ToolExecutionMode.SEQUENTIAL, tools.tool("ask_user").executionMode)
    }

    @Test
    fun badArgumentsNeverReachThePhone() = runBlocking {
        val tools = tools(Screen(AccessPrompter.Answer.ALWAYS))
        val asking = AgentMessage.Assistant(
            listOf(call("a", "set_alarm", """{"hour":25,"minute":0}"""), call("b", "open_url", """{"url":"https://example.com"}""")),
            stopReason = StopReason.TOOL_USE,
        )
        val llm = object : AgentLlmClient {
            var served = false

            override suspend fun stream(
                request: AgentLlmRequest,
                onDelta: suspend (AssistantDelta, AgentMessage.Assistant) -> Unit,
            ): AgentMessage.Assistant {
                if (served) return AgentMessage.Assistant(listOf(ContentBlock.Text("done")))
                served = true
                return asking
            }
        }
        val ends = Collections.synchronizedList(ArrayList<AgentEvent.ToolExecutionEnd>())

        AgentLoop(llm).run(listOf(userMessage("go")), AgentContext("system", ArrayList(), tools.all)) { event ->
            if (event is AgentEvent.ToolExecutionEnd) ends += event
        }

        assertEquals(listOf("a", "b"), ends.map { it.toolCallId })
        val alarm = ends.first { it.toolCallId == "a" }
        assertTrue(alarm.isError)
        assertTrue(alarm.result.text, alarm.result.text.startsWith("Invalid arguments for set_alarm") && alarm.result.text.contains("23"))
        assertFalse(ends.first { it.toolCallId == "b" }.isError)
        assertEquals(listOf("openUrl https://example.com"), phone.calls)
    }
}
