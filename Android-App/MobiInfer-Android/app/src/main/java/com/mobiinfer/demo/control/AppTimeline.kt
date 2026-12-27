package com.mobiinfer.demo.control

import android.app.ActivityManager
import android.app.Application
import android.app.ApplicationExitInfo
import android.os.Build
import com.mobiinfer.demo.ImageLocalApiController
import com.mobiinfer.demo.LlamaEngine
import com.mobiinfer.demo.LlamaState
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/** The only durable inspection data. Fixed event types and numbers, no chat or process identifiers. */
internal object AppTimeline {
    enum class Kind { start, resumed, paused, trim, low_memory, local_api, image_api, image_busy,
        control, loading, ready, unloading, engine_error, exit_low_memory, exit_crash, exit_anr, exit_other }
    private data class Entry(val at: Long, val kind: Kind, val value: Int?)
    @OptIn(ExperimentalCoroutinesApi::class)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))
    private val entries = mutableListOf<Entry>()
    private const val CAP = 64
    private var saving = false
    private var file: File? = null

    fun install(app: Application) {
        note(Kind.start)
        scope.launch {
            val target = File(app.noBackupFilesDir, "inspector-v1")
            val previous = runCatching { target.readLines().takeLast(CAP).mapNotNull { line ->
                val fields = line.split(' ')
                val at = fields.firstOrNull()?.toLongOrNull() ?: return@mapNotNull null
                val kind = Kind.entries.find { it.name == fields.getOrNull(1) } ?: return@mapNotNull null
                Entry(at, kind, fields.getOrNull(2)?.toIntOrNull())
            } }.getOrDefault(emptyList())
            val exits = if (Build.VERSION.SDK_INT >= 30) runCatching {
                app.getSystemService(ActivityManager::class.java).getHistoricalProcessExitReasons(null, 0, 6)
                    .filter { it.processName == app.packageName }.map {
                        val kind = when (it.reason) {
                            ApplicationExitInfo.REASON_LOW_MEMORY -> Kind.exit_low_memory
                            ApplicationExitInfo.REASON_CRASH, ApplicationExitInfo.REASON_CRASH_NATIVE -> Kind.exit_crash
                            ApplicationExitInfo.REASON_ANR -> Kind.exit_anr
                            else -> Kind.exit_other
                        }
                        Entry(it.timestamp, kind, it.reason)
                    }
            }.getOrDefault(emptyList()) else emptyList()
            synchronized(this@AppTimeline) {
                file = target
                val merged = (previous + exits + entries).distinct().sortedBy { it.at }.takeLast(CAP)
                entries.clear()
                entries.addAll(merged)
                save()
            }
        }
        scope.launch {
            ControlController.info.map { it.running }.distinctUntilChanged().collect { flag(Kind.control, it) }
        }
        scope.launch {
            ImageLocalApiController.runningInfoFlow.map { it.running }.distinctUntilChanged().collect { flag(Kind.image_api, it) }
        }
        scope.launch {
            ImageLocalApiController.runningInfoFlow.map { it.busy }.distinctUntilChanged().collect { flag(Kind.image_busy, it) }
        }
        scope.launch {
            LlamaEngine.instances.collectLatest { engine ->
                var loading = false
                engine?.state?.collect { state ->
                    when (state) {
                        LlamaState.LoadingModel -> {
                            loading = true
                            note(Kind.loading)
                        }
                        LlamaState.ModelReady -> if (loading) {
                            loading = false
                            note(Kind.ready)
                        }
                        LlamaState.UnloadingModel -> note(Kind.unloading)
                        is LlamaState.Error -> note(Kind.engine_error)
                        else -> Unit
                    }
                }
            }
        }
        scope.launch {
            LlamaEngine.instances.collectLatest { engine ->
                engine?.localApiRunningInfoFlow?.map { it.isRunning }?.distinctUntilChanged()?.collect { flag(Kind.local_api, it) }
            }
        }
    }

    private fun flag(kind: Kind, active: Boolean) = note(kind, if (active) 1 else 0)

    @Synchronized fun note(kind: Kind, value: Int? = null) {
        if (entries.size >= CAP) entries.removeAt(0)
        entries.add(Entry(System.currentTimeMillis(), kind, value))
        save()
    }

    // Coalesce bursts. UI and engine callbacks never touch storage.
    private fun save() {
        val target = file ?: return
        if (saving) return
        saving = true
        scope.launch {
            delay(250)
            val lines = synchronized(this@AppTimeline) {
                saving = false
                entries.joinToString("\n") { "${it.at} ${it.kind} ${it.value ?: ""}" }
            }
            runCatching { target.writeText(lines) }
        }
    }

    @Synchronized fun read(limit: Int): Map<String, Any> = mapOf(
        "events" to entries.takeLast(limit.coerceIn(1, CAP)).map {
            buildMap<String, Any> {
                put("atMs", it.at)
                put("event", it.kind.name)
                it.value?.let { n -> put("value", n) }
            }
        },
    )
}
