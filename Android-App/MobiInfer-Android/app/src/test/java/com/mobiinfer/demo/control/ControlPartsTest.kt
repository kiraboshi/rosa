package com.mobiinfer.demo.control

import android.content.SharedPreferences
import com.mobiinfer.demo.LlamaState
import com.mobiinfer.demo.agent.AppEvent
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class ControlHubTest {

    private class Stop : RuntimeException()

    /** A probe with a line of samples to give, and a clock that moves only when the loop waits. */
    private class Rig(private val heartbeat: Long = 15_000L) {
        val samples = ArrayDeque<ControlHub.Sample>()
        val wrote = ArrayList<Pair<String, String>>()
        var now = 0L
        val waits = ArrayList<Long>()

        val hub = ControlHub(
            probe = ControlHub.Probe { samples.removeFirstOrNull() ?: throw Stop() },
            intervalMs = 300,
            heartbeatMs = heartbeat,
            now = { now },
            wait = { ms -> waits += ms; now += ms },
        )

        fun run(topics: Set<String>? = null) {
            try {
                runBlocking { hub.stream(topics) { event, data -> wrote += event to data } }
            } catch (_: Stop) {
            }
        }
    }

    @Test
    fun aStateIsSentWhenItChangesAndOnlyThen() {
        val rig = Rig()
        rig.samples += ControlHub.Sample(mapOf("engine" to mapOf("state" to "ready"), "run" to "idle"))
        rig.samples += ControlHub.Sample(mapOf("engine" to mapOf("state" to "ready"), "run" to "idle"))
        rig.samples += ControlHub.Sample(mapOf("engine" to mapOf("state" to "generating"), "run" to "idle"))
        rig.samples += ControlHub.Sample(mapOf("engine" to mapOf("state" to "generating")))
        rig.run()
        assertEquals(
            listOf(
                "engine" to """{"state":"ready"}""",
                "run" to "\"idle\"",
                "engine" to """{"state":"generating"}""",
            ),
            rig.wrote,
        )
    }

    @Test
    fun anEventIsSentEachTimeAndATopicLeftOutIsNot() {
        val rig = Rig()
        rig.samples += ControlHub.Sample(mapOf("a" to 1), listOf("event" to mapOf("kind" to "tool_called"), "log" to "a line"))
        rig.samples += ControlHub.Sample(emptyMap(), listOf("event" to mapOf("kind" to "reply")))
        rig.run(topics = setOf("event", "a"))
        assertEquals(
            listOf("a" to "1", "event" to """{"kind":"tool_called"}""", "event" to """{"kind":"reply"}"""),
            rig.wrote,
        )
    }

    @Test
    fun aCommentKeepsTheConnectionAliveWhenNothingChanges() {
        val rig = Rig(heartbeat = 1_000)
        // Five readings, so that the fourth wait has passed a second of silence when the fifth is taken.
        repeat(5) { rig.samples += ControlHub.Sample(emptyMap()) }
        rig.run()
        // Four waits of 300 ms: past a second of silence by the fourth.
        assertEquals(listOf(300L, 300L, 300L, 300L, 300L), rig.waits)
        assertEquals(listOf("" to ""), rig.wrote)
    }

    @Test
    fun theLoopAsksAgainBetweenSends() {
        val rig = Rig()
        rig.samples += ControlHub.Sample(mapOf("a" to 1))
        rig.samples += ControlHub.Sample(mapOf("a" to 2))
        rig.run()
        assertEquals(listOf(300L, 300L), rig.waits)
    }
}

class PendingQuestionsTest {

    private class Ask<T : Any>(val describe: PendingQuestions.Describe<T>) {
        val answers = ArrayList<T?>()
        val question = PendingQuestions.open(describe, { answers += it }, null)
    }

    @Test
    fun aQuestionIsListedWithWhatCanBeAnswered() {
        val ask = Ask(PendingQuestions.Describe(PendingQuestions.Describe.CAPABILITY, "May the agent use files?", listOf("what" to "read files"), listOf("once" to 1, "no" to 0), capability = "files"))
        try {
            val listed = PendingQuestions.current
            assertEquals(1, listed.size)
            val question = listed.single()
            assertEquals(ask.question.id, question.id)
            assertEquals(listOf("once", "no"), question.choices)
            assertEquals("files", question.capability)
            assertFalse(question.freeText)
        } finally {
            PendingQuestions.close(ask.question)
        }
        assertTrue(PendingQuestions.current.isEmpty())
    }

