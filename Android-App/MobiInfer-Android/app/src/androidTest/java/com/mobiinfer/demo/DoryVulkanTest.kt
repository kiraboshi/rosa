package com.mobiinfer.demo

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Uses already-installed GGUFs. No downloads or changes to model selections. */
@RunWith(AndroidJUnit4::class)
class DoryVulkanTest {
    @Test fun residentSlotGeneratesAtEveryLoopCount() = runBlocking {
        val id = "dory2-4b-q4km"
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val model = requireNotNull(ModelInfo.findModelFor(id, RuntimeBackend.CPU))
        assumeTrue("Install $id to test the native slot", LlamaEngine.modelsExist(app, model))
        val engine = LlamaEngine.getInstance(app)
        val state = withTimeout(30_000L) {
            engine.state.first { it !is LlamaState.Uninitialized && it !is LlamaState.Initializing }
        }
        assertEquals(LlamaState.Initialized, state)
        assumeTrue("Requires Vulkan", LlamaEngine.getActiveBackend() == RuntimeBackend.GPU_VULKAN)
        val orch = ModelOrchestrator(
            driver = engine.createOrchestratorDriver(),
            deviceProfile = { DeviceTierProfile(LlamaEngine.getActiveBackend()) },
        )
        val role = ModelRole.DECISION
        val path = LlamaEngine.modelPath(app, model)
        try {
            // Dory expands a single input token into multiple GDN steps. Exercise both
            // graph reservation and real prompt decoding for each supported loop count.
            for (loops in 1..model.maxLoopCount) {
                val slot = checkNotNull(orch.ensureResident(role, model, path, loopCountOverride = loops))
                assertEquals(RuntimeBackend.GPU_VULKAN, slot.backend)
                assertEquals(loops, slot.loopCount)
                assertEquals(slot, orch.ensureResident(role, model, path, loopCountOverride = loops))
                val answer = orch.runResidentCompletion(role, "Answer with just a number.", "What is 2 + 2?", 16)
                assertTrue(answer.error, answer.ok)
                assertTrue("Loop $loops returned ${answer.text}", answer.genTokens > 0 && Regex("""\b4\b""").containsMatchIn(answer.text))
                assertTrue(orch.releaseResident(role))
                assertEquals(0, orch.snapshot().totalCoResidentReservedMb)
            }
        } finally {
            orch.shutdown()
        }
    }
}
