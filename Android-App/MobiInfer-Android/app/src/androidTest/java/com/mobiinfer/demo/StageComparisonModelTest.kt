package com.mobiinfer.demo

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.mobiinfer.demo.agent.ui.StageComparison
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Opt in with -e stageModel <installed decision model id>. No network or chat model. */
@RunWith(AndroidJUnit4::class)
class StageComparisonModelTest {
    @Test fun compareAndUpdateOnDevice() = runBlocking {
        val id = InstrumentationRegistry.getArguments().getString("stageModel")
        assumeTrue(!id.isNullOrBlank())
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val model = requireNotNull(ModelInfo.findModelFor(id, RuntimeBackend.CPU))
        check(model.isDecisionCapable && LlamaEngine.modelsExist(context, model))
        val engine = LlamaEngine.getInstance(context)
        withTimeout(30_000L) { engine.state.first { it == LlamaState.Initialized } }
        val orch = ModelOrchestrator(
            driver = engine.createOrchestratorDriver(),
            deviceProfile = { DeviceTierProfile(LlamaEngine.getActiveBackend()) },
        )
        val role = ModelRole.DECISION
        try {
            checkNotNull(orch.ensureResident(role, model, LlamaEngine.modelPath(context, model)))
            var output = ""
            val generator = StageComparison({ false }, { error("no consent needed") }, { error("no network") }) {
                val answer = orch.runResidentCompletion(role, StageComparison.SYSTEM, it, StageComparison.TOKENS)
                check(answer.ok && answer.finishReason != "length")
                answer.text.also { raw -> output = raw }
            }
            val cases = listOf(
                "The 08:30 train arrives earlier. The 09:15 train saves £12." to listOf("08:30", "09:15"),
                "The 08:30 train costs £44. The 09:15 train costs £32." to listOf("£44", "£32"),
                "Walk takes 25 minutes. Bus takes 10 minutes. Taxi takes 5 minutes." to listOf("Walk", "Bus", "Taxi"),
            )
            val failures = mutableListOf<String>()
            for ((index, case) in cases.withIndex()) {
                val action = if (index == 1) StageComparison.Action.UPDATE else StageComparison.Action.CREATE
                val result = generator.generate(action, case.first)
                if (result == null || result.options.size != case.second.size ||
                    case.second.withIndex().any { (i, value) ->
                        val option = result.options[i]
                        value !in option.title && value !in option.detail
                    }
                ) failures += "Case $index returned $output"
                else assertEquals(StageComparison.Route.LOCAL, result.route)
            }
            assertTrue(failures.joinToString(), failures.isEmpty())
        } finally {
            orch.shutdown()
        }
    }
}
