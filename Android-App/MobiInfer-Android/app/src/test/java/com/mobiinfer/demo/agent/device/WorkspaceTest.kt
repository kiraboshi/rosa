package com.mobiinfer.demo.agent.device

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

class WorkspaceTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun workspace() = Workspace(File(tempFolder.root, "workspace"))

    @Test
    fun pathsAreRelativeToTheWorkspaceAndNeverLeaveIt() {
        val workspace = workspace()

        assertEquals(File(tempFolder.root, "workspace/notes/todo.txt").canonicalFile, workspace.resolve(" notes/todo.txt "))
        assertEquals(File(tempFolder.root, "workspace/todo.txt").canonicalFile, workspace.resolve("./todo.txt"))
        assertEquals(File(tempFolder.root, "workspace/a/b.txt").canonicalFile, workspace.resolve("a\\b.txt"))
        for (outside in listOf("../secret.txt", "a/../../secret.txt", "", "  ", ".", "/")) {
            assertThrows(outside, IllegalArgumentException::class.java) { workspace.resolve(outside) }
        }
    }

    @Test
    fun aLinkInsideTheWorkspaceDoesNotLeadOutOfIt() {
        val workspace = workspace()
        workspace.root.mkdirs()
        val outside = File(tempFolder.root, "outside.txt").apply { writeText("private") }
        val link = File(workspace.root, "escape.txt").toPath()
        try {
            Files.createSymbolicLink(link, outside.toPath())
        } catch (e: Exception) {
            // Windows without the privilege to make links; the rule is the same either way.
            Assume.assumeNoException(e)
        }
        try {
            assertThrows(IllegalArgumentException::class.java) { workspace.resolve("escape.txt") }
        } finally {
            Files.deleteIfExists(link)
        }
    }

    @Test
    fun filesAreWrittenListedAndReadBackAPartAtATime() {
        val workspace = workspace()

        assertEquals("Wrote 12 characters to \"notes/plan.txt\".", workspace.write("notes/plan.txt", "first things"))
        assertEquals("Added 7 characters to \"notes/plan.txt\".", workspace.write("notes/plan.txt", "\nsecond", append = true))
        assertEquals("Wrote 5 characters to \"top.txt\".", workspace.write("top.txt", "hello"))
        // Appending to a file that is not there yet makes it.
        assertEquals("Wrote 3 characters to \"new.txt\".", workspace.write("new.txt", "abc", append = true))
        assertTrue(File(workspace.root, "notes/plan.txt").isFile)

        assertEquals("Contents of \"/\":\nnew.txt  (3 bytes)\nnotes/\ntop.txt  (5 bytes)", workspace.list(""))
        assertEquals("Contents of \"notes/\":\nplan.txt  (19 bytes)", workspace.list("notes/"))
        assertEquals("\"top.txt\" is a file of 5 bytes.", workspace.list("top.txt"))
        File(workspace.root, "empty").mkdir()
        assertEquals("The folder \"empty\" is empty.", workspace.list("empty"))
        assertThrows(IllegalArgumentException::class.java) { workspace.list("missing") }

        assertEquals("first things\nsecond", workspace.read("notes/plan.txt", 0, 4000))
        assertEquals(
            "thing\n\n[Characters 7 to 11 of 19. Call read_file again with offset=11 to read on.]",
            workspace.read("notes/plan.txt", 6, 5),
        )
        assertEquals("second\n\n[The end of the file, from character 14.]", workspace.read("notes/plan.txt", 13, 4000))
        // An offset past the end reads nothing rather than failing.
        assertTrue(workspace.read("notes/plan.txt", 500, 4000).startsWith("\n\n[The end of the file, from character 20.]"))
    }

    @Test
    fun whatIsNotTextOrNotThereOrTooBigIsRefusedWithAReason() {
        val workspace = workspace()

        assertThrows(IllegalArgumentException::class.java) { workspace.read("missing.txt", 0, 100) }.let {
            assertEquals("There is no file at \"missing.txt\"", it.message)
        }
        workspace.root.mkdirs()
        File(workspace.root, "blob.bin").writeBytes(byteArrayOf(1, 2, 0, 3, 4))
        assertThrows(IllegalArgumentException::class.java) { workspace.read("blob.bin", 0, 100) }.let {
            assertEquals("\"blob.bin\" is not a text file", it.message)
        }
        assertThrows(IllegalArgumentException::class.java) { workspace.write("big.txt", "a".repeat(Workspace.MAX_WRITE_BYTES + 1)) }.let {
            assertEquals("That is more than 256 KB; write it in parts", it.message)
        }
        File(workspace.root, "notes").mkdir()
        assertThrows(IllegalArgumentException::class.java) { workspace.write("notes", "x", append = false) }.let {
            assertEquals("\"notes\" is a folder", it.message)
        }
    }

    @Test
    fun textInAnyScriptSurvivesTheRoundTrip() {
        val workspace = workspace()
        val text = "计划：\n1. 下載 Qwen 模型\nGröße: 24 GB ✅"

        workspace.write("计划.txt", text)

        assertEquals(text, workspace.read("计划.txt", 0, 4000))
    }
}
