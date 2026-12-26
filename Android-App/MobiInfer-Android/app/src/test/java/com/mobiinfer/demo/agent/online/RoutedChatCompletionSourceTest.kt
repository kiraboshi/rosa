package com.mobiinfer.demo.agent.online

import com.mobiinfer.demo.LocalServerChatClient
import com.mobiinfer.demo.LocalServerChatClient.ChatCompletionRequest
import com.mobiinfer.demo.LocalServerChatClient.StreamEvent
import com.mobiinfer.demo.agent.AgentMessage
import com.mobiinfer.demo.agent.ChatCompletionSource
import com.mobiinfer.demo.monitor.CallLog
import com.mobiinfer.demo.monitor.DecodeMeter
import com.mobiinfer.demo.monitor.ModelKind
import com.mobiinfer.demo.monitor.ModelRef
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/** Where each call goes, and what happens when the online model cannot answer. */
class RoutedChatCompletionSourceTest {

    /**
     * A source whose stream is fixed: it sends [events], then fails with
     * [failure] where one is set. Where it is given a log, it notes its call
     * there as the phone's own source does.
     */
    private class Scripted(
        private val events: List<StreamEvent>,
        private val failure: Exception? = null,
        private val noted: Pair<CallLog, ModelRef>? = null,
    ) : ChatCompletionSource {
        val asked = ArrayList<ChatCompletionRequest>()

        override fun stream(request: ChatCompletionRequest): Flow<StreamEvent> = flow {
            asked += request
            val timing = noted?.let { it.first.time(it.second) }
            try {
                for (event in events) {
                    timing?.onEvent(event)
                    emit(event)
                }
                failure?.let { throw it }
                timing?.finished(events.filterIsInstance<StreamEvent.Completed>().lastOrNull()?.usage)
            } catch (e: Throwable) {
                timing?.failed()
                throw e
            }
        }
    }

    private val request = ChatCompletionRequest(model = "", messages = listOf(LocalServerChatClient.ChatMessage.User("Hello")))

    private val phone = ModelRef.onDevice("qwen4-35b-a3b")

    private val phoneDone = StreamEvent.Completed(
        finishReason = "stop",
        usage = LocalServerChatClient.ServerUsage(promptTokens = 100, completionTokens = 5, totalTokens = 105),
    )

    private val answered = listOf(StreamEvent.ContentDelta("Hi"), phoneDone)

    private val onlineAnswered = listOf(
        StreamEvent.ReasoningDelta("hmm"),
        StreamEvent.ContentDelta("Hi"),
        StreamEvent.Completed(
            finishReason = "stop",
            usage = LocalServerChatClient.ServerUsage(promptTokens = 100, completionTokens = 5, totalTokens = 105, cachedTokens = 80, reasoningTokens = 3),
        ),
    )

    private var route = ChatRoute.ON_DEVICE

    private val calls = CallLog()

    private val meter = DecodeMeter()

    private var fellBack = 0

    /** The phone's own source, noting its calls in the log the router keeps. */
    private fun onPhone(events: List<StreamEvent>, failure: Exception? = null) = Scripted(events, failure, noted = calls to phone)

    private fun router(
        local: ChatCompletionSource,
        online: ChatCompletionSource,
        agentSession: String? = null,
        localReady: Boolean = true,
        routeFor: (String?) -> ChatRoute = { route },
    ) = RoutedChatCompletionSource(
        local = local,
        online = online,
        route = routeFor,
        agentSession = { agentSession },
        canFallBack = { localReady },
        settings = { OnlineSettings(model = "deepseek-flash") },
        calls = calls,
        meter = meter,
        onFallBack = { fellBack++ },
    )

