package com.mobiinfer.demo.agent

/**
 * Notices a tool that fails again and again in the same way, and says so in
 * its result: trying a third time what failed twice the same way does not
 * help, and the model would otherwise go on, as it did with a shell it could
 * not reach.
 *
 * One per run. Only the same error counts: a tool that fails differently is
 * getting somewhere.
 */
internal class RepeatGuard(private val limit: Int = LIMIT) {

    private val counts = HashMap<String, Int>()

    /**
     * Notes that [name] failed with [error]; from the [limit]-th time on,
     * returns [error] with a line for the model after it, and null before.
     */
    fun failed(name: String, error: String): String? {
        val key = "$name\u0000${error.split(SPACES).filter { it.isNotEmpty() }.joinToString(" ")}"
        val times = (counts[key] ?: 0) + 1
        counts[key] = times
        if (times < limit) return null
        return error.trimEnd() + "\n\n[$name has failed $times times in this run with this same error, so trying it again will not help. " +
            "Do something else, or tell the user exactly what stands in the way and stop.]"
    }

    private companion object {
        const val LIMIT = 3
        val SPACES = Regex("\\s+")
    }
}
