package com.mobiinfer.demo.agent.extend

import com.mobiinfer.demo.agent.AgentJson
import com.mobiinfer.demo.agent.device.Capability
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class PluginManifestTest {

    @Test
    fun aManifestIsReadAndWrittenBackTheSame() {
        val manifest = PluginManifests.parse(
            """{"name": "weather", "version": "1.2", "description": " Today's weather. ", "capabilities": ["apps", "Location"]}""",
        )

        assertEquals(PluginManifest("weather", "1.2", "Today's weather.", setOf(Capability.APPS, Capability.LOCATION)), manifest)
        assertEquals(manifest, PluginManifests.parse(PluginManifests.write(manifest)))
        // With no capabilities at all, a plugin only has its own code.
        assertEquals(emptySet<Capability>(), PluginManifests.parse("""{"name":"a","version":"1","description":"d"}""").capabilities)
    }

    @Test
    fun theNameIsOneLowerCaseWordThatIsFree() {
        for (bad in listOf("", "Weather", "with space", "with/slash", "with.dot", "-lead", "a".repeat(33), "mobi", "android")) {
            val message = assertThrows(bad, IllegalArgumentException::class.java) {
                PluginManifests.parse(AgentJsonForTests.manifest(name = bad))
            }.message
            assertTrue(bad, message!!.startsWith("Plugin names") || message.contains("keeps for itself"))
        }
        assertTrue(PluginManifests.parse(AgentJsonForTests.manifest(name = "a")).name == "a")
        assertTrue(PluginManifests.parse(AgentJsonForTests.manifest(name = "word_counter-2")).name == "word_counter-2")

        val taken = assertThrows(IllegalArgumentException::class.java) {
            PluginManifests.parse(AgentJsonForTests.manifest(), taken = setOf("weather"))
        }
        assertEquals("There is a plugin named \"weather\" already; use update_plugin, or give this one another name", taken.message)
    }

    @Test
    fun theRestOfTheManifestIsCheckedToo() {
        // Each field on its own, over a manifest that is otherwise whole.
        for ((field, value, expected) in listOf(
            Triple("version", "", "The version is a short label"),
            Triple("version", "1.0; drop table", "The version is a short label"),
            Triple("description", "", "Give the plugin a description"),
            Triple("capabilities", "apps", "capabilities is a list of names"),
            Triple("capabilities", listOf("apps", 3), "capabilities is a list of names"),
            Triple("capabilities", listOf("rocket"), "Unknown capabilities: rocket"),
            Triple("name", 7, "Plugin names"),
        )) {
            val json = AgentJson.write(mapOf("name" to "weather", "version" to "1.0", "description" to "d", "capabilities" to emptyList<String>()) + mapOf(field to value))
            val message = assertThrows("$field=$value", IllegalArgumentException::class.java) { PluginManifests.parse(json) }.message
            assertTrue("$field=$value: $message", message!!.startsWith(expected))
        }
        assertTrue(
            assertThrows(IllegalArgumentException::class.java) { PluginManifests.parse("""{"name":"weather","version":"1","description":"d","capabilities":["rocket"]}""") }.message!!
                .contains("A plugin may declare: accessibility, alarms, alerts, apps,"),
        )
    }

    @Test
    fun aNameAloneIsCheckedForAChange() {
        PluginManifests.checkName("weather")
        assertThrows(IllegalArgumentException::class.java) { PluginManifests.checkName("Weather") }
    }
}

/** Small JSON builders shared by the tests of plugins. */
internal object AgentJsonForTests {
    fun manifest(name: String = "weather", version: String = "1.0", description: String = "Today's weather.", capabilities: List<String> = listOf("apps")): String =
        AgentJson.write(
            mapOf("name" to name, "version" to version, "description" to description, "capabilities" to capabilities),
        )
}

class PluginStoreTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun store(): PluginStore = PluginStore(File(tempFolder.root, "plugins"))

    @Test
    fun aPluginIsInstalledAndReadBack() {
        val store = store()

        assertTrue(store.names().isEmpty())
        assertNull(store.read("weather"))

        store.install("weather", MANIFEST, "code one")

        assertEquals(listOf("weather"), store.names())
        val stored = store.read("weather")!!
        assertEquals("weather", stored.name)
        assertEquals(MANIFEST, stored.manifest)
        assertEquals("code one", stored.source)
        assertFalse(stored.disabled)
    }

    @Test
    fun aNameMayBeTakenOnceOnlyAndMustBeAPluginsName() {
        val store = store()
        store.install("weather", MANIFEST, "code")

        assertEquals(
            "There is a plugin named \"weather\" already; use update_plugin to change it",
            assertThrows(IllegalArgumentException::class.java) { store.install("weather", MANIFEST, "other") }.message,
        )
        for (bad in listOf("../weather", "Weather", "a/b", "mobi")) assertThrows(bad, IllegalArgumentException::class.java) { store.install(bad, MANIFEST, "x") }
    }

    @Test
    fun aChangeKeepsWhatWasThereToGoBackTo() {
        val store = store()
        store.install("weather", MANIFEST, "code one")
        store.update("weather", "code two")
        store.update("weather", "code three")

        assertEquals("code three", store.read("weather")!!.source)
        // The earlier code, oldest first.
        val versions = File(tempFolder.root, "plugins/weather/versions").listFiles()!!.sortedBy { it.name }.map { it.readText() }
        assertEquals(listOf("code one", "code two"), versions)

        // Back to what it was, and forward again: nothing is lost either way.
        assertTrue(store.undo("weather"))
        assertEquals("code two", store.read("weather")!!.source)
        assertTrue(store.undo("weather"))
        assertEquals("code three", store.read("weather")!!.source)

        assertFalse(store.update("missing", "x"))
        assertFalse(store.undo("missing"))
    }

    @Test
    fun historyStaysOrderedAndBoundedWhenTheClockMovesBackwards() {
        val store = store()
        store.install("weather", MANIFEST, "code 0")
        val history = File(tempFolder.root, "plugins/weather/versions")
        history.mkdirs()
        File(history, "9000000000000000-0.js").writeText("old")
        for (i in 1..12) assertTrue(store.update("weather", "code $i"))

        val saved = history.listFiles()!!.sortedBy { it.name }.map { it.readText() }
        assertEquals((2..11).map { "code $it" }, saved)
        assertTrue(store.undo("weather"))
        assertEquals("code 11", store.read("weather")!!.source)
    }

    @Test
    fun aPluginThatWasNeverChangedHasNothingToGoBackTo() {
        val store = store()
        store.install("weather", MANIFEST, "code one")

        assertFalse(store.undo("weather"))
        assertEquals("code one", store.read("weather")!!.source)
    }

    @Test
    fun aPluginCanBeSwitchedOffAndItsManifestRestatedAndItAllRemoved() {
        val store = store()
        store.install("weather", MANIFEST, "code")
        assertTrue(store.names().contains("weather"))

        store.setDisabled("weather", true)
        assertTrue(store.read("weather")!!.disabled)

        store.writeManifest("weather", MANIFEST.replace("1.0", "2.0"))
        assertTrue(store.read("weather")!!.manifest.contains("2.0"))
        assertEquals("code", store.read("weather")!!.source)

        store.setDisabled("weather", false)
        assertFalse(store.read("weather")!!.disabled)

        // Of a plugin there is not, nothing comes of it.
        store.setDisabled("missing", true)
        store.writeManifest("missing", MANIFEST)

        assertTrue(store.delete("weather"))
        assertFalse(store.delete("weather"))
        assertTrue(store.names().isEmpty())
    }

    @Test
    fun foldersThatHoldNoPluginAreIgnored() {
        val store = store()
        val root = File(tempFolder.root, "plugins")
        File(root, ".hidden").mkdirs()
        File(root, ".hidden/main.js").writeText("x")
        File(root, "empty").mkdirs()
        File(root, "notes").mkdirs()
        File(root, "notes/readme.txt").writeText("not a plugin")
        store.install("weather", MANIFEST, "code")

        assertEquals(listOf("weather"), store.names())
        assertNull(store.read("empty"))
    }

    companion object {
        internal const val MANIFEST = """{"name":"weather","version":"1.0","description":"Today's weather.","capabilities":["apps"]}"""
    }
}
