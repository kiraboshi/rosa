package com.mobiinfer.demo

/**
 * The title a conversation is given from what the user said in it. The first
 * thing said is often a greeting, which tells nobody what the chat is about,
 * so the first line that says something is taken, with the greeting and the
 * words of a request taken off the front of it. The words themselves stay as
 * they were typed: the title is a quotation, not a heading.
 */
object ChatTitles {

    private val GREETING = Regex(
        "^[\\s,.!?]*(?:hi+|hello+|hey+|yo|ok(?:ay)?|test(?:ing)?|thanks|thank you|ta|wow|nice(?: work| job| one)?|cool|great|" +
            "good (?:morning|evening|afternoon)|sup)[\\s,.!?]*$",
        RegexOption.IGNORE_CASE,
    )

    private val FILLER = Regex(
        "^(?:please|can you|could you|would you|kindly|i want you to|i need you to|i would like you to|i'd like you to|" +
            "hi+|hello+|hey+)(?:[\\s,.!?]+|$)",
        RegexOption.IGNORE_CASE,
    )

    /**
     * The first of [userTexts] that says something, as a title; null when none
     * does. One line only, whatever was typed.
     */
    fun pick(userTexts: List<String>): String? = userTexts.asSequence()
        .map { it.lineSequence().firstOrNull().orEmpty() }
        .map { it.trim() }
        .filter { it.isNotEmpty() && !GREETING.matches(it) && it.any(Char::isLetterOrDigit) }
        .map(::clean)
        .firstOrNull { it.isNotEmpty() }

    /** [text] without the greeting and the request words in front of it; empty when there was nothing else. */
    fun clean(text: String): String {
        var at = text.trim()
        while (true) {
            val next = FILLER.replaceFirst(at, "")
            if (next == at) break
            at = next
        }
        return at.trim()
    }

    /** Whether [title] is only a greeting or a noise word, and so says nothing about the chat. */
    fun saysNothing(title: String): Boolean = GREETING.matches(title.trim())
}
