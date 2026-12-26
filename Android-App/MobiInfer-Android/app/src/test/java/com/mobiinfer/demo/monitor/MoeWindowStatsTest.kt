package com.mobiinfer.demo.monitor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MoeWindowStatsTest {

    /** What native dumps for a loaded model: every field, integers as nlohmann writes them. */
    private val native =
        """{"context_size":16384,"dynamic_env":false,"full_bytes":25769803776,"generation":3,"kv_offload_mode":1,""" +
            """"kv_offloaded_bytes":1509949440,"kv_trimmed_bytes":327155712,"last_kv_offloaded_bytes":1048576,""" +
            """"last_kv_trimmed_bytes":2097152,"last_moe_freed_bytes":0,"last_step_us":68250,"miss":1300,""" +
            """"moe_window_slots_cur":81,"moe_window_slots_max":120,"pool_bytes":2147483648,"pressure_tier":2,""" +
            """"ready":true,"streamer_acquire_stall_us":12000,"streamer_bytes_read":2147483648,""" +
            """"streamer_prefetch_io_us":12000,"streamer_prefetch_reqs":400,"streamer_qsa_gather_calls":9,""" +
            """"streamer_qsa_gather_us":3000,"unique":10000,"width":140,"window_bytes":2030043136,""" +
            """"kv_paged_active":true}"""

    @Test
    fun everyFieldIsRead() {
        val stats = MoeWindowStats.parse(native)!!
        assertTrue(stats.ready)
        assertEquals(16384, stats.contextSize)
        assertEquals(140, stats.width)
        assertEquals(2030043136L, stats.windowBytes)
        assertEquals(25769803776L, stats.fullBytes)
        assertEquals(2147483648L, stats.poolBytes)
        assertEquals(3L, stats.generation)
        assertEquals(10000L, stats.uniqueExperts)
        assertEquals(1300L, stats.missExperts)
        assertEquals(2, stats.pressureTier)
        assertEquals(1, stats.kvOffloadMode)
        assertEquals(327155712L, stats.kvTrimmedBytes)
        assertEquals(1509949440L, stats.kvOffloadedBytes)
        assertEquals(2097152L, stats.lastKvTrimmedBytes)
        assertEquals(1048576L, stats.lastKvOffloadedBytes)
        assertEquals(0L, stats.lastMoeFreedBytes)
        assertEquals(68250L, stats.lastStepUs)
        assertEquals(81, stats.moeSlotsCur)
        assertEquals(120, stats.moeSlotsMax)
        assertEquals(12000L, stats.streamerPrefetchIoUs)
        assertEquals(12000L, stats.streamerAcquireStallUs)
        assertEquals(3000L, stats.streamerQsaGatherUs)
        assertEquals(2147483648L, stats.streamerBytesRead)
        assertEquals(400L, stats.streamerPrefetchReqs)
        assertEquals(9L, stats.streamerQsaGatherCalls)
        assertTrue(stats.kvPagedActive)
        assertFalse(stats.dynamicWindowEnv)
    }

    @Test
    fun whatIsDerivedFromTheCounts() {
        val stats = MoeWindowStats.parse(native)!!
        // Experts found in the window out of all asked for.
        assertEquals(0.87, stats.hitRate!!, 1e-12)
        assertEquals(81f / 120f, stats.windowFraction!!, 1e-6f)
        assertEquals(MoeWindowStats.PressureTier.KV_FLASH_OFFLOAD, stats.pressure)
        assertEquals(MoeWindowStats.KvOffload.STREAMING, stats.offload)
        assertEquals(68.25, stats.lastStepMs!!, 1e-9)
        assertEquals(stats.kvOffloadedBytes, stats.kvOnFlashBytes)
    }

    @Test
    fun beforeAnythingWasAskedOrTimed() {
        val stats = MoeWindowStats.parse("""{"ready":true,"unique":0,"miss":0,"last_step_us":0,"moe_window_slots_max":0}""")!!
        assertNull(stats.hitRate)
        assertNull(stats.windowFraction)
        assertNull(stats.lastStepMs)
        assertEquals(MoeWindowStats.PressureTier.NONE, stats.pressure)
        assertEquals(MoeWindowStats.KvOffload.NONE, stats.offload)
    }

    @Test
    fun theLadderNamesWhatItIsGiven() {
        assertEquals(MoeWindowStats.PressureTier.KV_TRIM, MoeWindowStats.PressureTier.of(1))
        assertEquals(MoeWindowStats.PressureTier.MOE_EXPERT_SHRINK, MoeWindowStats.PressureTier.of(3))
        assertEquals(MoeWindowStats.KvOffload.IDLE_EVICT, MoeWindowStats.KvOffload.of(2))
        // A code this build does not know is shown as no pressure rather than crashed on.
        assertEquals(MoeWindowStats.PressureTier.NONE, MoeWindowStats.PressureTier.of(7))
        assertEquals(MoeWindowStats.KvOffload.NONE, MoeWindowStats.KvOffload.of(-1))
    }

    @Test
    fun noModelLoaded() {
        val stats = MoeWindowStats.parse("""{"ready":false,"reason":"no_moe_runtime","kv_paged_active":false,"context_size":0}""")!!
        assertFalse(stats.ready)
        assertEquals(0, stats.contextSize)
        assertFalse(stats.kvPagedActive)
        assertEquals(0L, stats.windowBytes)
    }

    @Test
    fun anythingElseIsNotTheEnginesAnswer() {
        assertNull(MoeWindowStats.parse(null))
        assertNull(MoeWindowStats.parse(""))
        assertNull(MoeWindowStats.parse("   "))
        assertNull(MoeWindowStats.parse("not json"))
        assertNull(MoeWindowStats.parse("[1,2]"))
        assertNull(MoeWindowStats.parse("""{"context_size":16384}"""))
        assertNull(MoeWindowStats.parse("""{"ready":"yes"}"""))
    }

    @Test
    fun numbersHoweverTheyAreWritten() {
        // The pressure controller's test double and other builds may write them as doubles or text.
        val stats = MoeWindowStats.parse(
            """{"ready":true,"context_size":16384.0,"window_bytes":"2030043136","unique":1e3,"miss":"x","pressure_tier":2.0}""",
        )!!
        assertEquals(16384, stats.contextSize)
        assertEquals(2030043136L, stats.windowBytes)
        assertEquals(1000L, stats.uniqueExperts)
        assertEquals(0L, stats.missExperts)
        assertEquals(2, stats.pressureTier)
    }
}
