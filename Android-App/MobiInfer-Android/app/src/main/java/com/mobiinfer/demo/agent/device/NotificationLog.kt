package com.mobiinfer.demo.agent.device

import com.mobiinfer.demo.agent.AgentJson
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * What other apps posted, as the app's own listener saw it: the newest
 * [MAX_KEPT], for [MAX_AGE_MS] at most, in one file of the app's own. So the
 * agent can be asked about a notification that came while nobody was looking.
 * It holds only what other apps chose to show on the lock screen, and what is
 * a week old is dropped.
 *
 * Pure, so it is tried on the JVM.
 */
class NotificationLog(private val file: File, private val clock: () -> Long = System::currentTimeMillis) {
    private val lock = Any()
    private val kept = ArrayList<Posted>()
    private var read = false

    /** The newest [limit] first; only those of an app whose name or package contains [of], when it is given. */
    fun recent(limit: Int, of: String? = null): List<Posted> = synchronized(lock) {
        val wanted = of?.trim().orEmpty()
        all().asReversed()
            .filter { clock() - it.at <= MAX_AGE_MS }
            .filter {
                wanted.isEmpty() || it.app.contains(wanted, ignoreCase = true) || it.label?.contains(wanted, ignoreCase = true) == true
            }
            .take(limit.coerceAtLeast(0))
    }

    /** Notes one from the package [app], posted at [at]. */
    fun add(app: String, title: String?, text: String?, at: Long = clock()) = synchronized(lock) {
        all()
        kept += Posted(at, app, title.orEmpty().take(MAX_TITLE), text.orEmpty().take(MAX_TEXT))
        trim()
        // A notification that cannot be noted is no reason to trouble the phone.
        runCatching { write() }
    }

    fun clear() = synchronized(lock) {
        all()
        kept.clear()
        file.delete()
    }

    /** How many are kept that are not too old, as [recent] would give them. */
    fun size(): Int = synchronized(lock) { all().count { clock() - it.at <= MAX_AGE_MS } }

    /** What the file holds, oldest first; anything unreadable in it is left out. */
    private fun all(): List<Posted> {
        if (!read) {
            kept.clear()
            kept += load()
            trim()
            read = true
        }
        return kept
    }

    private fun load(): List<Posted> {
        val lines = runCatching { file.takeIf { it.isFile }?.readLines() }.getOrNull() ?: return emptyList()
        return lines.mapNotNull { line ->
            runCatching {
                val raw = AgentJson.parseObject(line)
                Posted((raw["at"] as? Number)?.toLong() ?: return@mapNotNull null, raw["app"].toString(), raw["title"].toString(), raw["text"].toString())
            }.getOrNull()
        }.sortedBy { it.at }
    }

    private fun trim() {
        val now = clock()
        kept.removeAll { now - it.at > MAX_AGE_MS }
        while (kept.size > MAX_KEPT) kept.removeAt(0)
    }

    private fun write() {
        if (!file.parentFile.isDirectory && !file.parentFile.mkdirs()) return
        val partial = File(file.parentFile, file.name + ".partial")
        partial.writeText(kept.joinToString("\n", postfix = if (kept.isEmpty()) "" else "\n") {
            AgentJson.write(mapOf("at" to it.at, "app" to it.app, "title" to it.title, "text" to it.text))
        })
        try {
            Files.move(partial.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(partial.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    companion object {
        /** A page of the phone's morning, not a history of it. */
        const val MAX_KEPT = 100

        /** What is older than a week is nobody's to read back here. */
        const val MAX_AGE_MS = 7L * 24 * 60 * 60 * 1000
        const val MAX_TITLE = 200
        const val MAX_TEXT = 500
    }
}
