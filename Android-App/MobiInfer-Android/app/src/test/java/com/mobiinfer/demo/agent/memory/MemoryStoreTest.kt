package com.mobiinfer.demo.agent.memory

import com.mobiinfer.demo.agent.AgentArgs
import com.mobiinfer.demo.agent.AgentTool
import com.mobiinfer.demo.agent.ToolCallContext
import com.mobiinfer.demo.agent.ui.UiPanelPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlinx.coroutines.runBlocking

/** What the agent remembers between chats: saved once, found by words, carried in a prompt within a bound. */
class MemoryStoreTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private var now = 1_700_000_000_000L

    private fun store() = MemoryStore(File(tempFolder.root, "memory")) { now }

    @Test
    fun aMemoryIsSavedOnceAndReadBackAfterARestart() {
        val store = store()
        assertTrue(store.all().isEmpty())

        val first = store.add("Kira prefers short answers.")
        assertEquals("m1", first.memory.id)
        assertTrue(first.added)
        assertNull(first.replaced)

        // The same words again, with other spacing, are not saved twice.
        val again = store.add("  Kira prefers short answers. ")
        assertFalse(again.added)
        assertEquals("m1", again.memory.id)

        now += 1000
        val second = store.add("The phone is a Z Fold 8.")
        assertEquals("m2", second.memory.id)

        // Read again from the files, as after a restart: the newest first.
        assertEquals(listOf("m2", "m1"), store().all().map { it.id })
        assertEquals("Kira prefers short answers.", store().get("m1")!!.text)
        assertNull(store().get("m99"))
    }

    @Test
    fun theMemoryUsedMostRecentlyComesFirst() {
        val store = store()
        store.add("one thing")
        now += 1000
        store.add("another thing")
        now += 1000
        store.touch("m1")

        assertEquals(listOf("m1", "m2"), store().all().map { it.id })
        // A name that is no memory is nothing done.
        store.touch("nope")
        store.touch("../x")
        assertEquals(listOf("m1", "m2"), store().all().map { it.id })
    }

    @Test
    fun searchFindsByWordsBestFirstAndCountsAHitAsUsed() {
        val store = store()
        store.add("Kira prefers short answers.")
        now += 1000
        store.add("The phone is a Z Fold 8.")
        now += 1000
        store.add("Kira lives in Melbourne.")

        // Equal matches: the newer first.
        assertEquals(listOf("m3", "m1"), store.search("kira").map { it.id })
        // Two words of the query in one memory: that one first.
        assertEquals(listOf("m3", "m1"), store.search("Melbourne KIRA").map { it.id })
        now += 1000
        assertEquals(listOf("m2"), store.search("fold").map { it.id })
        assertEquals(listOf("m2"), store.search("8").map { it.id })
        assertTrue(store.search("   ").isEmpty())
        assertTrue(store.search("nothing-like-this").isEmpty())
        // The small words of a query are not looked for: "kind of the" names nothing here.
        assertTrue(store.search("kind of the").isEmpty())
        assertEquals(listOf("m2"), store.search("the phone").map { it.id })
        // What was found counts as used, so the one found last is carried first in the next prompt;
        // of two found at the same moment, the newer made comes first.
        assertEquals(listOf("m2", "m3", "m1"), store().all().map { it.id })
        // At most eight come back.
        repeat(12) { store.add("note number $it") }
        assertEquals(8, store.search("note").size)
    }

    @Test
    fun thePromptCarriesTheNewestThatFit() {
        val store = store()
        repeat(6) { store.add("memory number $it, which is about ${"x".repeat(30)} characters long"); now += 1 }
        // Each line comes to 83 characters: two fit in 170, and the rest are left to recall.
        val lines = store.block(170)
        assertEquals(2, lines.size)
        assertEquals("- m6: memory number 5, which is about ${"x".repeat(30)} characters long", lines[0])
        assertEquals("- m5: memory number 4, which is about ${"x".repeat(30)} characters long", lines[1])
        // At least one, however small the bound.
        assertEquals(1, store.block(1).size)
        assertEquals(6, store().block(10_000).size)
        // A memory with line breaks is one line in a prompt.
        store.add("two\nlines")
        assertTrue(store.block(10_000).first().endsWith("- m7: two lines"))
    }

    @Test
    fun forgettingOneOrAll() {
        val store = store()
        store.add("one")
        store.add("two")
        assertTrue(store.remove("m1"))
        assertFalse(store.remove("m1"))
        assertFalse(store.remove("../x"))
        assertFalse(store.remove("m1.json"))
        assertEquals(listOf("m2"), store.all().map { it.id })
        assertEquals(1, store.clear())
        assertTrue(store().all().isEmpty())
    }

    @Test
    fun whenFullTheMemoryUsedLongestAgoMakesRoom() {
        val store = store()
        repeat(MemoryStore.MAX_ENTRIES) { store.add("memory $it"); now += 1 }
        assertEquals(MemoryStore.MAX_ENTRIES, store.all().size)
        // The first one is used again, so it is not the oldest any more.
        store.touch("m1")
        now += 1

        val full = store.add("one more")

        assertEquals("m${MemoryStore.MAX_ENTRIES + 1}", full.memory.id)
        assertEquals("m2", full.replaced!!.id)
        assertEquals(MemoryStore.MAX_ENTRIES, store().all().size)
        assertNull(store.get("m2"))
        assertNotNull(store.get("m1"))
    }

    @Test
    fun aMemoryHasToBeSomethingAndShort() {
        val store = store()
        for (nothing in listOf("", "   ", "\n")) {
            assertEquals("Say what to remember", assertThrows(nothing, IllegalArgumentException::class.java) { store.add(nothing) }.message)
        }
        val long = "x".repeat(MemoryStore.MAX_TEXT + 1)
        assertEquals(
            "A memory is at most ${MemoryStore.MAX_TEXT} characters; keep it to one thing",
            assertThrows(IllegalArgumentException::class.java) { store.add(long) }.message,
        )
        assertTrue(store.all().isEmpty())
    }

    @Test
    fun aFileThatIsNotAMemoryIsLeftAlone() {
        val folder = File(tempFolder.root, "memory")
        folder.mkdirs()
        File(folder, "notes.json").writeText("""{"title":"not a memory"}""")
        File(folder, "m5.json").writeText("""{"id":"m5","text":"half of one""")
        val store = store()

        assertTrue(store.all().isEmpty())
        assertEquals(0, store.clear())
        assertTrue(File(folder, "notes.json").isFile)
        assertTrue(File(folder, "m5.json").isFile)
    }

    @Test
    fun whatWasKeptBeforeIsReadInOnce() {
        val store = store()
        store.importOnce { listOf("user_name is Kira (from the memory file the agent kept before it had a memory)") }

        assertEquals("m1", store.all().single().id)
        // A later start reads nothing in again, whatever the file holds by then.
        now += 1000
        store.importOnce { listOf("something else") }
        assertEquals(1, store.all().size)
        // Forgetting everything leaves the note that it was done.
        assertEquals(1, store.clear())
        store().importOnce { listOf("something else") }
        assertTrue(store.all().isEmpty())
    }

    private fun <T> assertNotNull(value: T?) = assertTrue(value != null)
}

