package com.mobiinfer.demo.agent.memory

import com.mobiinfer.demo.agent.AgentJson
import java.io.File
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** One thing remembered: a short text, with an id the agent can name to forget it. */
data class Memory(val id: String, val text: String, val createdMs: Long, val usedMs: Long)

/**
 * What the agent remembers between chats. Asked on the first evening what it
 * knew of the user, it answered from a file it kept itself and guessed; here
 * the app keeps it. Each memory is a file of its own under [directory]; a
 * prompt carries the newest few within a bound ([block]), and `recall` looks
 * through the rest by words.
 *
 * Pure, so all of it is tried on the JVM.
 */
class MemoryStore(private val directory: File, private val clock: () -> Long = System::currentTimeMillis) {

    /** Every memory, the one used or made most recently first. */
    @Synchronized
    fun all(): List<Memory> = entries().sortedWith(compareByDescending<Memory> { it.usedMs }.thenByDescending { it.createdMs }.thenBy { it.id })

    @Synchronized
    fun get(id: String): Memory? = entries().firstOrNull { it.id == id }

    /**
     * Saves [text]. The same text saved again is not saved twice. When the
     * store is full, the memory used longest ago makes room.
     */
    @Synchronized
    fun add(text: String): Outcome {
        val clean = text.trim()
        require(clean.isNotEmpty()) { "Say what to remember" }
        require(clean.length <= MAX_TEXT) { "A memory is at most $MAX_TEXT characters; keep it to one thing" }
        entries().firstOrNull { it.text == clean }?.let { return Outcome(it, added = false, replaced = null) }
        val now = clock()
        val existing = entries()
        val dropped = existing.takeIf { it.size >= MAX_ENTRIES }?.minWithOrNull(compareBy<Memory> { it.usedMs }.thenBy { it.createdMs })
        dropped?.let { file(it.id).delete() }
        val memory = Memory("m${existing.maxOfOrNull { it.id.removePrefix("m").toIntOrNull() ?: 0 }?.plus(1) ?: 1}", clean, now, now)
        write(memory)
        return Outcome(memory, added = true, replaced = dropped)
    }

    /** Forgets [id]; false when there is none. */
    @Synchronized
    fun remove(id: String): Boolean = isId(id) && file(id).delete()

    /** Forgets everything; how many there were. */
    @Synchronized
    fun clear(): Int = entries().count { file(it.id).delete() }

    /** Notes that [id] was used now, so that it stays among the ones a prompt carries. */
    @Synchronized
    fun touch(id: String) {
        val memory = get(id) ?: return
        write(memory.copy(usedMs = clock()))
    }

    /**
     * Saves what [facts] gives, once for this store: a note is kept beside
     * the memories that it was done, so a later start reads nothing in
     * again. The same text is not saved twice in any case ([add]).
     */
    @Synchronized
    fun importOnce(facts: () -> List<String>) {
        val note = File(directory, IMPORTED)
        if (note.isFile) return
        for (fact in facts()) add(fact)
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("The memory's folder could not be made")
        note.writeText("What the agent kept before it had a memory was read in.\n")
    }

    /**
     * The memories that match [query] by words, the best matches first and
     * the newer before the older when they match equally. Each one matched
     * counts as used. A query with no word in it matches nothing.
     */
    @Synchronized
    fun search(query: String, limit: Int = SEARCH_LIMIT): List<Memory> {
        val words = words(query)
        if (words.isEmpty()) return emptyList()
        val scored = entries().map { memory -> memory to words.count { memory.text.lowercase().contains(it) } }
            .filter { it.second > 0 }
            .sortedWith(compareByDescending<Pair<Memory, Int>> { it.second }.thenByDescending { it.first.usedMs })
            .map { it.first }
        for (memory in scored) touch(memory.id)
        return scored.take(limit).map { get(it.id) ?: it }
    }

    /**
     * The lines a prompt carries: the newest memories that fit in [limitChars]
     * characters, at least one, each with its id.
     */
    @Synchronized
    fun block(limitChars: Int): List<String> {
        val lines = ArrayList<String>()
        var used = 0
        for (memory in all()) {
            val line = "- ${memory.id}: ${memory.text.replace(Regex("\\s+"), " ")}"
            if (lines.isNotEmpty() && used + line.length > limitChars) break
            lines += line
            used += line.length
        }
        return lines
    }

    class Outcome(val memory: Memory, /** False when the same text was saved before. */ val added: Boolean, /** The memory that made room, when one had to. */ val replaced: Memory?)

    private fun entries(): List<Memory> = directory.listFiles { entry -> entry.isFile && entry.name.endsWith(SUFFIX) }.orEmpty()
        .mapNotNull { file ->
            runCatching {
                val raw = AgentJson.parseObject(file.readText(Charsets.UTF_8))
                val id = raw["id"].toString()
                // A file that is not a memory of ours, whatever it is named, is left alone and not read.
                require(ID.matches(id))
                Memory(id, raw["text"].toString(), (raw["createdMs"] as? Number)?.toLong() ?: 0L, (raw["usedMs"] as? Number)?.toLong() ?: 0L)
            }.getOrNull()
        }

    private fun file(id: String): File = File(directory, id + SUFFIX)

    private fun isId(id: String): Boolean = ID.matches(id)

    private fun write(memory: Memory) {
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("The memory's folder could not be made")
        val target = file(memory.id)
        val partial = File(directory, memory.id + SUFFIX + ".partial")
        partial.writeText(AgentJson.write(mapOf("id" to memory.id, "text" to memory.text, "createdMs" to memory.createdMs, "usedMs" to memory.usedMs)))
        try {
            Files.move(partial.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(partial.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        } catch (e: IOException) {
            partial.delete()
            throw IOException("The memory could not be saved", e)
        }
    }

    /** The words a query is matched by. The small words of English are in nearly every memory, so they are left out unless they are all there is. */
    private fun words(text: String): List<String> {
        val all = text.lowercase().split(Regex("[^\\p{L}\\p{N}']+")).filter { it.length >= 2 || (it.length == 1 && it[0].isDigit()) }.distinct()
        return all.filterNot { it in SMALL_WORDS }.ifEmpty { all }
    }

    companion object {
        /** A memory is one thing said shortly; these are tried in tests too. */
        const val MAX_TEXT = 500
        const val MAX_ENTRIES = 200
        const val BLOCK_CHARS = 900
        private const val SUFFIX = ".json"
        private const val IMPORTED = "imported"
        private const val SEARCH_LIMIT = 8
        private val ID = Regex("^m[0-9]{1,6}$")
        private val SMALL_WORDS = setOf(
            "the", "a", "an", "and", "or", "of", "to", "in", "on", "at", "is", "are", "was", "were", "be", "been", "it", "its",
            "for", "with", "that", "this", "these", "those", "as", "by", "do", "does", "did", "has", "have", "had", "not", "but", "from",
        )
    }
}
