package com.mobiinfer.demo.agent.device

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ShellRulesTest {

    @Test
    fun aCommandIsCheckedBeforeItIsRun() {
        assertEquals("dumpsys battery", ShellRules.check("  dumpsys battery\n"))
        for ((command, message) in listOf(
            "" to "Give the command to run",
            "su -c ls" to "Commands run as the shell user; becoming root is not allowed",
            "/system/xbin/su ls" to "Commands run as the shell user; becoming root is not allowed",
            "sudo ls" to "Commands run as the shell user; becoming root is not allowed",
            // On a debug build this would become the app, and read its preferences: the keys and the control token.
            "run-as com.mobiinfer.demo.fork cat shared_prefs/model_prefs.xml" to "Commands run as the shell user; becoming the app is not allowed",
            "/system/bin/run-as ls" to "Commands run as the shell user; becoming the app is not allowed",
            "x".repeat(2001) to "The command is too long",
            "ls\u0000rm" to "The command has a stray character in it",
        )) {
            val error = assertThrows(command, IllegalArgumentException::class.java) { ShellRules.check(command) }
            assertEquals(message, error.message)
        }
    }

    @Test
    fun aPlainCommandHasNoShellSyntaxInIt() {
        assertTrue(ShellRules.isPlain("dumpsys -t 5 battery"))
        assertTrue(ShellRules.isPlain("ls '/sdcard/My Files'"))
        for (syntax in listOf("ls | grep x", "a && b", "a || b", "a; b", "cat f > g", "cat g < f", "echo $(id)", "echo `id`", "ls\ncd")) {
            assertFalse(syntax, ShellRules.isPlain(syntax))
        }
    }

    @Test
    fun onlyWhatReadsMayBeAllowedForGood() {
        // A program that only reads, whatever it is given.
        assertEquals("ls", ShellRules.prefixOf("ls -la /sdcard"))
        assertEquals("cat", ShellRules.prefixOf("cat /sdcard/a.txt"))
        assertEquals("grep", ShellRules.prefixOf("grep -i foo /sdcard/a.txt"))
        // A subcommand that only reads, of a program whose other ones change the phone.
        assertEquals("dumpsys meminfo", ShellRules.prefixOf("dumpsys meminfo"))
        assertEquals("dumpsys meminfo", ShellRules.prefixOf("  dumpsys   meminfo  com.android.systemui "))
        assertEquals("pm list", ShellRules.prefixOf("pm list packages -3"))
        assertEquals("settings get", ShellRules.prefixOf("settings get global wifi_on"))
        assertEquals("service list", ShellRules.prefixOf("service list"))
    }

    @Test
    fun aCommandThatChangesAnythingIsConfirmedEveryTime() {
        // What would run without a word to the user could be anything: the phone's settings, its grants, its screen.
        val never = listOf(
            "settings put system screen_brightness 120", "settings delete system x", "settings", "settings --help",
            "pm grant com.example android.permission.CAMERA", "pm revoke com.example android.permission.CAMERA",
            "pm uninstall com.example", "pm", "pm disable-user com.example",
            "dumpsys battery reset", "dumpsys deviceidle force-idle", "dumpsys activity kill com.example", "dumpsys", "dumpsys -t 5 meminfo",
            "input tap 5 5", "am start -n com.example/.Main", "cmd package list", "screencap -p /sdcard/a.png",
            "logcat -d -t 100", "wm size", "dpm set-device-owner com.example/.Admin", "sm list-volumes",
            // Not named by its bare word, or a program that runs another.
            "/system/bin/dumpsys meminfo", "sh script.sh", "sh -c rm", "bash x.sh", "env ls", "xargs rm",
            // Anything else at all.
            "rm -rf /sdcard/x", "touch x", "mkdir x", "cp a b", "tool.sh arg",
            // Shell syntax.
            "ls | grep x", "cat f > g", "dumpsys meminfo; rm x",
        )
        for (command in never) assertNull(command, ShellRules.prefixOf(command))
    }

    @Test
    fun anAllowedKindCoversTheCommandsThatStartWithIt() {
        val allowed = setOf("dumpsys battery", "ls")
        assertTrue(ShellRules.isAllowed("dumpsys battery", allowed))
        assertTrue(ShellRules.isAllowed("dumpsys battery reset", allowed))
        assertTrue(ShellRules.isAllowed("ls -la /sdcard", allowed))
        assertFalse(ShellRules.isAllowed("dumpsys power", allowed))
        assertFalse(ShellRules.isAllowed("lsof x", allowed))
        assertFalse(ShellRules.isAllowed("dumpsys battery | grep x", allowed))
        assertFalse(ShellRules.isAllowed("ls", emptySet()))
    }

    @Test
    fun whatWasAllowedForGoodStaysAllowed() {
        val prefs = FakePreferences()
        val allowlist = ShellAllowlist(prefs)
        assertFalse(allowlist.allows("dumpsys battery"))
        allowlist.add("dumpsys battery")
        val again = ShellAllowlist(prefs)
        assertEquals(setOf("dumpsys battery"), again.entries())
        assertTrue(again.allows("dumpsys battery level"))
        assertFalse(again.allows("dumpsys power"))
        again.remove("dumpsys battery")
        assertTrue(again.entries().isEmpty())
        assertFalse(again.allows("dumpsys battery"))
    }
}