/** The three tools as the model sees their answers. */
class MemoryToolsTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    // Made when a test first asks, since the folder they live in is made by then and not before.
    private val memory by lazy { MemoryStore(File(tempFolder.root, "memory")) { 1_700_000_000_000L } }

    private val tools by lazy { MemoryTools(memory).all }

    private fun call(name: String, vararg arguments: Pair<String, Any?>): String =
        runBlocking { tools.first { it.name == name }.execute(ToolCallContext("c", AgentArgs(mapOf(*arguments))) {}).text }

    @Test
    fun theToolsAreThreeSmallOnes() {
        assertEquals(listOf("remember", "recall", "forget"), tools.map { it.name })
        assertEquals(listOf("Remember", "Recall", "Forget"), tools.map { it.label })
        for (tool in tools) assertTrue(tool.name, tool.parameters.contains("\"additionalProperties\":false"))
    }

    @Test
    fun whatIsRememberedIsFoundAndForgottenById() {
        assertEquals("Saved as m1.", call("remember", "text" to "Kira prefers short answers."))
        assertEquals("Saved as m2.", call("remember", "text" to "The phone is a Z Fold 8."))
        assertEquals("You remember that already, as m1.", call("remember", "text" to "Kira prefers short answers."))

        assertEquals("- m2: The phone is a Z Fold 8.\n(2 memories in all)", call("recall", "query" to "fold"))
        assertEquals("Nothing remembered matches \"nothing of the kind\".", call("recall", "query" to "nothing of the kind"))

        assertEquals("Forgotten m1.", call("forget", "id" to "m1"))
        assertEquals("There is no memory m1; recall answers with ids.", call("forget", "id" to "m1"))
        assertEquals("There is no memory ../x; recall answers with ids.", call("forget", "id" to "../x"))
        assertEquals("Say what to remember", assertThrows(IllegalArgumentException::class.java) { call("remember", "text" to " ") }.message)
    }

    @Test
    fun theAgentsEarlierFileIsReadOnceIntoMemories() {
        assertTrue(MemoryImport.fromWorkspaceJson(null).isEmpty())
        assertTrue(MemoryImport.fromWorkspaceJson("not json").isEmpty())
        assertEquals(
            listOf(
                "user_name is Kira (from the memory file the agent kept before it had a memory)",
                "likes_short_answers is yes (from the memory file the agent kept before it had a memory)",
                "alarm_hour is 7 (from the memory file the agent kept before it had a memory)",
            ),
            MemoryImport.fromWorkspaceJson("""{"user_name":"Kira","likes_short_answers":true,"alarm_hour":7,"nested":{"a":1},"blank":" "}"""),
        )
    }

    @Test
    fun aKeyIsNeverAMemory() = runBlocking {
        // A made-up key of a shape the chat recognises. A memory is carried in every prompt and shown in Settings.
        val key = "sk_" + "Zz9Yy8Xx7".repeat(4)
        val answer = tools.first { it.name == "remember" }.execute(ToolCallContext("c", AgentArgs(mapOf("text" to "the key is $key, for later"))) {}).text

        assertTrue(answer, answer.startsWith("That looks like a key, and nothing was saved"))
        assertFalse(answer, answer.contains(key))
        assertTrue(memory.all().isEmpty())
    }

    @Test
    fun recallKeepsItsFindsAsDataForAPanel() = runBlocking {
        call("remember", "text" to "The phone is a Z Fold 8.")
        call("remember", "text" to "Kira prefers short answers.")
        val result = tools.first { it.name == "recall" }.execute(ToolCallContext("c", AgentArgs(mapOf("query" to "fold"))) {})

        assertEquals("- m1: The phone is a Z Fold 8.\n(2 memories in all)", result.text)
        assertEquals(listOf(mapOf("id" to "m1", "text" to "The phone is a Z Fold 8.")), result.details)
        assertEquals("""[{"id":"m1","text":"The phone is a Z Fold 8."}]""", UiPanelPolicy.forPanel(result))
        // Nothing found is an empty list, not the sentence the model reads.
        val none = tools.first { it.name == "recall" }.execute(ToolCallContext("c", AgentArgs(mapOf("query" to "nothing of the kind"))) {})
        assertEquals("[]", UiPanelPolicy.forPanel(none))
    }
}
