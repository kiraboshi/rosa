package com.mobiinfer.demo.monitor

import android.content.Context
import android.graphics.Typeface
import android.util.AttributeSet
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import com.mobiinfer.demo.R
import com.mobiinfer.demo.agent.RunItem
import com.mobiinfer.demo.agent.RunSnapshot
import com.mobiinfer.demo.agent.ToolCallState

/**
 * The stage beside the chat, on a screen wide enough for both.
 *
 * It shows what the pill in the toolbar chooses among, all of it: every figure
 * of the model's execution, one to a line, with the sparkline; then the steps
 * of the run in progress, a tap bringing that card into view in the chat; and
 * the last calls, the phone's and the online model's. A panel the agent
 * designed can be moved here from its card and is then shown whole, at the
 * stage's full height, until it goes back.
 *
 * The pane only draws. What the figures are is [EnginePill]'s, which steps
 * there are is [steps]', and the screen feeds it on every reading.
 */
class StagePane(context: Context, attrs: AttributeSet? = null) : LinearLayout(context, attrs) {

    /** A tool call of the run, as the stage lists it. */
    data class Step(val callId: String, val name: String, val running: Boolean, val failed: Boolean)

    /** Asks for the card of a step to be brought into view in the chat. */
    var onStep: ((callId: String) -> Unit)? = null

    /** Asks for the panel shown here to go back to its card. */
    var onBack: (() -> Unit)? = null

    init {
        orientation = VERTICAL
        // Inflated first: everything below is looked up inside what it laid out.
        LayoutInflater.from(context).inflate(R.layout.view_stage_pane, this, true)
        findViewById<View>(R.id.btn_stage_back).setOnClickListener { onBack?.invoke() }
    }

    private val liveAll: View = findViewById(R.id.layout_stage_live_all)
    private val stateView: TextView = findViewById(R.id.tv_stage_state)
    private val sparkline: SparklineView = findViewById(R.id.spark_stage)
    private val liveList: LinearLayout = findViewById(R.id.layout_stage_live)
    private val panelHead: View = findViewById(R.id.layout_stage_panel_head)
    private val panelTitle: TextView = findViewById(R.id.tv_stage_panel)
    private val runList: LinearLayout = findViewById(R.id.layout_stage_run)
    private val callList: LinearLayout = findViewById(R.id.layout_stage_calls)

    /** The slot a panel's WebView is shown in. */
    val panelSlot: FrameLayout = findViewById(R.id.stage_panel_slot)

    private val valueColour = ContextCompat.getColor(context, R.color.settings_text_primary)
    private val labelColour = ContextCompat.getColor(context, R.color.settings_text_secondary)
    private val servingColour = ContextCompat.getColor(context, R.color.monitor_dot_serving)
    private val warnColour = ContextCompat.getColor(context, R.color.monitor_dot_error)

    /** What the three lists were last drawn from, so they are rebuilt only when that changes. */
    private var liveStamp: List<String>? = null
    private var runStamp: List<Step>? = null
    private var callStamp: List<CallRecord>? = null

    /** Whether a panel is being shown here right now. */
    val showingPanel: Boolean get() = panelSlot.isVisible

    /** Makes the whole stage room for a panel: [title] names the call that made it. */
    fun showPanel(title: String, backLabel: Int = R.string.stage_back_to_chat) {
        findViewById<TextView>(R.id.btn_stage_back).setText(backLabel)
        panelTitle.text = title
        liveAll.isVisible = false
        panelHead.isVisible = true
        panelSlot.isVisible = true
    }

    /** The panel has gone back to the chat: the figures and the lists return. */
    fun hidePanel() {
        panelHead.isVisible = false
        panelSlot.isVisible = false
        liveAll.isVisible = true
    }

    /** Puts the model's figures, the run's steps and the last calls on the stage. */
    fun render(facts: EnginePill.Facts, pill: EnginePill, run: List<Step>, calls: List<CallRecord>) {
        val figures = pill.figures(facts)
        stateView.text = figures.firstOrNull()?.text.orEmpty()
        stateView.setTextColor(if (facts.decode.active) servingColour else valueColour)
        sparkline.setHistory(facts.decode.history)

        val live = figures.drop(1)
        val liveStamp = live.map { it.text }
        if (liveStamp != this.liveStamp) {
            this.liveStamp = liveStamp
            liveList.removeAllViews()
            // A figure that is a warning is coloured as one, as the pill colours it.
            for (item in live) liveList.addLine(line().apply { text = item.text }, warn = item.warn)
        }

        if (run != runStamp) {
            runStamp = run
            runList.removeAllViews()
            if (run.isEmpty()) runList.addView(note(R.string.stage_run_none))
            for ((index, step) in run.withIndex()) {
                runList.addView(
                    tap().apply {
                        text = "${index + 1}  ${step.name}"
                        setTextColor(when {
                            step.running -> servingColour
                            step.failed -> warnColour
                            else -> valueColour
                        })
                        setTypeface(typeface, if (step.running) Typeface.BOLD else Typeface.NORMAL)
                        contentDescription = step.name
                        setOnClickListener { onStep?.invoke(step.callId) }
                    },
                )
            }
        }

        if (calls != callStamp) {
            callStamp = calls
            callList.removeAllViews()
            if (calls.isEmpty()) callList.addView(note(R.string.engine_calls_none))
            for (call in calls) callList.addView(line().apply { text = call.line(context) })
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density + 0.5f).toInt()

    /** One line of a list. */
    private fun line(): TextView = TextView(context).apply {
        textSize = 12f
        setTextColor(valueColour)
        fontFeatureSettings = "tnum"
        setPadding(0, dp(4), 0, dp(4))
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
    }

    /** A line that says there is nothing to list. */
    private fun note(text: Int): TextView = line().apply {
        setTextColor(labelColour)
        setText(text)
    }

    /** A line that can be tapped, with room around it for its ripple. */
    private fun tap(): TextView = line().apply {
        setPadding(dp(8), dp(8), dp(8), dp(8))
        isClickable = true
        isFocusable = true
        background = TypedValue().let { value ->
            context.theme.resolveAttribute(android.R.attr.selectableItemBackground, value, true)
            ContextCompat.getDrawable(context, value.resourceId)
        }
    }

    /** Adds a line to [this] list, its text coloured as a warning where it is one. */
    private fun LinearLayout.addLine(view: TextView, warn: Boolean = false) {
        if (warn) view.setTextColor(warnColour)
        addView(view)
    }

    companion object {
        /**
         * The run's tool calls as the stage lists them, in order. A run of
         * another conversation, or none at all, lists nothing: the screen
         * passes only the snapshot of the conversation it shows.
         */
        fun steps(snapshot: RunSnapshot?): List<Step> = snapshot?.items
            ?.filterIsInstance<RunItem.ToolCall>()
            ?.map { Step(it.callId, it.name, it.state == ToolCallState.RUNNING, it.isError) }
            .orEmpty()
    }
}
