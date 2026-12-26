package com.mobiinfer.demo.agent.decision

import com.mobiinfer.demo.agent.AppEvent
import com.mobiinfer.demo.agent.decision.DecisionStore.Action
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** The agent's rules as files: written whole, read back the same, and what is not a rule is skipped. */
class DecisionStoreTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun store() = DecisionStore(File(tempFolder.root, "decisions"))

    /** A rule as the agent might write it: a failure of a tool is worth a notification. */
    private fun toolFailed(classifier: String? = null) = DecisionStore.Rule(
        name = "tool-failed",
        description = "Lets the user know when a tool fails.",
        on = listOf(AppEvent.KIND_TOOL_FINISHED),
        filter = DecisionStore.Filter("/error|failed|refused/i"),
        labels = listOf("failed", "fine"),
        confidence = 0.8,
        classifier = classifier,
        actions = linkedMapOf(
            "failed" to Action(Action.NOTIFY, "Heads up|A tool failed: {event}"),
            "fine" to Action(Action.LOG, "{event}"),
        ),
        guidance = "failed: the tool's result reports an error, a timeout or a refusal.\nfine: it did what was asked.",
    )

    @Test
    fun aRuleIsWrittenAsAFileAndReadBackTheSame() {
        val store = store()
        val rule = toolFailed(classifier = DecisionStore.LOCAL)

        val written = store.write(rule)

        assertEquals("tool-failed", written.name)
        val file = File(tempFolder.root, "decisions/tool-failed/DECISION.md")
        assertTrue(file.isFile)
        val text = file.readText()
        assertTrue(text.startsWith("---\nname: tool-failed\ndescription: Lets the user know when a tool fails.\non: tool_finished\n"))
        assertTrue(text.contains("labels: failed, fine\nconfidence: 0.8\nclassifier: local\n"))
        assertTrue(text.contains("actions: failed=notify:Heads up|A tool failed: {event}; fine=log:{event}\n---\n"))
        assertTrue(text.endsWith("fine: it did what was asked.\n"))

        val read = store.read("tool-failed")
        assertEquals(rule.name, read.name)
        assertEquals(rule.description, read.description)
        assertEquals(rule.on, read.on)
        assertEquals(rule.filterText, read.filterText)
        assertEquals(rule.labels, read.labels)
        assertEquals(rule.confidence, read.confidence, 0.0)
        assertEquals(DecisionStore.LOCAL, read.classifier)
        assertEquals("failed", read.actions.keys.first())
        assertEquals(Action.NOTIFY, read.actions["failed"]?.kind)
        assertEquals("Heads up|A tool failed: {event}", read.actions["failed"]?.text)
        assertEquals(Action.LOG, read.actions["fine"]?.kind)
        assertEquals(rule.guidance, read.guidance)
    }

    @Test
    fun whatIsLeftOutIsLeftOutOfTheFileAndComesBackAsTheDefault() {
        val store = store()
        val bare = DecisionStore.Rule(
            name = "angry-user",
            description = "Calms the user down.",
            on = listOf(AppEvent.KIND_PROMPT),
            filter = null,
            labels = listOf("cross", "calm"),
            confidence = DecisionStore.DEFAULT_CONFIDENCE,
            classifier = null,
            actions = mapOf("cross" to Action(Action.STEER, "Take a breath.")),
            guidance = "cross: shouting or swearing.",
        )

        store.write(bare)
        val text = File(tempFolder.root, "decisions/angry-user/DECISION.md").readText()

        assertFalse(text.contains("when:"))
        assertFalse(text.contains("classifier:"))
        assertTrue(text.contains("confidence: 0.7\n"))
        val read = store.read("angry-user")
        assertNull(read.filter)
        assertNull(read.classifier)
        assertEquals(DecisionStore.DEFAULT_CONFIDENCE, read.confidence, 0.0)
    }

    @Test
    fun aFilePutByHandIsARuleToo() {
        val file = File(tempFolder.root, "decisions/break-in/DECISION.md")
        file.parentFile.mkdirs()
        // Kinds in any order and split either way, a filter as a plain word, confidence left to the default.
        file.writeText(
            """
            ---
            name: break-in
            description: Notices when something is wrong with the phone.
            on: run_finished,tool_called
            when: warning
            labels: alert, nothing
            actions: alert=prompt:Look into this: {event}
            ---
            alert: a warning from the system.
            nothing: ordinary work.
            """.trimIndent(),
        )

        val read = store().read("break-in")

        assertEquals(listOf(AppEvent.KIND_TOOL_CALLED, AppEvent.KIND_RUN_FINISHED), read.on)
        assertEquals("warning", read.filterText)
        assertEquals(0.7, read.confidence, 0.0)
        assertEquals(listOf("alert"), read.actions.keys.toList())
        assertEquals(Action.PROMPT, read.actions["alert"]?.kind)
        assertEquals("Look into this: {event}", read.actions["alert"]?.text)
        assertEquals("alert: a warning from the system.\nnothing: ordinary work.", read.guidance)
    }

    @Test
    fun aFileThatIsNotARuleIsSkippedNotAnError() {
        val root = File(tempFolder.root, "decisions")
        fun put(name: String, text: String) = File(root, name).apply { mkdirs() }.let { File(it, "DECISION.md").writeText(text) }
        put("no-fields", "Just some notes.\n")
        put("no-name", "---\ndescription: Nothing names it.\nlabels: a, b\nactions: a=log:x\n---\nbody")
        put("bad-kind", "---\nname: bad-kind\ndescription: d\non: telepathy\nlabels: a, b\nactions: a=log:x\n---\nbody")
        put("one-label", "---\nname: one-label\ndescription: d\non: reply\nlabels: only\nactions: only=log:x\n---\nbody")
        put("no-actions", "---\nname: no-actions\ndescription: d\non: reply\nlabels: a, b\n---\nbody")
        put("action-for-another-label", "---\nname: stray\ndescription: d\non: reply\nlabels: a, b\nactions: c=log:x\n---\nbody")
        put("broken-regex", "---\nname: broken-regex\ndescription: d\non: reply\nwhen: /a(/\nlabels: a, b\nactions: a=log:x\n---\nbody")
        put("broken-action", "---\nname: broken-action\ndescription: d\non: reply\nlabels: a, b\nactions: a=shout:loud\n---\nbody")
        put("no-body", "---\nname: no-body\ndescription: d\non: reply\nlabels: a, b\nactions: a=log:x\n---\n")
        put("odd-name", "---\nname: not a name\ndescription: d\non: reply\nlabels: a, b\nactions: a=log:x\n---\nbody")
        File(root, "empty/notes.txt").parentFile.mkdirs().let { File(root, "empty/notes.txt").writeText("x") }
        // A folder without a name of its own choosing, starting with a dot, is passed over as the skills' are.
        put(".hidden", "---\nname: hidden\ndescription: d\non: reply\nlabels: a, b\nactions: a=log:x\n---\nbody")
        store().write(toolFailed())

        assertEquals(listOf("tool-failed"), store().list().map { it.name })
    }

    @Test
    fun aLinkMustNotLeadOutOfTheDecisionsFolder() {
        val store = store()
        store.write(toolFailed())
        assertThrows(IllegalArgumentException::class.java) { store.read("../audit") }
        assertThrows(IllegalArgumentException::class.java) { store.delete("..") }
    }

    @Test
    fun kindsAcceptAllAndEitherSeparator() {
        assertEquals(AppEvent.KINDS, DecisionStore.kinds("all"))
        assertEquals(listOf(AppEvent.KIND_REPLY, AppEvent.KIND_TOOL_FINISHED), DecisionStore.kinds("tool_finished REPLY"))
        val error = assertThrows(IllegalArgumentException::class.java) { DecisionStore.kinds("reply, guess") }
        assertTrue(error.message!!.contains("run_started"))
        assertThrows(IllegalArgumentException::class.java) { DecisionStore.kinds(" ") }
    }

    @Test
    fun anActionIsReadFromItsText() {
        val notify = DecisionStore.action("notify:Heads up|A tool failed at {event}")
        assertEquals(Action.NOTIFY, notify.kind)
        assertEquals("Heads up" to "A tool failed at {event}", notify.notification("ignored"))
        assertEquals("Heads up|A tool failed at [failed] Error 404", notify.filled("[failed] Error 404"))
        // A part of it, for a body that is sent on its own.
        assertEquals("A tool failed at [failed] Error 404", DecisionStore.Action.fill(notify.notification("ignored").second, "[failed] Error 404"))

        // A notification without a bar has the rule's description for its title.
        val bare = DecisionStore.action("notify:Something is wrong")
        assertEquals("The rule" to "Something is wrong", bare.notification("The rule"))

        // A tool: its name, then its arguments as an object.
        val tool = DecisionStore.action("""tool:clipboard_set:{"text":"a: b"}""")
        assertEquals(Action.TOOL, tool.kind)
        assertEquals("clipboard_set", tool.text)
        assertEquals(mapOf("text" to "a: b"), tool.toolArgs)
        assertEquals(emptyMap<String, Any?>(), DecisionStore.action("tool:device_info").toolArgs)

        val prompt = DecisionStore.action("prompt:Summarise what went wrong: {event}")
        assertEquals(Action.PROMPT, prompt.kind)
        assertEquals("Summarise what went wrong: x", prompt.filled("x"))

        for (bad in listOf("shout:loud", "notify", "log:", "tool:", """tool:x:[1,2]""")) {
            assertThrows("an action is not \"$bad\"", IllegalArgumentException::class.java) { DecisionStore.action(bad) }
        }
    }

    @Test
    fun aFilterMatchesASubstringEitherWayRoundAndARegexWithItsFlags() {
        val word = DecisionStore.Filter("ERROR")
        assertTrue(word.matches("Fetch failed: error 404"))
        assertFalse(word.matches("all good"))

        val regex = DecisionStore.Filter("/^\\[failed\\]/")
        assertTrue(regex.matches("[failed] Interrupted"))
        assertFalse(regex.matches("the [failed] one"))
        // A regular expression is as written, case and all, unless its flags say otherwise: m anchors to each line.
        assertFalse(DecisionStore.Filter("/ERROR/").matches("error"))
        assertTrue(DecisionStore.Filter("/ERROR/i").matches("error"))
        assertTrue(DecisionStore.Filter("/^404$/im").matches("Error:\n404"))
        assertFalse(DecisionStore.Filter("/^404$/").matches("Error:\n404"))

        // The way the agent writes one, with the flag after the closing slash.
        val usual = DecisionStore.Filter("/error|failed/i")
        assertTrue(usual.matches("[failed] Error: 404"))
        assertTrue(usual.matches("ERROR"))
        assertFalse(usual.matches("all good"))

        // Letters after the closing slash that are no flag make it a substring, the slashes included.
        assertEquals(false, DecisionStore.Filter("/a/x").matches("a"))
        assertTrue(DecisionStore.Filter("/a/x").matches("x /a/x y"))

        // Slashes alone are a substring, short as that is: only a pair around something is a regular expression.
        assertTrue(DecisionStore.Filter("//").matches("a // b"))
        assertFalse(DecisionStore.Filter("//").matches("abc"))

        // What is written around it is not part of it.
        assertTrue(DecisionStore.Filter("  error ").matches("an ERROR here"))
    }

    @Test
    fun checkSaysWhatIsWrongSoTheModelCanActOnIt() {
        val good = toolFailed()
        DecisionStore.check(good)

        val cases = listOf(
            good.copy(name = "not ok") to "rule's name",
            good.copy(description = "") to "one-line description",
            good.copy(description = "two\nlines") to "one-line description",
            good.copy(on = emptyList()) to "kinds of event",
            good.copy(on = listOf("guess")) to "kinds of event",
            good.copy(labels = listOf("only")) to "2 to 8 labels",
            good.copy(labels = listOf("Not Lower", "fine")) to "lower-case letters",
            good.copy(labels = listOf("same", "same")) to "different from each other",
            good.copy(confidence = 1.5) to "at most 1",
            good.copy(confidence = 0.0) to "above 0",
            good.copy(classifier = "oracle") to "classifier",
            good.copy(actions = emptyMap()) to "at least one label",
            good.copy(actions = mapOf("other" to Action(Action.LOG, "x"))) to "for a label the rule has",
            // The actions are one line of the file, semicolons between them: what would break that is not written.
            good.copy(actions = mapOf("failed" to Action(Action.NOTIFY, "Heads up|a; b"))) to "cannot hold a semicolon",
            good.copy(actions = mapOf("failed" to Action(Action.PROMPT, "first\nsecond"))) to "one line",
            good.copy(guidance = " ") to "needs a body",
        )
        for ((rule, words) in cases) {
            val error = assertThrows("check should refuse ${rule.name}: $words", IllegalArgumentException::class.java) { DecisionStore.check(rule) }
            assertTrue("\"${error.message}\" should say \"$words\"", error.message!!.contains(words))
            assertFalse(DecisionStore.valid(rule))
        }
        assertTrue(DecisionStore.valid(good))
    }

    @Test
    fun deletingRemovesTheRuleAndItsFolder() {
        val store = store()
        store.write(toolFailed())
        assertEquals(listOf("tool-failed"), store.list().map { it.name })

        assertTrue(store.delete("tool-failed"))
        assertFalse(File(tempFolder.root, "decisions/tool-failed").exists())
        assertTrue(store.list().isEmpty())
        assertFalse(store.delete("tool-failed"))
        assertThrows(IllegalArgumentException::class.java) { store.read("tool-failed") }
    }
}
