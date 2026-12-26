package com.mobiinfer.demo.agent.extend

import com.mobiinfer.demo.agent.FrontMatter
import com.mobiinfer.demo.agent.Skill
import java.io.File
import java.io.IOException

/**
 * The agent's skills, one folder each under [directory], as in Pi:
 *
 *     skills/<name>/SKILL.md
 *
 * A file that cannot be read as a skill is skipped. The agent writes here
 * through [write]; the user may also put files here by hand.
 */
class SkillStore(val directory: File) {

    /** Every readable skill, by name. */
    fun list(): List<Skill> {
        val files = directory.takeIf { it.isDirectory }
            ?.listFiles { file -> file.isDirectory && !file.name.startsWith(".") }
            ?.map { File(it, FILE) }?.filter { it.isFile }.orEmpty()
        return files.mapNotNull { file -> readText(file)?.let(::parse) }.sortedBy { it.name }
    }

    /** The skill called [name]; throws when there is none. */
    fun read(name: String): Skill {
        val skill = readText(file(name))?.let(::parse)
        requireNotNull(skill) { "There is no skill named \"${checked(name)}\"" }
        return skill
    }

    /** Writes [skill] over an existing one of the same name. */
    fun write(name: String, description: String, body: String): Skill {
        check(name, description, body)
        val file = file(name)
        if (!file.parentFile!!.isDirectory && !file.parentFile!!.mkdirs()) throw IOException("The folder for \"$name\" could not be made")
        file.writeText(FrontMatter.write(listOf("name" to name, "description" to description.trim()), body), Charsets.UTF_8)
        return Skill(name, description.trim(), body.trim())
    }

    /** Removes the skill and its folder. Returns false when there is none. */
    fun delete(name: String): Boolean {
        val folder = file(name).parentFile!!
        if (!folder.isDirectory) return false
        folder.deleteRecursively()
        return !folder.exists()
    }

    private fun file(name: String): File {
        val folder = File(directory, checked(name))
        // A link inside the skills folder must not lead out of it.
        if (!folder.canonicalPath.startsWith(directory.canonicalPath + File.separator)) {
            throw IllegalArgumentException("\"$name\" is not a skill name")
        }
        return File(folder, FILE)
    }

    private fun checked(name: String): String {
        checkName(name)
        return name
    }

    private fun readText(file: File): String? = runCatching {
        file.takeIf { it.isFile && it.length() in 1..(MAX_FILE_BYTES) }?.readText(Charsets.UTF_8)?.take(MAX_FILE_CHARS)
    }.getOrNull()

    private fun parse(text: String): Skill? {
        val parsed = FrontMatter.parse(text) ?: return null
        val name = parsed.fields["name"] ?: return null
        if (!NAME.matches(name)) return null
        return Skill(name, parsed.fields["description"].orEmpty(), parsed.body)
    }

    companion object {
        const val FILE = "SKILL.md"
        const val MAX_BODY_BYTES = 24 * 1024
        private const val MAX_DESCRIPTION = 1000
        private const val MAX_FILE_BYTES = 256L * 1024
        private const val MAX_FILE_CHARS = 48 * 1024
        private val NAME = Regex("^[A-Za-z0-9][A-Za-z0-9_-]{0,63}$")

        /** Throws, with a message the model can act on, unless these make a skill. */
        fun check(name: String, description: String, body: String) {
            checkName(name)
            require(description.isNotBlank()) { "Give the skill a one-line description of when to use it" }
            require(description.length <= MAX_DESCRIPTION) { "The description is at most $MAX_DESCRIPTION characters" }
            require(body.isNotBlank()) { "The skill needs a body: what to do when it is loaded" }
            require(body.toByteArray(Charsets.UTF_8).size <= MAX_BODY_BYTES) { "The skill is at most ${MAX_BODY_BYTES / 1024} KB" }
        }

        private fun checkName(name: String) {
            require(NAME.matches(name)) { "A skill's name is 1 to 64 letters, digits, '_' or '-', and starts with a letter or digit" }
        }
    }
}
