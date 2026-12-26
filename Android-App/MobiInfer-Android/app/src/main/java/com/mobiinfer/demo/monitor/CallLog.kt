package com.mobiinfer.demo.monitor

import android.content.Context
import com.mobiinfer.demo.LocalServerChatClient.ServerUsage
import com.mobiinfer.demo.LocalServerChatClient.StreamEvent
import com.mobiinfer.demo.R
import com.mobiinfer.demo.agent.AgentJson
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.util.Calendar

/** Where a model runs: on the phone, or on the internet. */
enum class ModelKind { ON_DEVICE, ONLINE }

/** A model as the dashboard names it: where it runs, its id, and what is shown for it. */
data class ModelRef(val kind: ModelKind, val id: String, val label: String) {
    companion object {
        fun onDevice(id: String) = ModelRef(ModelKind.ON_DEVICE, id, id)

        fun online(id: String) = ModelRef(ModelKind.ONLINE, id, id)
    }
}

/** One completion, whichever model made it. The tokens are what that model's server reported. */
data class CallRecord(
    val model: ModelRef,
    /** When the call began. */
    val atMs: Long,
    val durationMs: Long,
    /** Until the first token of the answer, reasoning included; null when none came. */
    val firstTokenMs: Long?,
    val promptTokens: Int = 0,
    val completionTokens: Int = 0,
    val cachedTokens: Int = 0,
    val reasoningTokens: Int = 0,
    val ok: Boolean,
    /** The online model failed before its first token, and the phone answered instead. */
    val fellBack: Boolean = false,
) {
    /**
     * How fast the answer came once it started, tokens over the time from the
     * first of them to the end; null when none came or the time cannot be told.
     */
    val tokensPerSecond: Double?
        get() = firstTokenMs?.let { first -> (durationMs - first).takeIf { it > 0L } }?.takeIf { completionTokens > 0 }?.let { completionTokens * 1000.0 / it }
}

/**
 * The last calls to either model, the newest last, as one list where each
 * says which model answered. Kept across restarts so the day can be counted;
 * a record is small, so the file is one line per call.
 */
