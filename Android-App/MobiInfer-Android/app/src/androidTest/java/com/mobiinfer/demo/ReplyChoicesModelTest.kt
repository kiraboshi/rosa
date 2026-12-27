package com.mobiinfer.demo

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.mobiinfer.demo.agent.AgentLlmClient
import com.mobiinfer.demo.agent.AgentMessage
import com.mobiinfer.demo.agent.AgentRuntime
import com.mobiinfer.demo.agent.ContentBlock
import com.mobiinfer.demo.agent.StopReason
import com.mobiinfer.demo.agent.decision.Classifier
import com.mobiinfer.demo.agent.decision.DedicatedDecisionClassifier
import com.mobiinfer.demo.agent.decision.ReplyChoices
import com.mobiinfer.demo.agent.decision.Verdict
import com.mobiinfer.demo.agent.userMessage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Pass -e replyModel <installed model id>. Only the primary chat reply is scripted. */
@RunWith(AndroidJUnit4::class)
class ReplyChoicesModelTest {
    private data class Case(
        val name: String, val answer: String, val expected: List<String>? = null,
        val judge: Boolean = expected != null, val stop: StopReason = StopReason.STOP,
    )

    @Test fun choicesAfterInference() = runBlocking {
        val id = InstrumentationRegistry.getArguments().getString("replyModel")
        assumeTrue("Pass replyModel to run with installed weights", !id.isNullOrBlank())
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
            Case("train", "Both trains are direct. Would you prefer the earlier arrival or the cheaper fare?",
                listOf("the earlier arrival", "the cheaper fare")),
            Case("long", "Background information. ".repeat(160) + "\n\nShould I show the full patch or just the diff?",
                listOf("show the full patch", "just the diff")),
            Case("offer", "I can draft a reply or summarize the conversation.",
                listOf("draft a reply", "summarize the conversation")),
            Case("wrapped", "If you’d like, I can look for hotels\nor compare train fares.",
                listOf("look for hotels", "compare train fares")),
            Case("formats", "Choose a PDF, a spreadsheet, or a slide deck.",
                listOf("a PDF", "a spreadsheet", "a slide deck")),
            Case("commas", "Would you prefer a short, simple summary or a detailed, technical explanation?",
                listOf("a short, simple summary", "a detailed, technical explanation")),
            Case("steps", "Which would you prefer?\n1. Walk to the station\n2. Take a taxi\n3. Wait for the bus",
                listOf("Walk to the station", "Take a taxi", "Wait for the bus")),
            Case("follow-up", "I can compare prices or check reviews. Which would you prefer?",
                listOf("compare prices", "check reviews")),
            Case("de", "Möchtest du eine Karte oder eine Wegbeschreibung?", listOf("eine Karte", "eine Wegbeschreibung")),
            Case("zh", "你想要简短摘要还是详细说明？", listOf("简短摘要", "详细说明")),
            Case("explanation", "The train may be delayed or cancelled."),
            Case("fact", "I can run on the CPU or the GPU.", judge = true),
            Case("question", "What city are you leaving from?"),
            Case("earlier", "Would you prefer tea or coffee?\n\nThere is no need to decide yet."),
            Case("code", "Examples\n```text\nDo you prefer red or blue?\n```"),
            Case("truncated", "Should I send a letter or an email?", stop = StopReason.LENGTH),
            Case("cancelled", "Should I send a letter or an email?", stop = StopReason.ABORTED),
        )
        val failures = mutableListOf<String>()
        try {
            val slot = checkNotNull(orch.ensureResident(role, model, path))
            Log.i(TAG, "Loaded ${slot.model.id} on ${slot.backend}")
            for (case in cases) {
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                var calls = 0
                var elapsed = 0L
                var verdict: Verdict? = null
                val classifier = DedicatedDecisionClassifier(
                    ensureResident = { orch.residentSlot(role) != null },
                    runResident = { system, input, limit ->
                        calls++
                        orch.runResidentCompletion(role, system, input, limit).also { elapsed = it.elapsedMs }
                    },
                    fallback = Classifier { _, _ -> error("Decision slot unavailable") },
                )
                val choices = ReplyChoices(
                    scope, Classifier { rule, events -> classifier.judge(rule, events).also { verdict = it } },
                    enabled = { true },
                )
                val llm = AgentLlmClient { _, _ ->
                    AgentMessage.Assistant(listOf(ContentBlock.Text(case.answer)), stopReason = case.stop)
                }
                val runtime = AgentRuntime(llm, scope, { emptyList() }, { "Help the user." })
                runtime.replyChoices = choices
                try {
                    check(runtime.start(emptyList(), userMessage("What are my options?"), "chat"))
                    withTimeout(60_000L) {
                        val parent = scope.coroutineContext[Job]!!
                        while (parent.children.any()) parent.children.toList().joinAll()
                    }
                    val offer = choices.offer.value
                    Log.i(TAG, "${case.name} calls=$calls elapsedMs=$elapsed verdict=$verdict choices=${offer?.options?.size}")
                    if (calls != (if (case.judge) 1 else 0) || case.judge && verdict !is Verdict.Decided ||
                        offer?.options != case.expected) failures += "${case.name} got ${offer?.options}, $verdict, $calls calls"
                    if (offer != null) {
                        assertEquals("chat", offer.conversation)
                        assertTrue(choices.consume(offer))
                    }
                } finally {
                    scope.cancel()
                }
            }
        } finally {
            orch.shutdown()
        }
        assertTrue(failures.joinToString(), failures.isEmpty())
    }

    companion object {
        private const val TAG = "RosaChoicesTest"
    }
}
