package com.mobiinfer.demo.monitor

import java.text.NumberFormat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Numbers as the dashboard writes them: short, and never wider than they need
 * to be. What is not known is shown as [NONE], never as a zero.
 */
object MonitorFormat {
    const val NONE = "—"

    private val UNITS = arrayOf("B", "KB", "MB", "GB", "TB")

    /** Bytes in the largest binary unit that keeps them under four digits: 812 B, 11.4 MB, 1.4 GB, 136 MB. */
    fun bytes(bytes: Long?): String {
        if (bytes == null) return NONE
        var value = bytes.toDouble()
        var unit = 0
        while (value >= 1024.0 && unit < UNITS.lastIndex) {
            value /= 1024.0
            unit++
        }
        val digits = if (unit == 0 || value >= 100.0) "%.0f %s" else "%.1f %s"
        return String.format(Locale.US, digits, value, UNITS[unit])
    }

    fun rate(tokensPerSecond: Double?): String =
        tokensPerSecond?.takeIf { it >= 0.0 && it.isFinite() }?.let { String.format(Locale.US, "%.1f", it) } ?: NONE

    /** The same for a rate the engine reports whole, as prefill progress is. */
    fun rate(tokensPerSecond: Int?): String = rate(tokensPerSecond?.toDouble())

    private val COUNT_UNITS = arrayOf("", "K", "M", "G")

    /** A count of tokens in binary units, as bytes are, so that it fits beside the window it is counted against: 512, 7.4K, 64K, 1.2M. */
    fun compact(count: Long): String {
        var value = count.toDouble()
        var unit = 0
        while (value >= 1024.0 && unit < COUNT_UNITS.lastIndex) {
            value /= 1024.0
            unit++
        }
        if (unit == 0) return String.format(Locale.US, "%.0f", value)
        return String.format(Locale.US, if (value < 10.0) "%.1f%s" else "%.0f%s", value, COUNT_UNITS[unit])
    }

    fun count(number: Long, locale: Locale = Locale.getDefault()): String = NumberFormat.getIntegerInstance(locale).format(number)

    /** A span under a minute in tenths of a second, then minutes and seconds. */
    fun seconds(ms: Long?): String {
        if (ms == null) return NONE
        val tenths = (ms + 50L) / 100L
        return if (tenths < 600L) {
            String.format(Locale.US, "%d.%d s", tenths / 10L, tenths % 10L)
        } else {
            val whole = (tenths + 5L) / 10L
            String.format(Locale.US, "%d:%02d", whole / 60L, whole % 60L)
        }
    }

    fun percent(fraction: Double?): String = fraction?.let { "${(it * 100.0).roundToInt()}%" } ?: NONE

    fun clock(epochMs: Long): String = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(epochMs))
}
