package com.mobiinfer.demo

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.PriorityQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Option D Hybrid-Tiered Multi-Model Orchestrator.
 *
 * Coordinates three residency tiers within the hardware limits of Snapdragon Hexagon HTP
 * (single VTCM / serialized `ggml_hexagon_session`) and mobile RAM (12–16 GB):
 *
 * 1. **Tier 1 (`FAST_RESIDENT`)**: Always-resident lightweight dense model (e.g. Qwen3-1.7B
 *    or Qwen3-0.6B on ARM CPU KleidiAI, or Dory 2.0 4B on 16 GB+ devices) serving
 *    [ModelRole.DECISION] concurrently with zero HTP/VTCM contention.
 * 2. **Tier 2 (`PRIMARY_HEAVY`)**: Primary [ModelRole.GENERAL] model (e.g. Qwen4-35B-A3B
 *    or MiniCPM5-15B-A2.5B on Hexagon HTP) whose memory budget automatically deducts
 *    resident Tier 1 footprints.
 * 3. **Tier 3 (`QUEUED_SWAP`)**: Priority execution queue with **request coalescing** for
 *    heavy specialists ([ModelRole.IMAGE] or secondary heavy models): drains all pending
 *    tasks for the loaded swap model in one residency window before releasing/restoring.
 */
