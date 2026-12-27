package com.mobiinfer.demo.monitor

import android.content.Context
import android.os.Build
import android.os.Debug
import android.os.PowerManager
import android.os.SystemClock
import com.mobiinfer.demo.LlamaEngine
import com.mobiinfer.demo.LlamaState
import com.mobiinfer.demo.LocalApiTelemetrySnapshot
import com.mobiinfer.demo.ModelInfo
import com.mobiinfer.demo.ModelPrefsStore
import com.mobiinfer.demo.ModelStorage
import com.mobiinfer.demo.PrefillProgress
import com.mobiinfer.demo.agent.online.ChatRoute
import com.mobiinfer.demo.agent.online.OnlineSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/** A file of the model on disk; its size is null when it is not there to be measured. */
data class ModelFile(val name: String, val bytes: Long?)

/**
 * The model as loaded: what it is, where it lives, and what the engine was
 * asked for. The expert files are the ones streamed from storage while the
 * model runs; a model without any has all of it in memory.
 */
data class LoadedModel(
    val id: String,
    val name: String,
    val quant: String,
    val backend: String,
    val directory: String,
    val weights: ModelFile?,
    val vision: ModelFile?,
    val experts: ModelFile?,
    val contextSize: Int,
    val requestedContextSize: Int,
    val elasticResize: Boolean?,
    val memoryBudgetMb: Int?,
    val kvPaged: Boolean,
)

/** Memory as the dashboard shows it: what is free on the phone, and what the app itself holds. */
data class MemoryUse(
    /** Free memory on the phone as the engine's telemetry reports it; null when it does not. */
    val availableMb: Long?,
    /** Everything the app has mapped, shared pages counted by share; null when it could not be read. */
    val pssMb: Long?,
    val javaHeapMb: Long,
    val nativeHeapMb: Long,
)

/**
 * What the dashboard shows of the online model: what is set for it, whether
 * the chat on screen goes there, and its stream as the meter reads it. Nothing
 * of the engine's applies to it, so with it the dashboard's figures are its own.
 */
data class OnlineFacts(
    val settings: OnlineSettings,
    val route: ChatRoute,
    val decode: DecodeMeter.Reading,
    /** The online model's call that ended last, if any; it tells the size of the prompt while the next one streams. */
    val last: CallRecord?,
)

/**
 * Everything the dashboard shows about the model, read in one go: the engine's
 * own state as it stands, and what only native knows, polled.
 *
 * All of it is read off the main thread and under no inference lock, so it can
 * go on while the model generates.
 */
