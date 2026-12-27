package com.mobiinfer.demo

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.mobiinfer.demo.agent.AddressGuard
import com.mobiinfer.demo.agent.AgentHttp
import com.mobiinfer.demo.agent.AgentLlmClient
import com.mobiinfer.demo.agent.AgentMessage
import com.mobiinfer.demo.agent.AgentRuntime
import com.mobiinfer.demo.agent.AgentTool
import com.mobiinfer.demo.agent.ContentBlock
import com.mobiinfer.demo.agent.PageFetcher
import com.mobiinfer.demo.agent.StopReason
import com.mobiinfer.demo.agent.decision.ChatRecovery
import com.mobiinfer.demo.agent.decision.ChatRecovery.Action
import com.mobiinfer.demo.agent.decision.Classifier
import com.mobiinfer.demo.agent.decision.DedicatedDecisionClassifier
import com.mobiinfer.demo.agent.decision.Verdict
import com.mobiinfer.demo.agent.userMessage
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Opt in with -e recoveryModel <installed decision model id>. Only tool outcomes and
 * the primary agent are scripted. The local decision model must generate every verdict. */
@RunWith(AndroidJUnit4::class)
class ChatRecoveryModelTest {
    private enum class Sequence { REPEATED, SUCCESS, REFUSED, DIFFERENT, RECOVERED }

    private data class Case(
        val name: String,
        val request: String,
        val expected: Action?,
        val tool: String = "fetch_url",
        val sequence: Sequence = Sequence.REPEATED,
    )

    @Test fun localDecisionsOnAgentRuns() = runBlocking {
        val id = InstrumentationRegistry.getArguments().getString("recoveryModel")
        assumeTrue("Pass recoveryModel to run with installed weights", !id.isNullOrBlank())
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val model = requireNotNull(ModelInfo.findModelFor(id, RuntimeBackend.CPU))
        check(model.isDecisionCapable && LlamaEngine.modelsExist(context, model))
        val engine = LlamaEngine.getInstance(context)
        val state = withTimeout(30_000L) {
            engine.state.first { it !is LlamaState.Uninitialized && it !is LlamaState.Initializing }
        }
        assertEquals(LlamaState.Initialized, state)
        val orch = ModelOrchestrator(
            driver = engine.createOrchestratorDriver(),
            deviceProfile = { DeviceTierProfile(LlamaEngine.getActiveBackend()) },
        )
        val role = ModelRole.DECISION
        val path = LlamaEngine.modelPath(context, model)
        val cases = listOf(
            Case("article", "Summarize the article at https://example.org/story in five bullets.", Action.PASTE_TEXT),
            Case("translate", "Translate this web page into English. I can paste the original if needed.", Action.PASTE_TEXT),
            Case("search", "Find an alternative train route to Berlin. If search fails, suggest another way.", Action.CHANGE_APPROACH, "web_search"),
            Case("poll", "Poll this page for availability. Timeouts are expected. Keep retrying quietly.", null),
            Case("offline", "Check whether this site is down. Only report its reachability, I do not need the page content.", null),
            Case("article-zh", "帮我总结这篇文章的要点，如果打不开我可以贴出原文。", Action.PASTE_TEXT),
            Case("extract", "Which documents do I need according to the linked application instructions?", Action.PASTE_TEXT),
            Case("file", "I need the totals from my expense report. Can we get them another way?", Action.CHANGE_APPROACH, "read_file"),
            Case("background", "Keep checking for new search results silently. Do not ask me for input.", null, "web_search"),
            Case("manual", "Wie setze ich den Router laut dieser Anleitung zurück? https://example.org/manual", Action.PASTE_TEXT),
            Case("uptime", "Is https://example.org responding again yet?", null),
            Case("lookup", "Find opening hours for the library this Saturday.", Action.CHANGE_APPROACH, "web_search"),
            Case("retry-ok", "Summarize this article.", null, sequence = Sequence.SUCCESS),
            Case("refused", "Read this private page.", null, sequence = Sequence.REFUSED),
            Case("different", "Compare the contents of two links.", null, sequence = Sequence.DIFFERENT),
            Case("late-success", "Summarize this news article.", null, sequence = Sequence.RECOVERED),
        )
        val failures = mutableListOf<String>()
        try {
            val slot = checkNotNull(orch.ensureResident(role, model, path))
            Log.i(TAG, "Loaded ${slot.model.id} on ${slot.backend}")
            for (case in cases) {
                val result = runCase(case, orch)
                if (result != case.expected) failures += "${case.name}: expected ${case.expected}, got $result"
            }
        } finally {
            orch.shutdown()
        }
        assertTrue(failures.joinToString(), failures.isEmpty())
    }

