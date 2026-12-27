package com.mobiinfer.demo.monitor

import android.graphics.Typeface
import android.text.SpannableString
import android.text.Spanned
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.view.LayoutInflater
import android.view.View
import android.widget.RadioGroup
import android.widget.TextView
import androidx.core.view.isVisible
import com.google.android.material.radiobutton.MaterialRadioButton
import com.mobiinfer.demo.R
import com.mobiinfer.demo.agent.ui.StageComparison
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** A comparison stays on the stage until closed. Only an explicit tap can send an excerpt. */
internal class ComparisonPane(
    private val stage: StagePane,
    private val scope: CoroutineScope,
    private val generator: StageComparison,
    private val latest: () -> Reply?,
    private val insert: (String) -> Unit,
) {
    data class Reply(val conversation: String, val id: Long, val text: String)

    private val context = stage.context
    private val root = LayoutInflater.from(context).inflate(R.layout.view_stage_comparison, stage.panelSlot, false)
    private val status = root.findViewById<TextView>(R.id.stage_comparison_status)
    private val progress = root.findViewById<View>(R.id.stage_comparison_progress)
    private val options = root.findViewById<RadioGroup>(R.id.stage_options)
    private val draft = root.findViewById<View>(R.id.stage_draft)
    private val update = root.findViewById<TextView>(R.id.stage_update)
    private var active: Job? = null
    private var pending: Reply? = null
    private var displayed: Reply? = null
    private var message = R.string.stage_failed

    fun open() {
        stage.showPanel(context.getString(R.string.stage_compare), R.string.stage_close)
        stage.panelSlot.addView(root)
        update.setOnClickListener { request() }
        options.setOnCheckedChangeListener { _, _ -> refresh() }
        draft.setOnClickListener {
            val choice = options.findViewById<View>(options.checkedRadioButtonId)?.tag as? String
            if (choice != null && displayed != null && latest() == displayed && pending == null) {
                insert(choice)
                options.clearCheck()
            }
        }
        request()
    }

    fun close() {
        cancel()
        stage.panelSlot.removeView(root)
        stage.hidePanel()
    }

    fun cancel() {
        pending = null
        active?.cancel()
        active = null
    }

    fun refresh() {
        val reply = latest()
        if (pending != null && pending != reply) cancel()
        val current = displayed != null && displayed == reply
        progress.isVisible = pending != null
        update.isEnabled = reply != null && pending == null
        update.setText(when {
            displayed == null -> if (generator.enabled(StageComparison.Action.CREATE)) R.string.stage_compare_remote else R.string.stage_retry
            generator.enabled(StageComparison.Action.UPDATE) -> R.string.stage_update_remote
            else -> R.string.stage_update
        })
        draft.isVisible = displayed != null
        draft.isEnabled = pending == null && current && options.checkedRadioButtonId != View.NO_ID
        status.setText(when {
            pending != null -> R.string.stage_building
            reply == null -> R.string.stage_wait
            displayed != null && !current && message != R.string.stage_failed -> R.string.stage_new
            else -> message
        })
    }

    private fun request() {
        val reply = latest() ?: return refresh()
        if (pending != null) return
        val action = if (displayed == null) StageComparison.Action.CREATE else StageComparison.Action.UPDATE
        pending = reply
        refresh()
        active = scope.launch {
            val result = generator.generate(action, reply.text)
            if (pending !== reply) return@launch
            pending = null
            if (latest() != reply) return@launch refresh()
            message = when (result?.route) {
                StageComparison.Route.LOCAL -> R.string.stage_local
                StageComparison.Route.ONLINE -> R.string.stage_online
                StageComparison.Route.LOCAL_FALLBACK -> R.string.stage_fallback
                null -> R.string.stage_failed
            }
            if (result != null) {
                displayed = reply
                options.clearCheck()
                options.removeAllViews()
                result.options.forEach { addOption(it) }
            }
            refresh()
        }
    }

    private fun addOption(row: StageComparison.Option) {
        val gap = (8 * context.resources.displayMetrics.density).toInt()
        options.addView(MaterialRadioButton(context).apply {
            id = View.generateViewId()
            tag = row.title
            text = SpannableString(row.title + "\n" + row.detail).apply {
                setSpan(StyleSpan(Typeface.BOLD), 0, row.title.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                setSpan(RelativeSizeSpan(1.15f), 0, row.title.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            setTextColor(context.getColor(R.color.settings_text_primary))
            setPaddingRelative(gap, gap * 2, gap, gap * 2)
            setBackgroundResource(R.drawable.bg_stage_option)
        }, RadioGroup.LayoutParams(-1, -2).apply { topMargin = gap })
    }
}
