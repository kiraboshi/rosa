package com.mobiinfer.demo.agent

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class AgentRolesTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val researcher = """
        ---
        name: researcher
        description: Finds and reads sources for one question.
        tools: web_search, fetch_url
        ---
        Search wide, then read the two best sources in full.
        Report facts with their links.
    """.trimIndent()

    @Test
    fun aRoleFileGivesItsNameItsToolsAndItsBrief() {
        val role = AgentRoles.parse(researcher)!!

        assertEquals("researcher", role.name)
        assertEquals("Finds and reads sources for one question.", role.description)
        assertEquals(setOf("web_search", "fetch_url"), role.tools)
        assertEquals("Search wide, then read the two best sources in full.\nReport facts with their links.", role.instructions)
    }

    @Test
    fun withoutAToolsLineTheRoleGetsEverything() {
        val star = AgentRoles.parse("---\nname: all\ntools: *\n---\nBrief")!!
        assertNull(star.tools)
        val none = AgentRoles.parse("---\nname: plain\n---\n")!!
        assertNull(none.tools)
        assertEquals("", none.instructions)
        assertEquals("", none.description)
    }

    @Test
    fun filesThatAreNotRolesAreSkipped() {
        assertNull(AgentRoles.parse("# Just a note\n\nname: nope"))
        assertNull(AgentRoles.parse("---\nname: unterminated\n---extra\n"))
        assertNull(AgentRoles.parse("---\ndescription: no name\n---\n"))
        assertNull(AgentRoles.parse("---\nname: has space\n---\n"))
        assertNull(AgentRoles.parse("---\nname: general\n---\nTries to replace the built-in role"))
        assertNull(AgentRoles.parse("---\nname: fine\nbroken line\n---\n"))
    }

    @Test
    fun rolesAreReadFromMarkdownFilesByNameAndNothingElse() {
        val directory = tempFolder.newFolder("agents")
        File(directory, "b-second.md").writeText("---\nname: zeta\ndescription: Last.\n---\n")
        File(directory, "a-first.md").writeText("\uFEFF${researcher}")
        File(directory, "notes.md").writeText("not a role")
        File(directory, "role.txt").writeText("---\nname: ignored\n---\n")
        File(directory, "empty.md").writeText("")
        tempFolder.newFolder("agents", "nested.md")

        val roles = AgentRoles.load(directory)

        assertEquals(listOf("researcher", "zeta"), roles.map { it.name })
        assertEquals("Last.", roles[1].description)
        assertTrue(AgentRoles.load(File(tempFolder.root, "missing")).isEmpty())
        assertTrue(AgentRoles.load(null).isEmpty())
    }
}

class SubagentToolTest {

    private companion object {
        const val TEXT_ARG = """{"type":"object","required":["text"],"properties":{"text":{"type":"string"}}}"""
        const val BRIEF = "You test subagents."
    }

    private val echo = AgentTool("echo", "Echo", "Returns its text", TEXT_ARG) { AgentToolResult.text(args.string("text")) }

    /** Answers the subagent from a script; anything else is the parent's and is refused. */
    private class Child(vararg script: AgentMessage.Assistant) : AgentLlmClient {
        private val remaining = ArrayDeque(script.toList())
        val requests = ArrayList<AgentLlmRequest>()

        override suspend fun stream(
            request: AgentLlmRequest,
            onDelta: suspend (AssistantDelta, AgentMessage.Assistant) -> Unit,
        ): AgentMessage.Assistant {
            requests += request
            return remaining.removeFirst()
        }
    }

    private class StallingChild : AgentLlmClient {
        var cancelled = false
        val requests = ArrayList<AgentLlmRequest>()

        override suspend fun stream(
            request: AgentLlmRequest,
            onDelta: suspend (AssistantDelta, AgentMessage.Assistant) -> Unit,
        ): AgentMessage.Assistant {
            requests += request
            return try {
                awaitCancellation()
            } catch (e: kotlinx.coroutines.CancellationException) {
                cancelled = true
                throw e
            }
        }
    }

    private fun answer(text: String) = AgentMessage.Assistant(listOf(ContentBlock.Text(text)))

    private fun calling(vararg calls: ContentBlock.ToolCall) = AgentMessage.Assistant(content = calls.toList(), stopReason = StopReason.TOOL_USE)

    private suspend fun run(tool: AgentTool, vararg args: Pair<String, Any?>): Pair<AgentToolResult, List<String>> {
        val updates = ArrayList<String>()
        val result = tool.execute(ToolCallContext("s1", AgentArgs(mapOf(*args))) { updates += it.text })
        return result to updates
    }

    private val researcher = AgentRole("researcher", "Reads sources.", setOf("echo"), BRIEF)

    @Test
    fun theChildWorksInItsOwnContextAndOnlyItsAnswerComesBack() = runBlocking {
        val child = Child(
            calling(ContentBlock.ToolCall("k1", "echo", """{"text":"look"}""")),
            answer("Found: 42."),
        )
        val subagent = SubagentTool(child, listOf(echo), listOf(researcher))
        assertEquals(listOf("echo", "subagent"), listOf(echo, subagent.tool).map { it.name })

        val (result, updates) = run(subagent.tool, "role" to "researcher", "task" to "What is the answer?")

        assertEquals("Found: 42.", result.text)
        // A context of its own: the task alone, the role's brief, and only the role's tools.
        val first = child.requests[0]
        assertEquals(listOf("What is the answer?"), first.messages.map { (it as AgentMessage.User).text })
        assertTrue(first.systemPrompt.contains("Your role: researcher. $BRIEF"))
        assertEquals(listOf("echo"), first.tools.map { it.name })
        assertEquals(listOf("user", "assistant", "toolResult"), child.requests[1].messages.map { it.role })
        // The card followed its steps and its words.
        assertTrue(updates.toString(), updates.contains("echo..."))
        assertTrue(updates.toString(), updates.last().contains("echo: 4 characters"))
    }

