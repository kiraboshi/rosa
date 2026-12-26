package com.mobiinfer.demo.monitor

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NeuronLabTest {
    private val dense = NeuronRow(2, null, FloatArray(10) { 1f }, 0, 10)
    private val routed = NeuronRow(2, 0, floatArrayOf(7f, Float.NaN), 0, 2)

    @Test fun changesAreUniqueAndReversible() {
        val plan = NeuronPlan()
        assertTrue(plan.set(dense, 0, Gain.OFF))
        assertTrue(plan.set(routed, 0, Gain.DOUBLE))
        assertTrue(plan.set(dense, 0, Gain.HALF))
        assertArrayEquals(intArrayOf(2, -1, 0, 1, 2, 0, 0, 4), plan.encode())
        plan.restore(NeuronTarget(2, null, 0))
        assertArrayEquals(intArrayOf(2, 0, 0, 4), plan.encode())
        plan.clear()
        assertTrue(plan.encode().isEmpty())
    }

    @Test fun checksLimitsAndAllowsUpdatesAtCapacity() {
        val plan = NeuronPlan()
        assertFalse(plan.set(dense, -1, Gain.DOUBLE))
        assertFalse(plan.set(dense, 10, Gain.OFF))
        assertFalse(plan.set(routed, 1, Gain.OFF))
        repeat(8) { assertTrue(plan.set(dense, it, Gain.OFF)) }
        assertFalse(plan.set(dense, 8, Gain.OFF))
        assertTrue(plan.set(dense, 7, Gain.INVERT))
        assertEquals(-2, plan.encode().last())
        assertEquals(32, plan.encode().size)
    }

    @Test fun decodesPairedResultsIncludingTokenText() {
        val raw = """{"base":"猫","test":"","distance":0.25,"tokens":[[8,"猫",0.5,0.25]],
            "layers":[[1,0.0],[2,0.125]],"hits":[[-1.2,-1.0,0,42]]}""".toByteArray()
        val result = NeuronComparison.parse(raw, 1)
        assertEquals("猫", result.original)
        assertEquals("", result.modified)
        assertEquals(0.25, result.distance, 0.0)
        assertEquals(NeuronComparison.Token(8, "猫", 0.5, 0.25), result.tokens.single())
        assertEquals(2 to 0.125, result.layers.last())
        assertEquals(42, result.hits.single().expert)
        assertTrue(runCatching { NeuronComparison.parse(raw, 2) }.isFailure)
    }
}
