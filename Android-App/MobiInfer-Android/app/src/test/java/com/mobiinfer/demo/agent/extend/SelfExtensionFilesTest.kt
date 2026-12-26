package com.mobiinfer.demo.agent.extend

import com.mobiinfer.demo.agent.FrontMatter
import com.mobiinfer.demo.agent.Skill
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class FrontMatterTest {

    @Test
    fun theFieldsAndTheBodyAreRead() {
        val parsed = FrontMatter.parse("\uFEFF---\nname: researcher\ndescription: Finds sources: for one question.\n---\nThe brief.\n\nMore.\n")!!

        assertEquals(mapOf("name" to "researcher", "description" to "Finds sources: for one question."), parsed.fields)
        assertEquals("The brief.\n\nMore.", parsed.body)
        assertNull(FrontMatter.parse("no block here"))
        assertNull(FrontMatter.parse("---\nnever closed"))
        assertNull(FrontMatter.parse("---\nname: x\nno colon\n---\nbody"))
    }

    @Test
    fun whatIsWrittenIsReadBack() {
        val text = FrontMatter.write(listOf("name" to "a", "description" to "when: to use it"), "  Body line.\n")

        assertEquals("---\nname: a\ndescription: when: to use it\n---\nBody line.\n", text)
        assertEquals("Body line.", FrontMatter.parse(text)!!.body)
    }
}

class SkillStoreTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun store(): SkillStore = SkillStore(File(tempFolder.root, "skills"))

    @Test
    fun aSkillIsWrittenWithAFrontMatterAndReadBack() {
        val skills = store()
        assertTrue(skills.list().isEmpty())

        skills.write("pdf-forms", " Filling in PDF forms. ", "# PDF forms\n\nFill the fields.")

        val skill = skills.read("pdf-forms")
        assertEquals(Skill("pdf-forms", "Filling in PDF forms.", "# PDF forms\n\nFill the fields."), skill)
        assertEquals(listOf(skill), skills.list())
        assertEquals(
            "---\nname: pdf-forms\ndescription: Filling in PDF forms.\n---\n# PDF forms\n\nFill the fields.\n",
            File(tempFolder.root, "skills/pdf-forms/SKILL.md").readText(),
        )
    }

    @Test
    fun filesThatAreNotSkillsAreSkippedNotFatal() {
        val root = File(tempFolder.root, "skills")
        File(root, "good").mkdirs()
        File(root, "good/SKILL.md").writeText("---\nname: good\ndescription: Fine.\n---\nBody")
        File(root, "no-block").mkdirs()
        File(root, "no-block/SKILL.md").writeText("just text")
        File(root, "no-name").mkdirs()
        File(root, "no-name/SKILL.md").writeText("---\ndescription: No name.\n---\nBody")
        File(root, ".hidden").mkdirs()
        File(root, ".hidden/SKILL.md").writeText("---\nname: hidden\ndescription: d\n---\nB")
        File(root, "loose.md").writeText("---\nname: loose\ndescription: d\n---\nB")

        assertEquals(listOf("good"), store().list().map { it.name })
    }

    @Test
    fun whatDoesNotMakeASkillIsSaidBeforeAnythingIsWritten() {
        val skills = store()
        data class Try(val name: String, val description: String, val body: String, val said: String)

        for (attempt in listOf(
            Try("../out", "d", "b", "A skill's name"),
            Try("with space", "d", "b", "A skill's name"),
            Try("-lead", "d", "b", "A skill's name"),
            Try("fine", "  ", "b", "Give the skill a one-line description"),
            Try("fine", "d", "", "The skill needs a body"),
            Try("fine", "d", "x".repeat(SkillStore.MAX_BODY_BYTES + 1), "The skill is at most"),
        )) {
            val message = assertThrows(attempt.name, IllegalArgumentException::class.java) { skills.write(attempt.name, attempt.description, attempt.body) }.message
            assertTrue(attempt.name, message!!.startsWith(attempt.said))
        }
        assertTrue(skills.list().isEmpty())
    }

    @Test
    fun aSkillIsRemovedWithItsFolder() {
        val skills = store()
        skills.write("old", "d", "b")

        assertTrue(skills.delete("old"))
        assertFalse(skills.delete("old"))
        assertFalse(File(tempFolder.root, "skills/old").exists())
        assertTrue(skills.list().isEmpty())
        assertEquals("There is no skill named \"old\"", assertThrows(IllegalArgumentException::class.java) { skills.read("old") }.message)
    }
}

class AgentInstructionsTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val instructions by lazy { AgentInstructions(File(tempFolder.root, "agent/AGENTS.md")) }

    @Test
    fun withNoFileThereAreNoInstructions() {
        assertNull(instructions.read())
        File(tempFolder.root, "agent").mkdirs()
        File(tempFolder.root, "agent/AGENTS.md").writeText("  \n")
        assertNull(instructions.read())
    }

    @Test
    fun whatIsWrittenIsReplacedOrAddedTo() {
        instructions.write("Always answer in Welsh.", append = false)
        assertEquals("Always answer in Welsh.", instructions.read()!!.content)

        instructions.write("Be brief.", append = true)
        assertEquals("Always answer in Welsh.\n\nBe brief.", instructions.read()!!.content)

        instructions.write("Start over.", append = false)
        assertEquals("Start over.", instructions.read()!!.content)
    }

    @Test
    fun instructionsStayShortEnoughForASmallModel() {
        instructions.write("x".repeat(AgentInstructions.MAX_CHARS), append = false)
        assertEquals(AgentInstructions.MAX_CHARS, instructions.read()!!.content.length)

        // A file that grew past the cap by hand is cut, not refused; one that would is refused first.
        instructions.file.writeText("y".repeat(AgentInstructions.MAX_CHARS + 500))
        assertEquals(AgentInstructions.MAX_CHARS, instructions.read()!!.content.length)
        assertEquals(
            "The instructions are at most ${AgentInstructions.MAX_CHARS} characters altogether; there is no room for this",
            assertThrows(IllegalArgumentException::class.java) { instructions.preview("one more line", append = true) }.message,
        )
    }

}

class AuditLogTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val log by lazy { AuditLog(File(tempFolder.root, "agent/audit.jsonl")) }

    @Test
    fun everyChangeIsALineAndReadingGivesTheLatest() {
        assertTrue(log.read().isEmpty())

        log.record("install_plugin", 1_000L, mapOf("plugin" to "weather", "version" to "1.0"))
        log.record("disable_plugin", 2_000L, mapOf("plugin" to "weather"))
        log.record("reload", 3_000L)

        assertEquals(
            listOf(
                """{"time":1000,"action":"install_plugin","plugin":"weather","version":"1.0"}""",
                """{"time":2000,"action":"disable_plugin","plugin":"weather"}""",
                """{"time":3000,"action":"reload"}""",
            ),
            log.read(),
        )
        assertEquals(listOf("""{"time":3000,"action":"reload"}"""), log.read(limit = 1))
    }

    @Test
    fun aLogThatGrewTooLongKeepsItsNewestLines() {
        repeat(400) { log.record("reload", it.toLong(), mapOf("note" to "y".repeat(900))) }
        log.record("install_plugin", 99_999L, mapOf("plugin" to "late"))

        val lines = log.read(limit = 1000)
        assertTrue(lines.size in 100..300)
        assertTrue(lines.last().contains("\"plugin\":\"late\""))
        val times = lines.map { it.substringAfter("\"time\":").substringBefore(',').toLong() }
        assertEquals(times, times.sorted())
        // Never more than the cap, plus the one line that went past it.
        assertTrue(File(tempFolder.root, "agent/audit.jsonl").length() <= AuditLog.MAX_BYTES + 2000)
    }

    @Test
    fun aLogThatCannotBeWrittenIsNoReasonToFail() {
        // Where its folder should be there is a file: nothing can be written, and nothing is thrown.
        File(tempFolder.root, "blocked").mkdirs()
        File(tempFolder.root, "blocked/audit.jsonl").writeText("not a folder")
        val blocked = AuditLog(File(tempFolder.root, "blocked/audit.jsonl/audit.jsonl"))
        blocked.record("reload", 1L)
        assertTrue(blocked.read().isEmpty())
    }
}
