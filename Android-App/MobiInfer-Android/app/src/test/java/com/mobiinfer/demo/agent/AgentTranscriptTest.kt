package com.mobiinfer.demo.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class AgentTranscriptTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun newFile(): File = File(tempFolder.root, "conversations/session-1/agent.jsonl")

    private val header = """{"type":"session","version":1,"id":"session-1","timestamp":1700000000000}"""

    private val messages = listOf(
        AgentMessage.User(
            listOf(ContentBlock.Text("what is in this picture?"), ContentBlock.Image("AAAA", "image/png")),
            timestamp = 1_700_000_000_001L,
        ),
        AgentMessage.Assistant(
            content = listOf(
                ContentBlock.Thinking("easy"),
                ContentBlock.Text("Let me work it out."),
                ContentBlock.ToolCall("call_0", "calculator", """{"expression":"2+2","nested":{"a":[1,2]}}"""),
            ),
            stopReason = StopReason.TOOL_USE,
            usage = TokenUsage(120, 14, 134, 32),
            timestamp = 1_700_000_000_002L,
        ),
        AgentMessage.ToolResult("call_0", "calculator", toolResultText("4"), isError = true, timestamp = 1_700_000_000_003L),
        AgentMessage.Assistant(
            content = listOf(ContentBlock.Text("The answer is 4.")),
            stopReason = StopReason.ERROR,
            errorMessage = "the server went away",
            timestamp = 1_700_000_000_004L,
        ),
        AgentMessage.User(listOf(ContentBlock.Text("thanks")), timestamp = 1_700_000_000_005L),
    )

    @Test
    fun messagesRoundTripThroughThePiJsonlFormat() {
        val file = newFile()
        val transcript = AgentTranscript(file)
        transcript.ensureHeader("session-1", 1_700_000_000_000L)
        assertEquals(listOf("1", "2", "3", "4", "5"), messages.map { transcript.append(it) })

        val lines = file.readLines()
        assertEquals(header, lines[0])
        // A plain-text user message is a string; a rich one is an array.
        assertTrue(lines[1], lines[1].contains(""""content":[{"type":"text","text":"what is in this picture?"},{"type":"image","data":"AAAA","mimeType":"image/png"}]"""))
        assertTrue(
            lines[2],
            lines[2].contains(""""parentId":"1","timestamp":1700000000002,"message":{"role":"assistant","content":[{"type":"thinking","thinking":"easy"},{"type":"text","text":"Let me work it out."},{"type":"toolCall","id":"call_0","name":"calculator","arguments":{"expression":"2+2","nested":{"a":[1,2]}}}],"stopReason":"toolUse","usage":{"input":120,"output":14,"total":134,"cached":32},"errorMessage":null,"timestamp":1700000000002}"""),
        )
        assertTrue(lines[3], lines[3].contains(""""role":"toolResult","toolCallId":"call_0","toolName":"calculator","content":[{"type":"text","text":"4"}],"isError":true"""))
        assertTrue(lines[4], lines[4].contains(""""stopReason":"error","usage":null,"errorMessage":"the server went away","timestamp":1700000000004}"""))
        assertTrue(lines[5], lines[5].contains(""""role":"user","content":"thanks","timestamp":1700000000005}"""))

        val reloaded = AgentTranscript(file)
        assertEquals(messages, reloaded.toMessages())
        assertEquals(listOf(null, "1", "2", "3", "4"), reloaded.entries.map { it.parentId })
    }

    @Test
    fun whichModelAnsweredIsKeptWithTheAnswer() {
        val file = newFile()
        val transcript = AgentTranscript(file).also { it.ensureHeader("session-1", 1_700_000_000_000L) }
        transcript.append(AgentMessage.User(listOf(ContentBlock.Text("hello")), timestamp = 1L))
        transcript.append(
            AgentMessage.Assistant(
                content = listOf(ContentBlock.Text("Hello.")),
                stopReason = StopReason.STOP,
                timestamp = 2L,
                model = "deepseek-flash",
            ),
        )
        transcript.append(
            AgentMessage.Assistant(
                content = listOf(ContentBlock.Text("From the phone, then.")),
                stopReason = StopReason.STOP,
                timestamp = 3L,
                note = AgentMessage.NOTE_FELL_BACK,
            ),
        )

        val line = file.readLines()[2]
        val expected = """{"role":"assistant","content":[{"type":"text","text":"Hello."}],"stopReason":"stop","usage":null,"errorMessage":null,"timestamp":2,"model":"deepseek-flash"}"""
        assertTrue(line, line.contains(expected))
        val reloaded = AgentTranscript(file).toMessages().filterIsInstance<AgentMessage.Assistant>()
        assertEquals("deepseek-flash", reloaded[0].model)
        assertEquals(null, reloaded[0].note)
        assertEquals(AgentMessage.NOTE_FELL_BACK, reloaded[1].note)
        assertEquals(null, reloaded[1].model)
    }

    @Test
    fun anAnswerFromBeforeTheModelWasNotedStillLoads() {
        val file = newFile()
        file.parentFile.mkdirs()
        // As an earlier version wrote it: no model, no note.
        file.writeText("""{"type":"session","version":1,"id":"session-1","timestamp":0}""" + "\n" +
            """{"type":"message","id":"1","parentId":null,"timestamp":0,"message":{"role":"assistant","content":[{"type":"text","text":"old"}],"stopReason":"stop","usage":null,"errorMessage":null,"timestamp":0}}""" + "\n")

        val answer = AgentTranscript(file).toMessages().single() as AgentMessage.Assistant
        assertEquals(null, answer.model)
        assertEquals(null, answer.note)
    }

    @Test
    fun theHeaderIsWrittenOnceAndOnlyWhenTheFileHasNone() {
        val file = newFile()
        AgentTranscript(file).ensureHeader("session-1", 1_700_000_000_000L)
        AgentTranscript(file).ensureHeader("other", 2L)

        assertEquals(listOf(header), file.readLines())
    }

    @Test
    fun aTruncatedLastLineIsSkippedAndNotJoinedToTheNextMessage() {
        val file = newFile()
        file.parentFile.mkdirs()
        val good = AgentTranscript(file).also { it.ensureHeader("session-1", 1_700_000_000_000L) }.append(userMessage("first"))
        file.appendText("""{"type":"message","id":"2","parentId":"1","timestamp":0,"message":{"role":"user","con""")
        file.appendText("tent\":\"cut off mid write")

        val reopened = AgentTranscript(file)
        assertEquals(listOf("first"), reopened.toMessages().map { (it as AgentMessage.User).text })
        reopened.ensureHeader("session-1", 9L)
        assertEquals("2", reopened.append(userMessage("second")))

        val afterCrash = AgentTranscript(file)
        assertEquals(listOf("first", "second"), afterCrash.toMessages().map { (it as AgentMessage.User).text })
        assertEquals(listOf(good, "2"), afterCrash.entries.map { it.id })
        assertEquals(listOf(null, good), afterCrash.entries.map { it.parentId })
        assertTrue("header duplicated", file.readLines().count { it == header } == 1)
    }

    @Test
    fun unparsableLinesAreIgnored() {
        val file = newFile()
        file.parentFile.mkdirs()
        file.writeText("$header\nnot json at all\n\n{\"type\":\"unknown\"}\n")

        assertEquals(0, AgentTranscript(file).entries.size)
    }

    @Test
    fun messagesWithoutASessionHeaderAreReported() {
        val file = newFile()
        file.parentFile.mkdirs()
        file.writeText("""{"type":"message","id":"1","parentId":null,"timestamp":0,"message":{"role":"user","content":"orphan"}}""")

        assertThrows(IOException::class.java) { AgentTranscript(file).entries }.let {
            assertTrue(it.message!!.contains("no session header"))
        }
    }
}
