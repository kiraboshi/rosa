package com.mobiinfer.demo.agent.device

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** What the app's listener noted of other apps: a page of the phone's morning, newest first, and no older than a week. */
class NotificationLogTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private var now = 1_700_000_000_000L

    private val file: File get() = File(tempFolder.root, "notifications.jsonl")

    private fun log() = NotificationLog(file) { now }

    @Test
    fun theNewestComeFirstAndOnlyThoseAskedFor() {
        val log = log()
        assertTrue(log.recent(10).isEmpty())
        log.add("com.whatsapp", "Alice", "Are you coming?", now - 3000)
        log.add("com.x", null, "Bob liked your post", now - 2000)
        now += 1000

        assertEquals(listOf("Bob liked your post", "Are you coming?"), log.recent(10).map { it.text })
        assertEquals("", log.recent(10).first().title)
        // By part of the package or of the name the user knows, either way round.
        assertEquals(listOf("com.whatsapp"), log.recent(10, " whats ")?.map { it.app })
        assertEquals(listOf("Bob liked your post"), log.recent(10, "COM.X").map { it.text })
        assertEquals(listOf("Bob liked your post"), log.recent(1).map { it.text })
        assertTrue(log.recent(0).isEmpty())
        assertEquals(2, log.size())
    }

    @Test
    fun whatIsKeptIsBounded() {
        val log = log()
        log.add("com.x", "t".repeat(250), "x".repeat(600), now)

        val kept = log.recent(1).single()
        assertEquals(NotificationLog.MAX_TITLE, kept.title.length)
        assertEquals(NotificationLog.MAX_TEXT, kept.text.length)
        assertNull(kept.label)
    }

    @Test
    fun onlyTheLastHundredAreKeptAndOnlyForAWeek() {
        val log = log()
        repeat(150) { log.add("app$it", "title", "n$it", now - (150 - it) * 1000L) }

        assertEquals(NotificationLog.MAX_KEPT, log.size())
        assertEquals("n149", log.recent(1).single().text)
        assertEquals("n50", log.recent(100).last().text)
        // A week later nothing of it is anybody's to read back.
        now += NotificationLog.MAX_AGE_MS + 1
        assertTrue(log.recent(10).isEmpty())
        assertEquals(0, log.size())
    }

    @Test
    fun whatWasNotedIsThereAfterARestart() {
        val log = log()
        log.add("com.whatsapp", "Alice", "hi", now - 1000)
        log.add("com.x", "X", "yo", now)

        assertEquals(listOf("yo", "hi"), NotificationLog(file) { now }.recent(10).map { it.text })
        // Written whole or not at all: nothing half-written is left beside it.
        assertFalse(File(tempFolder.root, "notifications.jsonl.partial").exists())
    }

    @Test
    fun aDamagedFileLosesOnlyItsDamagedLines() {
        file.writeText("not json\n{\"at\":${now - 1000},\"app\":\"a\",\"title\":\"t\",\"text\":\"kept\"}\n{\"app\":\"no time\"}\n")

        assertEquals(listOf("kept"), log().recent(10).map { it.text })
    }

    @Test
    fun clearingRemovesTheFile() {
        val log = log()
        log.add("com.x", "X", "yo", now)
        log.clear()

        assertFalse(file.exists())
        assertTrue(log.recent(10).isEmpty())
        assertTrue(NotificationLog(file) { now }.recent(10).isEmpty())
    }
}
