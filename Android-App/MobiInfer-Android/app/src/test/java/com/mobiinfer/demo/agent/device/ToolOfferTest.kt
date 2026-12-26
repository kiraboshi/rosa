package com.mobiinfer.demo.agent.device

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolOfferTest {

    /** The phone with everything off, as it comes. */
    private class Phone {
        var service = false
        var shizuku = ShellState.NOT_INSTALLED
        val grants = HashSet<String>()

        val offer = ToolOffer(
            controlService = { service },
            shellInstalled = { shizuku != ShellState.NOT_INSTALLED },
            shellReady = { shizuku == ShellState.READY },
            granted = { it in grants },
        )
    }

    @Test
    fun withNothingSwitchedOnOnlyTheEverydayToolsAreOffered() {
        val phone = Phone()
        assertTrue(phone.offer.offered("open_app"))
        assertTrue(phone.offer.offered("web_search"))
        assertTrue(phone.offer.offered("render_ui"))
        for (name in ToolOffer.GUARDED) assertFalse(name, phone.offer.offered(name))
        assertEquals(
            "Not on offer until the user switches them on, on the app's Permissions & access screen: " +
                "the screen (reading it, tapping in it, taking pictures of it), shell commands (which need Shizuku), " +
                "the phone's system settings, the phone's system log (the app's own log is readable as it is). " +
                "If a task needs one of these, call request_access: it asks the user and opens the way in. Do not look for another way in yourself.",
            phone.offer.locked(),
        )
    }

    @Test
    fun whatIsSwitchedOnComesOnOffer() {
        val phone = Phone()
        phone.service = true
        for (name in ToolOffer.SCREEN_CONTROL) assertTrue(name, phone.offer.offered(name))
        assertTrue(phone.offer.offered("screenshot"))
        assertFalse(phone.offer.offered("shell_exec"))

        phone.shizuku = ShellState.NOT_RUNNING
        // Shizuku on the phone is enough to offer the shell; the tool itself says that it has to be started.
        assertTrue(phone.offer.offered("shell_exec"))

        phone.grants += android.Manifest.permission.WRITE_SECURE_SETTINGS
        phone.grants += android.Manifest.permission.READ_LOGS
        for (name in ToolOffer.GUARDED) assertTrue(name, phone.offer.offered(name))
        assertNull(phone.offer.locked())
    }

    @Test
    fun aPictureOfTheScreenCanBeHadThroughShizukuAlone() {
        val phone = Phone()
        assertFalse(phone.offer.offered("screenshot"))
        phone.shizuku = ShellState.READY
        assertTrue(phone.offer.offered("screenshot"))
        // Reading and tapping still needs the control service; the shell is on offer, since Shizuku is there.
        assertFalse(phone.offer.offered("ui_click"))
        assertEquals(
            "Not on offer until the user switches them on, on the app's Permissions & access screen: " +
                "the screen (reading it, tapping in it, taking pictures of it), the phone's system settings, " +
                "the phone's system log (the app's own log is readable as it is). " +
                "If a task needs one of these, call request_access: it asks the user and opens the way in. Do not look for another way in yourself.",
            phone.offer.locked(),
        )
    }
}