    @Test
    fun aRoleNarrowsTheToolsAndNeverGetsTheSubagentItself() = runBlocking {
        val child = Child(answer("ok"))
        val other = AgentTool("other", "Other", "Another tool", """{"type":"object"}""") { AgentToolResult.text("x") }
        val subagent = SubagentTool(child, listOf(echo, other, subagentStub()), listOf(AgentRole("picky", "Few tools.", setOf("echo", "subagent", "nosuch"), "")))

        run(subagent.tool, "role" to "picky", "task" to "go")

        assertEquals(listOf("echo"), child.requests.single().tools.map { it.name })
    }

    @Test
    fun theGeneralRoleNeedsNoFileAndHasEveryTool() = runBlocking {
        val child = Child(answer("fine"))
        val other = AgentTool("other", "Other", "Another tool", """{"type":"object"}""") { AgentToolResult.text("x") }

        val (result, _) = run(SubagentTool(child, listOf(echo, other), emptyList()).tool, "role" to "general", "task" to "anything")

        assertEquals("fine", result.text)
        assertEquals(listOf("echo", "other"), child.requests.single().tools.map { it.name })
        assertFalse(child.requests.single().systemPrompt.contains("Your role"))
    }

    @Test
    fun theSubagentStartsFromTheAgentsOwnPromptHoweverItWasWritten() = runBlocking {
        val child = Child(answer("fine"))
        val subagent = SubagentTool(child, listOf(echo), listOf(researcher), prompt = { "  You are Jarvis.\n " })

        run(subagent.tool, "role" to "researcher", "task" to "look")

        // Its own text first, then what the app keeps and its role.
        val prompt = child.requests.single().systemPrompt
        assertTrue(prompt.startsWith("You are Jarvis.\n\nFrom the app:\n"))
        assertFalse(prompt.contains("helpful assistant"))
        assertTrue(prompt.contains("Your role: researcher. $BRIEF"))
    }

    @Test
    fun anUnknownRoleOrAnEmptyTaskIsRefusedBeforeAnyRequest() = runBlocking {
        val child = Child(answer("never"))
        val tool = SubagentTool(child, listOf(echo), listOf(researcher)).tool

        val unknown = assertThrows(IllegalArgumentException::class.java) {
            runBlocking { run(tool, "role" to "plumber", "task" to "fix the sink") }
        }
        assertEquals("There is no subagent named \"plumber\". Available: general, researcher", unknown.message)
        assertThrows(IllegalArgumentException::class.java) { runBlocking { run(tool, "role" to "general", "task" to "  ") } }

        assertTrue(child.requests.isEmpty())
    }

    @Test
    fun aChildThatKeepsWorkingEndsAtItsOwnTurnLimit() = runBlocking {
        val child = Child(
            *(1..5).map { calling(ContentBlock.ToolCall("k$it", "echo", """{"text":"again"}""")) }.toTypedArray(),
            answer("That is all I could check."),
        )
        val tool = SubagentTool(child, listOf(echo), emptyList()).tool

        val (result, _) = run(tool, "role" to "general", "task" to "keep going")

        assertEquals(SubagentTool.MAX_TURNS, child.requests.size)
        assertTrue(child.requests[SubagentTool.MAX_TURNS - 2].tools.isNotEmpty())
        // Its last turn has no tools, so it has to answer.
        assertTrue(child.requests.last().tools.isEmpty())
        assertEquals("That is all I could check.", result.text)
    }

    @Test
    fun aChildThatFailsReportsWhy() {
        val child = Child(AgentMessage.Assistant(stopReason = StopReason.ERROR, errorMessage = "engine gone"))
        val tool = SubagentTool(child, listOf(echo), emptyList()).tool

        val error = assertThrows(IllegalStateException::class.java) {
            runBlocking { run(tool, "role" to "general", "task" to "go") }
        }

        assertEquals("The subagent failed: engine gone", error.message)
    }

    @Test
    fun theDescriptionAndSchemaOfferTheRoles() {
        val tool = SubagentTool(Child(answer("x")), listOf(echo), listOf(researcher)).tool

        assertTrue(tool.description, tool.description.contains("Roles:\n- general: General-purpose assistant for any kind of task.\n- researcher: Reads sources."))
        val role = (tool.schema["properties"] as Map<*, *>)["role"] as Map<*, *>
        assertEquals(listOf("general", "researcher"), role["enum"])
    }

    @Test
    fun cancellingTheCallStopsTheChildToo() = runBlocking {
        val child = StallingChild()
        val tool = SubagentTool(child, listOf(echo), emptyList()).tool
        val job = launch {
            tool.execute(ToolCallContext("s1", AgentArgs(mapOf("role" to "general", "task" to "wait"))) {})
        }
        withTimeout(5_000) { while (child.requests.isEmpty()) kotlinx.coroutines.delay(10) }

        job.cancelAndJoin()

        assertTrue(child.cancelled)
    }

    private fun subagentStub(): AgentTool =
        AgentTool(SubagentTool.NAME, "Stub", "A subagent slot that must never reach a child", """{"type":"object"}""") { AgentToolResult.text("x") }
}
