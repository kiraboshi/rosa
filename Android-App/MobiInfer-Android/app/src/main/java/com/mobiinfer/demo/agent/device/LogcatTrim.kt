package com.mobiinfer.demo.agent.device

/** Keeps what the phone's log gives the model small enough to read. */
object LogcatTrim {

    const val MAX_LINES = 500
    const val MAX_LINE = 300
    const val MAX_CHARS = 12_000

    /**
     * The last [wanted] lines of [log] that contain [filter], when there is
     * one, each cut to one screen line, and the whole to what a small context
     * can take. A note says how much was left out.
     */
    fun trim(log: String, wanted: Int, filter: String?): String {
        val lines = log.lineSequence().map { it.trimEnd() }.filter { it.isNotBlank() }
            .filter { filter.isNullOrBlank() || it.contains(filter, ignoreCase = true) }
            .map { if (it.length > MAX_LINE) it.take(MAX_LINE) + "…" else it }
            .toList()
        val latest = lines.takeLast(wanted.coerceIn(1, MAX_LINES))
        if (latest.isEmpty()) return if (filter.isNullOrBlank()) "(The log is empty.)" else "(No line of the log contains \"$filter\".)"
        val kept = ArrayList<String>()
        var size = 0
        // Newest lines matter most; the oldest give way when it is too much.
        for (line in latest.asReversed()) {
            if (size + line.length + 1 > MAX_CHARS && kept.isNotEmpty()) break
            kept += line
            size += line.length + 1
        }
        val dropped = latest.size - kept.size
        val head = when {
            lines.size > latest.size && dropped > 0 ->
                "[${lines.size - latest.size} matching lines before these were left out; ask for fewer or use a filter, and ${dropped} more of the oldest were cut for size.]"
            lines.size > latest.size -> "[${lines.size - latest.size} matching lines before these were left out; use a filter to narrow it.]"
            dropped > 0 -> "[$dropped of the oldest lines were cut for size.]"
            else -> null
        }
        return (if (head == null) "" else "$head\n") + kept.asReversed().joinToString("\n")
    }
}
