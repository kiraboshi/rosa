package com.mobiinfer.demo.control

import android.content.Context
import com.mobiinfer.demo.LlamaEngine
import com.mobiinfer.demo.agent.AppEvent
import com.mobiinfer.demo.agent.AgentRuntimeProvider
import com.mobiinfer.demo.monitor.CallRecord
import com.mobiinfer.demo.RuntimeLogBuffer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withContext

/** The screen in front: what it shows, and what is done to it. */
internal class ScreenPart(context: Context, audit: ControlAudit) : ControlPart(context, audit), ScreenControl {

    override suspend fun screen(): Map<String, Any?> = main {
        val state = ScreenBridge.screen?.snapshot() ?: ScreenState(
            resumed = false, conversation = null, busy = false, generating = false, agentRunning = false,
            draft = null, messageCount = 0, streaming = null, shade = false, drawer = false, stage = false, stagePanel = null,
        )
        val activity = ActivityTracker.resumed
        ControlJson.screen(state) + mapOf(
            "activity" to activity?.javaClass?.simpleName,
            "dialogs" to (WindowTracking.live().count { it !in PendingQuestions.windows() }),
        )
    }

    override suspend fun screenTree(format: String): Any? = ScreenDriver.tree(format)

    override suspend fun screenScreenshot(maxEdge: Int): Reply = ScreenDriver.screenshot(maxEdge)

    override suspend fun screenOpen(screen: String, conversation: String?): Map<String, Any?> {
        ScreenBridge.open(app, screen, conversation?.let(::checked))
        audit.change("screen_open", "screen" to screen.lowercase())
        return mapOf("screen" to screen.lowercase(), "conversation" to conversation, "asked" to true)
    }

    override suspend fun screenClick(id: String?, text: String?, node: Int?, long: Boolean): Map<String, Any?> =
        ScreenDriver.click(id, text, node, long).also {
            audit.change("screen_click", "id" to id, "text" to text?.take(80), "node" to node, "long" to long)
        }

    override suspend fun screenType(id: String?, node: Int?, text: String, replace: Boolean): Map<String, Any?> =
        ScreenDriver.type(id, node, text, replace).also {
            audit.change("screen_type", "id" to id, "node" to node, "characters" to text.length, "replaced" to replace)
        }

    override suspend fun screenScroll(direction: String, node: Int?): Map<String, Any?> =
        ScreenDriver.scroll(direction, node).also { audit.change("screen_scroll", "direction" to direction.lowercase()) }

    override suspend fun screenGesture(x1: Int, y1: Int, x2: Int, y2: Int, milliseconds: Int): Map<String, Any?> =
        ScreenDriver.gesture(x1, y1, x2, y2, milliseconds).also { audit.change("screen_gesture", "milliseconds" to milliseconds) }

    override suspend fun screenBack(): Map<String, Any?> = ScreenDriver.back().also { audit.change("screen_back") }

    override suspend fun screenBubble(on: Boolean): Map<String, Any?> =
        ScreenDriver.bubble(app, on).also { audit.change("bubble", "on" to on) }
}

/** The endpoint's own account of itself, and the two things it can do to itself. */
internal class SelfPart(context: Context, audit: ControlAudit) : ControlPart(context, audit), ControlSelf {

    override fun control(): Map<String, Any?> {
        val info = ControlController.info.value
        return mapOf(
            "running" to info.running,
            "port" to info.port,
            "bindHost" to info.bindHost,
            "tokenHint" to info.tokenHint,
            "enabled" to ControlSettings.isEnabled(prefs),
            "handled" to ControlController.handled,
            "refused" to ControlController.refused,
            "wrongTokensLately" to ControlController.wrongTokensLately,
            "streams" to ControlController.streams,
        )
    }

    override fun controlAudit(limit: Int): Map<String, Any?> = mapOf("lines" to audit.read(limit))

    /** Makes a new token; the one that asked stops working the moment this is answered. */
    override suspend fun controlRotate(): Map<String, Any?> {
        val token = ControlController.rotateToken(app)
        audit.change("control_rotated", "hint" to ControlToken.hint(token))
        return mapOf("token" to token, "hint" to ControlToken.hint(token))
    }

