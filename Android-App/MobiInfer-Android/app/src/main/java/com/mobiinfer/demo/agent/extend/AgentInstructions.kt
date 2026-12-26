package com.mobiinfer.demo.agent.extend

import com.mobiinfer.demo.agent.SystemPromptBuilder
import java.io.File
import java.io.IOException

/**
 * The user's own standing instructions for the agent, in `AGENTS.md` in the
 * agent's folder, as in Pi. Read for every run, so a change applies to the
 * next one without a reload.
 */
class AgentInstructions(val file: File) {

    /** The file's text for the system prompt, or null when there is none. */
    fun read(): SystemPromptBuilder.Instruction? {
        val text = runCatching {
            file.takeIf { it.isFile && it.length() in 1..(MAX_CHARS * 4L) }?.readText(Charsets.UTF_8)
        }.getOrNull()?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return SystemPromptBuilder.Instruction(file.path, text.take(MAX_CHARS))
    }

    /** What the file will hold if [text] is written; throws when that would be too long. */
    fun preview(text: String, append: Boolean): String {
        val existing = if (append && file.isFile) file.readText(Charsets.UTF_8) else ""
        val combined = if (existing.isBlank()) text.trim() else existing.trimEnd() + "\n\n" + text.trim()
        require(combined.length <= MAX_CHARS) { "The instructions are at most $MAX_CHARS characters altogether; there is no room for this" }
        return combined
    }

    /** Replaces the instructions with [text], or adds it after what is there when [append]. */
    fun write(text: String, append: Boolean) {
        val combined = preview(text, append)
        require(combined.isNotBlank()) { "The instructions would be empty" }
        if (!file.parentFile!!.isDirectory && !file.parentFile!!.mkdirs()) throw IOException("The agent's folder could not be made")
        file.writeText(combined + "\n", Charsets.UTF_8)
    }

    companion object {
        /** Kept short: on a small model every line here is a line the conversation cannot use. */
        const val MAX_CHARS = 4000
    }
}
