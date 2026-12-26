package com.mobiinfer.demo.agent.device

import com.mobiinfer.demo.agent.ContentBlock

/** The phone's system as far as a test needs it: what it was asked for, and what it can answer. */
internal class FakeSystem : SystemActions {
    val settings = HashMap<String, String>()
    val puts = ArrayList<String>()
    var log = ""

    override fun get(namespace: String, key: String): String? = settings["$namespace.$key"]

    override fun put(namespace: String, key: String, value: String?): String {
        puts += "$namespace.$key=${value ?: "<cleared>"}"
        if (value == null) settings.remove("$namespace.$key") else settings["$namespace.$key"] = value
        return if (value == null) "Cleared $namespace.$key." else "Set $namespace.$key to $value."
    }

    override fun log(): String = log
}

/** A shell that is in whatever state the test says, and answers with what it was given. */
internal class FakeShell(var status: ShellState = ShellState.NOT_INSTALLED) : ShellActions {
    val commands = ArrayList<Pair<String, Long>>()
    val answers = ArrayDeque<ShellOutput>()
    var picture: ByteArray? = null

    override fun state(): ShellState = status

    override fun run(command: String, timeoutMillis: Long): ShellOutput {
        commands += command to timeoutMillis
        return answers.removeFirstOrNull() ?: ShellOutput("", 0)
    }

    override fun screenshot(): ByteArray? = picture
}

/** One node of a screen made for a test; [holder] puts nodes inside one. */
internal class TestNode(
    override val text: String?,
    override val description: String?,
    override val viewId: String?,
    override val clickable: Boolean,
    override val editable: Boolean,
    override val visible: Boolean,
    override val bounds: IntArray,
    override val children: List<UiNode>,
) : UiNode {
    override var parent: UiNode? = null
}

/** One node of a screen made for a test; [holder] puts nodes inside one. */
internal fun node(
    text: String? = null,
    desc: String? = null,
    id: String? = null,
    clickable: Boolean = false,
    editable: Boolean = false,
    visible: Boolean = true,
    bounds: IntArray = intArrayOf(0, 0, 100, 100),
): UiNode = TestNode(text, desc, id, clickable, editable, visible, bounds, emptyList())

/** A node that holds [children], as a window or a button does; each child knows what it is in. */
internal fun holder(vararg children: UiNode, clickable: Boolean = false, bounds: IntArray = intArrayOf(0, 0, 100, 100)): UiNode {
    val below = children.toList()
    return TestNode(null, null, null, clickable, false, true, bounds, below)
        .also { made -> below.forEach { (it as TestNode).parent = made } }
}

/** The screen in front, with what was done to it. */
internal class FakeScreen(var window: UiNode? = null, var picture: ContentBlock.Image? = null) : ScreenActions {
    val clicks = ArrayList<String>()
    val taps = ArrayList<Pair<Int, Int>>()
    val typed = ArrayList<String>()
    val swipes = ArrayList<String>()
    val pressed = ArrayList<String>()

    override suspend fun screenshot(): ContentBlock.Image? = picture

    override suspend fun root(): UiNode? = window

    override suspend fun tree(): String = UiTree.dump(window)

    override suspend fun click(node: UiNode): String {
        clicks += UiTree.nameOf(node)
        return "Tapped ${clicks.last()}."
    }

    override suspend fun tap(x: Int, y: Int): String {
        taps += x to y
        return "Tapped ($x, $y)."
    }

    override suspend fun type(text: String): String {
        typed += text
        return "Typed ${text.length} characters into the field."
    }

    override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, milliseconds: Int): String {
        swipes += "$x1,$y1,$x2,$y2,$milliseconds"
        return "Swiped from ($x1, $y1) to ($x2, $y2) in $milliseconds ms."
    }

    override suspend fun action(name: String): String {
        pressed += name
        return "Pressed $name."
    }
}

/** The mark, counted; [up] is true from the moment it is shown to the moment it is taken down. */
internal class FakeBanner(override var available: Boolean = true) : ControlBanner() {
    var shows = 0
    var hides = 0

    var up = false
        private set

    override fun show() {
        shows++
        up = true
    }

    override fun hide() {
        hides++
        up = false
    }
}

internal val ELEVATED_TEXTS = ElevatedTools.Texts(
    shellTitle = "Run a command?",
    shellCommand = "Command",
    shellAlways = "Allow %s commands without asking",
    shellNotConfirmed = "The command was not allowed.",
)

/** The further-reaching tools over fakes of everything they touch. */
internal fun elevatedTools(
    guard: CapabilityGuard,
    system: SystemActions = FakeSystem(),
    screen: FakeScreen? = null,
    shell: FakeShell = FakeShell(),
    banner: FakeBanner = FakeBanner(),
    allowlist: ShellAllowlist = ShellAllowlist(FakePreferences()),
    appLog: () -> List<String> = { emptyList() },
): ElevatedTools = ElevatedTools(system, { screen }, shell, guard, allowlist, banner, ELEVATED_TEXTS, appLog)