class ModelOrchestrator(
    private val driver: SlotDriver,
    private val deviceProfile: () -> DeviceTierProfile,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    /** Low-level native/runtime bridge implemented by [LlamaEngine] in production and faked in JVM tests. */
    interface SlotDriver {
        fun openAuxSlot(
            modelPath: String,
            backendMode: Int,
            nCtx: Int,
            nThreads: Int,
            kvOverridesJson: String?,
        ): Long

        fun runAuxCompletion(
            handle: Long,
            systemPrompt: String,
            userPrompt: String,
            maxTokens: Int,
            temperature: Float,
            enableThinking: Boolean,
        ): AuxCompletionOutput

        fun closeAuxSlot(handle: Long): Boolean
        fun setPrimaryCoResidentReservedMb(reservedMb: Int)
        suspend fun pausePrimaryForSwap(targetModel: ModelInfo): Boolean = true
        suspend fun resumePrimaryAfterSwap(): Unit = Unit
    }

    data class AuxCompletionOutput(
        val ok: Boolean,
        val text: String = "",
        val finishReason: String = "",
        val error: String = "",
        val promptTokens: Int = 0,
        val genTokens: Int = 0,
        val elapsedMs: Long = 0L,
    )

    data class ResidentSlotInfo(
        val role: ModelRole,
        val model: ModelInfo,
        val handle: Long,
        val backend: RuntimeBackend,
        val reservedRamMb: Int,
        val loopCount: Int,
    )

    data class OrchestratorSnapshot(
        val residentSlots: Map<ModelRole, ResidentSlotInfo>,
        val activeSwapModelId: String?,
        val queuedSwapTasks: Int,
        val totalCoResidentReservedMb: Int,
    )

    enum class Priority(val rank: Int) {
        URGENT(0),
        INTERACTIVE(1),
        BACKGROUND(2),
    }

    private data class QueuedSwapWork(
        val seq: Long,
        val role: ModelRole,
        val model: ModelInfo,
        val priority: Priority,
        val execute: suspend () -> Any?,
        val deferred: CompletableDeferred<Any?>,
    ) : Comparable<QueuedSwapWork> {
        override fun compareTo(other: QueuedSwapWork): Int {
            val p = priority.rank.compareTo(other.priority.rank)
            return if (p != 0) p else seq.compareTo(other.seq)
        }
    }

    private val residentLock = Mutex()
    private val residentSlots = ConcurrentHashMap<ModelRole, ResidentSlotInfo>()
    private var primaryReserveMb: Int? = null

    /** Pin the reserve before native MoE initialization. A running primary cannot be resized. */
    internal suspend fun preparePrimaryBudget(budgetMb: Int?, decision: ModelInfo?) = residentLock.withLock {
        primaryReserveMb = budgetMb?.let { budget ->
            val available = (budget - ModelPrefsStore.MIN_MEMORY_BUDGET_MB).coerceAtLeast(0)
            val current = residentSlots.values.sumOf { it.reservedRamMb }
            val planned = current - (residentSlots[ModelRole.DECISION]?.reservedRamMb ?: 0) +
                (decision?.let { ModelCatalog.estimatedFootprintMb(it) } ?: 0)
            if (current > available) {
                // The budget was reduced between loads. Release the optional slot first.
                residentSlots[ModelRole.DECISION]?.let { slot ->
                    check(withContext(ioDispatcher) { driver.closeAuxSlot(slot.handle) })
                    residentSlots.remove(ModelRole.DECISION)
                }
            }
            val retained = residentSlots.values.sumOf { it.reservedRamMb }
            check(retained <= available) { "Resident slots exceed the primary memory budget" }
            maxOf(retained, planned.takeIf { it <= available } ?: 0)
        }
        syncCoResidentReserveLocked()
    }

    private val swapQueueLock = Any()
    private val swapQueue = PriorityQueue<QueuedSwapWork>()
    private val swapSeq = AtomicLong(0L)
    private var swapWorkerRunning = false
    @Volatile
    private var activeSwapModelId: String? = null
    private val swapLoadCount = AtomicInteger(0)

    /** True when [role] has an active Tier 1 resident slot on CPU/Vulkan that runs concurrently with Tier 2 HTP. */
    fun canRunConcurrentlyWithPrimary(role: ModelRole): Boolean {
        val slot = residentSlots[role] ?: return false
        return !slot.backend.isHexagonNpu
    }

    /** Returns the currently loaded resident slot for [role], or null if not resident. */
    fun residentSlot(role: ModelRole): ResidentSlotInfo? = residentSlots[role]

    /** Number of Tier 3 model swap transitions performed (exposed for diagnostics and tests). */
    fun swapTransitions(): Int = swapLoadCount.get()

    /** Snapshot of resident slots, active swap model, and co-resident RAM reserve. */
    fun snapshot(): OrchestratorSnapshot {
        val slots = residentSlots.toMap()
        val queued = synchronized(swapQueueLock) { swapQueue.size }
        return OrchestratorSnapshot(
            residentSlots = slots,
            activeSwapModelId = activeSwapModelId,
            queuedSwapTasks = queued,
            totalCoResidentReservedMb = slots.values.sumOf { it.reservedRamMb },
        )
    }

    /**
     * Ensures [model] at [modelPath] is loaded in the Tier 1 resident slot for [role].
     *
     * Idempotent when the same model + loop count is already resident. Deducts the slot's
     * estimated footprint from the Tier 2 MoE memory planner via [SlotDriver.setPrimaryCoResidentReservedMb].
     */
    suspend fun ensureResident(
        role: ModelRole,
        model: ModelInfo,
        modelPath: String,
        nCtx: Int = DEFAULT_AUX_CTX,
        nThreads: Int = DEFAULT_AUX_THREADS,
        loopCountOverride: Int? = null,
    ): ResidentSlotInfo? = residentLock.withLock {
        val device = deviceProfile()
        val desiredLoopCount = resolveLoopCount(model, role, loopCountOverride)
        val existing = residentSlots[role]
        if (existing != null && existing.model.id == model.id && existing.loopCount == desiredLoopCount) {
            return@withLock existing
        }

        // A newly installed or larger decision model must wait for the next primary load.
        val footprint = ModelCatalog.estimatedFootprintMb(model)
        val required = residentSlots.values.sumOf { it.reservedRamMb } - (existing?.reservedRamMb ?: 0) + footprint
        if (required > (primaryReserveMb ?: Int.MAX_VALUE)) return@withLock null

        // Release any superseded model bound to the same role before loading the replacement.
        if (existing != null) {
            residentSlots.remove(role)
            withContext(ioDispatcher) { driver.closeAuxSlot(existing.handle) }
            syncCoResidentReserveLocked()
        }

        val execBackend = ModelCatalog.resolveExecutionBackend(model, role, device)
        val backendMode = when (execBackend) {
            RuntimeBackend.CPU -> AUX_BACKEND_CPU
            RuntimeBackend.GPU_VULKAN -> AUX_BACKEND_VULKAN
            RuntimeBackend.NPU_HEXAGON -> AUX_BACKEND_HTP_ARBITED
        }
        val kvOverridesJson = buildKvOverridesJson(model, desiredLoopCount)

        val handle = withContext(ioDispatcher) {
            driver.openAuxSlot(
                modelPath = modelPath,
                backendMode = backendMode,
                nCtx = nCtx,
                nThreads = nThreads,
                kvOverridesJson = kvOverridesJson,
            )
        }
        if (handle <= 0L) {
            syncCoResidentReserveLocked()
            return@withLock null
        }

        val info = ResidentSlotInfo(
            role = role,
            model = model,
            handle = handle,
            backend = execBackend,
            reservedRamMb = footprint,
            loopCount = desiredLoopCount,
        )
        residentSlots[role] = info
        syncCoResidentReserveLocked()
        info
    }

    /**
     * Runs a single isolated completion on the Tier 1 resident slot for [role]
     * (never touches the Tier 2 primary conversation KV cache or HTP session when CPU-pinned).
     */
    suspend fun runResidentCompletion(
        role: ModelRole,
        systemPrompt: String,
        userPrompt: String,
        maxTokens: Int = DEFAULT_DECISION_MAX_TOKENS,
        temperature: Float = 0.0f,
        enableThinking: Boolean = false,
    ): AuxCompletionOutput {
        val slot = residentSlots[role]
            ?: return AuxCompletionOutput(ok = false, finishReason = "error", error = "No resident model loaded for $role")
        return withContext(ioDispatcher) {
            driver.runAuxCompletion(
                handle = slot.handle,
                systemPrompt = systemPrompt,
                userPrompt = userPrompt,
                maxTokens = maxTokens,
                temperature = temperature,
                enableThinking = enableThinking,
            )
        }
    }

    /** Unloads the Tier 1 resident slot for [role] and restores the co-resident RAM reserve. */
    suspend fun releaseResident(role: ModelRole): Boolean = residentLock.withLock {
        val existing = residentSlots.remove(role) ?: return@withLock false
        val closed = withContext(ioDispatcher) { driver.closeAuxSlot(existing.handle) }
        syncCoResidentReserveLocked()
        closed
    }

    /**
     * Enqueues a Tier 3 heavy/swap task (such as [ModelRole.IMAGE] generation or a secondary
     * specialist model) onto the priority swap queue.
     *
     * Pending tasks targeting the same `(role, model.id)` are **coalesced** so they execute
     * back-to-back within a single swap window before returning HTP/RAM to the primary model.
     */
    @Suppress("UNCHECKED_CAST")
    suspend fun <T> submitQueuedSwap(
        role: ModelRole,
        model: ModelInfo,
        priority: Priority = Priority.INTERACTIVE,
        block: suspend () -> T,
    ): T {
        val deferred = CompletableDeferred<Any?>()
        val item = QueuedSwapWork(
            seq = swapSeq.incrementAndGet(),
            role = role,
            model = model,
            priority = priority,
            execute = { block() },
            deferred = deferred,
        )
        val launchWorker = synchronized(swapQueueLock) {
            swapQueue.add(item)
            if (swapWorkerRunning) {
                false
            } else {
                swapWorkerRunning = true
                true
            }
        }
        if (launchWorker) {
            scope.launch { drainSwapQueue() }
        }
        return deferred.await() as T
    }

    private suspend fun drainSwapQueue() {
        var pausedPrimary = false
        try {
            while (true) {
                val head = synchronized(swapQueueLock) { swapQueue.poll() } ?: break
                val batch = ArrayList<QueuedSwapWork>()
                batch += head

                // Coalesce all currently queued tasks targeting the same heavy model to amortize swap cost.
                synchronized(swapQueueLock) {
                    val remaining = ArrayList<QueuedSwapWork>()
                    while (swapQueue.isNotEmpty()) {
                        val next = swapQueue.poll() ?: break
                        if (next.role == head.role && next.model.id == head.model.id) {
                            batch += next
                        } else {
                            remaining += next
                        }
                    }
                    swapQueue.addAll(remaining)
                }

                if (activeSwapModelId != head.model.id) {
                    if (!pausedPrimary) {
                        val ok = runCatching { driver.pausePrimaryForSwap(head.model) }.getOrDefault(false)
                        if (!ok) {
                            val err = IllegalStateException("Could not yield primary model for ${head.model.id}")
                            batch.forEach { it.deferred.completeExceptionally(err) }
                            continue
                        }
                        pausedPrimary = true
                    }
                    activeSwapModelId = head.model.id
                    swapLoadCount.incrementAndGet()
                }

                for (work in batch) {
                    try {
                        work.deferred.complete(work.execute())
                    } catch (t: Throwable) {
                        work.deferred.completeExceptionally(t)
                    }
                }
            }
        } finally {
            activeSwapModelId = null
            if (pausedPrimary) {
                runCatching { driver.resumePrimaryAfterSwap() }
            }
            val restart = synchronized(swapQueueLock) {
                if (swapQueue.isNotEmpty()) {
                    true
                } else {
                    swapWorkerRunning = false
                    false
                }
            }
            if (restart) {
                scope.launch { drainSwapQueue() }
            }
        }
    }

    suspend fun shutdown() {
        residentLock.withLock {
            val all = residentSlots.values.toList()
            residentSlots.clear()
            withContext(ioDispatcher) {
                for (slot in all) {
                    driver.closeAuxSlot(slot.handle)
                }
            }
            driver.setPrimaryCoResidentReservedMb(0)
        }
        scope.cancel()
    }

    private fun syncCoResidentReserveLocked() {
        val reserved = primaryReserveMb ?: residentSlots.values.sumOf { it.reservedRamMb }
        driver.setPrimaryCoResidentReservedMb(reserved)
    }

    companion object {
        const val AUX_BACKEND_CPU = 0
        const val AUX_BACKEND_VULKAN = 1
        const val AUX_BACKEND_HTP_ARBITED = 2

        const val DEFAULT_AUX_CTX = 4096
        const val DEFAULT_AUX_THREADS = 4
        const val DEFAULT_DECISION_MAX_TOKENS = 400

        /**
         * Resolves effective Dory 2.0 loop count: defaults to `1` (fast shallow verdict) when
         * bound to [ModelRole.DECISION], or `model.defaultLoopCount` (`2`) for [ModelRole.GENERAL].
         */
        fun resolveLoopCount(model: ModelInfo, role: ModelRole, override: Int? = null): Int {
            if (!model.isLoopedRecurrent) return 0
            val raw = override ?: if (role == ModelRole.DECISION) 1 else model.defaultLoopCount
            return raw.coerceIn(1, model.maxLoopCount)
        }

        /**
         * Builds a JSON KV-override payload for looped architectures (Dory 2.0), or null for standard models.
         */
        fun buildKvOverridesJson(model: ModelInfo, loopCount: Int): String? {
            if (!model.isLoopedRecurrent || loopCount <= 0) return null
            val kvMode = model.defaultRecurrentKvMode ?: "last_loop"
            return """{"dory2.num_loops":$loopCount,"dory2.recurrent_kv_cache_mode":"$kvMode"}"""
        }
    }
}