    @Test
    fun anAnswerReachesTheAskerAsItsOwnButtonWouldOnce() {
        val ask = Ask(PendingQuestions.Describe(PendingQuestions.Describe.CONFIRM, "Send it?", emptyList(), listOf("yes" to true, "no" to false)))
        assertEquals(PendingQuestions.Answer.OK, PendingQuestions.answer(ask.question, "yes"))
        // The asker closes it when it resumes; until then a second answer would only reach a settled question.
        PendingQuestions.close(ask.question)
        assertEquals(PendingQuestions.Answer.CLOSED, PendingQuestions.answer(ask.question, "no"))
        assertEquals(listOf(true), ask.answers)
    }

    @Test
    fun anAnswerThatIsNotOneOfItsChoicesIsRefused() {
        val ask = Ask(PendingQuestions.Describe(PendingQuestions.Describe.APPROVE, "Save rule?", emptyList(), listOf("yes" to true, "no" to false)))
        try {
            assertEquals(PendingQuestions.Answer.BAD_CHOICE, PendingQuestions.answer(ask.question, "always"))
            assertTrue(ask.answers.isEmpty())
        } finally {
            PendingQuestions.close(ask.question)
        }
    }

    @Test
    fun aQuestionWithNoOptionsTakesAnyText() {
        val ask = Ask(PendingQuestions.Describe.free("Which file?", emptyList()))
        try {
            assertTrue(PendingQuestions.current.single().freeText)
            assertEquals(PendingQuestions.Answer.OK, PendingQuestions.answer(ask.question, "the one in Downloads"))
            assertEquals(listOf("the one in Downloads"), ask.answers)
        } finally {
            PendingQuestions.close(ask.question)
        }
    }

    @Test
    fun aQuestionCanBeAnsweredFromAnotherThreadWhileItIsOpen() {
        val ask = Ask(PendingQuestions.Describe(PendingQuestions.Describe.CONFIRM_ALLOWING, "Run it?", emptyList(), listOf("yes" to "Y", "no" to "N")))
        val answered = CountDownLatch(1)
        val fromThere = AtomicReference<PendingQuestions.Answer>()
        Thread {
            fromThere.set(PendingQuestions.answer(ask.question, "yes"))
            answered.countDown()
        }.start()
        assertTrue(answered.await(5, TimeUnit.SECONDS))
        assertEquals(PendingQuestions.Answer.OK, fromThere.get())
        assertEquals(listOf("Y"), ask.answers)
        PendingQuestions.close(ask.question)
    }

    @Test
    fun closingRisesTheVersionAndForgetsTheQuestion() {
        val before = PendingQuestions.version
        val ask = Ask(PendingQuestions.Describe(PendingQuestions.Describe.CONFIRM, "Sure?", emptyList(), listOf("yes" to true)))
        assertEquals(before + 1, PendingQuestions.version)
        assertNotNull(PendingQuestions.find(ask.question.id))
        PendingQuestions.close(ask.question)
        assertNull(PendingQuestions.find(ask.question.id))
        assertEquals(before + 2, PendingQuestions.version)
        // Closing twice is nothing.
        PendingQuestions.close(ask.question)
        assertEquals(before + 2, PendingQuestions.version)
    }
}

class CommandQueueTest {

    @Test
    fun commandsAreTakenInOrderAndNoMoreThanTheScreenIsReadyFor() {
        val queue = CommandQueue()
        queue.offer(ScreenCommand.Open("c1", 0))
        queue.offer(ScreenCommand.Send("hi", 1))
        queue.offer(ScreenCommand.NewChat(2))
        val taken = ArrayList<String>()
        var ready = false
        val first = queue.drain(now = 10, ready = { ready }) { command -> taken += command.name() }
        // The first is always taken; the rest waited behind a conversation opening.
        assertEquals(1, first)
        assertEquals(listOf("open c1"), taken)
        assertEquals(2, queue.size)
        ready = true
        assertEquals(2, queue.drain(now = 20, ready = { ready }) { command -> taken += command.name() })
        assertEquals(listOf("open c1", "send hi", "new"), taken)
        assertEquals(0, queue.size)
    }

    @Test
    fun aCommandThatWaitedTooLongIsDroppedAndTheNextIsTaken() {
        val queue = CommandQueue(maxAgeMs = 1_000)
        queue.offer(ScreenCommand.Send("old", 0))
        queue.offer(ScreenCommand.Send("new", 500))
        val taken = ArrayList<String>()
        assertEquals(1, queue.drain(now = 1_200, ready = { true }) { taken += it.name() })
        assertEquals(listOf("send new"), taken)
    }