    @Test
    fun onlinePlainChatBeforeAnyAgentRunNeedsNoLoopbackServer() = runBlocking {
        val local = onPhone(emptyList(), failure = IllegalStateException("The agent harness needs the loopback server"))
        val online = Scripted(answered)
        // The screen has selected Online, but the agent has no active conversation.
        val source = router(local, online, localReady = false) { id ->
            if (id == "plain") ChatRoute.ONLINE else ChatRoute.ON_DEVICE
        }
        val turn = OnlineTurn(source, "plain")

        assertEquals("Hi", turn.stream(request).toList().joinToString(""))
        assertEquals("deepseek-flash", turn.model)
        assertEquals(listOf(request), online.asked)
        assertTrue(local.asked.isEmpty())
    }

    @Test
    fun plainChatAndTheLastAgentSessionUseTheirOwnRoutes() = runBlocking {
        val local = onPhone(answered)
        val online = Scripted(answered)
        val source = router(local, online, agentSession = "previous") { id ->
            if (id == "plain") ChatRoute.ONLINE else ChatRoute.ON_DEVICE
        }
        val turn = OnlineTurn(source, "plain")
        turn.stream(request).toList()
        assertTrue(local.asked.isEmpty())
        assertEquals("deepseek-flash", turn.model)
        source.stream(request).toList()
        assertEquals(1, online.asked.size)
        assertEquals(1, local.asked.size)
    }

    @Test
    fun switchingOffOnlineBeforeCollectionKeepsTheRequestOnDevice() = runBlocking {
        val local = onPhone(answered)
        val online = Scripted(answered)
        route = ChatRoute.ONLINE
        val pending = OnlineTurn(router(local, online), "plain").stream(request)
        route = ChatRoute.ON_DEVICE
        pending.toList()
        assertTrue(online.asked.isEmpty())
        assertEquals(listOf(request), local.asked)
    }

    @Test
    fun withoutLoopbackTheOnlineErrorIsReturnedWithoutTryingThePhone() = runBlocking {
        val local = onPhone(answered)
        val problem = OnlineException("The online model did not answer in time.")
        val online = Scripted(emptyList(), failure = problem)
        route = ChatRoute.ONLINE
        val turn = OnlineTurn(router(local, online, localReady = false), "plain")
        val error = runCatching { turn.stream(request).toList() }.exceptionOrNull()
        assertEquals(problem, error)
        assertTrue(local.asked.isEmpty())
        assertEquals(0, fellBack)
        assertFalse(meter.reading().active)
    }

    @Test
    fun aChatOnThePhoneIsAskedAsBefore() = runBlocking {
        val local = onPhone(answered)
        val online = Scripted(onlineAnswered)

        val events = router(local, online).stream(request).toList()

        assertEquals(answered, events)
        assertTrue(online.asked.isEmpty())
        assertEquals(listOf(request), local.asked)
        // The one call in the log is the phone's, and nothing says the online model was anywhere near it.
        val call = calls.recent().single()
        assertEquals(phone, call.model)
        assertFalse(call.fellBack)
        assertFalse(meter.reading().active)
        assertEquals(0, fellBack)
    }

    @Test
    fun anOnlineChatIsAnsweredThereAndNamed() = runBlocking {
        route = ChatRoute.ONLINE
        val local = onPhone(answered)
        val online = Scripted(onlineAnswered)

        val events = router(local, online).stream(request).toList()

        assertEquals(onlineAnswered.dropLast(1), events.dropLast(1))
        val done = events.last() as StreamEvent.Completed
        assertEquals("deepseek-flash", done.model)
        assertNull(done.note)
        assertTrue(local.asked.isEmpty())
        assertEquals(listOf(request), online.asked)

        // The call is in the log under the online model, with what its server told of it.
        val call = calls.recent().single()
        assertEquals(ModelKind.ONLINE, call.model.kind)
        assertEquals("deepseek-flash", call.model.id)
        assertEquals(100, call.promptTokens)
        assertEquals(5, call.completionTokens)
        assertEquals(80, call.cachedTokens)
        assertEquals(3, call.reasoningTokens)
        assertTrue(call.ok)
        assertFalse(call.fellBack)
        // Counted by the online meter, and by no other.
        assertEquals(5, meter.reading().tokens)
        assertFalse(meter.reading().active)
    }