class CallLog(
    private val file: File? = null,
    private val clock: () -> Long = System::currentTimeMillis,
    private val nano: () -> Long = System::nanoTime,
) {
    private val lock = Any()
    private val records = ArrayDeque<CallRecord>()
    private val _latest = MutableStateFlow<CallRecord?>(null)

    /** The call that ended last, or is the one most recently recorded; null before any. */
    val latest: StateFlow<CallRecord?> = _latest.asStateFlow()

    init {
        file?.takeIf { it.isFile }?.let { keep ->
            runCatching { keep.readLines() }.getOrDefault(emptyList()).mapNotNull(::decode).takeLast(MAX_RECORDS)
                .forEach { records.addLast(it); _latest.value = it }
        }
    }

    fun record(call: CallRecord) {
        synchronized(lock) {
            records.addLast(call)
            while (records.size > MAX_RECORDS) records.removeFirst()
            file?.let { write(call) }
        }
        _latest.value = call
    }

    /** The newest [limit] calls, newest first. */
    fun recent(limit: Int = MAX_RECORDS): List<CallRecord> = synchronized(lock) { records.asReversed().take(limit) }

    /** The calls since local midnight. */
    fun today(now: Long = clock()): List<CallRecord> {
        val start = Calendar.getInstance().apply {
            timeInMillis = now
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
        return synchronized(lock) { records.filter { it.atMs >= start } }
    }

    /**
     * Notes on the newest call, the phone's, that it stood in for the online
     * model: that one could not answer, so the device did. Called right after
     * the phone's call ended, which is when it is the newest.
     */
    fun markFellBack() {
        val noted = synchronized(lock) {
            val last = records.lastOrNull() ?: return
            if (last.model.kind != ModelKind.ON_DEVICE) return
            val marked = last.copy(fellBack = true)
            records.removeLast()
            records.addLast(marked)
            rewrite()
            marked
        }
        _latest.value = noted
    }

    /** Times one call for the log: [Timing.onEvent] for each event, then [Timing.finished] or [Timing.failed]. */
    inner class Timing(val model: ModelRef, private val startedAt: Long = clock(), private val startedNano: Long = nano()) {
        // Written where the stream arrives and read where the call is closed, which may be another thread.
        @Volatile
        private var firstNano: Long? = null

        fun onEvent(event: StreamEvent) {
            if (firstNano == null && event.isToken) firstNano = nano()
        }

        fun finished(usage: ServerUsage?, fellBack: Boolean = false) = record(
            CallRecord(
                model = model,
                atMs = startedAt,
                durationMs = elapsed(),
                firstTokenMs = firstNano?.let { (it - startedNano) / 1_000_000L },
                promptTokens = usage?.promptTokens ?: 0,
                completionTokens = usage?.completionTokens ?: 0,
                cachedTokens = usage?.cachedTokens ?: 0,
                reasoningTokens = usage?.reasoningTokens ?: 0,
                ok = true,
                fellBack = fellBack,
            ),
        )

        fun failed() = record(CallRecord(model, startedAt, elapsed(), null, ok = false))

        private fun elapsed() = (nano() - startedNano) / 1_000_000L
    }

    fun time(model: ModelRef): Timing = Timing(model)

    private val StreamEvent.isToken: Boolean
        get() = this is StreamEvent.ReasoningDelta || this is StreamEvent.ContentDelta || this is StreamEvent.ToolCallDelta

    /** A line is appended; once the file holds twice what is kept, it is written again with what is. */
    private fun write(call: CallRecord) {
        runCatching {
            file?.let { keep ->
                keep.appendText(encode(call) + "\n")
                if (runCatching { keep.readLines() }.getOrDefault(emptyList()).size > MAX_RECORDS * 2) rewrite()
            }
        }
    }

    private fun rewrite() {
        file?.let { keep -> keep.writeText(synchronized(lock) { records }.joinToString("") { encode(it) + "\n" }) }
    }

    private fun encode(call: CallRecord): String = AgentJson.write(
        linkedMapOf(
            "kind" to call.model.kind.name,
            "id" to call.model.id,
            "at" to call.atMs,
            "ms" to call.durationMs,
            "first" to call.firstTokenMs,
            "in" to call.promptTokens,
            "out" to call.completionTokens,
            "cached" to call.cachedTokens,
            "reasoning" to call.reasoningTokens,
            "ok" to call.ok,
            "fellBack" to call.fellBack,
        ),
    )

    private fun decode(line: String): CallRecord? = runCatching {
        val map = AgentJson.parseObject(line)
        CallRecord(
            model = ModelRef(ModelKind.valueOf(map["kind"] as String), map["id"] as String, map["id"] as String),
            atMs = (map["at"] as Number).toLong(),
            durationMs = (map["ms"] as Number).toLong(),
            firstTokenMs = (map["first"] as? Number)?.toLong(),
            promptTokens = (map["in"] as? Number)?.toInt() ?: 0,
            completionTokens = (map["out"] as? Number)?.toInt() ?: 0,
            cachedTokens = (map["cached"] as? Number)?.toInt() ?: 0,
            reasoningTokens = (map["reasoning"] as? Number)?.toInt() ?: 0,
            ok = map["ok"] == true,
            fellBack = map["fellBack"] == true,
        )
    }.getOrNull()

    companion object {
        const val FILE_NAME = "calls.jsonl"

        /** Calls kept, in memory and in the file. */
        const val MAX_RECORDS = 200
    }
}

/**
 * A call as one line of a dashboard list: when, which model took it, its
 * tokens, how fast it answered once it started, how long, and how it went.
 */
fun CallRecord.line(context: Context): String = listOfNotNull(
    MonitorFormat.clock(atMs),
    context.getString(if (model.kind == ModelKind.ONLINE) R.string.engine_call_online else R.string.engine_call_on_device),
    context.getString(R.string.engine_call_tokens, MonitorFormat.count(promptTokens.toLong()), MonitorFormat.count(completionTokens.toLong())),
    tokensPerSecond?.takeIf { it > 0.0 }?.let { MonitorFormat.rate(it) },
    MonitorFormat.seconds(durationMs),
    if (!ok) context.getString(R.string.engine_call_failed) else null,
    // The phone's call that stood in is the one right after the online model's failure.
    if (fellBack) context.getString(R.string.engine_call_stood_in) else null,
).joinToString(" · ")
