package com.mobiinfer.demo.agent.device

/**
 * What a key looks like on a line of text: a long unbroken run of letters,
 * digits, `_` and `-` with digits in it, that is neither a hex digest nor a
 * UUID. Used to keep a key out of places it should not be put, and to know one
 * when it is pasted.
 */
object SecretShapes {

    /** A run of at least 20 characters, not the tail of a path, a link or a base64 blob. */
    private val RUN = Regex("(?<![A-Za-z0-9_+/=-])([A-Za-z0-9_-]{20,})(?![A-Za-z0-9_+=])")
    private val UUID_LIKE = Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")
    private val HEX = Regex("^[0-9a-fA-F]+$")

    /** How keys of well-known services begin. */
    private val PREFIXES = listOf(
        "sk-", "sk_", "bsk_", "pk_live_", "pk_test_", "rk_live_", "rk_test_", "ak_live_", "AKIA", "ASIA", "ghp_", "gho_",
        "github_pat_", "xoxb_", "xoxp_", "xoxa_", "AIza", "hf_", "glpat-", "npm_", "r8_", "shpat_", "shpss_", "sbp_",
        "docker.pat_", "dop_v1_", "key-", "Bearer ",
    )

    /** The first run in [text] that looks like a key; null when none does. */
    fun first(text: String): String? = RUN.findAll(text).map { it.groupValues[1] }.firstOrNull(::isSecret)

    /** Whether [run], one unbroken token, looks like a key. */
    fun isSecret(run: String): Boolean {
        if (run.length < 20 || run.none { it.isDigit() } || run.none { it.isLetter() }) return false
        // A checksum or an id is not a secret.
        if (UUID_LIKE.matches(run) || HEX.matches(run)) return false
        val prefixed = PREFIXES.any { prefix ->
            run.startsWith(prefix, ignoreCase = true) || prefix.length > 4 && run.contains(prefix, ignoreCase = true)
        }
        if (prefixed) return true
        // Without a known beginning, a key is long and mixes cases; a name is written in one case.
        return run.length >= 32 && run.any { it.isUpperCase() } && run.any { it.isLowerCase() }
    }

    /** [text] with every run that looks like a key changed to [mark]. */
    fun redact(text: String, mark: String = "***"): String = RUN.replace(text) { if (isSecret(it.value)) mark else it.value }
}
