package com.mobiinfer.demo.agent

/** Keys are always resolved through the packaged manifest before opening an asset.
 * Search is literal. Caller and declaration searches are lexical, not a compiler call graph. */
internal class SourceIndex(private val open: (String) -> java.io.InputStream) {
    private val entries by lazy {
        open("index").bufferedReader().useLines { lines ->
            lines.map { it.split('\t') }.associateBy { it.first() }
        }
    }

    fun query(mode: String, file: String?, query: String?, start: Int): String {
        val key = file?.substringAfterLast('/')?.removeSuffix(".kt")?.removeSuffix(".cpp")
        if (key != null && key !in entries) throw AgentArgError("Unknown source. Use mode=list.")
        if (mode == "list") return entries.values.joinToString("\n") { "${it[1]} (${it[2]} lines)" }
        if (mode == "read" && key == null) throw AgentArgError("Specify file from mode=list")
        val term = query.orEmpty().trim()
        if (mode != "read" && term.isEmpty()) throw AgentArgError("Specify query")
        val out = StringBuilder()
        var count = 0
        for (name in entries.keys) {
            if (key != null && name != key) continue
            open(name).bufferedReader().useLines { lines ->
                for ((i, line) in lines.withIndex()) {
                    if (i + 1 < start) continue
                    if (mode != "read") {
                        if (!line.contains(term, ignoreCase = true)) continue
                        val declaration = if (entries.getValue(name)[1].endsWith(".cpp")) {
                            line.contains("$term(") && !line.trimStart().startsWith("//") && !line.contains(';')
                        } else listOf("fun ", "class ", "object ", "interface ", "val ", "var ")
                            .any { line.contains(it + term) }
                        if (mode == "symbol" && !declaration) continue
                        if (mode == "callers" && (declaration || !line.contains("$term("))) continue
                    }
                    if (++count > 45 || out.length > 3700) return out.append("… continue at $name:${i+1}").toString()
                    out.append(name).append(':').append(i+1).append(' ').appendLine(line.take(320))
                }
            }
        }
        return out.toString().ifEmpty { "No matching lines in the packaged sources." }
    }
}
