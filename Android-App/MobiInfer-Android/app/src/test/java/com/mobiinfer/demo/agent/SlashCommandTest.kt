package com.mobiinfer.demo.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SlashCommandTest {

    @Test
    fun aLoneSlashWordIsACommandHoweverItIsSpelled() {
        assertEquals(SlashCommand.New, SlashCommand.parse("/new"))
        assertEquals(SlashCommand.Compact, SlashCommand.parse("  /compact "))
        assertEquals(SlashCommand.Tools, SlashCommand.parse("/TOOLS"))
        assertEquals(SlashCommand.Help, SlashCommand.parse("/help\t"))
        assertEquals(SlashCommand.Reload, SlashCommand.parse("/Reload"))
        assertEquals(SlashCommand.Online, SlashCommand.parse("/ONLINE"))
        // Words after the command are ignored.
        assertEquals(SlashCommand.Tools, SlashCommand.parse("/tools please"))
        assertEquals(SlashCommand.New, SlashCommand.parse("/New\nnow"))
    }

    @Test
    fun anythingElseIsAnOrdinaryMessage() {
        for (text in listOf("hello", "", "   ", "/", "//", "what is /new", "1/2 of it")) {
            assertNull(text, SlashCommand.parse(text))
        }
    }

    @Test
    fun pathsAreNotCommands() {
        for (path in listOf("/tmp/file is where it went", "/home/user", "/etc/passwd", "/usr/bin/env x")) {
            assertNull(path, SlashCommand.parse(path))
        }
    }

    @Test
    fun anUnknownWordIsReportedWithItsName() {
        assertEquals("/foo", (SlashCommand.parse("/foo") as SlashCommand.Unknown).let { "/${it.word}" })
        assertEquals("RESET", (SlashCommand.parse("/RESET all") as SlashCommand.Unknown).word)
    }

    @Test
    fun everyListedNameParses() {
        for (name in SlashCommand.NAMES) {
            val command = SlashCommand.parse("/$name")
            assertEquals(name, false, command is SlashCommand.Unknown)
        }
    }
}
