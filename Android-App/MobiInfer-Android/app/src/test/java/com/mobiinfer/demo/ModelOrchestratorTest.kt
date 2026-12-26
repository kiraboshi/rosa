package com.mobiinfer.demo

import com.mobiinfer.demo.agent.AppEvent
import com.mobiinfer.demo.agent.decision.Classifier
import com.mobiinfer.demo.agent.decision.DecisionEngine
import com.mobiinfer.demo.agent.decision.DecisionLedger
import com.mobiinfer.demo.agent.decision.DecisionStore
import com.mobiinfer.demo.agent.decision.DedicatedDecisionClassifier
import com.mobiinfer.demo.agent.decision.Verdict
import com.mobiinfer.demo.agent.device.FakePreferences
import com.mobiinfer.demo.agent.extend.AuditLog
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class ModelOrchestratorTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class FakeSlotDriver : ModelOrchestrator.SlotDriver {
        val nextHandle = AtomicLong(100L)
        val opened = CopyOnWriteArrayList<OpenCall>()
        val closed = CopyOnWriteArrayList<Long>()
        val reservedHistory = CopyOnWriteArrayList<Int>()
        val primaryPauseCount = AtomicInteger(0)
        val primaryResumeCount = AtomicInteger(0)
        var failNextOpen = false
        var completionOutput = ModelOrchestrator.AuxCompletionOutput(
            ok = true,
            text = """{"label":"failed","confidence":0.95,"reason":"tool reported 404"}""",
            finishReason = "stop",
            promptTokens = 48,
            genTokens = 18,
            elapsedMs = 120L,
        )

        data class OpenCall(
            val modelPath: String,
            val backendMode: Int,
            val nCtx: Int,
            val nThreads: Int,
            val kvOverridesJson: String?,
        )

        override fun openAuxSlot(
            modelPath: String,
            backendMode: Int,
            nCtx: Int,
            nThreads: Int,
            kvOverridesJson: String?,
        ): Long {
            opened += OpenCall(modelPath, backendMode, nCtx, nThreads, kvOverridesJson)
            if (failNextOpen) {
                failNextOpen = false
                return 0L
            }
            return nextHandle.incrementAndGet()
        }

        override fun runAuxCompletion(
            handle: Long,
            systemPrompt: String,
            userPrompt: String,
            maxTokens: Int,
            temperature: Float,
            enableThinking: Boolean,
        ): ModelOrchestrator.AuxCompletionOutput = completionOutput

        override fun closeAuxSlot(handle: Long): Boolean {
            closed += handle
            return true
        }

        override fun setPrimaryCoResidentReservedMb(reservedMb: Int) {
            reservedHistory += reservedMb
        }

        override suspend fun pausePrimaryForSwap(targetModel: ModelInfo): Boolean {
            primaryPauseCount.incrementAndGet()
            return true
        }

        override suspend fun resumePrimaryAfterSwap() {
            primaryResumeCount.incrementAndGet()
        }
    }

    @Test
    fun lazyDecisionMustFitTheBudgetReservedBeforePrimaryLoad() = runBlocking {
        val driver = FakeSlotDriver()
        val orch = ModelOrchestrator(driver, { DeviceTierProfile(RuntimeBackend.NPU_HEXAGON, 16) },
            ioDispatcher = Dispatchers.Unconfined)
        try {
            val small = requireNotNull(ModelInfo.findModelFor("qwen3-1.7b-decision-q4km", RuntimeBackend.NPU_HEXAGON))
            val large = requireNotNull(ModelInfo.findModelFor("dory2-4b-q4km", RuntimeBackend.NPU_HEXAGON))
            orch.preparePrimaryBudget(10200, null)
            assertNull(orch.ensureResident(ModelRole.DECISION, small, "small"))
            orch.preparePrimaryBudget(10200, small)
            assertEquals(1550, driver.reservedHistory.last())
            assertTrue(driver.opened.isEmpty())
            val slot = requireNotNull(orch.ensureResident(ModelRole.DECISION, small, "small"))
            assertNull(orch.ensureResident(ModelRole.DECISION, large, "large"))
            assertEquals(slot, orch.residentSlot(ModelRole.DECISION))
            orch.preparePrimaryBudget(4000, small)
            assertEquals(listOf(slot.handle), driver.closed.toList())
            assertEquals(0, driver.reservedHistory.last())
            assertNull(orch.ensureResident(ModelRole.DECISION, small, "small"))
            orch.preparePrimaryBudget(null, null)
            assertNotNull(orch.ensureResident(ModelRole.DECISION, large, "large"))
        } finally {
            orch.shutdown()
        }
    }

    @Test
    fun tier1DecisionSlotResidesOnCpuDeductsBudgetAndReplacesCleanly() = runBlocking {
        val driver = FakeSlotDriver()
        val orch = ModelOrchestrator(
            driver = driver,
            deviceProfile = { DeviceTierProfile(RuntimeBackend.NPU_HEXAGON, totalRamGb = 16, lowVmem = false) },
            ioDispatcher = Dispatchers.Unconfined,
        )
        try {
            val qwen17b = requireNotNull(ModelInfo.findModelFor("qwen3-1.7b-decision-q4km", RuntimeBackend.NPU_HEXAGON))
            val dory2 = requireNotNull(ModelInfo.findModelFor("dory2-4b-q4km", RuntimeBackend.NPU_HEXAGON))

            // 1. Load Qwen3-1.7B decision model -> CPU KleidiAI, concurrent with HTP primary.
            val slot1 = requireNotNull(orch.ensureResident(ModelRole.DECISION, qwen17b, "/models/qwen3-1.7b.gguf"))
            assertEquals(RuntimeBackend.CPU, slot1.backend)
            assertEquals(ModelOrchestrator.AUX_BACKEND_CPU, driver.opened.last().backendMode)
            assertNull(driver.opened.last().kvOverridesJson)
            assertTrue(orch.canRunConcurrentlyWithPrimary(ModelRole.DECISION))
            assertEquals(1550, orch.snapshot().totalCoResidentReservedMb)
            assertEquals(1550, driver.reservedHistory.last())

            // 2. Idempotent re-call does not re-open.
            val slot1Again = orch.ensureResident(ModelRole.DECISION, qwen17b, "/models/qwen3-1.7b.gguf")
            assertEquals(slot1.handle, slot1Again?.handle)
            assertEquals(1, driver.opened.size)

            // 3. Switch Decision role to Dory 2.0 4B -> closes previous handle and applies k=1 last_loop KV override.
            val slot2 = requireNotNull(orch.ensureResident(ModelRole.DECISION, dory2, "/models/dory2-4b.gguf"))
            assertEquals(listOf(slot1.handle), driver.closed.toList())
            assertEquals(1, slot2.loopCount)
            assertEquals(
                """{"dory2.num_loops":1,"dory2.recurrent_kv_cache_mode":"last_loop"}""",
                driver.opened.last().kvOverridesJson,
            )
            assertEquals(3100, orch.snapshot().totalCoResidentReservedMb)

            // 4. Release restores co-resident reserve to 0.
            assertTrue(orch.releaseResident(ModelRole.DECISION))
            assertFalse(orch.canRunConcurrentlyWithPrimary(ModelRole.DECISION))
            assertEquals(0, driver.reservedHistory.last())
        } finally {
            orch.shutdown()
        }
    }

    @Test
    fun tier3SwapQueueCoalescesSameModelTasksAndRespectsPriority() = runBlocking {
        val driver = FakeSlotDriver()
        val orch = ModelOrchestrator(
            driver = driver,
            deviceProfile = { DeviceTierProfile(RuntimeBackend.NPU_HEXAGON, totalRamGb = 16, lowVmem = false) },
            ioDispatcher = Dispatchers.Unconfined,
        )
        try {
            val mossQ4 = requireNotNull(ModelInfo.findModelFor("sd-moss-image-q4", RuntimeBackend.NPU_HEXAGON))
            val mossFp16 = requireNotNull(ModelInfo.findModelFor("sd-moss-image-fp16", RuntimeBackend.NPU_HEXAGON))

            val gate = CompletableDeferred<Unit>()
            val order = CopyOnWriteArrayList<String>()

            // First task starts draining and blocks on `gate` so tasks 2..4 queue behind it.
            val t1 = async {
                orch.submitQueuedSwap(ModelRole.IMAGE, mossQ4, ModelOrchestrator.Priority.INTERACTIVE) {
                    order += "q4-1"
                    gate.await()
                    "r1"
                }
            }
            // Wait until worker has paused primary and started t1.
            withTimeout(5_000) {
                while (order.isEmpty()) delay(5)
            }
            val t2 = async {
                orch.submitQueuedSwap(ModelRole.IMAGE, mossFp16, ModelOrchestrator.Priority.BACKGROUND) {
                    order += "fp16-1"
                    "r2"
                }
            }
            val t3 = async {
                orch.submitQueuedSwap(ModelRole.IMAGE, mossQ4, ModelOrchestrator.Priority.INTERACTIVE) {
                    order += "q4-2"
                    "r3"
                }
            }
            val t4 = async {
                orch.submitQueuedSwap(ModelRole.IMAGE, mossQ4, ModelOrchestrator.Priority.URGENT) {
                    order += "q4-urgent"
                    "r4"
                }
            }
            withTimeout(5_000) {
                while (orch.snapshot().queuedSwapTasks < 3) delay(5)
            }
            gate.complete(Unit)

            assertEquals("r1", t1.await())
            assertEquals("r2", t2.await())
            assertEquals("r3", t3.await())
            assertEquals("r4", t4.await())

            // q4-urgent + q4-2 coalesce onto the already-active mossQ4 window (zero extra swap!),
            // then a single swap runs mossFp16, totaling only 2 model transitions for 4 jobs.
            assertEquals(listOf("q4-1", "q4-urgent", "q4-2", "fp16-1"), order.toList())
            assertEquals(2, orch.swapTransitions())
            assertEquals(1, driver.primaryPauseCount.get())
            assertEquals(1, driver.primaryResumeCount.get())
        } finally {
            orch.shutdown()
        }
    }

    @Test
    fun dedicatedDecisionClassifierRunsConcurrentlyMidAgentRunAndFallsBackWhenUnavailable() = runBlocking {
        val driver = FakeSlotDriver()
        val orch = ModelOrchestrator(
            driver = driver,
            deviceProfile = { DeviceTierProfile(RuntimeBackend.NPU_HEXAGON, totalRamGb = 16, lowVmem = false) },
            ioDispatcher = Dispatchers.Unconfined,
        )
        val scope = CoroutineScope(Job() + Dispatchers.Default)
        try {
            val qwen17b = requireNotNull(ModelInfo.findModelFor("qwen3-1.7b-decision-q4km", RuntimeBackend.NPU_HEXAGON))
            assertNotNull(orch.ensureResident(ModelRole.DECISION, qwen17b, "/models/qwen3-1.7b.gguf"))

            val events = MutableSharedFlow<AppEvent>(extraBufferCapacity = 32)
            val fallbackUsed = AtomicInteger(0)
            val dedicated = DedicatedDecisionClassifier(
                ensureResident = { orch.residentSlot(ModelRole.DECISION) != null },
                runResident = { sys, usr, maxTok ->
                    orch.runResidentCompletion(ModelRole.DECISION, sys, usr, maxTok)
                },
                fallback = Classifier { _, _ ->
                    fallbackUsed.incrementAndGet()
                    Verdict.Decided("fine", 0.9, "fallback")
                },
            )
            val rule = DecisionStore.Rule(
                name = "mid-run-error",
                description = "Catch tool failure immediately while agent is running.",
                on = listOf(AppEvent.KIND_TOOL_FINISHED),
                filter = DecisionStore.Filter("/404/"),
                labels = listOf("failed", "fine"),
                confidence = 0.8,
                classifier = DecisionStore.LOCAL,
                actions = mapOf("failed" to DecisionStore.Action(DecisionStore.Action.LOG, "caught: {event}")),
                guidance = "failed: tool errored.",
            )
            val prefs = FakePreferences()
            val ledger = DecisionLedger(prefs) { "2026-12-26" }.apply { setEnabled(rule.name, true) }
            val audit = AuditLog(File(tempFolder.root, "decision-concurrent-audit.jsonl"))
            val logs = CopyOnWriteArrayList<String>()
            val actions = object : DecisionEngine.Actions {
                override suspend fun notify(title: String, text: String) = ""
                override suspend fun prompt(text: String) = ""
                override suspend fun steer(text: String) = ""
                override suspend fun tool(name: String, args: Map<String, Any?>) = ""
                override fun log(text: String) {
                    logs += text
                }
            }
            val collectors = events.subscriptionCount.value + 1
            val engine = DecisionEngine(
                events = events,
                rules = { listOf(rule) },
                classifier = { dedicated },
                remote = { false },
                canRunConcurrently = { orch.canRunConcurrentlyWithPrimary(ModelRole.DECISION) },
                leave = { true },
                allowed = { true },
                actions = actions,
                ledger = ledger,
                audit = audit,
                scope = scope,
                wait = { },
            ).also { it.start() }

            withTimeout(5_000) { events.subscriptionCount.first { it >= collectors } }

            // Start an active agent run and emit a failing tool event WITHOUT emitting RunFinished.
            events.emit(AppEvent.RunStarted("chat-1", false))
            events.emit(AppEvent.ToolFinished("fetch_url", false, "HTTP 404", "chat-1", false))

            // Because Tier 1 Decision is CPU-resident, DecisionEngine fires mid-run without holding!
            withTimeout(5_000) {
                while (logs.isEmpty()) delay(10)
            }
            assertEquals(1, logs.size)
            assertEquals(0, fallbackUsed.get())

            // If resident slot is released, DedicatedDecisionClassifier falls back cleanly.
            orch.releaseResident(ModelRole.DECISION)
            val trial = engine.tryRule(rule, AppEvent.KIND_TOOL_FINISHED, "HTTP 404", byUser = true)
            assertEquals("fine", (trial.verdict as Verdict.Decided).label)
            assertEquals(1, fallbackUsed.get())
        } finally {
            scope.cancel()
            orch.shutdown()
        }
    }
}
