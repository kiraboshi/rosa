package com.mobiinfer.demo.agent.extend

import com.mobiinfer.demo.agent.SystemPromptBuilder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** The agent's own system prompt: a file that stands in for the built-in one, and keeps what it replaces. */
class AgentPromptTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private var now = 1_700_000_000_000L
    private lateinit var prompt: AgentPrompt

    @Before
    fun make() {
        prompt = AgentPrompt(File(tempFolder.root, "agent/${AgentPrompt.FILE_NAME}")) { now }
    }

    @Test
    fun untilItIsWrittenTheBuiltInOneStands() {
        assertTrue(prompt.isBuiltin)
        assertNull(prompt.read())
        assertEquals(SystemPromptBuilder.BUILTIN, prompt.current())
        assertTrue(prompt.history().isEmpty())
        // Putting the built-in one back while it stands changes nothing, and keeps nothing.
        prompt.reset()
        assertTrue(prompt.isBuiltin)
        assertTrue(prompt.history().isEmpty())
    }

    @Test
    fun whatIsWrittenIsInForceAndWhatItReplacedIsKept() {
        prompt.write("You are Jarvis.", append = false)
        assertEquals("You are Jarvis.", prompt.read())
        assertFalse(prompt.isBuiltin)
        // The file holds it, for the next run to read.
        assertEquals("You are Jarvis.\n", prompt.file.readText())
        val first = prompt.history().single()
        assertEquals(SystemPromptBuilder.BUILTIN, first.text)
        assertEquals(now, first.atMs)

        now += 1_000L
        prompt.write("Be brief.", append = true)
        assertEquals("You are Jarvis.\n\nBe brief.", prompt.current())
        // The latest first: what was in force until now, then the built-in one.
        assertEquals(listOf("You are Jarvis.", SystemPromptBuilder.BUILTIN), prompt.history().map { it.text })
    }

    @Test
    fun anEarlierTextIsPutBackAndThenTheBuiltInOne() {
        prompt.write("You are Jarvis.", append = false)
        now += 1_000L
        prompt.write("Second.", append = false)
        // The text before the last change.
        val jarvis = prompt.history().first()
        assertEquals("You are Jarvis.", jarvis.text)

        prompt.restore(jarvis)
        assertEquals("You are Jarvis.", prompt.current())
        // What was in force joins the earlier texts, the latest first.
        assertEquals(listOf("Second.", "You are Jarvis.", SystemPromptBuilder.BUILTIN), prompt.history().map { it.text })

        prompt.reset()
        assertTrue(prompt.isBuiltin)
        assertEquals(SystemPromptBuilder.BUILTIN, prompt.current())
        assertFalse(prompt.file.exists())
        assertEquals(listOf("You are Jarvis.", "Second.", "You are Jarvis.", SystemPromptBuilder.BUILTIN), prompt.history().map { it.text })
    }

    @Test
    fun addingToTheBuiltInOneKeepsItWhole() {
        prompt.write("Prefer tables.", append = true)
        assertEquals(SystemPromptBuilder.BUILTIN + "\n\nPrefer tables.", prompt.current())
    }

    @Test
    fun itsCapAndHowManyEarlierTextsAreKept() {
        val tooLong = "x".repeat(AgentPrompt.MAX_CHARS + 1)
        assertEquals(
            "The system prompt is at most ${AgentPrompt.MAX_CHARS} characters altogether; there is no room for this",
            assertThrows(IllegalArgumentException::class.java) { prompt.write(tooLong, append = false) }.message,
        )
        // Nothing was written, and nothing kept.
        assertTrue(prompt.isBuiltin)
        assertTrue(prompt.history().isEmpty())
        // The built-in one is well under the cap, so there is room to grow.
        assertTrue(SystemPromptBuilder.BUILTIN.length < AgentPrompt.MAX_CHARS / 2)

        repeat(AgentPrompt.MAX_KEPT + 3) { version ->
            prompt.write("Version $version.", append = false)
            now += 1L
        }
        // The latest are the ones kept.
        assertEquals(AgentPrompt.MAX_KEPT, prompt.history().size)
        assertEquals("Version ${AgentPrompt.MAX_KEPT + 1}.", prompt.history().first().text)
        assertEquals("Version 2.", prompt.history().last().text)
    }

    @Test
    fun twoChangesInOneMomentAreBothKeptTheLaterFirst() {
        prompt.write("First.", append = false)
        prompt.write("Second.", append = false)
        assertEquals("Second.", prompt.current())
        assertEquals(listOf("First.", SystemPromptBuilder.BUILTIN), prompt.history().map { it.text })
    }

    @Test
    fun aFileThatIsNoPromptIsIgnored() {
        prompt.file.parentFile.mkdirs()
        prompt.file.writeText("   \n")
        assertTrue(prompt.isBuiltin)
        // Far too long to be one: not read at all.
        prompt.file.writeText("x".repeat(AgentPrompt.MAX_CHARS * 4 + 1))
        assertNull(prompt.read())
        assertEquals(SystemPromptBuilder.BUILTIN, prompt.current())
    }
}
