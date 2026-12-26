package com.mobiinfer.demo.monitor

import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Locale

class MonitorFormatTest {

    @Test
    fun bytesInTheirLargestUnit() {
        assertEquals("812 B", MonitorFormat.bytes(812L))
        assertEquals("1.0 KB", MonitorFormat.bytes(1024L))
        assertEquals("136 MB", MonitorFormat.bytes(142_898_700L))
        assertEquals("312 MB", MonitorFormat.bytes(327_155_712L))
        assertEquals("11.4 MB", MonitorFormat.bytes(11_929_156L))
        assertEquals("1.4 GB", MonitorFormat.bytes(1_509_949_440L))
        assertEquals("2.0 GB", MonitorFormat.bytes(2_147_483_648L))
        assertEquals("24.0 GB", MonitorFormat.bytes(25_769_803_776L))
        assertEquals("1.0 TB", MonitorFormat.bytes(1L shl 40))
        // Past every unit there is, the number simply grows.
        assertEquals("1024 TB", MonitorFormat.bytes(1L shl 50))
    }

    @Test
    fun whatIsNotKnownIsNotAZero() {
        assertEquals(MonitorFormat.NONE, MonitorFormat.bytes(null))
        assertEquals(MonitorFormat.NONE, MonitorFormat.rate(null as Double?))
        assertEquals(MonitorFormat.NONE, MonitorFormat.rate(null as Int?))
        assertEquals(MonitorFormat.NONE, MonitorFormat.rate(Double.NaN))
        assertEquals(MonitorFormat.NONE, MonitorFormat.rate(Double.POSITIVE_INFINITY))
        assertEquals(MonitorFormat.NONE, MonitorFormat.rate(-1.0))
        assertEquals(MonitorFormat.NONE, MonitorFormat.rate(-1))
        assertEquals(MonitorFormat.NONE, MonitorFormat.seconds(null))
        assertEquals(MonitorFormat.NONE, MonitorFormat.percent(null))
        // A real zero is shown as one.
        assertEquals("0 B", MonitorFormat.bytes(0L))
        assertEquals("0.0", MonitorFormat.rate(0.0))
    }

    @Test
    fun ratesCountsAndPercentages() {
        assertEquals("14.8", MonitorFormat.rate(14.76))
        assertEquals("210.0", MonitorFormat.rate(210.0))
        // A rate the engine reports whole reads the same.
        assertEquals("210.0", MonitorFormat.rate(210))
        assertEquals("7,021", MonitorFormat.count(7021L, Locale.US))
        assertEquals("1,700,000", MonitorFormat.count(1_700_000L, Locale.US))
        assertEquals("87%", MonitorFormat.percent(0.87))
        assertEquals("100%", MonitorFormat.percent(1.0))
        assertEquals("0%", MonitorFormat.percent(0.004))
    }

    @Test
    fun tokenCountsInBinaryUnitsAsBytesAre() {
        assertEquals("0", MonitorFormat.compact(0L))
        assertEquals("512", MonitorFormat.compact(512L))
        assertEquals("1.0K", MonitorFormat.compact(1_024L))
        // A window of 65,536 is the 64K it is named by.
        assertEquals("64K", MonitorFormat.compact(65_536L))
        assertEquals("128K", MonitorFormat.compact(131_072L))
        assertEquals("7.2K", MonitorFormat.compact(7_400L))
        assertEquals("10K", MonitorFormat.compact(10_240L))
        assertEquals("1.1M", MonitorFormat.compact(1_200_000L))
        // Past every unit there is, the number simply grows.
        assertEquals("1024G", MonitorFormat.compact(1L shl 40))
    }

    @Test
    fun spansOfTime() {
        assertEquals("0.0 s", MonitorFormat.seconds(0L))
        assertEquals("3.2 s", MonitorFormat.seconds(3200L))
        // Rounded like the figure it becomes: 59.999 s is a minute.
        assertEquals("59.9 s", MonitorFormat.seconds(59_940L))
        assertEquals("1:00", MonitorFormat.seconds(59_999L))
        assertEquals("1:00", MonitorFormat.seconds(60_000L))
        assertEquals("1:05", MonitorFormat.seconds(65_400L))
        assertEquals("12:07", MonitorFormat.seconds(727_000L))
    }
}
