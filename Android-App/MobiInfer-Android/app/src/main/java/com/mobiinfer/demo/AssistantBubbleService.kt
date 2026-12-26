package com.mobiinfer.demo

import android.app.ForegroundServiceStartNotAllowedException
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.util.Log
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.color.MaterialColors
import com.mobiinfer.demo.agent.AgentChatHost
import com.mobiinfer.demo.agent.AgentRuntime
import com.mobiinfer.demo.agent.AgentPermissionActivity
import com.mobiinfer.demo.agent.AgentRuntimeProvider
import com.mobiinfer.demo.agent.AssistantScript
import com.mobiinfer.demo.agent.RunItem
import com.mobiinfer.demo.agent.RunSnapshot
import com.mobiinfer.demo.agent.SlashCommand
import com.mobiinfer.demo.agent.device.AccessPrompter
import com.mobiinfer.demo.agent.device.Capability
import com.mobiinfer.demo.agent.device.CapabilityText
import com.mobiinfer.demo.agent.secrets.PastedKey
import com.mobiinfer.demo.agent.secrets.Secrets
import com.mobiinfer.demo.agent.online.OnlineSettings
import com.mobiinfer.demo.control.PendingQuestions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * The assistant's floating window: a small bubble over other apps that opens
 * into a panel, so the phone can be used as normal and the agent given a task
 * or looked in on without leaving what is in front.
 *
 * It is a foreground service, so the process outlives the chat screen and the
 * model stays loaded. It owns no run of its own: text goes to
 * [AgentChatHost], which starts it on the assistant's thread with no screen
 * involved. With the chat screen gone it is also where the capability guard
 * asks, and with the last Activity gone it is what keeps the engine alive,
 * and frees it when the bubble is switched off.
 */
class AssistantBubbleService : Service() {

    private class Panel(val root: FrameLayout) {
        lateinit var question: LinearLayout
        lateinit var status: TextView
        lateinit var stop: ImageButton
        lateinit var scroll: ScrollView
        lateinit var body: TextView
        lateinit var input: EditText
    }

    /** A question waiting in the panel; [settle] ends it, with null when nobody answered. */
    private class Pending<T>(val settle: (T?) -> Unit, val card: View) {
        var timeout: Job? = null

        fun dismiss() = settle(null)
    }

    private lateinit var host: AgentChatHost
    private val runtime: AgentRuntime get() = AgentRuntimeProvider.get(this)
    private lateinit var windowManager: WindowManager
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var bubble: FrameLayout? = null
    private var ring: ProgressBar? = null
    private var badge: View? = null
    private var panel: Panel? = null
    private var pending: Pending<*>? = null
    private var wakeLock: PowerManager.WakeLock? = null

    /** The assistant's thread as last read from disk, for while nothing runs there. */
    private var saved = emptyList<ChatMessage>()
    private var notes: List<AssistantScript.Line>? = null
    private var runWasGoing = false

    /** Text typed in the panel but not sent, put back when it opens again. */
    private var typed: String? = null

    private val access = BubbleAccess()

