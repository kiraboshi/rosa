package com.mobiinfer.demo.agent.secrets

import java.io.File
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Seals and opens bytes with a key that stays where it was made: the phone's
 * keystore on the device, a key held in memory in tests.
 */
interface Protector {
    /** [plain] as bytes only the key can read back. */
    fun seal(plain: ByteArray): ByteArray

    /** What [seal] made of some bytes; throws when they were not its making, or were changed since. */
    fun open(sealed: ByteArray): ByteArray
}

/** What a secret may be called, so that the name is safe as a file name and inside `${secret:name}`. */
object SecretNames {
    const val MAX = 48
    private val SHAPE = Regex("^[a-z0-9][a-z0-9_.-]{0,47}$")

    fun isName(name: String): Boolean = SHAPE.matches(name)

    /** Throws, with the rule, when [name] is not a name. */
    fun check(name: String) {
        require(isName(name)) {
            "A secret's name is 1 to $MAX lower-case letters, digits, '.', '_' or '-', starting with a letter or digit; \"$name\" is not"
        }
    }
}

/**
 * Secrets for the agent's plugins: each sealed with [protector] and kept in
 * a file of its own under [directory]. A value is read only to be put into a
 * request the app itself makes; nothing here writes one to a log or a list.
 */
class SecretStore(private val directory: File, private val protector: Protector) {

    /** The names there are, in alphabetical order. */
    @Synchronized
    fun names(): List<String> = kept().map { it.name }.sorted()

    /** The value of [name], or null when there is none, or when it cannot be read back. */
    @Synchronized
    fun get(name: String): String? {
        val file = file(name) ?: return null
        val sealed = try {
            file.readBytes()
        } catch (_: IOException) {
            return null
        }
        return try {
            String(protector.open(sealed), Charsets.UTF_8)
        } catch (_: Exception) {
            null
        }
    }

    /** The names whose file is there but reads back as nothing: the key changed under them, or a file was damaged. */
    @Synchronized
    fun unreadable(): List<String> = names().filter { name ->
        val sealed = try {
            file(name)?.readBytes()
        } catch (_: IOException) {
            null
        }
        sealed != null && runCatching { protector.open(sealed) }.isFailure
    }

    /** Saves [value] under [name], taking the place of what was saved under it before. */
    @Synchronized
    fun put(name: String, value: String) {
        SecretNames.check(name)
        val trimmed = value.trim()
        require(trimmed.isNotEmpty()) { "A secret has a value" }
        require(trimmed.length <= MAX_VALUE) { "A secret is at most $MAX_VALUE characters" }
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("The secrets' folder could not be made")
        val target = file(name) ?: throw IllegalArgumentException("Not a name for a secret: \"$name\"")
        // Sealed first: a value that cannot be sealed is never written, and the old one stays.
        val sealed = protector.seal(trimmed.toByteArray(Charsets.UTF_8))
        val partial = File(directory, "$name.partial")
        partial.writeBytes(sealed)
        try {
            // A rename over the file of before, so that a value is never a file half of each.
            Files.move(partial.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(partial.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        } catch (e: IOException) {
            partial.delete()
            throw IOException("The secret could not be saved", e)
        }
    }

    /** Forgets [name]; false when there was none. */
    @Synchronized
    fun remove(name: String): Boolean = file(name)?.delete() == true

    /** The file of [name], or null when the name is no name or would lead out of the folder. */
    private fun file(name: String): File? {
        if (!SecretNames.isName(name)) return null
        val file = File(directory, name)
        return file.takeIf { it.canonicalFile.parentFile == directory.canonicalFile }
    }

    /** The files that are secrets, in the folder only; a half-written one is not one yet. */
    private fun kept(): List<File> = directory.listFiles { entry -> entry.isFile && SecretNames.isName(entry.name) }.orEmpty().toList()

    private companion object {
        /** Long enough for any key or token, short enough to keep a pasted page out. */
        const val MAX_VALUE = 8_192
    }
}
