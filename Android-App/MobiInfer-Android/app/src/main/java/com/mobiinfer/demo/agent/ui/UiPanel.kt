package com.mobiinfer.demo.agent.ui

/**
 * A panel the agent designed: one page of HTML, shown in the chat. One made
 * with [replaces] takes the place of the panel that the call with that id
 * showed: the chat keeps one panel on that line, the newest.
 */
data class UiPanel(
    val title: String,
    val html: String,
    /** The call id of the panel this one takes the place of, when it does. */
    val replaces: String? = null,
) {
    companion object {
        const val MAX_TITLE = 120
        const val MAX_HTML = 64 * 1024
        const val MAX_ID = 120

        /** The panel as the model gave it, checked; throws with a message for the model when it cannot be shown. */
        fun of(title: String, html: String, replaces: String? = null): UiPanel {
            val name = title.trim()
            require(name.isNotEmpty()) { "Give the panel a title" }
            require(name.length <= MAX_TITLE) { "The title is at most $MAX_TITLE characters" }
            val page = html.trim()
            require(page.isNotEmpty()) { "Give the panel's HTML" }
            require(page.length <= MAX_HTML) {
                "The panel is at most ${MAX_HTML / 1024} KB of HTML; keep scripts and styles short, and data small"
            }
            require(page.none { it == '\u0000' }) { "The HTML has a stray character in it" }
            val taken = replaces?.trim()?.takeIf { it.isNotEmpty() }
            require(taken == null || taken.length <= MAX_ID) { "The id of the panel to take the place of is at most $MAX_ID characters" }
            return UiPanel(name, page, taken)
        }

        /** A panel as it was saved; null when it is not one worth showing. */
        fun restore(title: String, html: String, replaces: String? = null): UiPanel? =
            html.takeIf { it.isNotBlank() && it.length <= MAX_HTML }
                ?.let { UiPanel(title, it, replaces?.takeIf { it.isNotEmpty() }?.take(MAX_ID)) }
    }
}
