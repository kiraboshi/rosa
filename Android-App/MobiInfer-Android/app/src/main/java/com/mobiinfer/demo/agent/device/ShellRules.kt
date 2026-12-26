package com.mobiinfer.demo.agent.device

import android.content.SharedPreferences

/**
 * What counts as a command the agent may run, and which ones are "like" one
 * the user allowed for good.
 */
object ShellRules {

    const val MAX_COMMAND = 2000

    /** No root on top of the shell: that is not what was granted. */
    private val ROOT = setOf("su", "sudo")

    private val SHELL_SYNTAX = Regex("[;|&<>`$()\n\r]")

    /**
     * Programs that only read, whatever they are given: a command of one of
     * these may be allowed for good as a whole.
     */
    private val READ_ONLY = setOf(
        "cat", "date", "df", "du", "getprop", "grep", "head", "id", "ls", "netstat", "ps", "ss", "stat", "tail", "top", "uname",
        "uptime", "wc", "whoami",
    )

    /**
     * The subcommands that only read, for programs whose other ones change
     * the phone. A command that changes anything, such as `settings put`,
     * `pm grant` or `input tap`, is confirmed every time it runs.
     */
    private val READ_ONLY_SUBCOMMANDS = mapOf(
        "dumpsys" to setOf(
            "alarm", "audio", "batteryproperties", "batterystats", "connectivity", "cpuinfo", "diskstats", "display",
            "gfxinfo", "input", "location", "meminfo", "netstats", "notification", "phone", "procstats", "sensor",
            "telephony.registry", "thermal", "timezone", "usagestats", "vibrator", "window",
        ),
        "pm" to setOf("dump", "list", "path"),
        "service" to setOf("list"),
        "settings" to setOf("get", "list"),
    )

    /** The command, checked; throws with a message when it is not run. */
    fun check(command: String): String {
        val clean = command.trim()
        require(clean.isNotEmpty()) { "Give the command to run" }
        require(clean.length <= MAX_COMMAND) { "The command is too long" }
        require(clean.none { it == '\u0000' }) { "The command has a stray character in it" }
        val first = clean.split(Regex("\\s+")).first()
        require(first !in ROOT && !first.endsWith("/su")) { "Commands run as the shell user; becoming root is not allowed" }
        // `run-as` on a debug build becomes the app itself, which could read what is kept from the agent: the keys, and the control endpoint's token.
        require(first != "run-as" && !first.endsWith("/run-as")) { "Commands run as the shell user; becoming the app is not allowed" }
        return clean
    }

    /**
     * True when the command is one plain command with arguments: no piping,
     * chaining, redirection or substitution. Only such a command can be
     * "like" one that was allowed for good, since shell syntax could turn a
     * harmless start into anything.
     */
    fun isPlain(command: String): Boolean = !SHELL_SYNTAX.containsMatchIn(command)

    /**
     * What "commands like this one" means for [command], when it may be
     * allowed for good at all: a program that only reads, or such a program
     * with a subcommand that only reads, such as `pm list`.
     *
     * Null when there is nothing to allow: a command that changes anything,
     * shell syntax, a program that runs another, or one that is not named
     * by its bare word. Those are confirmed every time, since what would
     * run without a word to the user could be anything.
     */
    fun prefixOf(command: String): String? {
        if (!isPlain(command)) return null
        val words = command.trim().split(Regex("\\s+"))
        val program = words.first()
        if (program in READ_ONLY) return program
        val subcommand = words.getOrNull(1)?.takeIf { it.first().isLetter() } ?: return null
        return subcommand.takeIf { it in READ_ONLY_SUBCOMMANDS[program].orEmpty() }?.let { "$program $it" }
    }

    /** True when [command] starts with the words of one of [allowed]. */
    fun isAllowed(command: String, allowed: Set<String>): Boolean {
        if (!isPlain(command)) return false
        val words = command.trim().split(Regex("\\s+"))
        return allowed.any { entry ->
            val entryWords = entry.split(' ').filter { it.isNotEmpty() }
            entryWords.isNotEmpty() && words.size >= entryWords.size && words.subList(0, entryWords.size) == entryWords
        }
    }
}

/** The commands the user allowed for good, in the app's private preferences. */
class ShellAllowlist(private val prefs: SharedPreferences) {

    fun entries(): Set<String> = prefs.getStringSet(KEY, null)?.toSet().orEmpty()

    fun allows(command: String): Boolean = ShellRules.isAllowed(command, entries())

    fun add(prefix: String) = prefs.edit().putStringSet(KEY, entries() + prefix).apply()

    fun remove(prefix: String) = prefs.edit().putStringSet(KEY, entries() - prefix).apply()

    companion object {
        private const val KEY = "agent_shell_allowlist"
    }
}