class EngineTelemetry(
    context: Context,
    /** The engine read from; the dashboard is made anew when the screen takes another. */
    val engine: LlamaEngine,
    private val ownMemory: OwnMemory = OwnMemory(),
    private val thermal: Thermal = Thermal(context),
    private val clock: () -> Long = { SystemClock.elapsedRealtime() },
) {
    private val appContext: Context = context.applicationContext

    data class Reading(
        val atMs: Long,
        val state: LlamaState,
        /** Null until a model is loaded. */
        val model: LoadedModel?,
        /** Set while a prompt is being read. */
        val prefill: PrefillProgress?,
        val decode: DecodeMeter.Reading,
        /** Null when no model is loaded or native did not answer. */
        val moe: MoeWindowStats?,
        val api: LocalApiTelemetrySnapshot,
        val kvStore: ModelPrefsStore.KvSnapshotStats,
        /** The snapshots on disk, the last used first. */
        val snapshots: List<KvSnapshotEntry>,
        val snapshotDirectory: String,
        val memory: MemoryUse,
        /** How far the phone is from the heat at which Android slows it; null where Android does not say. */
        val thermalHeadroomC: Float? = null,
        /** The online model's side; null until a key is saved for it. */
        val online: OnlineFacts? = null,
        /** The last calls to either model, the newest first; empty where none are logged. */
        val calls: List<CallRecord> = emptyList(),
        val inspector: List<String> = emptyList(),
    )

    /** Size of the expert files, which do not change while the model is loaded. */
    private var expertsBytes: Pair<String, Long?>? = null

    /** The online model's side of the dashboard; asked on every reading, for the chat on screen. */
    var online: (() -> OnlineFacts?)? = null

    /** The log of the calls both models took, the newest first. */
    var calls: (() -> List<CallRecord>)? = null
    var inspector: (() -> List<String>)? = null

    suspend fun read(): Reading = withContext(Dispatchers.IO) {
        val moe = engine.readMoeWindowStats()
        val api = engine.getLocalApiTelemetry()
        Reading(
            atMs = clock(),
            state = engine.state.value,
            model = loadedModel(moe),
            prefill = engine.prefillProgress.value,
            decode = engine.decodeMeter.reading(),
            moe = moe,
            api = api,
            kvStore = engine.readKvSnapshotStats(),
            snapshots = KvSnapshotIndex
                .read(File(LlamaEngine.kvSnapshotDir(appContext), KvSnapshotIndex.FILE_NAME))
                .sortedByDescending { it.lastUsedMs },
            snapshotDirectory = LlamaEngine.kvSnapshotDir(appContext).absolutePath,
            memory = ownMemory.read().copy(availableMb = api.memAvailableMb.takeIf { it >= 0L }),
            thermalHeadroomC = thermal.read(),
            online = online?.invoke(),
            calls = calls?.invoke().orEmpty(),
            inspector = inspector?.invoke().orEmpty(),
        )
    }

    private fun loadedModel(moe: MoeWindowStats?): LoadedModel? {
        val id = LlamaEngine.loadedModelId ?: return null
        val info: ModelInfo = LlamaEngine.resolveLoadedOrSelectedModel(appContext)
        val directory = ModelStorage.modelDirFor(appContext, info)
        return LoadedModel(
            id = id,
            name = info.displayName,
            quant = info.quant,
            backend = LlamaEngine.getLoadedBackendDescription(),
            directory = directory,
            weights = measured(File(directory, info.ggufFileName), info.ggufFileName),
            vision = info.mmprojFileName?.let { measured(File(directory, it), it) },
            experts = info.expertsDirectory?.let { experts(File(directory, it), it, id) },
            contextSize = engine.getLoadedContextSize() ?: 0,
            requestedContextSize = engine.getLoadedRequestedContextSize() ?: 0,
            elasticResize = engine.getLoadedElasticResize(),
            memoryBudgetMb = engine.getLoadedMemoryBudgetMb(),
            kvPaged = moe?.kvPagedActive ?: false,
        )
    }

    private fun measured(file: File, name: String): ModelFile = ModelFile(name, file.length().takeIf { file.isFile })

    private fun experts(dir: File, name: String, modelId: String): ModelFile {
        val cached = expertsBytes
        val bytes = if (cached != null && cached.first == modelId) {
            cached.second
        } else {
            runCatching { dir.walkTopDown().filter { it.isFile }.sumOf { it.length() } }
                .getOrNull()
                .also { expertsBytes = modelId to it }
        }
        return ModelFile(name, bytes)
    }

    /**
     * The app's own memory. Its full size is read from the process's memory
     * map, which is not free, so that is taken every [PSS_EVERY_MS] at most;
     * the two heap figures are cheap and always fresh.
     */
    class OwnMemory(
        private val pssKb: () -> Long = { Debug.getPss().toLong() },
        private val javaHeapBytes: () -> Long = { Runtime.getRuntime().let { it.totalMemory() - it.freeMemory() } },
        private val nativeHeapBytes: () -> Long = { Debug.getNativeHeapAllocatedSize() },
        private val clock: () -> Long = { SystemClock.elapsedRealtime() },
    ) {
        private var pssAt = Long.MIN_VALUE
        private var pssMb: Long? = null

        @Synchronized
        fun read(): MemoryUse {
            val now = clock()
            if (pssAt == Long.MIN_VALUE || now - pssAt >= PSS_EVERY_MS) {
                pssMb = pssKb().takeIf { it > 0L }?.div(1024L)
                pssAt = now
            }
            return MemoryUse(
                availableMb = null,
                pssMb = pssMb,
                javaHeapMb = javaHeapBytes() / BYTES_PER_MB,
                nativeHeapMb = nativeHeapBytes() / BYTES_PER_MB,
            )
        }

        companion object {
            const val PSS_EVERY_MS = 5_000L
            const val BYTES_PER_MB = 1024L * 1024L
        }
    }

    /**
     * How far the phone is, in Celsius, from the heat at which Android begins
     * to slow it. Android takes a moment to answer, so it is asked at most
     * every [THERMAL_EVERY_MS]; where it has nothing to say, that is null.
     */
    class Thermal(
        private val headroom: () -> Float,
        private val clock: () -> Long = { SystemClock.elapsedRealtime() },
    ) {
        private var at = Long.MIN_VALUE
        private var last: Float? = null

        constructor(context: Context) : this(
            headroom = {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    context.getSystemService(PowerManager::class.java)?.getThermalHeadroom(0) ?: Float.NaN
                } else {
                    Float.NaN
                }
            },
        )

        @Synchronized
        fun read(): Float? {
            val now = clock()
            if (at == Long.MIN_VALUE || now - at >= THERMAL_EVERY_MS) {
                last = try {
                    headroom().takeIf { it.isFinite() }
                } catch (_: Exception) {
                    null
                }
                at = now
            }
            return last
        }

        companion object {
            const val THERMAL_EVERY_MS = 5_000L
        }
    }
}
