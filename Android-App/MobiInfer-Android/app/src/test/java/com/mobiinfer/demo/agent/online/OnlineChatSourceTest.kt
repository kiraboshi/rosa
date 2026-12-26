package com.mobiinfer.demo.agent.online

import com.mobiinfer.demo.LocalServerChatClient
import com.mobiinfer.demo.LocalServerChatClient.ChatCompletionRequest
import com.mobiinfer.demo.LocalServerChatClient.ChatMessage
import com.mobiinfer.demo.LocalServerChatClient.SamplingOptions
import com.mobiinfer.demo.LocalServerChatClient.StreamEvent
import com.mobiinfer.demo.agent.AgentJson
import com.mobiinfer.demo.agent.FakeHttp
import com.mobiinfer.demo.agent.ok
import com.mobiinfer.demo.agent.status
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/** What goes out to the online model, what comes back, and that the key never leaves the request. */
class OnlineChatSourceTest {

    private val key = "sk-test-1234567890abcdef"

    private val settings = OnlineSettings()

    private val request = ChatCompletionRequest(
        model = "",
        messages = listOf(ChatMessage.System("You are a phone assistant."), ChatMessage.User("Hello")),
    )

    private fun bodyOf(request: ChatCompletionRequest, settings: OnlineSettings = this.settings): Map<String, Any?> =
        AgentJson.parseObject(OnlineRequest.body(request, settings))

    @Suppress("UNCHECKED_CAST")
    private fun Map<String, Any?>.map(key: String): Map<String, Any?> = this[key] as Map<String, Any?>

    @Suppress("UNCHECKED_CAST")
    private fun Map<String, Any?>.list(key: String): List<Map<String, Any?>> = this[key] as List<Map<String, Any?>>

    @Test
    fun theBodyIsTheOpenAIShapeInAFixedOrder() {
        // The same fields in the same order every time, so that what the server kept of an earlier request still matches.
        assertEquals(
            """{"model":"deepseek-flash","stream":true,"stream_options":{"include_usage":true},"messages":""" +
                """[{"role":"system","content":"You are a phone assistant."},{"role":"user","content":"Hello"}],""" +
                """"max_tokens":8192,"thinking":{"type":"enabled"},"reasoning_effort":"low"}""",
            OnlineRequest.body(request, settings),
        )
        // Nothing of the phone's own server is in it, whatever the request says.
        val asked = request.copy(sampling = SamplingOptions(temperature = 0.3f, topK = 20, repeatPenalty = 1.1f), maxTokens = 0, toolsRawJson = " ")
        val body = OnlineRequest.body(asked, settings)
        for (phoneOnly in listOf("top_k", "top_p", "repeat_penalty", "mobi", "tools")) {
            assertFalse(phoneOnly, body.contains(phoneOnly))
        }
    }

    @Test
    fun thinkingIsAskedForUntilItIsOff() {
        // While the model thinks, the temperature has no effect and is not sent.
        assertFalse(bodyOf(request).containsKey("temperature"))

        val off = bodyOf(request.copy(sampling = SamplingOptions(temperature = 0.7f)), settings.copy(thinking = Thinking.OFF))
        assertEquals(0.7, off["temperature"] as Double, 1e-9)
        assertFalse(off.containsKey("thinking"))
        assertFalse(off.containsKey("reasoning_effort"))

        val max = bodyOf(request, settings.copy(thinking = Thinking.MAX, maxTokens = 4_096))
        assertEquals("max", max["reasoning_effort"])
        assertEquals(4_096L, max["max_tokens"])
        // A turn's own budget, where one is set, is the one kept.
        assertEquals(1_000L, bodyOf(request.copy(maxTokens = 1_000), settings)["max_tokens"])
    }

    @Test
    fun theReasoningOfEarlierTurnsIsSentBackWithTheirCalls() {
        // With tools offered, DeepSeek refuses a request that leaves out the reasoning of an earlier turn.
        val withTools = request.copy(
            toolsRawJson = """[{"type":"function","function":{"name":"get_time","parameters":{"type":"object"}}}]""",
            messages = listOf(
                ChatMessage.User("What time is it?"),
                ChatMessage.Assistant(
                    content = null,
                    toolCalls = listOf(LocalServerChatClient.ToolCall("call_1", "get_time", "{}")),
                    reasoningContent = "The time is needed.",
                ),
                ChatMessage.Tool("call_1", "12:00"),
                ChatMessage.Assistant(content = "It is noon."),
            ),
        )
        val body = OnlineRequest.body(withTools, settings)
        val messages = bodyOf(withTools).list("messages")
        assertEquals(listOf("user", "assistant", "tool", "assistant"), messages.map { it["role"] })

        val earlier = messages[1]
        assertEquals("The time is needed.", earlier["reasoning_content"])
        val call = earlier.list("tool_calls").single()
        assertEquals("call_1", call["id"])
        assertEquals("get_time", call.map("function")["name"])
        assertEquals("call_1", messages[2]["tool_call_id"])
        // A turn without reasoning has no field for it, and the tools are passed on as they came.
        assertFalse(messages[3].containsKey("reasoning_content"))
        assertTrue(body.contains(""""tools":[{"type":"function","function":{"name":"get_time","""))
    }