    @Test
    fun whenTheOnlineModelFailsBeforeItsFirstTokenThePhoneAnswers() = runBlocking {
        route = ChatRoute.ONLINE
        val local = onPhone(answered)
        val online = Scripted(emptyList(), failure = OnlineException("The online model answered HTTP 402: the account has no credit left"))

        val events = router(local, online).stream(request).toList()

        // The whole answer is the phone's, and it says the online model was asked first.
        assertEquals(
            listOf(StreamEvent.ContentDelta("Hi"), phoneDone.copy(note = AgentMessage.NOTE_FELL_BACK)),
            events,
        )
        assertEquals(listOf(request), local.asked)
        assertEquals(listOf(request), online.asked)
        assertEquals(1, fellBack)

        // Two calls in the log: the phone's that stood in, marked as such, and the online one that failed.
        val (stoodIn, failedOnline) = calls.recent()
        assertEquals(phone, stoodIn.model)
        assertTrue(stoodIn.ok)
        assertTrue(stoodIn.fellBack)
        assertEquals(ModelKind.ONLINE, failedOnline.model.kind)
        assertFalse(failedOnline.ok)
        assertTrue(calls.latest.value!!.fellBack)
        assertFalse(meter.reading().active)
    }

    @Test
    fun afterATokenWasShownTheReplyIsNeverMixed() = runBlocking {
        route = ChatRoute.ONLINE
        val local = onPhone(answered)
        val online = Scripted(listOf(StreamEvent.ContentDelta("Hel")), failure = OnlineException("The connection to the online model was lost."))

        val failure = runCatching { router(local, online).stream(request).toList() }.exceptionOrNull()

        // The partial reply is left as it is: the phone is not asked to finish another model's sentence.
        assertEquals("The connection to the online model was lost.", failure?.message)
        assertTrue(local.asked.isEmpty())
        assertEquals(0, fellBack)
        val call = calls.recent().single()
        assertFalse(call.ok)
        assertEquals(ModelKind.ONLINE, call.model.kind)
        assertFalse(meter.reading().active)
    }

    @Test
    fun whenNeitherAnswersBothFailuresAreKept() = runBlocking {
        route = ChatRoute.ONLINE
        val phoneFailure = IOException("the model is not loaded")
        val local = onPhone(emptyList(), failure = phoneFailure)
        val online = Scripted(emptyList(), failure = OnlineException("The online model did not answer in time."))

        val failure = runCatching { router(local, online).stream(request).toList() }.exceptionOrNull()

        // The online failure is the one worth reading; the phone's follows it.
        assertEquals("The online model did not answer in time.", failure?.message)
        assertTrue(failure!!.suppressed.contains(phoneFailure))
        assertEquals(1, fellBack)
        // Neither stood for anything.
        assertTrue(calls.recent().none { it.ok || it.fellBack })
    }

    @Test
    fun theRouteIsReadForEachCall() = runBlocking {
        val local = onPhone(answered)
        val online = Scripted(onlineAnswered)
        val router = router(local, online)

        assertEquals(ChatRoute.ON_DEVICE, router.routeNow())
        router.stream(request).toList()
        route = ChatRoute.ONLINE
        val events = router.stream(request).toList()

        assertEquals(1, local.asked.size)
        assertEquals(1, online.asked.size)
        assertEquals("deepseek-flash", (events.last() as StreamEvent.Completed).model)
    }

    @Test
    fun stoppingTheTurnEndsTheOnlineCall() = runBlocking {
        route = ChatRoute.ONLINE
        val router = router(onPhone(answered), Scripted(onlineAnswered))

        // Whoever collects the stream stops after the first token.
        router.stream(request).take(1).toList()

        assertFalse(meter.reading().active)
        // A call cut short is not one the server finished.
        assertFalse(calls.recent().single().ok)
    }
}
