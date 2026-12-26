package com.mobiinfer.demo.monitor

import org.json.JSONObject

internal data class NeuronTarget(val layer: Int, val slot: Int?, val index: Int)

internal enum class Gain(val doubled: Int) {
    OFF(0), HALF(1), DOUBLE(4), INVERT(-2),
}

/** Replacing a setting keeps its position in the native request and result. */
internal class NeuronPlan {
    private val items = linkedMapOf<NeuronTarget, Gain>()
    val changes get() = items.toList()

    fun set(row: NeuronRow, index: Int, gain: Gain): Boolean {
        if (index !in 0 until row.width || !row[index].isFinite()) return false
        val target = NeuronTarget(row.layer, row.slot, index)
        if (items.size == 8 && target !in items) return false
        items[target] = gain
        return true
    }

    fun restore(target: NeuronTarget) { items.remove(target) }
    fun clear() = items.clear()

    fun encode() = encode(changes)

    companion object {
        fun encode(changes: List<Pair<NeuronTarget, Gain>>) = changes.flatMap { (target, gain) ->
            listOf(target.layer, target.slot ?: -1, target.index, gain.doubled)
        }.toIntArray()
    }
}

internal data class NeuronComparison(
    val original: String,
    val modified: String,
    val distance: Double,
    val tokens: List<Token>,
    val layers: List<Pair<Int, Double>>,
    val hits: List<Hit>,
) {
    data class Token(val id: Int, val piece: String, val original: Double, val modified: Double)
    data class Hit(val baseline: Double, val before: Double, val after: Double, val expert: Int)

    companion object {
        fun parse(bytes: ByteArray, count: Int): NeuronComparison {
            val data = JSONObject(bytes.toString(Charsets.UTF_8))
            val hits = data.getJSONArray("hits")
            require(hits.length() == count)
            val tokens = data.getJSONArray("tokens")
            val layers = data.getJSONArray("layers")
            return NeuronComparison(
                data.getString("base"), data.getString("test"), data.getDouble("distance"),
                List(tokens.length()) { i ->
                    val row = tokens.getJSONArray(i)
                    Token(row.getInt(0), row.getString(1), row.getDouble(2), row.getDouble(3))
                },
                List(layers.length()) { i ->
                    val row = layers.getJSONArray(i)
                    row.getInt(0) to row.getDouble(1)
                },
                List(count) { i ->
                    val row = hits.getJSONArray(i)
                    Hit(row.getDouble(0), row.getDouble(1), row.getDouble(2), row.getInt(3))
                },
            )
        }
    }
}
