package com.mobiinfer.demo.monitor

import com.mobiinfer.demo.agent.AgentJson

/**
 * What the native engine reports of its expert window and KV pressure: the
 * JSON behind `nativeMoeStats()`, of which the app used to read two fields.
 * Native fills it under a lock of its own and only copies numbers, so it can
 * be read while the model generates. The counters are cumulative since the
 * model was loaded. Field names follow the native struct `MoeWindowStats`.
 */
data class MoeWindowStats(
    /** A context is behind the stats; false while no model is loaded. */
    val ready: Boolean = false,
    val contextSize: Int = 0,
    /** Experts kept in the window at full width, in rows. */
    val width: Int = 0,
    val windowBytes: Long = 0L,
    /** All experts, as if none were streamed. */
    val fullBytes: Long = 0L,
    val poolBytes: Long = 0L,
    val generation: Long = 0L,
    /** Experts asked for since the load, and how many of those were not in the window. */
    val uniqueExperts: Long = 0L,
    val missExperts: Long = 0L,
    val pressureTier: Int = 0,
    val kvOffloadMode: Int = 0,
    val kvTrimmedBytes: Long = 0L,
    val kvOffloadedBytes: Long = 0L,
    val lastKvTrimmedBytes: Long = 0L,
    val lastKvOffloadedBytes: Long = 0L,
    val lastMoeFreedBytes: Long = 0L,
    /** The last step as the pressure ladder timed it. */
    val lastStepUs: Long = 0L,
    val moeSlotsCur: Int = 0,
    val moeSlotsMax: Int = 0,
    val streamerPrefetchIoUs: Long = 0L,
    val streamerAcquireStallUs: Long = 0L,
    val streamerQsaGatherUs: Long = 0L,
    val streamerBytesRead: Long = 0L,
    val streamerPrefetchReqs: Long = 0L,
    val streamerQsaGatherCalls: Long = 0L,
    val kvPagedActive: Boolean = false,
    val dynamicWindowEnv: Boolean = false,
) {
    /** Share of the experts asked for that were already in the window; null until any were. */
    val hitRate: Double? get() = if (uniqueExperts > 0L) (uniqueExperts - missExperts).toDouble() / uniqueExperts else null

    /** The window's width as a share of its widest; null when the engine reports no maximum. */
    val windowFraction: Float? get() = if (moeSlotsMax > 0) moeSlotsCur.toFloat() / moeSlotsMax else null

    val pressure: PressureTier get() = PressureTier.of(pressureTier)

    val offload: KvOffload get() = KvOffload.of(kvOffloadMode)

    /** The KV cache on flash, as the streamer has put it so far. */
    val kvOnFlashBytes: Long get() = kvOffloadedBytes

    /** The last step in milliseconds; null when the ladder has not timed one. */
    val lastStepMs: Double? get() = lastStepUs.takeIf { it > 0L }?.div(1000.0)

    /** The ladder the engine is on. It goes up only as memory runs short, and back down in reverse. */
    enum class PressureTier(val code: Int) {
        NONE(0),
        /** Lossless: the KV cache is trimmed and the context may shrink. */
        KV_TRIM(1),
        /** Part of the KV cache is streamed from flash. */
        KV_FLASH_OFFLOAD(2),
        /** The window of experts in memory is narrowed. */
        MOE_EXPERT_SHRINK(3);

        companion object {
            fun of(code: Int): PressureTier = entries.firstOrNull { it.code == code } ?: NONE
        }
    }

    /** How the KV cache is kept when it does not fit. */
    enum class KvOffload(val code: Int) {
        NONE(0),
        STREAMING(1),
        IDLE_EVICT(2);

        companion object {
            fun of(code: Int): KvOffload = entries.firstOrNull { it.code == code } ?: NONE
        }
    }

    companion object {
        /**
         * The stats in [json]: with `ready` false when no model is loaded.
         * Null for anything that is not the engine's answer.
         */
        fun parse(json: String?): MoeWindowStats? {
            if (json.isNullOrBlank()) return null
            val root = try {
                AgentJson.parseObject(json)
            } catch (_: IllegalArgumentException) {
                return null
            }
            val ready = root["ready"] as? Boolean ?: return null
            return MoeWindowStats(
                ready = ready,
                contextSize = root.int("context_size"),
                width = root.int("width"),
                windowBytes = root.long("window_bytes"),
                fullBytes = root.long("full_bytes"),
                poolBytes = root.long("pool_bytes"),
                generation = root.long("generation"),
                uniqueExperts = root.long("unique"),
                missExperts = root.long("miss"),
                pressureTier = root.int("pressure_tier"),
                kvOffloadMode = root.int("kv_offload_mode"),
                kvTrimmedBytes = root.long("kv_trimmed_bytes"),
                kvOffloadedBytes = root.long("kv_offloaded_bytes"),
                lastKvTrimmedBytes = root.long("last_kv_trimmed_bytes"),
                lastKvOffloadedBytes = root.long("last_kv_offloaded_bytes"),
                lastMoeFreedBytes = root.long("last_moe_freed_bytes"),
                lastStepUs = root.long("last_step_us"),
                moeSlotsCur = root.int("moe_window_slots_cur"),
                moeSlotsMax = root.int("moe_window_slots_max"),
                streamerPrefetchIoUs = root.long("streamer_prefetch_io_us"),
                streamerAcquireStallUs = root.long("streamer_acquire_stall_us"),
                streamerQsaGatherUs = root.long("streamer_qsa_gather_us"),
                streamerBytesRead = root.long("streamer_bytes_read"),
                streamerPrefetchReqs = root.long("streamer_prefetch_reqs"),
                streamerQsaGatherCalls = root.long("streamer_qsa_gather_calls"),
                kvPagedActive = root.bool("kv_paged_active"),
                dynamicWindowEnv = root.bool("dynamic_env"),
            )
        }

        private fun Map<String, Any?>.long(key: String): Long = when (val value = this[key]) {
            is Long -> value
            is Int -> value.toLong()
            is Double -> value.toLong()
            is String -> value.toLongOrNull() ?: 0L
            else -> 0L
        }

        private fun Map<String, Any?>.int(key: String): Int =
            long(key).coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt()

        private fun Map<String, Any?>.bool(key: String): Boolean = this[key] as? Boolean ?: false
    }
}
