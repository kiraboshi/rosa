package com.mobiinfer.demo.agent.device

import com.mobiinfer.demo.agent.ToolCallContext
import com.mobiinfer.demo.agent.AgentTool
import com.mobiinfer.demo.agent.AgentArgs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.rules.TemporaryFolder

/** What the first evening showed missing on the phone's side of the agent. */
class TrustDeviceToolsTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    // ---- a key is known by its shape ----

    @Test
    fun aKeyIsKnownWhateverItIsCalled() {
        // Made-up keys of the shapes services hand out.
        for (key in listOf(
            "sk_" + "Xy7qLm".repeat(6),
            "bsk_live_v1_" + "A1b2C3d4".repeat(4),
            "sk-ant-api03-" + "Z9y8X7w6".repeat(4),
            "ghp_" + "Hh4Jj5Kk6".repeat(5),
            "AKIA" + "QQWWEE11RR22TT33",
            // With no prefix a key is still random: mixed case, digits, nothing that reads as words.
            "Zq7Xx2Mm9Pp4Ll6Kk1Jj5Vv8Bb3Nn7Cc",
        )) {
            assertTrue(key, SecretShapes.isSecret(key))
        }
    }

    @Test
    fun idsChecksumsAndNamesAreNotKeys() {
        for (notAKey in listOf(
            "2972ec22-f30a-4910-bbf9-a235bac94e05",
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            "abc_alert_dialog_material",
            "media_projection_running_2",
            "app-debug.apk",
            "com.mobiinfer.demo.fork",
            "screen_brightness",
            // Long, with digits, but words: a slug is not a key.
            "no-prefix-at-all-but-long-and-mixed-with-digits-1234567890",
        )) {
            assertFalse(notAKey, SecretShapes.isSecret(notAKey))
            assertNull(notAKey, SecretShapes.first(notAKey))
        }
    }

    @Test
    fun aKeyInALineIsFoundAndCanBeTakenOut() {
        val key = "sk_" + "Zz9Yy8Xx7".repeat(5)
        assertEquals(key, SecretShapes.first("the key is $key, use it well"))
        assertEquals("the key is ***, use it well", SecretShapes.redact("the key is $key, use it well"))
        assertNull(SecretShapes.first("set brightness to 120 and read /data/local/tmp/x"))
    }

    @Test
    fun aKeyIsNeitherReadFromNorWrittenToThePhonesSettings() {
        // Read back in clear on the first evening, for want of the word.
        for (key in listOf("brave_search_api_key", "my_apikey", "signing.key", "keystore_password")) {
            val error = assertThrows(key, IllegalArgumentException::class.java) { SettingsPolicy.forKeyRead(key) }
            assertEquals("\"$key\" can hold a secret; the agent does not read it", error.message)
        }
        assertEquals("screen_brightness", SettingsPolicy.forKeyRead("screen_brightness"))
        // A name with "key" in it that keeps no secret still reads.
        assertEquals("keyguard_disabled", SettingsPolicy.forKeyRead("keyguard_disabled"))

        val value = assertThrows(IllegalArgumentException::class.java) { SettingsPolicy.value("sk_" + "Aa1Bb2Cc3".repeat(4)) }
        assertTrue(value.message!!.startsWith("That value looks like a key or a token, and the phone's settings are not where this agent keeps secrets."))
        assertEquals("120", SettingsPolicy.value(" 120 "))
        assertNull(SettingsPolicy.value("  "))
    }

    // ---- an empty workspace ----

    @Test
    fun anEmptyWorkspaceSaysSo() {
        val workspace = Workspace(File(tempFolder.root, "workspace"))
        assertEquals("The workspace is empty.", workspace.list(""))
        assertEquals("The workspace is empty.", workspace.list("  "))
        val missing = assertThrows(IllegalArgumentException::class.java) { workspace.list("notes") }
        assertEquals("Nothing is at \"notes\" yet", missing.message)
    }

    // ---- the app's own log needs no grant ----

    @Test
    fun theAppsOwnLogIsReadWithoutAnyGrantAndThePhonesLogNeedsOne() = runBlocking {
        val phone = FakeSystem().apply { log = "I/1: from the system" }
        // Nobody to ask, nothing granted: a tool that needs the user's leave refuses.
        val tools = elevatedTools(
            guard = CapabilityGuard(ConsentStore(FakePreferences()), { false }, null),
            system = phone,
            appLog = { listOf("10:00:01.000 [agent] run started", "10:00:02.000 [plugin] hello", "10:00:03.000 [chat] saved") },
        )
        val read = tools.all.first { it.name == "read_logs" }

        assertEquals("10:00:01.000 [agent] run started\n10:00:02.000 [plugin] hello\n10:00:03.000 [chat] saved", call(read))
        assertEquals("(No line of the log contains \"shizuku\".)", call(read, "filter" to "shizuku"))
        val refused = assertThrows(CapabilityRefused::class.java) { runBlocking { call(read, "source" to "system") } }
        assertTrue(refused.message!!.contains("request_access opens the app's Permissions & access screen"))
        assertTrue(read.description.contains("needs no grant"))
    }

    @Test
    fun theOfferCountsTheLogToolInFromTheStartAndNamesTheSystemLogAsWhatIsMissing() {
        val offer = ToolOffer({ false }, { false }, { false }, { false })
        assertTrue(offer.offered("read_logs"))
        assertFalse("read_logs" in ToolOffer.GUARDED)
        assertTrue(offer.locked()!!.contains("the phone's system log (the app's own log is readable as it is)"))
        assertFalse(offer.locked()!!.contains("the phone's log."))
    }

    private suspend fun call(tool: AgentTool, vararg arguments: Pair<String, Any?>): String =
        tool.execute(ToolCallContext("c1", AgentArgs(mapOf(*arguments))) {}).text
}
