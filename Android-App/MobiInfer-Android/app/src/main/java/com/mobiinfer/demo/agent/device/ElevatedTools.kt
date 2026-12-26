package com.mobiinfer.demo.agent.device

import com.mobiinfer.demo.agent.AgentJson
import com.mobiinfer.demo.agent.AgentTool
import com.mobiinfer.demo.agent.AgentToolResult
import com.mobiinfer.demo.agent.ContentBlock
import com.mobiinfer.demo.agent.ToolCallContext
import com.mobiinfer.demo.agent.ToolExecutionMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext

/**
 * The tools that reach further into the phone than the others: the system's
 * settings and log, the screen in front, and a shell. Each one asks for its
 * capability first, says plainly when something it needs is not there, and
 * the ones that operate the phone do so under the [banner].
 */
class ElevatedTools(
    private val system: SystemActions,
    /** The screen's actions while the accessibility service is on; null while it is off. */
    private val screen: () -> ScreenActions?,
    private val shell: ShellActions,
    private val guard: CapabilityGuard,
    private val allowlist: ShellAllowlist,
    private val banner: ControlBanner,
    private val texts: Texts,
    /** The app's own log: what chat, agent, engine and plugins have said lately. */
    private val appLog: () -> List<String> = { emptyList() },
) {
    /** What the shell's confirmation says. */
    class Texts(
        val shellTitle: String,
        val shellCommand: String,
        val shellAlways: String,
        val shellNotConfirmed: String,
    )

    /** Given to a tool's body: [during] is where it operates the phone, under the mark. */
    private class Control(private val banner: ControlBanner?) {
        suspend fun <T> during(work: suspend () -> T): T = banner?.whileControlling(work) ?: work()
    }

    private val settingsGet = tool(
        name = "settings_get",
        description = "Reads one of the phone's system settings. The namespace is system, secure or global; " +
            "the key is Android's own, such as screen_brightness or wifi_on.",
        schema = mapOf(
            "namespace" to arg("system, secure or global."),
            "key" to arg("The setting's key."),
        ),
        required = listOf("namespace", "key"),
    ) {
        // What is asked for is checked before the user is asked anything.
        val namespace = SettingsPolicy.namespace(args.string("namespace"))
        val key = SettingsPolicy.forKeyRead(args.string("key"))
        guard.require(Capability.SETTINGS)
        val value = system.get(namespace, key)
        text(if (value == null) "(\"$key\" is not set in $namespace.)" else "$namespace.$key = $value")
    }

    private val settingsPut = tool(
        name = "settings_put",
        description = "Changes one of the phone's system settings. " +
            "Keys that keep the phone or the agent's own access safe are refused.",
        schema = mapOf(
            "namespace" to arg("system, secure or global."),
            "key" to arg("The setting's key."),
            "value" to arg("The value to set; leave it out to clear the setting.", optional = true, maxLength = SettingsPolicy.MAX_VALUE),
        ),
        required = listOf("namespace", "key"),
        sequential = true,
    ) {
        val namespace = SettingsPolicy.namespace(args.string("namespace"))
        val key = SettingsPolicy.forKeyWrite(args.string("key"))
        val value = SettingsPolicy.value(args.optionalString("value"))
        guard.require(Capability.SETTINGS)
        text(system.put(namespace, key, value))
    }

    private val readLogs = tool(
        name = "read_logs",
        description = "Reads the last lines of a log, optionally only the lines that contain a word. " +
            "\"app\" is this app's own log (chat, agent, engine, plugins): the one to read to debug the agent itself, and it needs no grant. " +
            "\"system\" is the whole phone's logcat, which is noisy: filter it and ask for few lines.",
        schema = mapOf(
            "source" to arg("\"app\" or \"system\"; app unless said.", optional = true, maxLength = 20),
            "lines" to int("How many lines at most to return; default 100, at most ${LogcatTrim.MAX_LINES}.", 1..LogcatTrim.MAX_LINES),
            "filter" to arg("Only lines containing this text.", optional = true, maxLength = 100),
        ),
        required = emptyList(),
    ) {
        val fromSystem = args.optionalString("source")?.equals("system", ignoreCase = true) == true
        // The phone's whole log is the one that needs the grant; the app's own is its own to read.
        if (fromSystem) guard.require(Capability.LOGS)
        val log = if (fromSystem) withContext(Dispatchers.IO) { system.log() } else appLog().joinToString("\n")
        text(LogcatTrim.trim(log, args.optionalInt("lines") ?: 100, args.optionalString("filter")))
    }

    private val uiTree = tool(
        name = "ui_tree",
        description = "Lists what is on screen right now: the visible texts and buttons with their ids and positions. " +
            "Use it to find what to tap with ui_click.",
        schema = emptyMap(),
        required = emptyList(),
        controlling = true,
    ) { control ->
        val actions = screenOrOff()
        guard.require(Capability.ACCESSIBILITY)
        control.during { text(actions.tree()) }
    }

    private val uiClick = tool(
        name = "ui_click",
        description = "Taps something on screen: the one with this text or id, or the point at these coordinates.",
        schema = mapOf(
            "text" to arg("The text or description shown on it, as ui_tree listed it.", optional = true, maxLength = 200),
            "id" to arg("Its id, as ui_tree listed it.", optional = true, maxLength = 200),
            "x" to int("A point to tap instead: its distance from the left.", 0..10_000),
            "y" to int("Its distance from the top.", 0..10_000),
        ),
        required = emptyList(),
        sequential = true,
        controlling = true,
    ) { control ->
        val label = args.optionalString("text")
        val wantedId = args.optionalString("id")
        val point = args.optionalInt("x")?.let { x -> args.optionalInt("y")?.let { y -> x to y } }
        // What is asked for is checked before the user is asked anything.
        require(point != null || label != null || wantedId != null) { "Give the text or id of what to tap, or x and y" }
        val actions = screenOrOff()
        guard.require(Capability.ACCESSIBILITY)
        control.during {
            when {
                point != null -> text(actions.tap(point.first, point.second))
                else -> {
                    val matches = UiTree.find(actions.root(), label, wantedId)
                    val node = matches.firstOrNull() ?: throw IllegalArgumentException(
                        "Nothing on screen is labelled \"${label ?: wantedId}\". Call ui_tree again to see what there is.",
                    )
                    // Several look alike: one that can be tapped goes first, and the model is told how many.
                    text(actions.click(node) + if (matches.size > 1) " (${matches.size} on screen match.)" else "")
                }
            }
        }
    }

    private val uiType = tool(
        name = "ui_type",
        description = "Types text into the field that has focus, adding it after what is there. Tap the field with ui_click first.",
        schema = mapOf("text" to arg("What to type.", maxLength = 2000)),
        required = listOf("text"),
        sequential = true,
        controlling = true,
    ) { control ->
        val actions = screenOrOff()
        guard.require(Capability.ACCESSIBILITY)
        control.during { text(actions.type(args.string("text"))) }
    }

    private val uiSwipe = tool(
        name = "ui_swipe",
        description = "Swipes from one point of the screen to another, to scroll or drag.",
        schema = mapOf(
            "x1" to int("Where to start: distance from the left.", 0..10_000),
            "y1" to int("Distance from the top.", 0..10_000),
            "x2" to int("Where to end: distance from the left.", 0..10_000),
            "y2" to int("Distance from the top.", 0..10_000),
            "milliseconds" to int("How long the swipe takes; default 300, at most 5000.", 10..5000),
        ),
        required = listOf("x1", "y1", "x2", "y2"),
        sequential = true,
        controlling = true,
    ) { control ->
        val actions = screenOrOff()
        guard.require(Capability.ACCESSIBILITY)
        control.during {
            text(actions.swipe(args.int("x1"), args.int("y1"), args.int("x2"), args.int("y2"), args.optionalInt("milliseconds") ?: 300))
        }
    }

    private val uiAction = tool(
        name = "ui_action",
        description = "Presses one of the phone's own buttons: back, home, or recents for the list of open apps.",
        schema = mapOf("action" to mapOf("type" to "string", "enum" to listOf("back", "home", "recents"), "description" to "Which button.")),
        required = listOf("action"),
        sequential = true,
        controlling = true,
    ) { control ->
        val actions = screenOrOff()
        guard.require(Capability.ACCESSIBILITY)
        control.during { text(actions.action(args.string("action").trim().lowercase())) }
    }

    private val screenshot = tool(
        name = "screenshot",
        description = "Takes a picture of the screen and shows it to you. " +
            "Use it after ui_click or ui_action to check what changed; it changes nothing on screen.",
        schema = emptyMap(),
        required = emptyList(),
        sequential = true,
        controlling = true,
    ) { control ->
        guard.require(Capability.SCREEN)
        // The mark goes up only when there is a way to take the picture at all.
        val service = screen()
        if (service == null && !shellCanShoot()) throw CapabilityRefused(NO_SCREENSHOT)
        control.during {
            // The accessibility service takes one without the shell; Shizuku's screencap is the other way.
            val picture = service?.screenshot() ?: shellPicture() ?: throw CapabilityRefused(NO_SCREENSHOT)
            AgentToolResult(listOf(ContentBlock.Text("A picture of the screen as it is right now."), picture))
        }
    }

    private val shellExec = tool(
        name = "shell_exec",
        description = "Runs a shell command on the phone as the shell user, through Shizuku, and returns what it printed. " +
            "The user sees the exact command and must approve it, unless they allowed commands like it before. " +
            "Keep the output small: pipe it through head, grep or wc.",
        schema = mapOf(
            "command" to arg("The command, on one line. Paths are from the root of the phone.", maxLength = ShellRules.MAX_COMMAND),
            "timeout_seconds" to int("How long it may take; default 20, at most 60.", 1..60),
        ),
        required = listOf("command"),
        sequential = true,
        controlling = true,
    ) { control ->
        val command = ShellRules.check(args.string("command"))
        when (shell.state()) {
            ShellState.READY -> Unit
            ShellState.NO_PERMISSION -> throw CapabilityRefused(SHELL_NO_PERMISSION)
            ShellState.NOT_RUNNING -> throw CapabilityRefused(SHELL_NOT_RUNNING)
            ShellState.NOT_INSTALLED -> throw CapabilityRefused(SHELL_NOT_INSTALLED)
        }
        // That the user never wants shell commands is kept; each one is otherwise shown as it is,
        // save for a kind the user allowed for good.
        if (guard.denied(Capability.SHELL)) throw CapabilityRefused(SHELL_OFF)
        if (!allowlist.allows(command)) {
            // Only a plain command of Android's own toolbox can be allowed for good; the rest is confirmed every time.
            val prefix = ShellRules.prefixOf(command)
            when (guard.confirmAllowing(texts.shellTitle, listOf(texts.shellCommand to command), prefix?.let { texts.shellAlways.format(it) })) {
                AccessPrompter.Always.YES -> Unit
                AccessPrompter.Always.ALWAYS -> prefix?.let(allowlist::add)
                AccessPrompter.Always.NO, null -> throw CapabilityRefused(texts.shellNotConfirmed)
            }
        }
        // Interruptible, so that Stop ends a command that is still running.
        val output = control.during {
            runInterruptible(Dispatchers.IO) { shell.run(command, (args.optionalInt("timeout_seconds") ?: 20) * 1000L) }
        }
        text(
            (if (output.exitCode != 0) "(The command ended with code ${output.exitCode}.)\n" else "") +
                output.text.ifBlank { "(It printed nothing.)" },
        )
    }

    /** Every tool, in the order they are offered to the model. */
    val all: List<AgentTool> = listOf(
        settingsGet, settingsPut, readLogs,
        uiTree, uiClick, uiType, uiSwipe, uiAction, screenshot,
        shellExec,
    )

    private fun screenOrOff(): ScreenActions = screen() ?: throw CapabilityRefused(SERVICE_OFF)

    /** Whether the shell could take a picture: only when it is ready, and the user has not said never to it. */
    private fun shellCanShoot(): Boolean = !guard.denied(Capability.SHELL) && shell.state() == ShellState.READY

    private suspend fun shellPicture(): ContentBlock.Image? {
        if (!shellCanShoot()) return null
        val bytes = runInterruptible(Dispatchers.IO) { shell.screenshot() } ?: return null
        return withContext(Dispatchers.IO) { ScreenShots.image(bytes) }
    }

    private fun text(value: String): AgentToolResult =
        AgentToolResult.text(value.take(MAX_OUTPUT) + if (value.length > MAX_OUTPUT) "\n[Cut short at $MAX_OUTPUT characters.]" else "")

    private fun tool(
        name: String,
        description: String,
        schema: Map<String, Any?>,
        required: List<String>,
        sequential: Boolean = false,
        controlling: Boolean = false,
        run: suspend ToolCallContext.(Control) -> AgentToolResult,
    ): AgentTool {
        val body: Map<String, Any?> = buildMap {
            put("type", "object")
            put("properties", schema)
            put("required", required)
            put("additionalProperties", false)
        }
        return AgentTool(
            name = name,
            label = name,
            description = description,
            parameters = AgentJson.write(body),
            executionMode = if (sequential) ToolExecutionMode.SEQUENTIAL else ToolExecutionMode.PARALLEL,
        ) {
            // Nothing operates the phone without the mark and its Stop on screen.
            if (controlling && !banner.available) throw CapabilityRefused(NO_BANNER)
            run(Control(if (controlling) banner else null))
        }
    }

    private fun arg(description: String, optional: Boolean = false, maxLength: Int = 0): Map<String, Any?> = buildMap {
        put("type", "string")
        put("description", description)
        if (maxLength > 0) put("maxLength", maxLength)
        if (!optional) put("minLength", 1)
    }

    private fun int(description: String, range: IntRange): Map<String, Any?> = mapOf(
        "type" to "integer",
        "description" to description,
        "minimum" to range.first,
        "maximum" to range.last,
    )

    companion object {
        const val MAX_OUTPUT = 6000

        const val SERVICE_OFF =
            "The agent cannot operate the screen: the \"MobiInfer Agent control\" accessibility service is off. " +
                "request_access (for \"accessibility\") opens the right screen for the user, after asking them."

        const val NO_BANNER =
            "The agent only operates the phone with its \"Stop\" mark on screen. " +
                "Ask the user to allow notifications, or \"Appear on top\", for the app."

        const val NO_SCREENSHOT =
            "No screenshot could be taken. The user can switch on the \"MobiInfer Agent control\" accessibility service, " +
                "or start Shizuku; the app's Permissions & access screen shows both."

        const val SHELL_NOT_INSTALLED =
            "Shizuku is not installed on this phone, so no shell command can run. It is an optional app that lets the agent " +
                "run commands as the shell user; ask the user whether they want it."

        const val SHELL_NOT_RUNNING =
            "Shizuku is installed but not running. It has to be started on the phone (it needs wireless debugging); " +
                "ask the user to start it."

        const val SHELL_NO_PERMISSION =
            "Shizuku is running, but this app has not been allowed to use it. " +
                "request_access (for \"shizuku\") raises Shizuku's own question for the user; do not try again until they say it is done."

        const val SHELL_OFF =
            "The user has switched shell commands off for the agent, on the app's Permissions & access screen. " +
                "Do not try again unless the user says so."
    }
}