    /** One question at a time: a second one waits for the first to be answered. */
    private val asking = Mutex()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        host = AgentRuntimeProvider.host(this)
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        instance = this
        ensureChannels()
        isRunning = true
        startForegroundCompat()
        if (!Settings.canDrawOverlays(this)) {
            // Taken away in the phone's settings. The system restarts the app
            // when that happens, so the bubble simply stays off from here.
            Log.i(TAG, "The overlay permission is gone; the bubble stays off")
            ModelPrefsStore.setAssistantBubbleEnabled(this, false)
            stopSelf()
            return
        }
        if (!showBubble()) {
            // Nothing can be shown, so there is nothing to keep alive.
            stopSelf()
            return
        }
        // A chat screen in front is where the agent asks; the bubble takes
        // over when that screen goes away.
        if (!MainActivity.hasStartedInstance()) takeOverAsking()
        scope.launch {
            runtime.snapshot.collectLatest { snapshot ->
                onSnapshot(snapshot)
                // Token by token is faster than anyone reads.
                delay(RENDER_EVERY_MS)
            }
        }
        scope.launch { reloadSaved() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_SHOW -> showPanel()
            ACTION_STOP -> {
                ModelPrefsStore.setAssistantBubbleEnabled(this, false)
                stopSelf()
                return START_NOT_STICKY
            }
        }
        // Started again after the process was killed: the bubble comes back,
        // though the model does not until the app is opened.
        return START_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        Log.w(TAG, "Foreground service timeout (startId=$startId); the bubble goes away for now")
        stopSelf()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // Folded or unfolded: the bubble goes back to an edge of the new display.
        bubble?.let { snap(it) }
        // The panel is sized for the display it opened on: it is opened again
        // on the new one, a question in it and any typed text included.
        if (panel != null) {
            hidePanel(keepQuestion = true)
            showPanel()
        }
    }

    /** Becomes the surface the agent asks on. */
    private fun takeOverAsking() {
        AgentRuntimeProvider.guard(this).attach(OWNER, access)
    }

    override fun onDestroy() {
        pending?.dismiss()
        scope.cancel()
        hidePanel()
        removeBubble()
        AgentRuntimeProvider.guard(this).detach(OWNER)
        releaseWakeLock()
        stopForegroundCompat()
        isRunning = false
        instance = null
        // With the last chat screen gone too, the bubble was what held the model.
        if (!MainActivity.hasLiveInstance()) {
            AgentRuntimeProvider.peek()?.abort()
            LlamaEngine.getInstanceOrNull()?.let { engine -> runCatching { engine.destroy() } }
            BackgroundRunService.stop(this)
        }
        super.onDestroy()
    }

    // ---- bubble ---------------------------------------------------------------

    /** Shows the bubble; false when the phone would not have it. */
    private fun showBubble(): Boolean {
        if (bubble != null) return true
        val size = dp(BUBBLE_DP)
        val metrics = resources.displayMetrics
        val view = FrameLayout(this).apply {
            setBackgroundResource(R.drawable.bg_assistant_bubble)
            elevation = dpf(6f)
            contentDescription = getString(R.string.assistant_bubble_name)
            setOnClickListener { if (panel == null) showPanel() else hidePanel() }
        }
        view.addView(
            ImageView(this).apply {
                setImageResource(R.mipmap.ic_launcher_round)
                scaleType = ImageView.ScaleType.FIT_CENTER
                val pad = dp(9f)
                setPadding(pad, pad, pad, pad)
            },
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
        )
        // Turning while the agent works.
        ring = ProgressBar(this, null, android.R.attr.progressBarStyleSmall).apply { visibility = View.GONE }
        view.addView(
            ring,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.CENTER
            },
        )
        // A mark while a question waits.
        badge = View(this).apply {
            setBackgroundResource(R.drawable.bg_assistant_badge)
            visibility = View.GONE
        }
        view.addView(
            badge,
            FrameLayout.LayoutParams(dp(14f), dp(14f)).apply {
                gravity = Gravity.TOP or Gravity.END
                marginEnd = dp(6f)
                topMargin = dp(6f)
            },
        )
        val params = WindowManager.LayoutParams(size, size, overlayType(), WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, android.graphics.PixelFormat.TRANSLUCENT).apply {
            gravity = Gravity.TOP or Gravity.START
            x = metrics.widthPixels - size - dp(8f)
            y = metrics.heightPixels / 3
        }
        view.setOnTouchListener(::dragging)
        try {
            windowManager.addView(view, params)
        } catch (e: Exception) {
            Log.w(TAG, "The bubble could not be shown: ${e.javaClass.simpleName}: ${e.message}")
            bubble = null
            ring = null
            badge = null
            return false
        }
        bubble = view
        return true
    }

    private fun removeBubble() {
        bubble?.let { view -> runCatching { windowManager.removeView(view) } }
        bubble = null
        ring = null
        badge = null
    }

    private var downX = 0f
    private var downY = 0f
    private var startX = 0
    private var startY = 0
    private var moved = false

    /** Dragging moves the bubble, which then settles on the nearer edge; a tap opens the panel. */
    private fun dragging(view: View, event: MotionEvent): Boolean {
        val params = view.layoutParams as? WindowManager.LayoutParams ?: return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.rawX
                downY = event.rawY
                startX = params.x
                startY = params.y
                moved = false
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = event.rawX - downX
                val dy = event.rawY - downY
                if (!moved && hypot(dx, dy) > ViewConfiguration.get(this).scaledTouchSlop) {
                    moved = true
                    view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                }
                if (moved) {
                    params.x = (startX + dx).toInt()
                    params.y = (startY + dy).toInt()
                    runCatching { windowManager.updateViewLayout(view, params) }
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                if (moved) snap(view) else view.performClick()
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                if (moved) snap(view)
                return true
            }
        }
        return false
    }

    /** Puts the bubble on the nearer left or right edge, clear of the system bars. */
    private fun snap(view: View) {
        val params = view.layoutParams as? WindowManager.LayoutParams ?: return
        val metrics = resources.displayMetrics
        val size = dp(BUBBLE_DP)
        val margin = dp(8f)
        val bars = ViewCompat.getRootWindowInsets(view)?.getInsets(WindowInsetsCompat.Type.systemBars())
        val left = if (params.x + size / 2 < metrics.widthPixels / 2) margin else metrics.widthPixels - size - margin
        val top = (bars?.top ?: dp(24f)) + margin
        val bottom = (bars?.bottom ?: dp(24f)) + margin
        val lowest = metrics.heightPixels - size - bottom
        params.x = left
        params.y = min(max(params.y, top), max(lowest, top))
        runCatching { windowManager.updateViewLayout(view, params) }
    }

    /** True while the agent works: the bubble shows a small ring. */
    private fun setWorking(working: Boolean) {
        ring?.visibility = if (working) View.VISIBLE else View.GONE
    }

    /** The bubble carries a mark while a question waits. */
    private fun setAttention(needed: Boolean) {
        badge?.visibility = if (needed) View.VISIBLE else View.GONE
    }

    @Suppress("DEPRECATION")
    private fun overlayType(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            WindowManager.LayoutParams.TYPE_PHONE
        }

    // ---- panel ----------------------------------------------------------------

    private fun showPanel() {
        if (panel != null) return
        val metrics = resources.displayMetrics
        val width = min(dp(PANEL_WIDTH_DP), metrics.widthPixels - dp(16f))
        val height = (metrics.heightPixels * PANEL_HEIGHT_FRACTION).toInt()
        val params = WindowManager.LayoutParams(width, height, overlayType(), WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL, PixelFormat.TRANSLUCENT).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = dp(8f)
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or
                WindowManager.LayoutParams.SOFT_INPUT_STATE_UNCHANGED
        }

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_assistant_panel)
            elevation = dpf(12f)
        }
        // The window's own root, so the back key closes the panel.
        val root = object : FrameLayout(this) {
            override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                if (event.keyCode == KeyEvent.KEYCODE_BACK) {
                    if (event.action == KeyEvent.ACTION_UP) hidePanel()
                    return true
                }
                return super.dispatchKeyEvent(event)
            }
        }.apply {
            isFocusableInTouchMode = true
            clipChildren = false
            clipToPadding = false
            val pad = dp(10f)
            setPadding(pad, pad, pad, pad)
            addView(card, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            // The keyboard takes room from the bottom rather than covering the input.
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val keyboard = insets.getInsets(WindowInsetsCompat.Type.ime())
            params.y = bars.top + dp(8f)
            params.height = max(height - keyboard.bottom, dp(240f))
            runCatching { windowManager.updateViewLayout(root, params) }
            insets
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16f), 0, dp(4f), 0)
        }
        val status = TextView(this).apply {
            setTextColor(primary())
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        header.addView(status, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        header.addView(icon(R.mipmap.ic_launcher_round, R.string.assistant_open_app, tint = false) { openApp() })
        val stop = icon(R.drawable.ic_pause, R.string.stop_generating) { runtime.abort() }.apply { visibility = View.GONE }
        header.addView(stop)
        header.addView(icon(R.drawable.ic_close, R.string.assistant_close) { hidePanel() })
        card.addView(header, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48f)))

        val question = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(dp(10f), dp(4f), dp(10f), dp(6f))
        }
        card.addView(question)

        val body = TextView(this).apply {
            setTextColor(textColor())
            textSize = 14.5f
            setLineSpacing(0f, 1.15f)
            setPadding(dp(16f), dp(6f), dp(16f), dp(10f))
            setTextIsSelectable(true)
        }
        val scroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            addView(body)
        }
        card.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        val composer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM
            setPadding(dp(12f), dp(6f), dp(8f), dp(10f))
        }
        val input = EditText(this).apply {
            hint = getString(R.string.assistant_hint)
            setHintTextColor(secondary())
            setTextColor(textColor())
            textSize = 15f
            setBackgroundResource(R.drawable.bg_assistant_input)
            setPadding(dp(14f), dp(10f), dp(14f), dp(10f))
            maxLines = 4
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES or
                android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE
            imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN
        }
        composer.addView(input, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        composer.addView(icon(R.drawable.ic_send, R.string.send) { sendFromPanel() })
        card.addView(composer)

        val made = Panel(root).also {
            it.question = question
            it.status = status
            it.stop = stop
            it.scroll = scroll
            it.body = body
            it.input = input
        }
        try {
            windowManager.addView(root, params)
        } catch (e: Exception) {
            Log.w(TAG, "The panel could not be shown: ${e.javaClass.simpleName}: ${e.message}")
            return
        }
        panel = made
        // The bubble would sit under the panel; it comes back when the panel closes.
        removeBubble()
        // A question that came in while the panel was closed is waiting to be shown.
        painted = null
        pending?.let { entry ->
            mount(made, entry.card)
            question.visibility = View.VISIBLE
        }
        clearAlert()
        typed?.let {
            typed = null
            input.setText(it)
        }
        render()
    }

    private fun hidePanel(keepQuestion: Boolean = false) {
        val current = panel ?: return
        panel = null
        if (!keepQuestion) pending?.dismiss()
        // A half-written instruction is not lost when the panel closes.
        typed = current.input.text?.toString()?.takeIf { it.isNotBlank() }
        (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager)
            .hideSoftInputFromWindow(current.root.windowToken, 0)
        runCatching { windowManager.removeView(current.root) }
        showBubble()
    }

    private fun icon(image: Int, description: Int, tint: Boolean = true, onClick: () -> Unit): ImageButton =
        ImageButton(this).apply {
            setImageResource(image)
            contentDescription = getString(description)
            background = null
            if (tint) imageTintList = ColorStateList.valueOf(secondary())
            val pad = dp(10f)
            setPadding(pad, pad, pad, pad)
            setOnClickListener { onClick() }
        }

    private fun primary(): Int = MaterialColors.getColor(this, com.google.android.material.R.attr.colorPrimary, 0)
    private fun textColor(): Int = MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurface, 0)
    private fun secondary(): Int = MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurfaceVariant, 0)
    private fun errorColor(): Int = MaterialColors.getColor(this, com.google.android.material.R.attr.colorError, 0xFFB3261E.toInt())

    private fun dp(value: Float): Int = dpf(value).toInt()

    private fun dpf(value: Float): Float = value * resources.displayMetrics.density

    /** Brings the whole app up on the assistant's thread. */
    private fun openApp() {
        if (AgentRuntimeProvider.openAssistantThread(this)) hidePanel() else toast(R.string.assistant_unavailable)
    }

    // ---- what the panel shows -------------------------------------------------

    private suspend fun reloadSaved() {
        val thread = host.thread()
        val messages = host.savedThread()
        if (thread == host.thread()) {
            saved = messages
            if (panel != null) render()
        }
    }

    private fun onSnapshot(snapshot: RunSnapshot?) {
        val thread = host.thread()
        val going = snapshot != null && !snapshot.finished
        setWorking(going)
        if (pending == null) setAttention(false)
        if (panel != null) render()
        syncWakeLock(snapshot != null && snapshot.sessionId == thread && !snapshot.finished)
        if (runWasGoing && !going) {
            // A run ended, here or in another chat: text that waited for it can go now.
            notes = null
            scope.launch { reloadSaved() }
            host.sendParked()?.let { announce(it) }
        }
        runWasGoing = going
    }

    private fun render() {
        val p = panel ?: return
        val thread = host.thread()
        val snapshot = runtime.snapshot.value
        // A run of the assistant's that nobody has saved yet is shown as it stands.
        val live = snapshot != null && snapshot.sessionId == thread && (!snapshot.finished || !runtime.resultTaken)
        val own = notes
        val lines = when {
            live && snapshot != null -> AssistantScript.run(snapshot, scriptLabels())
            own != null -> own
            else -> AssistantScript.history(saved, HISTORY_CHARS, getString(R.string.assistant_older))
                .ifEmpty { listOf(detail(getString(R.string.assistant_empty))) }
        }
        // The thread could not be written last time; the run itself is not lost.
        val all = if (host.unsaved) lines + listOf(detail(getString(R.string.assistant_unsaved))) else lines
        // Only a change puts new text in: re-setting it would drop a selection.
        val shown = all.map { it.text to it.kind }
        if (shown != painted) {
            painted = shown
            p.body.text = paint(all)
            if (live) p.scroll.post { p.scroll.fullScroll(View.FOCUS_DOWN) }
        }
        p.status.text = statusText(snapshot, thread)
        p.stop.visibility = if (live && snapshot != null && !snapshot.finished) View.VISIBLE else View.GONE
    }

    private var painted: List<Pair<String, AssistantScript.Kind>>? = null

    private fun scriptLabels() = AssistantScript.Labels(
        stopped = getString(R.string.agent_run_stopped),
        failed = getString(R.string.agent_run_failed, "%s"),
    )

    private fun statusText(snapshot: RunSnapshot?, thread: String): CharSequence {
        pending?.let { return getString(R.string.assistant_status_waiting) }
        val tool = (snapshot?.items?.lastOrNull() as? RunItem.ToolCall)?.name.orEmpty()
        return when (AssistantScript.phase(snapshot, thread)) {
            AssistantScript.Phase.THINKING -> getString(R.string.assistant_status_thinking)
            AssistantScript.Phase.ANSWERING -> getString(R.string.assistant_status_answering)
            AssistantScript.Phase.WORKING -> getString(R.string.assistant_status_working)
            AssistantScript.Phase.TOOL -> getString(R.string.assistant_status_tool, tool)
            AssistantScript.Phase.BUSY -> getString(R.string.assistant_status_busy)
            AssistantScript.Phase.IDLE -> getString(R.string.assistant_status_ready)
        }
    }

    private fun paint(lines: List<AssistantScript.Line>): CharSequence {
        val out = SpannableStringBuilder()
        for ((index, line) in lines.withIndex()) {
            if (index > 0) out.append(PARAGRAPH)
            val start = out.length
            out.append(line.text)
            val end = out.length
            val color = when (line.kind) {
                AssistantScript.Kind.PROMPT -> primary()
                AssistantScript.Kind.TOOL -> secondary()
                AssistantScript.Kind.ERROR -> errorColor()
                AssistantScript.Kind.REPLY -> 0
            }
            if (line.kind == AssistantScript.Kind.PROMPT) {
                out.setSpan(StyleSpan(Typeface.BOLD), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            if (color != 0) out.setSpan(ForegroundColorSpan(color), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        return out
    }

    private fun heading(text: String) = AssistantScript.Line(text, AssistantScript.Kind.PROMPT)

    private fun detail(text: String) = AssistantScript.Line(text, AssistantScript.Kind.TOOL)

    /** Lines the panel writes itself, shown until the next run or note. */
    private fun showNotes(lines: List<AssistantScript.Line>) {
        notes = lines
        render()
    }

    private fun commandNotes(unknown: String?): List<AssistantScript.Line> =
        listOfNotNull(
            unknown?.let { detail(getString(R.string.agent_unknown_command, it)) },
            heading(getString(R.string.agent_commands_title)),
            detail(getString(R.string.agent_command_new)),
            detail(getString(R.string.agent_command_compact)),
            detail(getString(R.string.agent_command_tools)),
            detail(getString(R.string.agent_command_online)),
            detail(getString(R.string.agent_command_reload)),
            detail(getString(R.string.agent_command_help)),
        )

    private fun sendFromPanel() {
        val text = panel?.input?.text?.toString()?.trim().orEmpty()
        if (text.isEmpty()) return
        panel?.input?.setText("")
        when (val command = SlashCommand.parse(text)) {
            SlashCommand.Tools -> {
                // Each group as it stands in the assistant's conversation, then what the agent has right now.
                val groups = runCatching { AgentRuntimeProvider.toolGroups(this, host.thread()) }.getOrDefault(emptyList())
                showNotes(
                    listOf(heading(getString(R.string.agent_tools_title))) +
                        groups.map { (group, on) ->
                            detail(getString(if (on) R.string.agent_tools_group_loaded else R.string.agent_tools_group_not_loaded, group.key))
                        } +
                        runtime.describeTools().map { (name, what) -> detail("$name — $what") },
                )
            }
            SlashCommand.Online -> switchOnlineModel()
            SlashCommand.Help -> showNotes(commandNotes(unknown = null))
            is SlashCommand.Unknown -> showNotes(commandNotes(command.word))
            SlashCommand.Reload -> reloadPlugins()
            // A key typed into the bubble is not sent on as it stands, as in the app: the user is asked whether to keep it in Secrets.
            else -> {
                val key = PastedKey.inText(text)
                if (key == null) announce(host.send(text)) else askAboutPastedKey(text, key)
            }
        }
    }

    /** The key goes into Secrets and a reference is sent; as typed, if the user says so; nothing, if the question is closed. */
    private fun askAboutPastedKey(text: String, key: String) {
        scope.launch {
            val save = getString(R.string.pasted_key_save)
            val send = getString(R.string.pasted_key_send)
            when (access.askQuestion(getString(R.string.pasted_key_message), listOf(save, send))) {
                save -> {
                    val named = PastedKey.suggestName(Secrets.names(this@AssistantBubbleService))
                    try {
                        Secrets.store(this@AssistantBubbleService).put(named, key)
                    } catch (e: Exception) {
                        // The class only: a message from the keystore could echo what it was given.
                        Log.w(TAG, "A pasted key could not be saved: ${e.javaClass.simpleName}")
                        showNotes(listOf(detail(getString(R.string.secrets_keystore_failed))))
                        return@launch
                    }
                    announce(host.send(PastedKey.referred(text, named)))
                }
                send -> announce(host.send(text))
                // Closed without an answer: nothing is sent, and the text goes back into the box.
                else -> panel?.input?.setText(text)
            }
        }
    }

    /** /online: the assistant's own conversation, between the phone and the online model, from the next turn. */
    private fun switchOnlineModel() {
        val thread = host.thread()
        val model = OnlineSettings.from(this).model
        scope.launch {
            when (AgentRuntimeProvider.switchOnlineModel(this@AssistantBubbleService, thread)) {
                AgentRuntimeProvider.OnlineSwitch.TURNED_ON -> showNotes(listOf(detail(getString(R.string.online_switched_on, model))))
                AgentRuntimeProvider.OnlineSwitch.TURNED_OFF -> showNotes(listOf(detail(getString(R.string.online_switched_off, model))))
                AgentRuntimeProvider.OnlineSwitch.NO_KEY -> toast(R.string.online_chip_no_key)
                AgentRuntimeProvider.OnlineSwitch.DENIED -> toast(R.string.online_chip_denied)
                AgentRuntimeProvider.OnlineSwitch.NOT_CHANGED -> Unit
            }
        }
    }

    /** Reads the agent's plugins again and lists what is running in the panel. */
    private fun reloadPlugins() {
        scope.launch {
            val lines = try {
                val report = AgentRuntimeProvider.reloadPlugins(this@AssistantBubbleService)
                listOf(
                    heading(getString(R.string.agent_reload_summary, report.plugins.size, report.failures.size)),
                ) + report.plugins.map { plugin ->
                    detail(
                        "${plugin.manifest.name} ${plugin.manifest.version}: " +
                            plugin.tools.joinToString(", ") { it.name }.ifEmpty { getString(R.string.agent_reload_no_tools) },
                    )
                } + report.failures.map { detail("${it.name}: ${it.problem}") }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                listOf(
                    detail(
                        getString(
                            R.string.agent_reload_failed,
                            e.message ?: e.javaClass.simpleName,
                        ),
                    ),
                )
            }
            showNotes(lines)
        }
    }

    private fun announce(result: AgentChatHost.Result) {
        when (result) {
            is AgentChatHost.Result.HandedOver -> {
                // No model is loaded to run on: the chat screen loads it and takes the text.
                if (AgentRuntimeProvider.handOverToApp(this, result.text)) {
                    toast(R.string.assistant_opening_app)
                    hidePanel()
                } else {
                    toast(R.string.assistant_unavailable)
                }
            }
            AgentChatHost.Result.Started -> {
                notes = null
                render()
            }
            AgentChatHost.Result.NewThread -> {
                saved = emptyList()
                notes = null
                toast(R.string.assistant_new_thread)
                render()
            }
            AgentChatHost.Result.Steered -> toast(R.string.agent_steering_toast)
            AgentChatHost.Result.Queued -> toast(R.string.assistant_queued)
            AgentChatHost.Result.Busy -> toast(R.string.thinking_in_progress)
            AgentChatHost.Result.Compact -> toast(R.string.agent_compact_queued)
            AgentChatHost.Result.Ignored -> Unit
        }
    }

    private fun toast(@StringRes res: Int) {
        Toast.makeText(this, res, Toast.LENGTH_SHORT).show()
    }

    // ---- questions -------------------------------------------------------------

    private fun clearQuestion() {
        val entry = pending ?: return
        pending = null
        (entry.card.parent as? ViewGroup)?.removeView(entry.card)
        panel?.question?.visibility = View.GONE
        setAttention(false)
        clearAlert()
        if (panel != null) render()
    }

    /**
     * The capability guard's way to the user while no chat screen is in
     * front. Each question is a card in the panel; with the panel closed the
     * bubble carries a mark and a notification says so instead, so nothing is
     * put over what the user is doing. Nobody answering in time counts as no
     * answer, and the guard then keeps the capability closed.
     */
    private inner class BubbleAccess : AccessPrompter {

        private suspend fun <T : Any> askWith(
            describe: PendingQuestions.Describe<T>,
            build: (card: LinearLayout, settle: (T?) -> Unit) -> Unit,
        ): T? {
            var opened: PendingQuestions.Question? = null
            try {
                return asking.withLock {
                    withContext(Dispatchers.Main) {
                        suspendCancellableCoroutine<T?> { continuation ->
                            val settled = AtomicBoolean(false)
                            lateinit var entry: Pending<T>
                            val settle: (T?) -> Unit = { value ->
                                if (settled.compareAndSet(false, true)) {
                                    if (pending === entry) clearQuestion()
                                    if (continuation.isActive) continuation.resumeWith(Result.success(value))
                                }
                            }
                            val card = LinearLayout(this@AssistantBubbleService).apply {
                                orientation = LinearLayout.VERTICAL
                                setBackgroundResource(R.drawable.bg_assistant_question)
                                val pad = dp(14f)
                                setPadding(pad, dp(8f), pad, dp(8f))
                            }
                            entry = Pending(settle, card)
                            build(card, settle)
                            pending = entry
                            panel?.let {
                                mount(it, card)
                                it.question.visibility = View.VISIBLE
                            }
                            setAttention(true)
                            if (panel == null) raiseAlert()
                            entry.timeout = scope.launch {
                                delay(QUESTION_TIMEOUT_MS)
                                settle(null)
                            }
                            // The control endpoint may answer it as well: the card comes down with the answer, as with a tap.
                            opened = PendingQuestions.open(describe, { value ->
                                Handler(Looper.getMainLooper()).post { settle(value) }
                            }, null)
                            // The run was stopped while the question was up: take it
                            // down too. This may run on any thread, and after the
                            // service's own work has ended.
                            continuation.invokeOnCancellation {
                                Handler(Looper.getMainLooper()).post { if (pending === entry) entry.dismiss() }
                            }
                        }
                    }
                }
            } finally {
                PendingQuestions.close(opened)
            }
        }

        override fun dismissQuestion() {
            // Asked from any thread; the panel is the main thread's.
            Handler(Looper.getMainLooper()).post { clearQuestion() }
        }

        override suspend fun ask(capability: Capability): AccessPrompter.Answer? = askWith(
            PendingQuestions.Describe(
                kind = PendingQuestions.Describe.CAPABILITY,
                title = getString(R.string.agent_consent_title, CapabilityText.label(this@AssistantBubbleService, capability)),
                lines = listOf("what" to CapabilityText.purpose(this@AssistantBubbleService, capability)),
                choices = listOf(
                    PendingQuestions.Describe.ONCE to AccessPrompter.Answer.ONCE,
                    PendingQuestions.Describe.ALWAYS to AccessPrompter.Answer.ALWAYS,
                    PendingQuestions.Describe.NO to AccessPrompter.Answer.NO,
                ),
                capability = capability.name.lowercase(),
            ),
        ) { card, settle ->
            line(card, getString(R.string.agent_consent_title, CapabilityText.label(this@AssistantBubbleService, capability)), bold = true)
            line(card, getString(R.string.agent_consent_text, CapabilityText.purpose(this@AssistantBubbleService, capability)), color = secondary())
            choice(card, getString(R.string.agent_consent_once)) { settle(AccessPrompter.Answer.ONCE) }
            choice(card, getString(R.string.agent_consent_always)) { settle(AccessPrompter.Answer.ALWAYS) }
            choice(card, getString(R.string.agent_consent_no)) { settle(AccessPrompter.Answer.NO) }
        }

        override suspend fun requestPermissions(capability: Capability): Boolean =
            AgentPermissionActivity.request(this@AssistantBubbleService, capability.permissions.toTypedArray())

        override suspend fun confirm(title: String, lines: List<Pair<String, String>>): Boolean =
            askWith<Boolean>(
                PendingQuestions.Describe(
                    kind = PendingQuestions.Describe.CONFIRM,
                    title = title,
                    lines = lines,
                    choices = listOf(
                        PendingQuestions.Describe.YES to true,
                        PendingQuestions.Describe.NO to false,
                    ),
                ),
            ) { card, settle ->
                line(card, title, bold = true)
                line(card, lines.joinToString(PARAGRAPH) { "${it.first}: ${it.second}" })
                choice(card, getString(R.string.send)) { settle(true) }
                choice(card, getString(R.string.agent_consent_no)) { settle(false) }
            } ?: false

        // A change the agent wants to make to itself. The panel is small: the
        // lines say what it is, and the start of the source can be read here;
        // the whole of it is in the chat screen's own dialog.
        override suspend fun approve(title: String, lines: List<Pair<String, String>>, source: String): Boolean =
            askWith<Boolean>(
                PendingQuestions.Describe(
                    kind = PendingQuestions.Describe.APPROVE,
                    title = title,
                    lines = lines,
                    choices = listOf(
                        PendingQuestions.Describe.YES to true,
                        PendingQuestions.Describe.NO to false,
                    ),
                    detail = source,
                ),
            ) { card, settle ->
                line(card, title, bold = true)
                line(card, lines.joinToString(PARAGRAPH) { "${it.first}: ${it.second}" })
                line(
                    card,
                    source.take(SHOWN_SOURCE_CHARS) + if (source.length > SHOWN_SOURCE_CHARS) "\n…" else "",
                    color = secondary(),
                    monospace = true,
                )
                choice(card, getString(R.string.agent_consent_once)) { settle(true) }
                choice(card, getString(R.string.agent_consent_no)) { settle(false) }
            } ?: false

        override suspend fun askQuestion(question: String, options: List<String>): String? = askWith(
            if (options.isEmpty()) {
                PendingQuestions.Describe.free(question, emptyList())
            } else {
                PendingQuestions.Describe(PendingQuestions.Describe.ASK, question, emptyList(), options.map { it to it })
            },
        ) { card, settle ->
            line(card, question)
            if (options.isEmpty()) {
                val answer = EditText(this@AssistantBubbleService).apply {
                    hint = getString(R.string.agent_ask_hint)
                    setHintTextColor(secondary())
                    setTextColor(textColor())
                    textSize = 15f
                    maxLines = 3
                    inputType = android.text.InputType.TYPE_CLASS_TEXT or
                        android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES or
                        android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE
                }
                card.addView(answer, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                choice(card, getString(R.string.send)) {
                    settle(answer.text?.toString()?.trim()?.takeIf { it.isNotEmpty() })
                }
            } else {
                for (option in options) choice(card, option) { settle(option) }
            }
        }

        private fun line(
            parent: LinearLayout,
            text: CharSequence,
            color: Int = textColor(),
            bold: Boolean = false,
            monospace: Boolean = false,
        ) {
            parent.addView(
                TextView(this@AssistantBubbleService).apply {
                    this.text = text
                    setTextColor(color)
                    textSize = if (monospace) 11f else 14.5f
                    typeface = when {
                        monospace -> Typeface.MONOSPACE
                        bold -> Typeface.DEFAULT_BOLD
                        else -> Typeface.DEFAULT
                    }
                    setPadding(0, dp(4f), 0, dp(4f))
                },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
            )
        }

        private fun choice(parent: LinearLayout, text: CharSequence, onClick: () -> Unit) {
            parent.addView(
                TextView(this@AssistantBubbleService).apply {
                    this.text = text
                    setTextColor(primary())
                    textSize = 15f
                    typeface = Typeface.DEFAULT_BOLD
                    minHeight = dp(44f)
                    gravity = Gravity.CENTER_VERTICAL
                    val side = dp(12f)
                    setPadding(side, 0, side, 0)
                    background = ripple()
                    setOnClickListener { onClick() }
                },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
            )
        }
    }

    private fun mount(into: Panel, card: View) {
        into.question.addView(card, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }

    private fun ripple(): android.graphics.drawable.Drawable? {
        val value = android.util.TypedValue()
        return if (theme.resolveAttribute(android.R.attr.selectableItemBackground, value, true)) {
            ContextCompat.getDrawable(this, value.resourceId)
        } else {
            null
        }
    }

    // ---- notifications and the wake lock ---------------------------------------

    private fun raiseAlert() {
        if (!notificationsAllowed()) return
        val notification = NotificationCompat.Builder(this, ALERT_CHANNEL_ID)
            .setContentTitle(getString(R.string.assistant_alert_title))
            .setContentText(getString(R.string.assistant_alert_text))
            .setSmallIcon(SMALL_ICON)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setTimeoutAfter(QUESTION_TIMEOUT_MS)
            .setContentIntent(serviceIntent(REQUEST_CODE_SHOW, ACTION_SHOW))
            .setAutoCancel(true)
            .build()
        runCatching { NotificationManagerCompat.from(this).notify(ALERT_NOTIFICATION_ID, notification) }
    }

    private fun clearAlert() {
        runCatching { NotificationManagerCompat.from(this).cancel(ALERT_NOTIFICATION_ID) }
    }

    private fun notificationsAllowed(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(this, android.Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    private fun serviceIntent(request: Int, action: String): PendingIntent =
        PendingIntent.getService(
            this,
            request,
            Intent(this, AssistantBubbleService::class.java).setAction(action),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

    private fun syncWakeLock(needed: Boolean) {
        try {
            if (!needed) {
                wakeLock?.takeIf { it.isHeld }?.release()
                wakeLock = null
                return
            }
            val existing = wakeLock
            if (existing != null) {
                if (!existing.isHeld) existing.acquire(WAKE_LOCK_TIMEOUT_MS)
                return
            }
            val pm = ContextCompat.getSystemService(this, PowerManager::class.java) ?: return
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG).apply {
                setReferenceCounted(false)
                acquire(WAKE_LOCK_TIMEOUT_MS)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Wake lock: ${e.message}")
        }
    }

    private fun releaseWakeLock() {
        try {
            wakeLock?.takeIf { it.isHeld }?.release()
        } catch (e: Exception) {
            Log.w(TAG, "Wake lock release failed: ${e.message}")
        }
        wakeLock = null
    }

    private fun startForegroundCompat() {
        try {
            val type = LocalApiForegroundPolicy.foregroundServiceTypeForSdk(Build.VERSION.SDK_INT)
            val notification = ongoingNotification()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && type != 0) {
                startForeground(NOTIFICATION_ID, notification, type)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (e: Exception) {
            // Android 12+ may refuse a start from the background. The bubble
            // still shows for as long as the process lives.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && e is ForegroundServiceStartNotAllowedException) {
                Log.w(TAG, "Foreground start blocked: the bubble is up without its notification", e)
            } else {
                Log.w(TAG, "Foreground start failed: ${e.javaClass.simpleName}: ${e.message}")
            }
        }
    }

    private fun stopForegroundCompat() {
        try {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        } catch (e: Exception) {
            Log.w(TAG, "stopForeground failed: ${e.message}")
        }
    }

    private fun ongoingNotification(): Notification =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.assistant_bubble_notification_title))
            .setContentText(getString(R.string.assistant_bubble_notification_text))
            .setSmallIcon(SMALL_ICON)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(serviceIntent(REQUEST_CODE_SHOW, ACTION_SHOW))
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                getString(R.string.assistant_bubble_turn_off),
                serviceIntent(REQUEST_CODE_STOP, ACTION_STOP),
            )
            .build()

    private fun ensureChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, getString(R.string.assistant_bubble_channel), NotificationManager.IMPORTANCE_LOW).apply {
                setShowBadge(false)
                enableVibration(false)
                setSound(null, null)
            },
        )
        nm.createNotificationChannel(
            NotificationChannel(ALERT_CHANNEL_ID, getString(R.string.assistant_alert_channel), NotificationManager.IMPORTANCE_HIGH),
        )
    }

    companion object {
        private const val TAG = "AssistantBubble"
        internal const val CHANNEL_ID = "assistant_bubble"
        internal const val ALERT_CHANNEL_ID = "assistant_alerts"
        internal const val NOTIFICATION_ID = 0xA9_40
        internal const val ALERT_NOTIFICATION_ID = 0xA9_41
        private const val REQUEST_CODE_SHOW = 120
        private const val REQUEST_CODE_STOP = 121
        private const val ACTION_SHOW = "com.mobiinfer.demo.action.ASSISTANT_SHOW"
        private const val ACTION_STOP = "com.mobiinfer.demo.action.ASSISTANT_STOP"
        internal const val WAKE_LOCK_TAG = "MobiInfer:AssistantWakeLock"
        private const val WAKE_LOCK_TIMEOUT_MS = 12L * 60 * 60 * 1000L
        private const val SMALL_ICON = android.R.drawable.ic_menu_compass
        private const val PARAGRAPH = "\n\n"
        private const val SHOWN_SOURCE_CHARS = 1500
        private const val BUBBLE_DP = 56f
        private const val PANEL_WIDTH_DP = 340f
        private const val PANEL_HEIGHT_FRACTION = 0.58f
        private const val RENDER_EVERY_MS = 120L
        private const val HISTORY_CHARS = 1_600
        private const val QUESTION_TIMEOUT_MS = 3L * 60 * 1000L

        /** The service's own identity when it takes a turn at asking on the guard. */
        private val OWNER = Any()

        /** True while the service lives: the bubble holds the process, and the model with it. */
        @Volatile
        var isRunning: Boolean = false
            private set

        @Volatile
        private var instance: AssistantBubbleService? = null

        /** The chat screen went away: the bubble asks from now on, for as long as it is up. */
        internal fun screenGone() {
            instance?.takeOverAsking()
        }

        /**
         * Brings the bubble up, or takes it down, so that it matches the
         * setting and the phone's permission to appear over other apps.
         */
        fun sync(context: Context) {
            val app = context.applicationContext
            val wanted = ModelPrefsStore.isAssistantBubbleEnabled(app) && Settings.canDrawOverlays(app)
            if (wanted && !isRunning) {
                try {
                    ContextCompat.startForegroundService(app, Intent(app, AssistantBubbleService::class.java))
                } catch (e: Exception) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && e is ForegroundServiceStartNotAllowedException) {
                        Log.w(TAG, "The bubble could not start from the background; it comes up when the app is opened", e)
                    } else {
                        Log.w(TAG, "The bubble could not start: ${e.javaClass.simpleName}: ${e.message}")
                    }
                }
            } else if (!wanted && isRunning) {
                app.stopService(Intent(app, AssistantBubbleService::class.java))
            }
        }
    }
}