    @Test
    fun theQueueHasAnEnd() {
        val queue = CommandQueue(capacity = 2)
        assertTrue(queue.offer(ScreenCommand.NewChat(0)))
        assertTrue(queue.offer(ScreenCommand.NewChat(0)))
        assertFalse(queue.offer(ScreenCommand.NewChat(0)))
        assertEquals(2, queue.size)
        queue.clear()
        assertEquals(0, queue.size)
    }

    private fun ScreenCommand.name(): String = when (this) {
        is ScreenCommand.Open -> "open $conversation"
        is ScreenCommand.Send -> "send $text"
        is ScreenCommand.NewChat -> "new"
    }
}

class RootWindowsTest {

    @Test
    fun aWindowOfTheActivitysOwnIsNeverAmongTheDialogs() {
        val own = Any()
        val dialog = Any()
        val roots = RootWindows(own)
        assertFalse(roots.attached(own))
        assertTrue(roots.attached(dialog))
        assertFalse(roots.attached(dialog))
        assertEquals(listOf(dialog), roots.live)
        roots.detached(dialog)
        assertTrue(roots.live.isEmpty())
    }

    @Test
    fun whatIsNoLongerAttachedIsForgotten() {
        val roots = RootWindows(Any())
        val here = Any()
        val gone = Any()
        roots.attached(here)
        roots.attached(gone)
        roots.forgetGone { it === here }
        assertEquals(listOf(here), roots.live)
    }
}

/** Views of a fake screen: what a caller names, and how it is written out. */
class TargetingTest {

    /** A node of a fake screen. */
    private class Node(
        val id: String?,
        val shownText: String?,
        override val clickable: Boolean,
        override val editable: Boolean,
        val shows: Boolean,
        val said: String?,
    ) : ViewLike {
        override var parent: Node? = null
        var under: List<Node> = emptyList()

        override val shortId: String? get() = id
        override val fullId: String? get() = id?.let { "com.mobiinfer.demo.fork:id/$it" }
        override val text: String? get() = shownText
        override val description: String? get() = said
        override val kind: String = "Node"
        override val enabled: Boolean = true
        override val checked: Boolean? = null
        override val focused: Boolean = false
        override val bounds: IntArray
            get() = if (shows) intArrayOf(0, 0, 100, 50) else intArrayOf(0, 0, 0, 0)
        override val children: List<Node> get() = under
    }

    private fun node(
        id: String?,
        text: String? = null,
        clickable: Boolean = false,
        editable: Boolean = false,
        shows: Boolean = true,
        said: String? = null,
        vararg children: Node,
    ): Node {
        val made = Node(id, text, clickable, editable, shows, said)
        made.under = children.toList()
        children.forEach { it.parent = made }
        return made
    }

    private val label = node(id = null, text = "Send")
    private val send = node(id = "btn_send", clickable = true, children = arrayOf(label))
    private val title = node(id = "tv_title", text = "Chat with the model")
    private val hidden = node(id = "gone", text = "Send", shows = false)
    private val screen = node(id = "chat_root", children = arrayOf(send, title, hidden))

    @Test
    fun whatShowsNothingIsLeftOutOfTheTreeAndWhatIsUnderIt() {
        val shown = Targeting.shown(listOf(screen))
        assertEquals(listOf("chat_root", "btn_send", null, "tv_title"), shown.map { it.shortId })
    }

    @Test
    fun somethingIsFoundByItsIdWholeOrShort() {
        assertEquals(send, Targeting.find(listOf(screen), "btn_send", null))
        assertEquals(send, Targeting.find(listOf(screen), "com.mobiinfer.demo.fork:id/btn_send", null))
        assertEquals(title, Targeting.find(listOf(screen), "TITLE", null))
        assertNull(Targeting.find(listOf(screen), "nope", null))
    }

    @Test
    fun somethingIsFoundByWhatItShowsExactlyFirstAndThenAsAPart() {
        assertEquals(label, Targeting.find(listOf(screen), null, "Send"))
        assertEquals(title, Targeting.find(listOf(screen), null, "with the model"))
        assertNull(Targeting.find(listOf(screen), null, "nothing like this"))
        // A view that shows nothing is not found, however well it matches.
        assertNull(Targeting.find(listOf(hidden), null, "Send"))
    }

