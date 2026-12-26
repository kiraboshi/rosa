package com.mobiinfer.demo.monitor

import android.graphics.Canvas
import android.graphics.Paint
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import com.google.android.material.button.MaterialButton
import com.mobiinfer.demo.LlamaEngine
import com.mobiinfer.demo.R
import kotlinx.coroutines.Job
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/** One frozen sample. Closing the shade to send a prompt leaves the request armed. */
internal class NeuronPanel(private val card: LinearLayout, launch: (suspend () -> Unit) -> Job) {
    private val context = card.context
    private var session = 0L
    private var waiting = false
    private val status = label().also { card.addView(it) }
    private val controls = LinearLayout(context).also { card.addView(it) }
    private val capture = MaterialButton(context).also { controls.addView(it) }
    private val clear = MaterialButton(context, null, com.google.android.material.R.attr.materialButtonOutlinedStyle)
        .also { controls.addView(it) }
    private val openLab = MaterialButton(context, null, com.google.android.material.R.attr.materialButtonOutlinedStyle)
        .also { card.addView(it) }
    private val labInput = column().also { card.addView(it) }
    private val results = column().also { card.addView(it) }
    private val labOutput = column().also { card.addView(it) }
    private val lab = NeuronLabPanel(labInput, labOutput, launch) { sample ->
        results.removeAllViews()
        if (sample != null) show(sample) else status.setText(R.string.lab_intro)
    }

    init {
        capture.setOnClickListener {
            if (session != 0L && NeuronProbe.arm(session, !waiting)) {
                reset(!waiting)
            } else {
                refresh(false)
            }
        }
        clear.setText(R.string.neuron_clear)
        clear.setOnClickListener { reset(false) }
        openLab.setOnClickListener {
            if (lab.isOpen) {
                reset(false)
            } else {
                results.removeAllViews()
                controls.isVisible = false
                status.setText(R.string.lab_intro)
                openLab.setText(R.string.lab_back)
                lab.open(session)
            }
        }
        reset(false)
    }

    /** Called by the shade's existing poll. Never enters the inference dispatcher. */
    fun refresh(hasModel: Boolean, engine: LlamaEngine? = null) {
        lab.engine = engine
        val id = if (hasModel) NeuronProbe.session() else 0L
        if (session != id) {
            if (waiting) NeuronProbe.arm(session, false)
            session = id
            reset(false)
        }
        if (!waiting) return
        val data = NeuronProbe.take(session) ?: return
        reset(false)
        val snapshot = NeuronSnapshot.parse(data)
        if (snapshot == null) {
            status.setText(R.string.neuron_empty)
            return
        }
        show(snapshot)
    }

    private fun reset(armed: Boolean) {
        lab.close()
        openLab.setText(R.string.lab_title)
        openLab.isVisible = session != 0L && !armed
        waiting = armed
        results.removeAllViews()
        controls.isVisible = session != 0L
        clear.isVisible = false
        capture.setText(if (armed) R.string.neuron_cancel else R.string.neuron_capture)
        status.setText(when {
            session == 0L -> R.string.neuron_unavailable
            armed -> R.string.neuron_waiting
            else -> R.string.neuron_intro
        })
    }

    private fun show(snapshot: NeuronSnapshot) {
        val layers = snapshot.rows.groupBy { it.layer }
        val ids = layers.keys.toList()
        clear.isVisible = !lab.isOpen
        status.text = context.getString(R.string.neuron_sample, ids.size)
        if (snapshot.truncated) status.append("\n" + context.getString(R.string.neuron_truncated))

        val detail = column()
        val layer = selector(ids.map { context.getString(R.string.neuron_layer, it) }) { index ->
            detail.removeAllViews()
            val rows = layers.getValue(ids[index])
            val chart = column()
            val labels = rows.map { row ->
                row.slot?.let { context.getString(R.string.neuron_slot, it) }
                    ?: context.getString(R.string.neuron_dense)
            }
            if (rows.size > 1) {
                detail.addView(selector(labels) { drawRow(chart, rows[it]) })
            } else {
                detail.addView(label(labels.first()))
                drawRow(chart, rows.first())
            }
            detail.addView(chart)
        }
        results.addView(layer)
        results.addView(detail)
    }

    private fun drawRow(chart: LinearLayout, row: NeuronRow) {
        chart.removeAllViews()
        val input = EditText(context)
        val stats = row.stats()
        chart.addView(label(context.getString(
            R.string.neuron_stats, row.width, stats.positive, stats.negative,
            stats.rms?.let { String.format(Locale.US, "%.4g", it) } ?: MonitorFormat.NONE,
        )))
        if (stats.invalid > 0) chart.addView(label(context.getString(R.string.neuron_invalid, stats.invalid)))
        if (stats.strongest.isNotEmpty()) {
            chart.addView(label(context.getString(R.string.neuron_strongest)))
            val peak = abs(row[stats.strongest.first()])
            for (index in stats.strongest) {
                val value = row[index]
                val line = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
                line.addView(label("#$index"), LinearLayout.LayoutParams(0, -2, 0.25f))
                line.addView(bar(value / peak), LinearLayout.LayoutParams(0, dp(14), 0.40f))
                line.addView(label(signed(value)).apply { gravity = Gravity.END }, LinearLayout.LayoutParams(0, -2, 0.35f))
                if (lab.isOpen) {
                    line.minimumHeight = dp(44)
                    line.setOnClickListener { input.setText(index.toString()) }
                }
                chart.addView(line)
            }
        }
        val lookup = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
        val answer = label().apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
        input.apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            textSize = 14f
            hint = context.getString(R.string.neuron_index, row.width - 1)
            doAfterTextChanged {
                val i = it?.toString()?.toIntOrNull()
                answer.text = when {
                    it.isNullOrEmpty() -> ""
                    i != null && i in 0 until row.width -> signed(row[i])
                    else -> context.getString(R.string.neuron_range)
                }
            }
        }
        lookup.addView(input, LinearLayout.LayoutParams(0, -2, 0.6f))
        lookup.addView(answer, LinearLayout.LayoutParams(0, -2, 0.4f))
        chart.addView(lookup)
        if (lab.isOpen) lab.picker(chart, row, input, stats.strongest.firstOrNull())
    }

    private fun selector(names: List<String>, selected: (Int) -> Unit) = Spinner(context).apply {
        minimumHeight = dp(48)
        adapter = ArrayAdapter(context, android.R.layout.simple_spinner_item, names).apply {
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
        onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: AdapterView<*>) = Unit
            override fun onItemSelected(parent: AdapterView<*>, view: View?, position: Int, id: Long) {
                selected(position)
            }
        }
    }

    private fun bar(fraction: Float) = object : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        override fun onDraw(canvas: Canvas) {
            val center = width / 2f
            val end = center * (1 + fraction)
            paint.color = ContextCompat.getColor(context, R.color.on_surface_variant)
            canvas.drawLine(center, 0f, center, height.toFloat(), paint)
            paint.color = ContextCompat.getColor(context, if (fraction > 0) R.color.primary else R.color.monitor_dot_error)
            canvas.drawRoundRect(minOf(center, end), 2f, maxOf(center, end), height - 2f, 4f, 4f, paint)
        }
    }

    private fun label(value: String = "") = TextView(context).apply {
        text = value
        textSize = 13f
        fontFeatureSettings = "tnum"
        setPadding(0, dp(3), 0, dp(3))
    }

    private fun column() = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private fun signed(value: Float) = String.format(Locale.US, "%+.4g", value)
    private fun dp(size: Int) = (size * context.resources.displayMetrics.density).roundToInt()
}
