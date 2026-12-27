package com.mobiinfer.demo.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The changelog kept in the agent's workspace: each build once, newest on top, the agent's own words kept. */
class BuildNotesTest {

    @Test
    fun withNoFileEveryBuildIsWrittenNewestFirst() {
        assertTrue(BuildNotes.missing(null).map { it.mark } == BuildNotes.BUILDS.map { it.mark })

        val text = BuildNotes.merged(null, BuildNotes.missing(null))

        assertTrue(text.take(120), text.startsWith("# What changed in this app\n\n## Controlled experiments\n<!-- controlled-experiments -->\n- "))
        val first = text.indexOf("<!-- build-2 -->")
        val second = text.indexOf("<!-- build-1 -->")
        assertTrue(first in 1 until second)
        assertTrue(text.takeLast(120), text.endsWith("and a control endpoint for a caller that holds the token.\n"))
    }

    @Test
    fun aBuildIsAddedOnTopOnceAndWhatTheAgentWroteStays() {
        val before = BuildNotes.merged(null, BuildNotes.BUILDS.drop(1))
        val own = "\n## Notes of my own\n- Kira likes short answers.\n"

        // Only the one build that is not there yet is written, above what was there.
        val added = BuildNotes.missing(before)
        assertEquals(listOf("controlled-experiments"), added.map { it.mark })
        val after = BuildNotes.merged(before + own, added)

        assertTrue(after.startsWith("# What changed in this app\n\n## Controlled experiments\n<!-- controlled-experiments -->\n"))
        assertTrue(after.indexOf("<!-- controlled-experiments -->") < after.indexOf("<!-- build-3 -->"))
        assertTrue(after.contains("## Notes of my own\n- Kira likes short answers."))
        assertEquals(1, Regex("<!-- build-2 -->").findAll(after).count())
        assertEquals(1, Regex("(?m)^# .*$").findAll(after).count())
        // Written again on the next start: nothing changes.
        assertTrue(BuildNotes.missing(after).isEmpty())
    }
}