    @Test
    fun aLabelIsTappedThroughTheButtonItIsInAndNoFurtherThanNeeded() {
        assertEquals(send, Targeting.clickTarget(label))
        assertEquals(send, Targeting.clickTarget(send))
        // A text with nothing clickable around it cannot be tapped.
        assertNull(Targeting.clickTarget(title))
    }

    @Test
    fun aFieldIsFoundByItselfOrNowhere() {
        val field = node(id = "et_input", editable = true)
        val row = node(id = "layout_input", children = arrayOf(field))
        assertEquals(field, Targeting.editTarget(field))
        assertEquals(listOf(field), Targeting.editors(listOf(row)))
        assertNull(Targeting.focusedEditor(listOf(row)))
        assertTrue(Targeting.editors(listOf(screen)).isEmpty())
    }

    @Test
    fun theTreeIsNumberedAcrossTheWindowsAndCutWhereItIsTold() {
        val other = node(id = "parentPanel", children = arrayOf(node(id = "buttonPanel", clickable = true)))
        val tree = TreeJson.render(
            listOf(
                TreeJson.Window(0, "main", screen, 1080, 2000),
                TreeJson.Window(1, "dialog", other, 800, 600),
            ),
        )
        val windows = tree["windows"] as List<*>
        assertEquals(2, windows.size)
        val main = windows[0] as Map<*, *>
        assertEquals("main", main["kind"])
        val nodes = main["nodes"] as List<*>
        assertEquals(4, nodes.size)
        val first = nodes[0] as Map<*, *>
        assertEquals(1, first["n"])
        assertEquals("chat_root", first["id"])
        assertEquals(listOf(0, 0, 100, 50), first["bounds"])
        assertNull(first["parent"])
        assertEquals(1, (nodes[1] as Map<*, *>)["parent"])
        val dialog = (windows[1] as Map<*, *>)["nodes"] as List<*>
        assertEquals(5, (dialog[0] as Map<*, *>)["n"])
        assertEquals(6, tree["count"])
        assertEquals(false, tree["truncated"])
    }

    @Test
    fun aTreeWithTooManyViewsIsCutAndSaysSo() {
        val rows = List(TreeJson.MAX_NODES + 10) { node(id = "row$it") }
        val many = node(id = "list", children = rows.toTypedArray())
        val tree = TreeJson.render(listOf(TreeJson.Window(0, "main", many, 100, 100)))
        val nodes = ((tree["windows"] as List<*>)[0] as Map<*, *>)["nodes"] as List<*>
        assertEquals(TreeJson.MAX_NODES, nodes.size)
        assertEquals(true, tree["truncated"])
    }

    @Test
    fun numbersKnowTheirViewsAndBack() {
        val numbering = Numbering()
        numbering.assign(listOf(screen, send, label))
        assertEquals(2, numbering.number(send))
        assertEquals(label, numbering.node(3))
        assertNull(numbering.node(4))
        assertEquals(3, numbering.size)
    }
}

class ControlSettingsTest {

    private class Memory : SharedPreferences {
        private val values = HashMap<String, Any?>()

