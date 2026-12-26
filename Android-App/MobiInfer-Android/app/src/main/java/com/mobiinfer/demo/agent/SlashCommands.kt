package com.mobiinfer.demo.agent

/**
 * A line the user typed that starts with a slash: a command for the app, not
 * for the model. Only a lone word counts, so a path such as `/tmp/file` is
 * still an ordinary message.
 */
sealed class SlashCommand {
    /** A fresh conversation. */
    data object New : SlashCommand()

    /** Summarise the older turns before the agent's next reply. */
    data object Compact : SlashCommand()

    /** List what the agent can do. */
    data object Tools : SlashCommand()

    /** Read the agent's plugins again: ones added, changed or switched on since. */
    data object Reload : SlashCommand()

    /** Send this conversation to the online model, or back to the phone if it already goes there. */
    data object Online : SlashCommand()

    data object Help : SlashCommand()

    /** Starts like a command but is none; the user is shown the list. */
    class Unknown(val word: String) : SlashCommand()

    companion object {
        /** The known commands, each without its slash. */
        val NAMES = listOf("new", "compact", "tools", "online", "reload", "help")

        fun parse(text: String): SlashCommand? {
            val line = text.trim()
            if (!line.startsWith('/')) return null
            val word = line.substring(1).substringBefore(' ').substringBefore('\t').substringBefore('\n')
            if (word.isEmpty() || word.contains('/')) return null
            return when (word.lowercase()) {
                "new" -> New
                "compact" -> Compact
                "tools" -> Tools
                "online" -> Online
                "reload" -> Reload
                "help" -> Help
                else -> Unknown(word)
            }
        }
    }
}
