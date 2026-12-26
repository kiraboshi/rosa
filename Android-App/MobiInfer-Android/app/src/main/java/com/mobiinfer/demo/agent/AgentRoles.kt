package com.mobiinfer.demo.agent

import java.io.File

/**
 * A part a subagent can be asked to play, from a markdown file with a front
 * matter block, as in pi's agent files:
 *
 *     ---
 *     name: researcher
 *     description: Finds and reads sources for one question.
 *     tools: web_search, fetch_url
 *     ---
 *     The brief written to the subagent as its role.
 *
 * `tools` names the parent's tools the role may use; `*` or no line means all
 * of them. Files live in `filesDir/agent/agents/`; one that cannot be read as
 * a role is skipped. The general-purpose role is always available.
 */
data class AgentRole(
    val name: String,
    val description: String,
    /** Null for every tool the parent has. */
    val tools: Set<String>?,
    val instructions: String,
)

object AgentRoles {

    val GENERAL = AgentRole("general", "General-purpose assistant for any kind of task.", null, "")

    private const val MAX_FILE_CHARS = 64 * 1024
    private val NAME = Regex("^[A-Za-z0-9_-]{1,40}$")

    /** Every readable role file in [directory], by name; empty when there is none. */
    fun load(directory: File?): List<AgentRole> {
        val files = directory?.takeIf { it.isDirectory }?.listFiles { file -> file.isFile && file.name.endsWith(".md", ignoreCase = true) }
            ?.toList().orEmpty()
        return files.mapNotNull { file ->
            val text = runCatching {
                file.takeIf { it.length() in 1..(MAX_FILE_CHARS * 4L) }?.readText(Charsets.UTF_8)?.take(MAX_FILE_CHARS)
            }.getOrNull()
            text?.let(::parse)
        }.sortedBy { it.name }
    }

    /** The role a file describes, or null when it is not one. */
    internal fun parse(text: String): AgentRole? {
        val parsed = FrontMatter.parse(text) ?: return null
        val fields = parsed.fields
        val name = fields["name"] ?: return null
        // "general" is the built-in role; a file cannot replace it.
        if (!NAME.matches(name) || name == GENERAL.name) return null
        val listed = fields["tools"]?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }
        val tools = when {
            listed == null || listed.any { it == "*" } -> null
            else -> listed.toSet()
        }
        return AgentRole(name, fields["description"].orEmpty(), tools, parsed.body)
    }
}