        override fun getAll(): MutableMap<String, *> = HashMap(values)
        override fun getString(key: String?, defValue: String?): String? = values[key] as? String ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = values[key] as? MutableSet<String> ?: defValues
        override fun getInt(key: String?, defValue: Int): Int = values[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = values[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = values[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = values[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = values.containsKey(key)
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = HashMap<String, Any?>()
            private val removed = HashSet<String>()

            override fun putString(key: String?, value: String?): SharedPreferences.Editor {
                pending[key!!] = value
                return this
            }

            @Suppress("UNCHECKED_CAST")
            override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor {
                pending[key!!] = values
                return this
            }

            override fun putInt(key: String?, value: Int): SharedPreferences.Editor {
                pending[key!!] = value
                return this
            }

            override fun putLong(key: String?, value: Long): SharedPreferences.Editor {
                pending[key!!] = value
                return this
            }

            override fun putFloat(key: String?, value: Float): SharedPreferences.Editor {
                pending[key!!] = value
                return this
            }

            override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor {
                pending[key!!] = value
                return this
            }

            override fun remove(key: String?): SharedPreferences.Editor {
                removed += key!!
                return this
            }

            override fun clear(): SharedPreferences.Editor {
                pending.clear()
                removed += this@Memory.values.keys
                return this
            }

            override fun commit(): Boolean {
                apply()
                return true
            }

            override fun apply() {
                for (key in removed) this@Memory.values.remove(key)
                this@Memory.values.putAll(pending)
            }
        }
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
    }

    @Test
    fun theEndpointIsOffWithNoTokenAndTheDefaultPort() {
        val made = ControlSettings.from(Memory())
        assertFalse(made.enabled)
        assertNull(made.token)
        assertEquals(ControlSettings.DEFAULT_PORT, made.port)
    }

    @Test
    fun aPortIsTheLocalApisOrTheImageApisOrNeither() {
        assertNull(ControlSettings.problem(8765, 8080, 8081))
        assertEquals(ControlSettings.PortProblem.RANGE, ControlSettings.problem(80, 8080, 8081))
        assertEquals(ControlSettings.PortProblem.RANGE, ControlSettings.problem(70_000, 8080, 8081))
        assertEquals(ControlSettings.PortProblem.LOCAL_API, ControlSettings.problem(8080, 8080, 8081))
        assertEquals(ControlSettings.PortProblem.IMAGE_API, ControlSettings.problem(8081, 8080, 8081))
    }

    @Test
    fun whatIsStoredIsGivenBackAndWhatCannotBeUsedIsNot() {
        val prefs = Memory()
        assertTrue(ControlSettings.setPort(prefs, 9000))
        assertFalse(ControlSettings.setPort(prefs, 10))
        assertEquals(9000, ControlSettings.port(prefs))
        ControlSettings.setEnabled(prefs, true)
        assertTrue(ControlSettings.isEnabled(prefs))
        val token = ControlToken.generate()
        ControlSettings.setToken(prefs, token)
        assertEquals(token, ControlSettings.token(prefs))
        // A token that is not shaped like one is as good as none.
        ControlSettings.setToken(prefs, "mctl-short")
        assertNull(ControlSettings.token(prefs))
        ControlSettings.setToken(prefs, null)
        assertFalse(prefs.contains("control_token"))
        // A port that cannot be read back as a port falls to the default.
        prefs.edit().putInt("control_port", 1).commit()
        assertEquals(ControlSettings.DEFAULT_PORT, ControlSettings.port(prefs))
    }
}

class ControlJsonTest {

    @Test
    fun everyStateOfTheEngineHasItsName() {
        val names = listOf(
            LlamaState.Uninitialized, LlamaState.Initializing, LlamaState.Initialized, LlamaState.LoadingModel,
            LlamaState.ModelReady, LlamaState.ProcessingSystemPrompt, LlamaState.PrefillingImage,
            LlamaState.ProcessingUserPrompt, LlamaState.Generating, LlamaState.UnloadingModel,
        ).associate { it to (ControlJson.state(it)["name"] as String) }
        assertEquals(
            mapOf(
                LlamaState.Uninitialized to "uninitialized", LlamaState.Initializing to "initializing",
                LlamaState.Initialized to "initialized", LlamaState.LoadingModel to "loading",
                LlamaState.ModelReady to "ready", LlamaState.ProcessingSystemPrompt to "system_prompt",
                LlamaState.PrefillingImage to "prefilling_image", LlamaState.ProcessingUserPrompt to "prefilling",
                LlamaState.Generating to "generating", LlamaState.UnloadingModel to "unloading",
            ),
            names,
        )
        val failed = ControlJson.state(LlamaState.Error(IllegalStateException("boom"))) as Map<String, Any?>
        assertEquals("error", failed["name"])
        assertEquals("boom", failed["message"])
    }

    @Test
    fun noRunIsWrittenAsNoRun() {
        val none = ControlJson.run(null)
        assertEquals(false, none["running"])
        assertEquals(true, none["finished"])
        assertEquals(emptyList<Any?>(), none["items"])
    }

    @Test
    fun anEventSaysItsKindItsToolAndHowItWent() {
        val called = ControlJson.event(AppEvent.ToolCalled("read_file", "reading", "c1", false))
        assertEquals("tool_called", called["kind"])
        assertEquals("read_file", called["tool"])
        assertEquals("c1", called["conversation"])
        val finished = ControlJson.event(AppEvent.ToolFinished("read_file", false, "[failed] no such file", "c1", true))
        assertEquals(false, finished["ok"])
        assertEquals(true, finished["byDecision"])
        val started = ControlJson.event(AppEvent.RunStarted("c1", false))
        assertEquals("run_started", started["kind"])
    }
}