    override suspend fun controlOff(): Map<String, Any?> {
        // Answered first, then stopped: the listener closes its sockets, this one with them.
        audit.change("control_off")
        ControlSettings.setEnabled(prefs, false)
        ControlController.stopLater(app)
        return mapOf("running" to false)
    }
}

/**
 * The app as the control endpoint sees it: the parts above, tied together.
 * Nothing in it is made until a route asks for it, and no route starts the
 * model engine or the agent as a side effect of a read.
 */
internal class AppWorld private constructor(
    context: Context,
    private val engine: EnginePart,
    chat: ChatPart,
    agent: AgentPart,
    rules: RulesPart,
    settings: SettingsPart,
    screen: ScreenPart,
    self: SelfPart,
) : ControlWorld,
    StateReads by engine,
    EngineControl by engine,
    ChatControl by chat,
    AgentControl by agent,
    RuleControl by rules,
    SettingsControl by settings,
    ScreenControl by screen,
    ControlSelf by self {

    constructor(context: Context, audit: ControlAudit) : this(
        context,
        EnginePart(context, audit),
        ChatPart(context, audit),
        AgentPart(context, audit),
        RulesPart(context, audit),
        SettingsPart(context, audit),
        ScreenPart(context, audit),
        SelfPart(context, audit),
    )

    private val app: Context = context.applicationContext
    private val logLines = Channel<String>(256, onBufferOverflow = kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST)
    private val onLog: (String) -> Unit = { line -> logLines.trySend(line.take(2_000)) }

    @Volatile
    private var lastEvent: AppEvent? = null

    @Volatile
    private var lastCall: CallRecord? = null

    init {
        RuntimeLogBuffer.addLineListener(onLog)
    }

    /** What a live stream is fed from. */
    val probe: ControlHub.Probe = ControlHub.Probe { sample() }

    private suspend fun sample(): ControlHub.Sample {
        val states = LinkedHashMap<String, Any?>()
        val events = ArrayList<Pair<String, Any?>>()
        val made = LlamaEngine.getInstanceOrNull()
        states["engine"] = made?.let {
            mapOf(
                "state" to ControlJson.state(it.state.value),
                "model" to LlamaEngine.loadedModelId,
                "decode" to ControlJson.decode(it.decodeMeter.reading()),
                "prefill" to ControlJson.prefill(it.prefillProgress.value),
            )
        }
        val runtime = AgentRuntimeProvider.peek()
        states["run"] = if (runtime == null) ControlJson.run(null) else ControlJson.run(runtime.snapshot.value, runtime.resultTaken)
        states["screen"] = withContext(Dispatchers.Main) { ScreenBridge.screen?.snapshot() }?.let(ControlJson::screen)
        states["questions"] = PendingQuestions.current.map { mapOf("id" to it.id, "kind" to it.kind, "title" to it.title) }
        states["servers"] = servers()
        states["control"] = mapOf("handled" to ControlController.handled, "refused" to ControlController.refused)

        // The events ring is append-only, so what came after the last one sent is what is new; a ring that rolled over is sent whole, once.
        val recent = runtime?.recentEvents(64) ?: emptyList()
        val last = lastEvent
        val fresh = when {
            recent.isEmpty() -> emptyList()
            last == null -> recent.takeLast(20)
            else -> recent.indexOfFirst { it === last }.let { if (it < 0) recent.takeLast(20) else recent.drop(it + 1) }
        }
        if (recent.isNotEmpty()) lastEvent = recent.last()
        fresh.forEach { events += "event" to ControlJson.event(it) }

        val call = AgentRuntimeProvider.callLog(app).latest.value
        if (call != null && call !== lastCall) {
            lastCall = call
            events += "call" to ControlJson.call(call)
        }
        while (true) {
            val line = logLines.tryReceive().getOrNull() ?: break
            events += "log" to line
        }
        return ControlHub.Sample(states, events)
    }

    /** Stops the stream's feed; the endpoint's own, when it stops. */
    fun close() {
        RuntimeLogBuffer.removeLineListener(onLog)
        logLines.close()
    }
}
