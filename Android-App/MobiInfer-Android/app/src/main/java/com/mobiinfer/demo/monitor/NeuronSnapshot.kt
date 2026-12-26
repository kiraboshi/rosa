package com.mobiinfer.demo.monitor

import kotlin.math.abs
import kotlin.math.sqrt

/** A view into a single bounded JNI buffer. Indices start at zero throughout. */
internal class NeuronRow(
    val layer: Int,
    val slot: Int?,
    private val data: FloatArray,
    private val start: Int,
    val width: Int,
) {
    operator fun get(index: Int): Float {
        require(index in 0 until width)
        return data[start + index]
    }

    data class Stats(val rms: Double?, val positive: Int, val negative: Int, val invalid: Int, val strongest: List<Int>)

    /** Rank by magnitude while preserving sign and breaking ties by neuron index. */
    fun stats(): Stats {
        val top = ArrayList<Int>(9)
        var squares = 0.0
        var positive = 0
        var negative = 0
        var invalid = 0
        for (i in 0 until width) {
            val value = this[i]
            if (!value.isFinite()) {
                invalid++
                continue
            }
            if (value == 0f) continue
            if (value > 0) positive++ else negative++
            squares += value.toDouble() * value
            var rank = top.size
            while (rank > 0 && abs(value) > abs(this[top[rank - 1]])) rank--
            if (rank < 8) {
                top.add(rank, i)
                if (top.size > 8) top.removeAt(8)
            }
        }
        val finite = width - invalid
        return Stats(if (finite > 0) sqrt(squares / finite) else null, positive, negative, invalid, top)
    }
}

internal class NeuronSnapshot(val truncated: Boolean, val rows: List<NeuronRow>) {
    companion object {
        // neuron_capture.h sends a truncation flag, then [layer, slot, width, values…] per row.
        fun parse(data: FloatArray): NeuronSnapshot? {
            if (data.isEmpty() || (data[0] != 0f && data[0] != 1f)) return null
            val rows = mutableListOf<NeuronRow>()
            var offset = 1
            while (offset < data.size) {
                if (data.size - offset < 3) return null
                fun nextInt(): Int? {
                    val value = data[offset++]
                    return value.toInt().takeIf { it.toDouble() == value.toDouble() }
                }
                val layer = nextInt() ?: return null
                val slot = nextInt() ?: return null
                val width = nextInt() ?: return null
                if (layer < 0 || slot < -1 || width !in 1..(data.size - offset)) return null
                rows += NeuronRow(layer, slot.takeIf { it >= 0 }, data, offset, width)
                offset += width
            }
            if (rows.isEmpty()) return null
            return NeuronSnapshot(data[0] == 1f, rows.sortedWith(compareBy({ it.layer }, { it.slot })))
        }
    }
}