    @Test
    fun picturesGoAsImagePartsBeforeTheText() {
        val withPicture = request.copy(
            messages = listOf(ChatMessage.User("What is this?", imageDataUris = listOf("data:image/jpeg;base64,AAAA"))),
        )
        val content = bodyOf(withPicture).list("messages").single()["content"] as List<*>
        assertEquals(
            listOf(
                mapOf("type" to "image_url", "image_url" to mapOf("url" to "data:image/jpeg;base64,AAAA")),
                mapOf("type" to "text", "text" to "What is this?"),
            ),
            content,
        )
        // Text alone is sent as text.
        assertEquals("Hello", bodyOf(request).list("messages")[1]["content"])
    }

    @Test
    fun theKeyTravelsOnlyInTheAuthorizationHeader() {
        val http = OnlineRequest.http(settings.completionsUrl, request, settings, key)
        assertEquals("https://api.deepseek.com/chat/completions", http.url.toString())
        assertEquals("POST", http.method)
        assertEquals("Bearer $key", http.header("Authorization"))
        assertEquals("text/event-stream", http.header("Accept"))
        // The body goes to the same server, but a log of it would show the conversation, not the key.
        val body = okio.Buffer().also { http.body!!.writeTo(it) }.readUtf8()
        assertFalse(body, body.contains(key))
        assertTrue(body.startsWith("""{"model":"deepseek-flash","stream":true,"""))
    }

    @Test
    fun whatWentWrongIsSaidWithoutTheKey() {
        fun said(exception: OnlineException): String {
            val message = exception.message!!
            assertFalse(message, message.contains(key))
            return message
        }

        val refused = said(OnlineException.refused(401, """{"error":{"message":"Authentication Fails, Your key $key is wrong"}}""", key))
        assertEquals("The online model answered HTTP 401: the key was not accepted (Authentication Fails, Your key *** is wrong)", refused)

        assertEquals("The online model answered HTTP 402: the account has no credit left", said(OnlineException.refused(402, "{}", key)))
        assertEquals("The online model answered HTTP 404: there is no such model or endpoint", said(OnlineException.refused(404, "", key)))
        assertEquals("The online model answered HTTP 429: the service is busy just now", said(OnlineException.refused(429, "not json", key)))
        assertEquals("The online model answered HTTP 503: the service failed on its side", said(OnlineException.refused(503, "", key)))
        assertEquals("The online model answered HTTP 418: it was refused", said(OnlineException.refused(418, "", key)))

        assertTrue(said(OnlineException.unreachable(UnknownHostException("api.deepseek.com"), key)).contains("no network, or the endpoint is wrong"))
        // An answer that stopped on the way is told apart from one that never began.
        assertEquals("The online model did not answer in time.", said(OnlineException.unreachable(SocketTimeoutException("timeout"), key)))
        assertEquals("The connection to the online model was lost.", said(OnlineException.unreachable(InterruptedIOException("connection reset $key"), key)))
        assertTrue(said(OnlineException.unreachable(java.io.IOException("reset by peer $key"), key)).endsWith("reset by peer ***"))
    }

