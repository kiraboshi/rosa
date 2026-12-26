package com.mobiinfer.demo.agent.device

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LogcatTrimTest {

    private val log = (1..10).joinToString("\n") { "line $it: something happened" }

    @Test
    fun theLastLinesAreKeptWithANoteOnThoseBefore() {
        assertEquals(
            "[7 matching lines before these were left out; use a filter to narrow it.]\n" +
                "line 8: something happened\nline 9: something happened\nline 10: something happened",
            LogcatTrim.trim(log, 3, null),
        )
        // Everything that was asked for is there: no note. ("line 1" also sits in "line 10".)
        assertEquals("line 1: something happened\nline 10: something happened", LogcatTrim.trim(log, 2, "line 1"))
    }

    @Test
    fun aFilterKeepsOnlyTheLinesThatContainIt() {
        assertEquals("line 1: something happened\nline 10: something happened", LogcatTrim.trim(log, 5, "line 1"))
        assertEquals(
            "[1 matching lines before these were left out; use a filter to narrow it.]\nline 10: something happened",
            LogcatTrim.trim(log, 1, "line 1"),
        )
        // The filter pays no mind to case, and is taken literally.
        assertEquals(log, LogcatTrim.trim(log, 500, "SOMETHING"))
        assertEquals("(No line of the log contains \"line [12]:\".)", LogcatTrim.trim(log, 5, "line [12]:"))
        assertEquals("(No line of the log contains \"nothing\".)", LogcatTrim.trim(log, 5, "nothing"))
    }

    @Test
    fun anEmptyLogSaysSo() {
        assertEquals("(The log is empty.)", LogcatTrim.trim("", 10, null))
        assertEquals("(The log is empty.)", LogcatTrim.trim("\n  \n", 10, null))
    }

    @Test
    fun longLinesAreCutToOneScreenLine() {
        val long = "x".repeat(LogcatTrim.MAX_LINE + 50)
        val trimmed = LogcatTrim.trim("start\n$long\nend", 10, null)
        val lines = trimmed.lines()
        assertEquals(listOf("start", "x".repeat(LogcatTrim.MAX_LINE) + "…", "end"), lines)
        assertEquals(LogcatTrim.MAX_LINE + 1, lines[1].length)
    }

    @Test
    fun theWholeIsCutToWhatASmallContextTakesNewestFirst() {
        // Six hundred lines of exactly 300 characters: 39 of them fit in the limit, the rest give way.
        val big = (1..600).joinToString("\n") { "L%03d ".format(it) + "x".repeat(295) }
        val lines = LogcatTrim.trim(big, 500, null).lines()
        assertEquals(
            "[100 matching lines before these were left out; ask for fewer or use a filter, and 461 more of the oldest were cut for size.]",
            lines.first(),
        )
        assertEquals(40, lines.size)
        assertTrue(lines[1].startsWith("L562 "))
        assertTrue(lines.last().startsWith("L600 "))
    }

    @Test
    fun howManyLinesIsKeptWithinBounds() {
        // Nothing asked for is one line; more than there is, is all there is.
        assertEquals(2, LogcatTrim.trim(log, 0, null).lines().size)
        val thousand = (1..1000).joinToString("\n") { "line $it" }
        val lines = LogcatTrim.trim(thousand, 1000, null).lines()
        assertEquals("[500 matching lines before these were left out; use a filter to narrow it.]", lines.first())
        assertEquals(501, lines.size)
        assertEquals("line 1000", lines.last())
    }
}
