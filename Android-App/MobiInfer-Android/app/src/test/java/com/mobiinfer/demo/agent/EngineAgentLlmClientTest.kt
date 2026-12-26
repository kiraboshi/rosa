package com.mobiinfer.demo.agent

import com.mobiinfer.demo.LocalServerChatClient
import com.mobiinfer.demo.LocalServerChatClient.ChatCompletionRequest
import com.mobiinfer.demo.LocalServerChatClient.ServerUsage
import com.mobiinfer.demo.LocalServerChatClient.StreamEvent
import com.mobiinfer.demo.LocalServerChatClient.ToolCall
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class EngineAgentLlmClientTest {

    private class RecordingSource(private val events: () -> Flow<StreamEvent>) : ChatCompletionSource {
        val requests = ArrayList<ChatCompletionRequest>()
        override fun stream(request: ChatCompletionRequest): Flow<StreamEvent> {
            requests += request
            return events()
        }
    }

    private class Deltas {
        val seen = ArrayList<AssistantDelta>()
        suspend fun onDelta(delta: AssistantDelta, partial: AgentMessage.Assistant) {
            seen += delta
        }
    }

    private val echo = AgentTool("echo", "Echo", "Returns its text", """{"type":"object","required":["text"],"properties":{"text":{"type":"string"}}}""") {
        AgentToolResult.text(args.string("text"))
    }

    @Test
    fun transcriptIsSentAsOpenAiMessagesWithTools() {
        val client = EngineAgentLlmClient(RecordingSource { flowOf() }, "qwen4", { AgentTurnOptions(512, true, 0.3f) })
        val request = AgentLlmRequest(
            systemPrompt = "be brief",
            messages = listOf(
                AgentMessage.User(
                    listOf(ContentBlock.Text("what is this?"), ContentBlock.Image("AAAA", "image/jpeg"))
                ),
                AgentMessage.Assistant(
                    listOf(
                        ContentBlock.Thinking("private reasoning"),
                        ContentBlock.Text("let me look"),
                        ContentBlock.ToolCall("c1", "echo", """{"text":"hi"}"""),
                    )
                ),
                AgentMessage.ToolResult("c1", "echo", toolResultText("hi")),
                AgentMessage.ToolResult("c2", "echo", emptyList()),
            ),
            tools = listOf(echo),
        )

        val body = LocalServerChatClient.serializeChatRequest(
            client.toChatRequest(request, "qwen4", AgentTurnOptions(512, true, 0.3f)),
        )
        fun expect(piece: String) = assertTrue("missing <$piece> in:\n$body", body.contains(piece))

        expect(""""model":"qwen4","stream":true,"mobi_progress":true,"stream_options":{"include_usage":true},"messages":[{"role":"system","content":"be brief"},""")
        expect(""""content":[{"type":"image_url","image_url":{"url":"data:image/jpeg;base64,AAAA"}},{"type":"text","text":"what is this?"}]""")
        // Thinking is never sent back; an assistant turn with tool calls has text or null.
        expect(""""role":"assistant","content":"let me look","tool_calls":[{"id":"c1","type":"function","function":{"name":"echo","arguments":"{\"text\":\"hi\"}"}}]}""")
        expect(""""role":"tool","tool_call_id":"c1","name":"echo","content":"hi"""")
        expect(""""role":"tool","tool_call_id":"c2","name":"echo","content":"(no output)"""")
        expect(""""tools":[{"type":"function","function":{"name":"echo","description":"Returns its text",""")
        expect(""""max_tokens":512""")
        expect(""""chat_template_kwargs":{"enable_thinking":true}""")
        expect(""""temperature":0.3""")
        assertFalse("thinking leaked", body.contains("private reasoning"))
    }

    @Test
    fun noToolsMeansNoToolsFieldAndNoSystemPromptMeansNoSystemMessage() {
        val client = EngineAgentLlmClient(RecordingSource { flowOf() }, "m")
        val request = AgentLlmRequest("", listOf(userMessage("hi")), emptyList())
        val body = LocalServerChatClient.serializeChatRequest(client.toChatRequest(request, "m", AgentTurnOptions()))
        assertTrue(body.startsWith("""{"model":"m","stream":true,"mobi_progress":true,"stream_options":{"include_usage":true},"messages":[{"role":"user","content":"hi"}]}"""))
        assertFalse(body.contains("tools"))
    }

    @Test
    fun structuredToolCallsAreAssembledAndTheFinalListWins() = runBlocking {
        val source = RecordingSource {
            flowOf(
                StreamEvent.ReasoningDelta("hmm"),
                StreamEvent.ContentDelta("looking"),
                StreamEvent.ToolCallDelta(0, id = "call_0", type = "function", name = "echo"),
                StreamEvent.ToolCallDelta(0, argumentsDelta = """{"te"""),
                StreamEvent.ToolCallDelta(0, argumentsDelta = """xt":1}"""),
                StreamEvent.Completed(
                    finishReason = "tool_calls",
                    toolCalls = listOf(ToolCall("call_0", "echo", """{"text":1}""")),
                    usage = ServerUsage(10, 5, 15, 4),
                ),
            )
        }
        val deltas = Deltas()

        val message = EngineAgentLlmClient(source, "m").stream(AgentLlmRequest("s", listOf(userMessage("hi")), listOf(echo)), deltas::onDelta)

        assertEquals(
            listOf(
                ContentBlock.Thinking("hmm"),
                ContentBlock.Text("looking"),
                ContentBlock.ToolCall("call_0", "echo", """{"text":1}"""),
            ),
            message.content,
        )
        assertEquals(StopReason.TOOL_USE, message.stopReason)
        assertEquals(TokenUsage(10, 5, 15, 4), message.usage)
        assertEquals(
            listOf("Thinking", "Text", "ToolCall", "ToolCall", "ToolCall"),
            deltas.seen.map { it::class.simpleName },
        )
    }

    @Test
    fun finishReasonsMapToStopReasons() = runBlocking {
        suspend fun finishWith(reason: String?): StopReason {
            val source = RecordingSource { flowOf(StreamEvent.Completed(finishReason = reason)) }
            val message = EngineAgentLlmClient(source, "m")
                .stream(AgentLlmRequest("s", emptyList(), emptyList()), Deltas()::onDelta)
            return message.stopReason
        }

        assertEquals(StopReason.STOP, finishWith("stop"))
        assertEquals(StopReason.STOP, finishWith(null))
        assertEquals(StopReason.LENGTH, finishWith("length"))
        assertEquals(StopReason.TOOL_USE, finishWith("function_call"))
    }

    @Test
    fun toolCallsWrittenAsTextAreParsedWhenNothingStructuredArrives() = runBlocking {
        val reply = """I'll look.
<tool_call>
{"name": "echo", "arguments": {"text": "hi"}}
</tool_call>
All set."""
        val source = RecordingSource { flowOf(StreamEvent.ContentDelta(reply), StreamEvent.Completed(finishReason = "stop")) }

        val message = EngineAgentLlmClient(source, "m").stream(AgentLlmRequest("s", listOf(userMessage("hi")), listOf(echo)), Deltas()::onDelta)

        assertEquals(StopReason.TOOL_USE, message.stopReason)
        assertEquals(ContentBlock.Text("I'll look.\n\nAll set."), message.content[0])
        assertEquals(ContentBlock.ToolCall("call_text_0", "echo", """{"text":"hi"}"""), message.content[1])
        assertEquals(2, message.content.size)
    }

    @Test
    fun toolCallTextIsLeftAloneWhenItDoesNotParseOrWasCutOff() = runBlocking {
        suspend fun reply(text: String, reason: String = "stop"): AgentMessage.Assistant {
            val source = RecordingSource { flowOf(StreamEvent.ContentDelta(text), StreamEvent.Completed(finishReason = reason)) }
            return EngineAgentLlmClient(source, "m").stream(AgentLlmRequest("s", listOf(userMessage("hi")), listOf(echo)), Deltas()::onDelta)
        }

        val broken = reply("""<tool_call>{"name": "echo", "arguments": </tool_call>""")
        assertEquals(StopReason.STOP, broken.stopReason)
        assertEquals(listOf(ContentBlock.Text("""<tool_call>{"name": "echo", "arguments": </tool_call>""")), broken.content)

        val truncated = reply("""<tool_call>{"name": "echo", "arguments": {"te""", reason = "length")
        assertEquals(StopReason.LENGTH, truncated.stopReason)
        assertTrue(truncated.content.single() is ContentBlock.Text)

        // Without tools on offer the text is never interpreted as a call.
        val plain = EngineAgentLlmClient(RecordingSource {
            flowOf(StreamEvent.ContentDelta("""<tool_call>{"name": "echo", "arguments": {}}</tool_call>"""), StreamEvent.Completed(finishReason = "stop"))
        }, "m").stream(AgentLlmRequest("s", listOf(userMessage("hi")), emptyList()), Deltas()::onDelta)
        assertEquals(StopReason.STOP, plain.stopReason)
        assertTrue(plain.content.single() is ContentBlock.Text)
    }

    @Test
    fun aFailingRequestBecomesAnErrorTurnThatKeepsThePartialText() = runBlocking {
        val source = RecordingSource {
            flow {
                emit(StreamEvent.ContentDelta("half an ans"))
                throw IOException("connection reset")
            }
        }

        val message = EngineAgentLlmClient(source, "m").stream(AgentLlmRequest("s", listOf(userMessage("hi")), emptyList()), Deltas()::onDelta)

        assertEquals(StopReason.ERROR, message.stopReason)
        assertEquals("connection reset", message.errorMessage)
        assertEquals("half an ans", message.text)
        assertNull(message.usage)
    }

    @Test
    fun cancellationIsTheOneExceptionThatPropagates() {
        val source = RecordingSource { flow { throw CancellationException("stop") } }
        assertThrows(CancellationException::class.java) {
            runBlocking {
                EngineAgentLlmClient(source, "m").stream(AgentLlmRequest("s", listOf(userMessage("hi")), emptyList()), Deltas()::onDelta)
            }
        }
    }

    @Test
    fun optionsAreReadForEveryTurn() = runBlocking {
        var turn = 0
        val source = RecordingSource { flowOf(StreamEvent.Completed(finishReason = "stop")) }
        val client = EngineAgentLlmClient(source, "m") { AgentTurnOptions(maxTokens = 100 * ++turn) }
        val request = AgentLlmRequest("s", listOf(userMessage("hi")), emptyList())

        client.stream(request, Deltas()::onDelta)
        client.stream(request, Deltas()::onDelta)

        assertEquals(listOf(100, 200), source.requests.map { it.maxTokens })
    }

    @Test
    fun textParserHandlesStringArgumentsNestedObjectsAndSeveralCalls() {
        val parsed = ToolCallTextParser.parse(
            """before<tool_call>{"name":"a","arguments":"{\"x\":1}"}</tool_call>
            <tool_call>
              {"name": "b", "arguments": {"filter": {"tags": ["q", 2]}, "n": null}}
            </tool_call>after""",
        )
        assertEquals(listOf("a", "b"), parsed.calls.map { it.name })
        assertEquals(listOf("call_text_0", "call_text_1"), parsed.calls.map { it.id })
        assertEquals("""{"x":1}""", parsed.calls[0].arguments)
        assertEquals("""{"filter":{"tags":["q",2]},"n":null}""", parsed.calls[1].arguments)
        assertEquals("before\n            after", parsed.remainingText)

        val none = ToolCallTextParser.parse("no calls here")
        assertEquals("no calls here", none.remainingText)
        assertTrue(none.calls.isEmpty())
    }

    @Test
    fun picturesFromToolsTravelInOneUserTurnRightAfterTheResults() {
        val client = EngineAgentLlmClient(RecordingSource { flowOf() }, "qwen4")
        val note = "[The pictures above came back from the tools the assistant called.]"
        val request = AgentLlmRequest(
            systemPrompt = "",
            messages = listOf(
                userMessage("look"),
                AgentMessage.Assistant(
                    listOf(
                        ContentBlock.Text("taking them"),
                        ContentBlock.ToolCall("p", "take_photo", "{}"),
                        ContentBlock.ToolCall("l", "get_location", "{}"),
                    ),
                    stopReason = StopReason.TOOL_USE,
                ),
                // The order the results come back in is the order they are sent in.
                AgentMessage.ToolResult("l", "get_location", toolResultText("51.5, -0.1")),
                AgentMessage.ToolResult(
                    "p", "take_photo",
                    listOf(ContentBlock.Text("Took a photo."), ContentBlock.Image("PIC1", "image/jpeg")),
                ),
                AgentMessage.Assistant(listOf(ContentBlock.Text("Here."))),
                AgentMessage.Assistant(listOf(ContentBlock.ToolCall("s", "screenshot", "{}")), stopReason = StopReason.TOOL_USE),
                // A picture on its own still says something to the model.
                AgentMessage.ToolResult("s", "screenshot", listOf(ContentBlock.Image("PIC2", "image/png"))),
            ),
            tools = emptyList(),
        )

        val body = LocalServerChatClient.serializeChatRequest(client.toChatRequest(request, "qwen4", AgentTurnOptions()))
        fun expect(piece: String) = assertTrue("missing <$piece> in:\n$body", body.contains(piece))

        expect(""""role":"tool","tool_call_id":"l","name":"get_location","content":"51.5, -0.1"""")
        expect(
            """{"role":"tool","tool_call_id":"p","name":"take_photo","content":"Took a photo."},""" +
                """{"role":"user","content":[{"type":"image_url","image_url":{"url":"data:image/jpeg;base64,PIC1"}},""" +
                """{"type":"text","text":"$note"}]},{"role":"assistant","content":"Here."}""",
        )
        // The last result of all is followed by its picture too, or the model would never see it.
        expect(
            """{"role":"tool","tool_call_id":"s","name":"screenshot","content":"(no output)"},""" +
                """{"role":"user","content":[{"type":"image_url","image_url":{"url":"data:image/png;base64,PIC2"}},""" +
                """{"type":"text","text":"$note"}]}]}""",
        )
        assertEquals(1, Regex("base64,PIC1").findAll(body).count())
    }
}
