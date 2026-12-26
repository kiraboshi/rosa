package com.mobiinfer.demo.agent.device

import java.io.File
import java.io.IOException

/**
 * The agent's own folder, for files it reads and writes. Paths are relative
 * to it and never leave it.
 */
class Workspace(val root: File) {

    /** The file a relative [path] names; throws when it would leave the workspace. */
    fun resolve(path: String): File {
        val parts = path.trim().replace('\\', '/').split('/').filter { it.isNotEmpty() && it != "." }
        if (parts.isEmpty()) throw IllegalArgumentException("Name a file inside the workspace")
        if (parts.any { it == ".." }) throw IllegalArgumentException("Paths stay inside the workspace")
        val file = File(root, parts.joinToString("/"))
        // A link inside the workspace must not lead out of it either.
        if (!file.canonicalPath.startsWith(root.canonicalPath + File.separator)) {
            throw IllegalArgumentException("Paths stay inside the workspace")
        }
        return file
    }

    /** A folder's entries, or one file's size. [path] empty is the workspace itself. */
    fun list(path: String): String {
        val target = if (path.isBlank()) root.canonicalFile else resolve(path)
        if (!target.exists()) {
            // Nothing has been written yet: the workspace itself is not made until the first file is.
            if (path.isBlank()) return "The workspace is empty."
            throw IllegalArgumentException("Nothing is at \"$path\" yet")
        }
        if (target.isFile) return "\"$path\" is a file of ${target.length()} bytes."
        val names = target.list()?.sorted() ?: throw IOException("The folder \"$path\" could not be read")
        if (names.isEmpty()) return "The folder \"${path.ifBlank { "/" }}\" is empty."
        val shown = names.take(MAX_ENTRIES).joinToString("\n") { name ->
            val entry = File(target, name)
            if (entry.isDirectory) "$name/" else "$name  (${entry.length()} bytes)"
        }
        return "Contents of \"${path.ifBlank { "/" }}\":\n$shown" +
            if (names.size > MAX_ENTRIES) "\n... and ${names.size - MAX_ENTRIES} more" else ""
    }

    /** Text from a file, from character [offset], at most [maxChars] of it. */
    fun read(path: String, offset: Int, maxChars: Int): String {
        val file = resolve(path)
        if (!file.isFile) throw IllegalArgumentException("There is no file at \"$path\"")
        if (file.length() > MAX_READ_BYTES) throw IllegalArgumentException("\"$path\" is too large to read (${file.length()} bytes)")
        val bytes = file.readBytes()
        if (bytes.take(BINARY_SNIFF_BYTES).any { it == 0.toByte() }) throw IllegalArgumentException("\"$path\" is not a text file")
        val text = String(bytes, Charsets.UTF_8)
        val start = offset.coerceIn(0, text.length)
        val end = minOf(text.length, start + maxChars.coerceAtLeast(1))
        val continuation = when {
            end < text.length -> "\n\n[Characters ${start + 1} to $end of ${text.length}. Call read_file again with offset=$end to read on.]"
            start > 0 -> "\n\n[The end of the file, from character ${start + 1}.]"
            else -> ""
        }
        return text.substring(start, end) + continuation
    }

    /** Writes [text] to [path], making folders on the way; appends when [append] and the file exists. */
    fun write(path: String, text: String, append: Boolean = false): String {
        if (text.toByteArray(Charsets.UTF_8).size > MAX_WRITE_BYTES) {
            throw IllegalArgumentException("That is more than ${MAX_WRITE_BYTES / 1024} KB; write it in parts")
        }
        val file = resolve(path)
        val existed = file.exists()
        if (existed && file.isDirectory) throw IllegalArgumentException("\"$path\" is a folder")
        if (!file.parentFile!!.isDirectory && !file.parentFile!!.mkdirs()) throw IOException("The folder for \"$path\" could not be made")
        if (append && existed) file.appendText(text, Charsets.UTF_8) else file.writeText(text, Charsets.UTF_8)
        return if (append && existed) "Added ${count(text.length)} to \"$path\"." else "Wrote ${count(text.length)} to \"$path\"."
    }

    private fun count(characters: Int): String =
        "$characters character" + if (characters == 1) "" else "s"

    companion object {
        const val MAX_ENTRIES = 200
        const val MAX_READ_BYTES = 512 * 1024
        const val MAX_WRITE_BYTES = 256 * 1024
        private const val BINARY_SNIFF_BYTES = 8192
    }
}
