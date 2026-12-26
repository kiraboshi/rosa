package com.mobiinfer.demo.agent.extend

import com.mobiinfer.demo.agent.AgentJson
import java.io.File
import java.io.IOException

/**
 * What the agent did to itself, one JSON line per change, in the agent's
 * folder. The agent cannot write here: the workspace is a different folder.
 * Nothing of this is ever a reason to fail a change; a line that cannot be
 * written is dropped.
 */
class AuditLog(val file: File) {

    /** Notes one change. [time] is milliseconds since the epoch. */
    fun record(action: String, time: Long, details: Map<String, Any?> = emptyMap()) {
        runCatching {
            file.parentFile?.let { if (!it.isDirectory) it.mkdirs() }
            trimIfLarge()
            file.appendText(AgentJson.write(mapOf("time" to time, "action" to action) + details) + "\n", Charsets.UTF_8)
        }
    }

    /** Every line, oldest first, at most [limit] of them. */
    fun read(limit: Int = 200): List<String> = runCatching {
        if (!file.isFile) emptyList() else file.readLines(Charsets.UTF_8).filter { it.isNotBlank() }.takeLast(limit)
    }.getOrDefault(emptyList())

    /** Past half the cap, the older half gives way; the newest lines stay. */
    private fun trimIfLarge() {
        if (!file.isFile || file.length() <= MAX_BYTES) return
        val lines = file.readLines(Charsets.UTF_8)
        var kept = 0L
        var from = lines.size
        while (from > 0 && kept < MAX_BYTES / 2) kept += lines[--from].length + 1L
        val temp = File(file.parentFile, file.name + ".tmp")
        temp.writeText(lines.drop(from).joinToString("\n", postfix = "\n"), Charsets.UTF_8)
        if (!file.delete() || !temp.renameTo(file)) {
            temp.delete()
            throw IOException("The audit log could not be trimmed")
        }
    }

    companion object {
        const val MAX_BYTES = 256L * 1024
    }
}
