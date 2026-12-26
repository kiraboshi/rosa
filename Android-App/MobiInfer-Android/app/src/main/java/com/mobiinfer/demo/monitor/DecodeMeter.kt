package com.mobiinfer.demo.monitor

import com.mobiinfer.demo.LocalServerChatClient
import com.mobiinfer.demo.LocalServerChatClient.StreamEvent

/**
 * Live decode speed and the shape of the model call in progress, counted
 * where the loopback stream hands out its events.
 *
 * Nothing native streams decode speed: the server reports it for a call once
 * the call has finished. While one goes on, a delta counts as a token, which
 * is how the server sends them; once it has finished, its own count stands.
 * Events arrive on I/O threads and the reading is taken on others, so every
 * method is synchronized.
 */
class DecodeMeter(private val clock: () -> Long = { System.nanoTime() / 1_000_000L }) {

    data class Reading(
        /** A model call is in flight. */
        val active: Boolean,
        /** The prompt is still being read: nothing has come back yet. */
        val prefilling: Boolean,
        /** Prompt tokens read so far, and the whole prompt. */
        val processed: Int,
        val total: Int,
        /** Of the whole prompt, the tokens that were already in the cache. */
        val cached: Int,
        /** Tokens this call generated: an estimate while it goes on. */
        val tokens: Int,
        /** Over the last [RATE_WINDOW_MS], once there is enough to measure. */
        val tokensPerSecond: Double?,
        /** From the request to its first token; null until then. */
        val firstTokenMs: Long?,
        /** Since the request; fixed once the call has ended. */
        val elapsedMs: Long,
        /** Tokens in each of the last [HISTORY_SECONDS] seconds, oldest first. */
        val history: List<Int>,
    ) {
        companion object {
            val NONE = Reading(false, false, 0, 0, 0, 0, null, null, 0L, List(HISTORY_SECONDS) { 0 })
        }
    }

    private var active = false
    private var startedAt: Long? = null
    private var firstTokenAt: Long? = null
    private var endedAt: Long? = null
    private var tokens = 0
    private var processed = 0
    private var total = 0
    private var cached = 0

    /** When each token of the current call arrived, oldest first. */
    private val stamps = ArrayDeque<Long>()

    /** A model call is being sent. */
    @Synchronized
    fun requestStarted() {
        active = true
        startedAt = clock()
        firstTokenAt = null
        endedAt = null
        tokens = 0
        processed = 0
        total = 0
        cached = 0
        stamps.clear()
    }

    /** What passed on the stream of the current call. */
    @Synchronized
    fun onEvent(event: StreamEvent) {
        when (event) {
            is StreamEvent.PrefillProgress -> if (event.total > 0) {
                processed = event.processed
                total = event.total
                cached = event.cache
            }

            is StreamEvent.ReasoningDelta, is StreamEvent.ContentDelta, is StreamEvent.ToolCallDelta -> token()

            is StreamEvent.Completed -> finished(event.usage?.completionTokens?.takeIf { it > 0 })
        }
    }

    @Synchronized
    fun token() {
        if (!active) return
        val now = clock()
        if (firstTokenAt == null) firstTokenAt = now
        tokens++
        stamps.addLast(now)
        prune(now)
    }

    /** The call ended; [exactTokens] is the server's own count when it gave one. */
    @Synchronized
    fun finished(exactTokens: Int? = null) {
        if (!active) return
        if (exactTokens != null) tokens = exactTokens
        end()
    }

    /** The call failed or was stopped; what it had generated still counts. */
    @Synchronized
    fun failed() = end()

    @Synchronized
    fun reading(): Reading {
        val now = clock()
        prune(now)
        val start = startedAt
        val first = firstTokenAt
        val rate = if (active && first != null) {
            val span = minOf(RATE_WINDOW_MS, now - first)
            if (span >= MIN_RATE_MS) stamps.count { it >= now - span } * 1000.0 / span else null
        } else {
            null
        }
        val buckets = IntArray(HISTORY_SECONDS)
        val second = now / 1000L
        for (stamp in stamps) {
            val age = (second - stamp / 1000L).toInt()
            if (age in 0 until HISTORY_SECONDS) buckets[HISTORY_SECONDS - 1 - age]++
        }
        return Reading(
            active = active,
            prefilling = active && first == null,
            processed = processed,
            total = total,
            cached = cached,
            tokens = tokens,
            tokensPerSecond = rate,
            firstTokenMs = if (first != null && start != null) first - start else null,
            elapsedMs = start?.let { (endedAt ?: now) - it } ?: 0L,
            history = buckets.toList(),
        )
    }

    private fun end() {
        if (!active) return
        active = false
        endedAt = clock()
    }

    /** Keeps only the stamps a reading can still use. */
    private fun prune(now: Long) {
        val oldest = now - KEEP_MS
        while (stamps.isNotEmpty() && stamps.first() < oldest) stamps.removeFirst()
    }

    companion object {
        /** The window the live rate is taken over. */
        const val RATE_WINDOW_MS = 3000L

        /** Shorter than this after the first token, no rate is given yet. */
        const val MIN_RATE_MS = 400L

        /** Seconds of per-second token counts a reading carries. */
        const val HISTORY_SECONDS = 60

        private const val KEEP_MS = HISTORY_SECONDS * 1000L + RATE_WINDOW_MS + 2000L
    }
}
