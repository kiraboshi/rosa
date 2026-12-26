package com.mobiinfer.demo.agent.extend

import com.mobiinfer.demo.agent.AgentJson
import com.mobiinfer.demo.agent.device.Capability
import com.mobiinfer.demo.agent.secrets.SecretNames

/**
 * What a plugin says about itself, in its `plugin.json`. [capabilities] names
 * what it may touch on the phone: a plugin can only use the parts of the
 * device bridge that it declared here, and every one of them still passes the
 * capability guard, so the user is asked as for any other tool.
 */
data class PluginManifest(
    val name: String,
    val version: String,
    val description: String,
    val capabilities: Set<Capability>,
    /** Names of secrets saved in the app's Settings that the plugin may refer to in request headers; their values never reach it. */
    val secrets: List<String> = emptyList(),
)

object PluginManifests {

    /**
     * Reads a manifest. The model's [json] is thrown back with a message it
     * can act on when something is wrong; [taken] are names other plugins have.
     */
    fun parse(json: String, taken: Set<String> = emptySet()): PluginManifest {
        val raw = try {
            AgentJson.parseObject(json)
        } catch (e: Exception) {
            throw IllegalArgumentException("The manifest is not a JSON object: ${e.message}")
        }
        val name = (raw["name"] as? String)?.trim().orEmpty()
        checkName(name)
        require(name !in taken) { "There is a plugin named \"$name\" already; use update_plugin, or give this one another name" }
        val version = (raw["version"] as? String)?.trim().orEmpty()
        require(version.length in 1..MAX_VERSION && version.all { it.isLetterOrDigit() || it in ".-+" }) {
            "The version is a short label such as \"1.0\""
        }
        val description = (raw["description"] as? String)?.trim().orEmpty()
        require(description.length in 1..MAX_DESCRIPTION) { "Give the plugin a description of $MAX_DESCRIPTION characters at most" }
        val listed = raw["capabilities"] ?: emptyList<String>()
        require(listed is List<*> && listed.all { it is String }) { "capabilities is a list of names, such as [\"apps\", \"location\"]" }
        @Suppress("UNCHECKED_CAST")
        // However the model wrote them, they are the lower-case names the app knows.
        val names = (listed as List<String>).map { it.lowercase() }
        val known = Capability.entries.associateBy { it.name.lowercase() }
        require(names.all { it in known }) {
            "Unknown capabilities: ${names.filter { it !in known }.joinToString(", ")}. " +
                "A plugin may declare: ${known.keys.sorted().joinToString(", ")}"
        }
        val listedSecrets = raw["secrets"] ?: emptyList<String>()
        require(listedSecrets is List<*> && listedSecrets.all { it is String }) {
            "secrets is a list of names of secrets saved in the app's Settings, such as [\"deepseek\", \"brave\"]"
        }
        // However the model wrote them, they are the lower-case names the store knows.
        val secrets = (listedSecrets as List<String>).map { it.trim().lowercase() }.distinct()
        secrets.forEach { SecretNames.check(it) }
        val capabilities = names.map { known.getValue(it) }.toSet()
        require(secrets.isEmpty() || Capability.HTTP in capabilities) {
            "A plugin with secrets needs the \"http\" capability, since a request header is the only place it can use one"
        }
        return PluginManifest(name, version, description, capabilities, secrets)
    }

    /** The manifest as it is stored next to the script. */
    fun write(manifest: PluginManifest): String = AgentJson.write(
        buildMap {
            put("name", manifest.name)
            put("version", manifest.version)
            put("description", manifest.description)
            put("capabilities", manifest.capabilities.map { it.name.lowercase() }.sorted())
            // Left out when there are none, so that a manifest written before secrets existed reads as unchanged.
            if (manifest.secrets.isNotEmpty()) put("secrets", manifest.secrets)
        },
    )

    /** Checks a name alone: for a plugin being written, whatever way it comes. */
    fun checkName(name: String) {
        require(NAME.matches(name)) {
            "Plugin names are 1 to 32 lower-case letters, digits, '_' or '-', and start with a letter or digit; \"$name\" is not"
        }
        require(name !in RESERVED) { "\"$name\" is a name the app keeps for itself" }
    }

    const val MAX_SOURCE_CHARS = 48 * 1024
    private const val MAX_VERSION = 32
    private const val MAX_DESCRIPTION = 1000
    private val NAME = Regex("^[a-z0-9][a-z0-9_-]{0,31}$")

    /** Tool names plugins share with the app's own; also not allowed as plugin names. */
    val RESERVED: Set<String> = setOf("mobi", "android", "console", "java", "__proto__", "constructor", "prototype")
}
