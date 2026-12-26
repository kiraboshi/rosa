package com.mobiinfer.demo.agent

/**
 * A text file that starts with a block of `key: value` lines between two
 * `---` lines, as in Pi's agent and skill files:
 *
 *     ---
 *     name: researcher
 *     description: Finds and reads sources for one question.
 *     ---
 *     The rest of the file.
 */
object FrontMatter {

    class Parsed(val fields: Map<String, String>, val body: String)

    /** The fields and the body, or null when the text does not start with such a block. */
    fun parse(text: String): Parsed? {
        val lines = text.removePrefix("\uFEFF").lines()
        if (lines.firstOrNull()?.trim() != "---") return null
        val end = (1 until lines.size).firstOrNull { lines[it].trim() == "---" } ?: return null
        val fields = LinkedHashMap<String, String>()
        for (line in lines.subList(1, end)) {
            val colon = line.indexOf(':')
            if (colon <= 0) return null
            fields[line.substring(0, colon).trim()] = line.substring(colon + 1).trim()
        }
        return Parsed(fields, lines.drop(end + 1).joinToString("\n").trim())
    }

    /** The same form, written back: [fields] in order, then the body. */
    fun write(fields: List<Pair<String, String>>, body: String): String =
        "---\n" + fields.joinToString("\n") { "${it.first}: ${it.second}" } + "\n---\n" + body.trim() + "\n"
}