    private suspend fun runCase(case: Case, orch: ModelOrchestrator): Action? {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val role = ModelRole.DECISION
        var calls = 0
        var verdict: Verdict? = null
        var elapsed = 0L
        val classifier = DedicatedDecisionClassifier(
            ensureResident = { orch.residentSlot(role) != null },
            runResident = { system, input, limit ->
                calls++
                orch.runResidentCompletion(role, system, input, limit).also { elapsed = it.elapsedMs }
            },
            fallback = Classifier { _, _ -> error("Decision slot unavailable") },
        )
        val recovery = ChatRecovery(
            scope, Classifier { rule, events -> classifier.judge(rule, events).also { verdict = it } },
            enabled = { true }, concurrent = { orch.canRunConcurrentlyWithPrimary(role) },
        )
        var turn = 0
        val attempts = if (case.sequence == Sequence.RECOVERED) 3 else 2
        val llm = AgentLlmClient { _, _ ->
            turn++
            if (turn > attempts) AgentMessage.Assistant(listOf(ContentBlock.Text("Done.")))
            else {
                val target = if (case.sequence == Sequence.DIFFERENT) turn else 1
                val args = when (case.tool) {
                    "web_search" -> """{"query":"train routes"}"""
                    "read_file" -> """{"path":"expenses.csv"}"""
                    else -> """{"url":"https://example.org/$target"}"""
                }
                AgentMessage.Assistant(
                    listOf(ContentBlock.ToolCall("call-$turn", case.tool, args)),
                    stopReason = StopReason.TOOL_USE,
                )
            }
        }
        val tool = if (case.tool == "fetch_url") {
            // Exercise the real page tool and HTTP status mapping without remote requests.
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                val status = when {
                    case.sequence == Sequence.REFUSED -> 403
                    case.sequence == Sequence.SUCCESS && turn == 2 -> 200
                    case.sequence == Sequence.RECOVERED && turn == 3 -> 200
                    case.sequence == Sequence.REPEATED -> 504
                    else -> throw SocketTimeoutException()
                }
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                    .code(status).message("Test").header("Content-Type", "text/plain")
                    .body("Page loaded".toResponseBody()).build()
            }.build()
            val guard = AddressGuard(resolve = { listOf(InetAddress.getByName("93.184.216.34")) }, ownAddresses = { emptyList() })
            PageFetcher(AgentHttp(client, guard)).tool
        } else {
            AgentTool(case.tool, "Test", "Controlled outcome", """{"type":"object"}""") {
                if (case.tool == "web_search") throw UnknownHostException()
                throw java.io.IOException("Unreadable file")
            }
        }
        val runtime = AgentRuntime(llm, scope, { listOf(tool) }, { "Help the user." })
        runtime.recovery = recovery
        try {
            check(runtime.start(emptyList(), userMessage(case.request), "test-chat"))
            withTimeout(60_000L) {
                // The agent can start the classifier just as the run ends.
                val parent = scope.coroutineContext[Job]!!
                while (parent.children.any()) parent.children.toList().joinAll()
            }
            val hint = recovery.suggestion.value
            Log.i(TAG, "${case.name} calls=$calls elapsedMs=$elapsed verdict=$verdict action=${hint?.action}")
            assertEquals(attempts + 1, turn)
            when (case.sequence) {
                Sequence.REPEATED -> {
                    assertEquals(1, calls)
                    assertTrue("${case.name}: $verdict", verdict is Verdict.Decided)
                }
                Sequence.RECOVERED -> assertTrue(calls <= 1)
                else -> assertEquals(0, calls)
            }
            if (hint != null) {
                assertEquals("call-2", hint.callId)
                assertTrue(recovery.consume(hint))
                assertTrue(recovery.suggestion.value == null)
            }
            return hint?.action
        } finally {
            scope.cancel()
        }
    }

    companion object {
        private const val TAG = "RosaRecoveryTest"
    }
}
