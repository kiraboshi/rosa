package com.mobiinfer.demo.agent.device

/**
 * What the agent may do to the phone's system settings, on top of what
 * Android itself allows. Reads are free apart from keys that could hold a
 * secret; the switches that keep the phone and the agent's own grants safe
 * are never written.
 */
object SettingsPolicy {

    val NAMESPACES = listOf("system", "secure", "global")

    const val MAX_VALUE = 500

    private val NEVER_WRITE = setOf(
        // The agent's own ways in, and the phone's guards.
        "adb_enabled", "adb_wifi_enabled", "development_settings_enabled", "install_non_market_apps", "package_verifier_enable",
        "accessibility_enabled", "enabled_accessibility_services", "touch_exploration_enabled", "device_provisioned",
    )

    private val SECRETISH = listOf(
        "password", "passwd", "credential", "token", "secret", "lock_pattern", "lockscreen.password", "biometric", "frp",
        // A key by any of its names. The Brave key was read back in clear once, for want of the word.
        "apikey", "api_key", "privatekey", "private_key", "access_key", "secret_key", "client_key", "signing_key", "keystore",
        "_key", "key_", "-key", ".key", "key.",
    )

    /** The namespace as Android spells it; throws when it is none of the three. */
    fun namespace(name: String): String {
        val lower = name.trim().lowercase()
        require(lower in NAMESPACES) { "The namespace is one of: ${NAMESPACES.joinToString(", ")}; \"$name\" is not" }
        return lower
    }

    /** The key, checked for reading; throws when it could hold a secret. */
    fun forKeyRead(key: String): String {
        val clean = key(key)
        require(!secretish(clean)) { "\"$clean\" can hold a secret; the agent does not read it" }
        return clean
    }

    /** The key, checked for writing; throws when it must not be written. */
    fun forKeyWrite(key: String): String {
        val clean = forKeyRead(key)
        require(clean !in NEVER_WRITE) { "\"$clean\" keeps the phone or the agent's own access safe; it is not changed" }
        return clean
    }

    /** The value to store, or null to clear the setting. */
    fun value(value: String?): String? {
        if (value == null || value.isBlank()) return null
        require(value.length <= MAX_VALUE) { "The value is at most $MAX_VALUE characters" }
        val clean = value.trim()
        // The phone's settings are a place every app with the grant can read; a key is kept in the app's own Settings instead.
        require(!SecretShapes.isSecret(clean) && SecretShapes.first(clean) == null) {
            "That value looks like a key or a token, and the phone's settings are not where this agent keeps secrets. " +
                "Ask the user to save it in the app's Settings instead"
        }
        return clean
    }

    private fun key(key: String): String {
        val clean = key.trim()
        require(clean.isNotEmpty() && clean.length <= 200 && clean.all { it.isLetterOrDigit() || it in "._-:$" }) { "Give the setting's key, such as \"screen_brightness\"" }
        return clean
    }

    private fun secretish(key: String): Boolean = SECRETISH.any { key.lowercase().contains(it) }
}
