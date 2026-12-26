package com.mobiinfer.demo.agent.device

import com.mobiinfer.demo.agent.AgentArgs
import com.mobiinfer.demo.agent.AgentTool
import com.mobiinfer.demo.agent.ContentBlock
import com.mobiinfer.demo.agent.ToolCallContext
import com.mobiinfer.demo.agent.ToolExecutionMode
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ElevatedToolsTest {

    /** Plays the user: the guard's questions, and the exact confirmations with their "allow again" answer. */
    private class Screen(vararg answers: AccessPrompter.Answer?) : AccessPrompter {
        private val next = ArrayDeque(answers.toList())
        val asked = ArrayList<Capability>()
        val confirmations = ArrayList<Triple<String, List<Pair<String, String>>, String?>>()
        var answer = AccessPrompter.Always.YES

        override suspend fun ask(capability: Capability): AccessPrompter.Answer? {
            asked += capability
            return next.removeFirstOrNull()
        }

        override suspend fun requestPermissions(capability: Capability): Boolean = false

        override suspend fun confirm(title: String, lines: List<Pair<String, String>>): Boolean = true

        override suspend fun askQuestion(question: String, options: List<String>): String? = null

        override suspend fun confirmAllowing(title: String, lines: List<Pair<String, String>>, alwaysLabel: String?): AccessPrompter.Always {
            confirmations += Triple(title, lines, alwaysLabel)
            return answer
        }
    }

    private val prefs = FakePreferences()
    private val consent = ConsentStore(prefs)

    /** What Android has granted; the adb-given permissions are in only when a test puts them in. */
    private val granted = HashSet<Capability>()
    private lateinit var screen: Screen
    private val phone = FakeSystem()
    private val shell = FakeShell(status = ShellState.READY)
    private val display = FakeScreen()
    private val mark = FakeBanner()

    private fun guard(vararg answers: AccessPrompter.Answer?): CapabilityGuard {
        screen = Screen(*answers)
        return CapabilityGuard(consent, { capability -> capability.permissions.all { capability in granted } }, screen)
    }

    /** Nobody is asked: each of [capabilities] was allowed for good, and Android agrees. */
    private fun allowedForGood(vararg capabilities: Capability): CapabilityGuard {
        granted += capabilities
        capabilities.forEach { consent.set(it, Consent.ALLOW) }
        return guard()
    }

    private fun tools(
        guard: CapabilityGuard,
        display: FakeScreen? = this.display,
        shell: FakeShell = this.shell,
        allowlist: ShellAllowlist = ShellAllowlist(prefs),
    ): ElevatedTools = elevatedTools(guard, phone, display, shell, mark, allowlist)

    private fun ElevatedTools.tool(name: String): AgentTool = all.first { it.name == name }

    private suspend fun call(tool: AgentTool, vararg args: Pair<String, Any?>): String =
        tool.execute(ToolCallContext("c", AgentArgs(args.toMap())) {}).text

    /** What the tool did when it refused the user's leave to; anything else that went wrong fails the test. */
    private fun refusing(block: suspend () -> Unit): CapabilityRefused {
        val error = assertThrows(IllegalArgumentException::class.java) { runBlocking { block() } }
        assertTrue(error.javaClass.simpleName, error is CapabilityRefused)
        return error as CapabilityRefused
    }

    @Test
    fun tenToolsAreOfferedAndWhatTouchesThePhoneRunsOneAtATime() {
        val tools = tools(allowedForGood(Capability.ACCESSIBILITY, Capability.SCREEN))
        assertEquals(
            listOf("settings_get", "settings_put", "read_logs", "ui_tree", "ui_click", "ui_type", "ui_swipe", "ui_action", "screenshot", "shell_exec"),
            tools.all.map { it.name },
        )
        // Only reading is done alongside others: the settings, the log, and a look at the screen.
        assertEquals(
            listOf("settings_get", "read_logs", "ui_tree"),
            tools.all.filter { it.executionMode == ToolExecutionMode.PARALLEL }.map { it.name },
        )
        // Each says exactly what it takes, and nothing more.
        assertTrue(tools.tool("ui_click").parameters.contains("\"additionalProperties\":false"))
    }

    @Test
    fun aSettingIsReadAndChangedOnlyAfterTheUserAgrees() = runBlocking {
        phone.settings["system.screen_brightness"] = "120"
        val tools = tools(guard(AccessPrompter.Answer.ONCE, AccessPrompter.Answer.ONCE, AccessPrompter.Answer.ONCE, AccessPrompter.Answer.ONCE))
        granted += Capability.SETTINGS
        val get = tools.tool("settings_get")
        assertEquals("system.screen_brightness = 120", call(get, "namespace" to "system", "key" to "screen_brightness"))
        assertEquals("(\"wifi_on\" is not set in global.)", call(get, "namespace" to "Global", "key" to "wifi_on"))
        val put = tools.tool("settings_put")
        assertEquals("Set system.screen_brightness to 80.", call(put, "namespace" to "system", "key" to "screen_brightness", "value" to "80"))
        assertEquals("Cleared system.screen_brightness.", call(put, "namespace" to "system", "key" to "screen_brightness"))
        assertEquals(listOf("system.screen_brightness=80", "system.screen_brightness=<cleared>"), phone.puts)
        assertEquals(List(4) { Capability.SETTINGS }, screen.asked)
    }

    @Test
    fun aGrantOnlyAdbCanGiveIsReportedAsSuch() {
        val tools = tools(guard(AccessPrompter.Answer.ONCE))
        val refused = refusing { call(tools.tool("settings_get"), "namespace" to "system", "key" to "screen_brightness") }
        assertEquals(
            "The agent may not use settings yet: it needs a one-time grant that only adb can give. " +
                "request_access opens the app's Permissions & access screen, which shows the command; the grant is the user's to give.",
            refused.message,
        )
        assertTrue(phone.settings.isEmpty())
    }

    @Test
    fun whatIsAskedForIsCheckedBeforeTheUserIsAskedAnything() {
        // Nothing was allowed: were the user asked first, the refusal would be theirs.
        val tools = tools(guard())
        val secret = assertThrows(IllegalArgumentException::class.java) {
            runBlocking { call(tools.tool("settings_get"), "namespace" to "secure", "key" to "lockscreen.password") }
        }
        assertEquals("\"lockscreen.password\" can hold a secret; the agent does not read it", secret.message)
        val guarded = assertThrows(IllegalArgumentException::class.java) {
            runBlocking { call(tools.tool("settings_put"), "namespace" to "global", "key" to "adb_enabled", "value" to "1") }
        }
        assertEquals("\"adb_enabled\" keeps the phone or the agent's own access safe; it is not changed", guarded.message)
        assertTrue(phone.puts.isEmpty())
        assertTrue(screen.asked.isEmpty())
    }

    @Test
    fun theLogIsReadCutToWhatWasAskedFor() = runBlocking {
        phone.log = (1..50).joinToString("\n") { if (it % 10 == 0) "E/$it: failed" else "I/$it: fine" }
        val read = tools(allowedForGood(Capability.LOGS)).tool("read_logs")
        // The phone's whole log is asked for by name; the app's own is the default.
        assertEquals("E/10: failed\nE/20: failed\nE/30: failed\nE/40: failed\nE/50: failed", call(read, "filter" to "failed", "source" to "system"))
        assertEquals(
            "[47 matching lines before these were left out; use a filter to narrow it.]\nI/48: fine\nI/49: fine\nE/50: failed",
            call(read, "lines" to 3, "source" to "system"),
        )
    }

    @Test
    fun theScreenToolsSayWhenTheControlServiceIsOff() {
        val tools = tools(allowedForGood(Capability.ACCESSIBILITY, Capability.SCREEN), display = null, shell = FakeShell())
        val everything = arrayOf("text" to "x", "action" to "back", "x" to 1, "y" to 1, "x1" to 1, "y1" to 1, "x2" to 1, "y2" to 1)
        for (name in listOf("ui_tree", "ui_click", "ui_type", "ui_swipe", "ui_action")) {
            assertEquals(name, ElevatedTools.SERVICE_OFF, refusing { call(tools.tool(name), *everything) }.message)
        }
        assertEquals(ElevatedTools.NO_SCREENSHOT, refusing { call(tools.tool("screenshot")) }.message)
        assertEquals(0, mark.shows)
    }

    @Test
    fun nothingOperatesThePhoneWithoutTheMark() {
        mark.available = false
        val tools = tools(allowedForGood(Capability.ACCESSIBILITY, Capability.SCREEN, Capability.SHELL))
        val everything = arrayOf("text" to "x", "action" to "back", "command" to "ls", "x" to 1, "y" to 1, "x1" to 1, "y1" to 1, "x2" to 1, "y2" to 1)
        for (name in listOf("ui_tree", "ui_click", "ui_type", "ui_swipe", "ui_action", "screenshot", "shell_exec")) {
            assertEquals(name, ElevatedTools.NO_BANNER, refusing { call(tools.tool(name), *everything) }.message)
        }
        assertTrue(display.taps.isEmpty())
        assertTrue(shell.commands.isEmpty())
        assertTrue(screen.confirmations.isEmpty())
        assertEquals(0, mark.shows)
    }

    @Test
    fun aNoToTheScreenToolsIsKept() {
        val tools = tools(guard(AccessPrompter.Answer.NO))
        val refused = refusing { call(tools.tool("ui_tree")) }
        assertEquals("The user did not let the agent use accessibility. Do not try again on your own; ask the user if it matters.", refused.message)
        assertEquals(Consent.DENY, consent.choice(Capability.ACCESSIBILITY))
    }

    @Test
    fun somethingIsTappedByItsLabelThroughTheButtonItIsIn() = runBlocking {
        display.window = holder(
            holder(node(text = "OK", bounds = intArrayOf(540, 1820, 960, 1960)), clickable = true),
            node(desc = "OK", bounds = intArrayOf(10, 10, 20, 20)),
            node(id = "com.example:id/agree", text = "Agree"),
        )
        val tools = tools(allowedForGood(Capability.ACCESSIBILITY))
        val click = tools.tool("ui_click")
        // The same name twice on screen: the one that can be tapped goes first, and the model is told.
        assertEquals("Tapped \"OK\". (2 on screen match.)", call(click, "text" to "OK"))
        assertEquals("Tapped \"Agree\".", call(click, "id" to "agree"))
        assertEquals("Tapped (540, 1200).", call(click, "x" to 540, "y" to 1200))
        val gone = assertThrows(IllegalArgumentException::class.java) { runBlocking { call(click, "text" to "Nope") } }
        assertEquals("Nothing on screen is labelled \"Nope\". Call ui_tree again to see what there is.", gone.message)
        val nothing = assertThrows(IllegalArgumentException::class.java) { runBlocking { call(click) } }
        assertEquals("Give the text or id of what to tap, or x and y", nothing.message)
        assertEquals(listOf("\"OK\"", "\"Agree\""), display.clicks)
        assertEquals(listOf(540 to 1200), display.taps)
        // The mark was up for each look and tap, and down again after; the request that named nothing never got that far.
        assertEquals(4, mark.shows)
        assertEquals(4, mark.hides)
        assertFalse(mark.up)
        assertTrue(call(tools.tool("ui_tree")).startsWith(UiTree.LEGEND + "\n- text=\"OK\" (540,1820)-(960,1960)\n- desc=\"OK\" (10,10)-(20,20)"))
    }

    @Test
    fun typingSwipingAndPressingButtonsAreDoneAsAsked() = runBlocking {
        val tools = tools(allowedForGood(Capability.ACCESSIBILITY))
        assertEquals("Typed 5 characters into the field.", call(tools.tool("ui_type"), "text" to "hello"))
        assertEquals("Swiped from (540, 1800) to (540, 600) in 300 ms.", call(tools.tool("ui_swipe"), "x1" to 540, "y1" to 1800, "x2" to 540, "y2" to 600))
        assertEquals("Swiped from (1, 2) to (3, 4) in 900 ms.", call(tools.tool("ui_swipe"), "x1" to 1, "y1" to 2, "x2" to 3, "y2" to 4, "milliseconds" to 900))
        assertEquals("Pressed back.", call(tools.tool("ui_action"), "action" to " BACK "))
        assertEquals(listOf("hello"), display.typed)
        assertEquals(listOf("540,1800,540,600,300", "1,2,3,4,900"), display.swipes)
        assertEquals(listOf("back"), display.pressed)
    }

    @Test
    fun aPictureComesFromTheControlServiceAfterTheUserAgrees() = runBlocking {
        val picture = ContentBlock.Image("SCREEN", "image/jpeg")
        display.picture = picture
        val tools = tools(guard(AccessPrompter.Answer.ONCE))
        val result = tools.tool("screenshot").execute(ToolCallContext("c", AgentArgs(emptyMap<String, Any?>())) {})
        assertEquals(listOf(ContentBlock.Text("A picture of the screen as it is right now."), picture), result.content)
        assertEquals(listOf(Capability.SCREEN), screen.asked)
        assertEquals(1, mark.shows)
        assertFalse(mark.up)
    }

    @Test
    fun aShellCommandNeedsShizukuThereAndThisAppAllowed() {
        for ((state, message) in listOf(
            ShellState.NOT_INSTALLED to ElevatedTools.SHELL_NOT_INSTALLED,
            ShellState.NOT_RUNNING to ElevatedTools.SHELL_NOT_RUNNING,
            ShellState.NO_PERMISSION to ElevatedTools.SHELL_NO_PERMISSION,
        )) {
            val quiet = FakeShell(state)
            val tools = tools(allowedForGood(Capability.SHELL), shell = quiet)
            assertEquals(message, refusing { call(tools.tool("shell_exec"), "command" to "ls") }.message)
            assertTrue(quiet.commands.isEmpty())
        }
        assertTrue(screen.confirmations.isEmpty())
    }

    @Test
    fun aCommandIsShownExactlyBeforeItRuns() = runBlocking {
        val tools = tools(guard())
        val run = tools.tool("shell_exec")
        shell.answers += ShellOutput("level: 100", 0)
        assertEquals("level: 100", call(run, "command" to "  dumpsys meminfo "))
        assertEquals(listOf(Triple("Run a command?", listOf("Command" to "dumpsys meminfo"), "Allow dumpsys meminfo commands without asking")), screen.confirmations)
        assertEquals(listOf("dumpsys meminfo" to 20_000L), shell.commands)
        shell.answers += ShellOutput("not found", 1)
        assertEquals("(The command ended with code 1.)\nnot found", call(run, "command" to "cat /nope", "timeout_seconds" to 5))
        assertEquals("cat /nope" to 5_000L, shell.commands.last())
        assertEquals("Allow cat commands without asking", screen.confirmations.last().third)
        assertEquals("(It printed nothing.)", call(run, "command" to "true"))
        // The mark is up while a command runs, and down after.
        assertEquals(3, mark.shows)
        assertEquals(3, mark.hides)
        assertFalse(mark.up)
    }

    @Test
    fun noToACommandMeansItDoesNotRunAndYesForGoodIsKeptForThatKind() = runBlocking {
        val allowlist = ShellAllowlist(FakePreferences())
        val tools = tools(guard(), allowlist = allowlist)
        val run = tools.tool("shell_exec")
        screen.answer = AccessPrompter.Always.NO
        assertEquals(ELEVATED_TEXTS.shellNotConfirmed, refusing { call(run, "command" to "rm -rf /sdcard/Download") }.message)
        // A command that cannot be allowed for good offers no way to.
        assertEquals(null, screen.confirmations.single().third)
        assertTrue(shell.commands.isEmpty())

        screen.answer = AccessPrompter.Always.ALWAYS
        call(run, "command" to "pm list packages -3")
        call(run, "command" to "pm list features")
        assertEquals(setOf("pm list"), allowlist.entries())
        // The second ran without a word to the user.
        assertEquals(2, screen.confirmations.size)

        // Shell syntax is confirmed every time, however it was answered.
        call(run, "command" to "pm list packages | grep mobi")
        call(run, "command" to "pm list packages | grep mobi")
        assertEquals(4, screen.confirmations.size)
        assertEquals(setOf("pm list"), allowlist.entries())
        assertEquals(
            listOf("pm list packages -3", "pm list features", "pm list packages | grep mobi", "pm list packages | grep mobi"),
            shell.commands.map { it.first },
        )
    }

    @Test
    fun whatTheUserSaidNeverToStaysOff() {
        consent.set(Capability.SHELL, Consent.DENY)
        val tools = tools(guard(), allowlist = ShellAllowlist(FakePreferences()).apply { add("dumpsys meminfo") })
        assertEquals(ElevatedTools.SHELL_OFF, refusing { call(tools.tool("shell_exec"), "command" to "dumpsys meminfo") }.message)
        assertTrue(shell.commands.isEmpty())
        assertTrue(screen.confirmations.isEmpty())
    }

    @Test
    fun becomingRootIsRefusedBeforeAnyoneIsAsked() {
        val tools = tools(guard())
        val error = assertThrows(IllegalArgumentException::class.java) { runBlocking { call(tools.tool("shell_exec"), "command" to "su -c ls") } }
        assertEquals("Commands run as the shell user; becoming root is not allowed", error.message)
        assertTrue(screen.confirmations.isEmpty())
        assertEquals(0, mark.shows)
    }

    @Test
    fun withNobodyToAskNoCommandRuns() {
        val tools = elevatedTools(CapabilityGuard(consent, { true }, null), phone, display, shell, mark, ShellAllowlist(prefs))
        assertEquals(ELEVATED_TEXTS.shellNotConfirmed, refusing { call(tools.tool("shell_exec"), "command" to "ls") }.message)
        assertTrue(shell.commands.isEmpty())
    }

    @Test
    fun whatIsTooMuchIsCutWithANote() = runBlocking {
        shell.answers += ShellOutput("x".repeat(ElevatedTools.MAX_OUTPUT + 50), 0)
        val text = call(tools(guard()).tool("shell_exec"), "command" to "ls")
        assertEquals("x".repeat(ElevatedTools.MAX_OUTPUT) + "\n[Cut short at ${ElevatedTools.MAX_OUTPUT} characters.]", text)
    }
}
