package com.mobiinfer.demo.monitor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class EngineTelemetryOwnMemoryTest {

    private var now = 0L
    private var pssReads = 0
    private var pssKb = 1_500_000L
    private var javaBytes = 300L * EngineTelemetry.OwnMemory.BYTES_PER_MB
    private var nativeBytes = 900L * EngineTelemetry.OwnMemory.BYTES_PER_MB

    private val memory = EngineTelemetry.OwnMemory(
        pssKb = { pssReads++; pssKb },
        javaHeapBytes = { javaBytes },
        nativeHeapBytes = { nativeBytes },
        clock = { now },
    )

    @Test
    fun theFullSizeIsReadNowAndThenAndTheHeapsAlways() {
        val first = memory.read()
        assertEquals(1_500_000L / 1024L, first.pssMb)
        assertEquals(300L, first.javaHeapMb)
        assertEquals(900L, first.nativeHeapMb)
        assertNull(first.availableMb)

        now = EngineTelemetry.OwnMemory.PSS_EVERY_MS - 1
        javaBytes = 310L * EngineTelemetry.OwnMemory.BYTES_PER_MB
        val second = memory.read()
        // Not yet time to read the memory map again.
        assertEquals(1, pssReads)
        assertEquals(first.pssMb, second.pssMb)
        assertEquals(310L, second.javaHeapMb)

        now = EngineTelemetry.OwnMemory.PSS_EVERY_MS
        pssKb = 1_024L * 2_048L
        assertEquals(2_048L, memory.read().pssMb)
        assertEquals(2, pssReads)
    }

    @Test
    fun aMemoryMapThatCannotBeReadIsNotShownAsEmpty() {
        pssKb = 0L
        val use = memory.read()
        assertNull(use.pssMb)
        assertEquals(300L, use.javaHeapMb)
    }
}

/** The clock is a variable the tests move. */
class EngineTelemetryThermalTest {

    private var now = 0L
    private var answer = 9.4f
    private var asks = 0

    private val thermal = EngineTelemetry.Thermal(
        headroom = { asks++; answer },
        clock = { now },
    )

    @Test
    fun androidIsAskedNowAndThen() {
        assertEquals(9.4f, thermal.read()!!, 0f)
        now = EngineTelemetry.Thermal.THERMAL_EVERY_MS - 1
        answer = 8.0f
        // Not yet time to ask again.
        assertEquals(9.4f, thermal.read()!!, 0f)
        assertEquals(1, asks)
        now = EngineTelemetry.Thermal.THERMAL_EVERY_MS
        assertEquals(8.0f, thermal.read()!!, 0f)
        assertEquals(2, asks)
    }

    @Test
    fun whereAndroidSaysNothingSoDoesTheDashboard() {
        answer = Float.NaN
        assertNull(thermal.read())
        now = EngineTelemetry.Thermal.THERMAL_EVERY_MS
        // An answer that is no number is not one.
        answer = Float.POSITIVE_INFINITY
        assertNull(thermal.read())
        // Neither is a failure to answer.
        val silent = EngineTelemetry.Thermal(headroom = { throw IllegalStateException("no thermometer") }, clock = { now })
        assertNull(silent.read())
        // A phone past its limit is told as it is, once it is time to ask again.
        now += EngineTelemetry.Thermal.THERMAL_EVERY_MS
        answer = -1.2f
        assertEquals(-1.2f, thermal.read()!!, 0f)
    }
}
