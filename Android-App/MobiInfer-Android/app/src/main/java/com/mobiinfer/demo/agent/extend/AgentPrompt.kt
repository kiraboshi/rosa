package com.mobiinfer.demo.agent.extend

import com.mobiinfer.demo.agent.SystemPromptBuilder
import java.io.File
import java.io.IOException

/**
 * The agent's own system prompt: who it is and how it goes about its work, in
 * `SYSTEM_PROMPT.md` in the agent's folder. Until it is written there is the
 * built-in one ([SystemPromptBuilder.BUILTIN]); the agent changes it with
 * `write_instructions`, the user in Settings, and every change keeps the text
 * it replaced. Read for every run, so a change applies to the next one.
 *
 * What the app keeps to the last, the tools, the user's AGENTS.md, the skills
 * and the date come after it whoever wrote it.
 */
class AgentPrompt(
    val file: File,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /** An earlier text, and when it was set aside. */
    class Version(val atMs: Long, val text: String, internal val kept: File)

    private val kept: File get() = File(file.absoluteFile.parentFile, KEPT_DIR)

    /** The file's text for the system prompt, or null while the built-in one stands. */
    fun read(): String? = runCatching {
        file.takeIf { it.isFile && it.length() in 1..(MAX_CHARS * 4L) }?.readText(Charsets.UTF_8)
    }.getOrNull()?.trim()?.takeIf { it.isNotEmpty() }?.take(MAX_CHARS)

    /** True while the built-in one stands. */
    val isBuiltin: Boolean get() = read() == null

    /** What is in force: the file's text, else the built-in one. */
    fun current(): String = read() ?: SystemPromptBuilder.BUILTIN

    /** What will be in force if [text] is written; throws when that would be too long. */
    fun preview(text: String, append: Boolean): String {
        val existing = if (append) current() else ""
        val combined = if (existing.isBlank()) text.trim() else existing.trimEnd() + "\n\n" + text.trim()
        require(combined.length <= MAX_CHARS) { "The system prompt is at most $MAX_CHARS characters altogether; there is no room for this" }
        return combined
    }

    /** Replaces the prompt with [text], or adds it after what is in force when [append]. What it replaced is kept. */
    fun write(text: String, append: Boolean) {
        val combined = preview(text, append)
        require(combined.isNotBlank()) { "The system prompt would be empty" }
        setAside()
        put(combined)
    }

    /** The built-in one again. What it replaced is kept; nothing is done while it already stands. */
    fun reset() {
        if (isBuiltin) return
        setAside()
        file.delete()
    }

    /** Earlier texts, the latest first; the oldest go past [MAX_KEPT]. */
    fun history(): List<Version> = kept.listFiles { f -> f.isFile && f.name.endsWith(SUFFIX) }
        ?.mapNotNull { runCatching { version(it) }.getOrNull() }
        // Two kept in one millisecond are told apart by their copy's number, the higher being the later.
        ?.sortedWith(compareByDescending<Pair<Version, Int>> { it.first.atMs }.thenByDescending { it.second })
        ?.map { it.first }
        ?: emptyList()

    /** Puts an earlier text back. What it replaces is kept. */
    fun restore(version: Version) {
        setAside()
        put(version.text)
    }

    /** An earlier text from its file, whose name is the moment and, after a dash, the copy's number. */
    private fun version(kept: File): Pair<Version, Int>? {
        val stem = kept.name.removeSuffix(SUFFIX)
        val atMs = stem.substringBefore('-').toLongOrNull() ?: return null
        val copy = stem.substringAfter('-', "0").toIntOrNull() ?: return null
        return Version(atMs, kept.readText(Charsets.UTF_8).trimEnd(), kept) to copy
    }

    /** What is in force now goes among the earlier texts. */
    private fun setAside() {
        if (!kept.isDirectory && !kept.mkdirs()) throw IOException("The folder of earlier prompts could not be made")
        val stamp = clock()
        var copy = File(kept, "$stamp$SUFFIX")
        var n = 0
        // Two changes in one millisecond, as in a test whose clock stands still: the later is the later still.
        while (copy.exists()) copy = File(kept, "$stamp-${++n}$SUFFIX")
        copy.writeText(current() + "\n", Charsets.UTF_8)
        for (old in history().drop(MAX_KEPT)) old.kept.delete()
    }

    private fun put(text: String) {
        val folder = file.absoluteFile.parentFile
        if (!folder.isDirectory && !folder.mkdirs()) throw IOException("The agent's folder could not be made")
        file.writeText(text + "\n", Charsets.UTF_8)
    }

    companion object {
        const val FILE_NAME = "SYSTEM_PROMPT.md"

        /**
         * Kept short, as the instructions are: on a small model every line here
         * is a line the conversation cannot use, and it is read on every turn.
         */
        const val MAX_CHARS = 6000

        /** How many earlier texts are kept. */
        const val MAX_KEPT = 10

        private const val KEPT_DIR = "prompt-history"
        private const val SUFFIX = ".md"
    }
}