    @Test
    fun theStreamIsReadLikeThePhonesOwn() = runBlocking {
        val sse = listOf(
            """data: {"choices":[{"index":0,"delta":{"role":"assistant","reasoning_content":"Thinking "}}]}""",
            "",
            """data: {"choices":[{"index":0,"delta":{"content":"Hello"}}]}""",
            "",
            """data: {"choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"id":"call_1","type":"function","function":{"name":"get_time","arguments":""}}]}}]}""",
            "",
            """data: {"choices":[{"index":0,"delta":{},"finish_reason":"tool_calls"}]}""",
            "",
            // DeepSeek's own usage: what its prefix cache held, and how much of the answer was reasoning.
            """data: {"choices":[],"usage":{"prompt_tokens":1200,"completion_tokens":40,"total_tokens":1240,"prompt_cache_hit_tokens":1024,"prompt_cache_miss_tokens":176,"completion_tokens_details":{"reasoning_tokens":30}}}""",
            "",
            "data: [DONE]",
            "",
        ).joinToString("\n")
        val http = FakeHttp { call -> ok(call, sse, "Content-Type" to "text/event-stream") }

        val events = OnlineChatSource(calls = http, settings = { settings }, key = { key }).stream(request).toList()

        assertEquals("Thinking ", events.filterIsInstance<StreamEvent.ReasoningDelta>().single().text)
        assertEquals("Hello", events.filterIsInstance<StreamEvent.ContentDelta>().single().text)
        val done = events.filterIsInstance<StreamEvent.Completed>().single()
        assertEquals("tool_calls", done.finishReason)
        assertEquals("get_time", done.toolCalls.single().name)
        assertEquals(LocalServerChatClient.ServerUsage(promptTokens = 1200, completionTokens = 40, totalTokens = 1240, cachedTokens = 1024, reasoningTokens = 30), done.usage)
        // No model names the answer yet: the router adds that.
        assertEquals(null, done.model)

        val sent = http.requests.single()
        assertEquals("Bearer $key", sent.header("Authorization"))
        assertEquals("https://api.deepseek.com/chat/completions", sent.url.toString())
    }

    @Test
    fun aRefusalIsReadInASentence() = runBlocking {
        val http = FakeHttp { call -> status(call, 402, """{"error":{"message":"Insufficient Balance, key $key"}}""") }
        val failure = runCatching { OnlineChatSource(calls = http, settings = { settings }, key = { key }).stream(request).toList() }.exceptionOrNull()
        val exception = checkNotNull(failure as? OnlineException) { "An OnlineException was expected, got $failure" }
        assertEquals("The online model answered HTTP 402: the account has no credit left (Insufficient Balance, key ***)", exception.message)
    }

    @Test
    fun withoutAKeyNothingIsAsked() = runBlocking {
        val http = FakeHttp { call -> ok(call, "") }
        val failure = runCatching { OnlineChatSource(calls = http, settings = { settings }, key = { null }).stream(request).toList() }.exceptionOrNull()
        assertEquals("No key is saved for the online model.", (failure as? OnlineException)?.message)
        assertTrue(http.requests.isEmpty())
    }

    @Test
    fun theKeyIsCheckedByListingTheModels() = runBlocking {
        val http = FakeHttp { call -> ok(call, """{"data":[{"id":"deepseek-flash"}]}""") }
        assertEquals(null, OnlineChatSource.check(settings, key, calls = http))
        val sent = http.requests.single()
        assertEquals("GET", sent.method)
        assertEquals("https://api.deepseek.com/models", sent.url.toString())
        assertEquals("Bearer $key", sent.header("Authorization"))

        // A key that is not accepted says so, in the same words a call would.
        val refused = FakeHttp { call -> status(call, 401, "") }
        assertEquals("The online model answered HTTP 401: the key was not accepted", OnlineChatSource.check(settings, key, calls = refused))
        // And a connection that fails.
        val down = FakeHttp { call -> throw UnknownHostException("api.deepseek.com $key") }
        val said = OnlineChatSource.check(settings, key, calls = down)!!
        assertTrue(said, said.contains("could not be reached") && !said.contains(key))
    }

    @Test
    fun anAddressThatIsNotOneIsSaidToBeThat() = runBlocking {
        val http = FakeHttp { call -> ok(call, "{}") }
        val said = OnlineChatSource.check(settings.copy(endpoint = "api.deepseek.com"), key, calls = http)
        assertEquals("The endpoint is not a valid address: it has to start with https://", said)
        assertTrue(http.requests.isEmpty())
        try {
            OnlineRequest.http("api.deepseek.com/chat/completions", request, settings, key)
            fail("An address without a scheme is not one")
        } catch (e: OnlineException) {
            assertEquals("The endpoint is not a valid address: it has to start with https://", e.message)
        }
    }

    @Test
    fun theEndpointLeadsToTheCompletionsPath() {
        assertEquals("https://api.deepseek.com/chat/completions", OnlineSettings().completionsUrl)
        assertEquals("https://api.deepseek.com/chat/completions", settings.copy(endpoint = "https://api.deepseek.com/").completionsUrl)
        assertEquals("https://example.net/v1/chat/completions", settings.copy(endpoint = "https://example.net/v1").completionsUrl)
        // An endpoint that names the path already is left as it is.
        assertEquals("https://example.net/v1/chat/completions", settings.copy(endpoint = "https://example.net/v1/chat/completions").completionsUrl)
    }
}
