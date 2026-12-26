package com.mobiinfer.demo.monitor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sqrt

class NeuronSnapshotTest {
    @Test fun separatesDenseAndRoutedRowsAndKeepsIndicesLocal() {
        val sample = NeuronSnapshot.parse(floatArrayOf(
            1f,
            5f, 0f, 2f, -7f, 9f,
            2f, -1f, 3f, 3f, 4f, 0f,
            5f, -1f, 1f, -2f,
        ))!!
        assertTrue(sample.truncated)
        assertEquals(listOf(2, 5, 5), sample.rows.map { it.layer })
        assertEquals(listOf(null, null, 0), sample.rows.map { it.slot })
        assertEquals(-7f, sample.rows.last()[0])
        assertEquals(sqrt(25.0 / 3), sample.rows.first().stats().rms!!, 1e-8)
    }

    @Test fun ranksSignedValuesStablyAndSkipsZerosAndNonFiniteValues() {
        val values = floatArrayOf(0f, -3f, Float.NaN, 3f, -5f, Float.NEGATIVE_INFINITY, 1f, 2f, 4f, 6f, 7f, 8f)
        val stats = NeuronRow(0, null, values, 0, values.size).stats()
        assertEquals(listOf(11, 10, 9, 4, 8, 1, 3, 7), stats.strongest)
        assertEquals(7, stats.positive)
        assertEquals(2, stats.negative)
        assertEquals(2, stats.invalid)
        assertEquals(sqrt(213.0 / 10), stats.rms!!, 1e-8)
        assertNull(NeuronRow(0, null, floatArrayOf(Float.NaN), 0, 1).stats().rms)
        assertTrue(NeuronRow(0, null, floatArrayOf(0f), 0, 1).stats().strongest.isEmpty())
    }

    @Test fun rejectsMissingMalformedAndIncompleteRows() {
        for (data in listOf(
            floatArrayOf(), floatArrayOf(0f), floatArrayOf(0f, 1f),
            floatArrayOf(0f, -1f, -1f, 1f, 1f),
            floatArrayOf(0f, 1f, -2f, 1f, 1f),
            floatArrayOf(0f, 1f, 0f, 1.5f, 1f),
            floatArrayOf(0f, 1f, -1f, 2f, 1f),
            floatArrayOf(0f, 1f, -1f, 0f),
        )) assertNull(NeuronSnapshot.parse(data))
    }
}
