package com.mobiinfer.demo.monitor

import android.graphics.Typeface
import android.text.InputFilter
import android.text.InputType
import android.view.View
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.Spinner
import android.widget.TextView
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import com.google.android.material.button.MaterialButton
import com.mobiinfer.demo.LlamaEngine
import com.mobiinfer.demo.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.util.Locale
import kotlin.math.roundToInt

/** The live observer and the lab share a row picker, never an inference context. */
internal class NeuronLabPanel(
    private val input: LinearLayout,
    private val output: LinearLayout,
    private val launch: (suspend () -> Unit) -> Job,
    private val display: (NeuronSnapshot?) -> Unit,
) {
    private val context = input.context
    private val plan = NeuronPlan()
    private var session = 0L
    private var job: Job? = null
    private var revision = 0
    var engine: LlamaEngine? = null
    val isOpen get() = session != 0L
    private val prompt = EditText(context).apply {
        hint = context.getString(R.string.lab_prompt)
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or
            InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        maxLines = 4
        filters = arrayOf(InputFilter.LengthFilter(1024))
        isSaveEnabled = false
        textSize = 15f
    }
    private val inspect = button(R.string.lab_inspect) { run(false) }
    private val logitLensBtn = button(R.string.lab_logit_lens, outlined = true) { runLogitLens() }
    private val layerSweepBtn = button(R.string.lab_layer_sweep, outlined = true) { runLayerSweep() }
    private val hardResetBtn = button(R.string.lab_hard_reset, outlined = true) { runHardReset() }
    private val researchRow = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        addView(logitLensBtn, LinearLayout.LayoutParams(0, -2, 1f))
        addView(layerSweepBtn, LinearLayout.LayoutParams(0, -2, 1f))
        addView(hardResetBtn, LinearLayout.LayoutParams(0, -2, 1f))
    }
    private val message = label("")
    private val progress = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
        isIndeterminate = true
        isVisible = false
    }
    private val comparison = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private val researchOutput = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private val gainLabels = listOf(R.string.lab_zero, R.string.lab_half, R.string.lab_double, R.string.lab_invert)
        .map { context.getString(it) }

    init {
        input.addView(prompt)
        input.addView(inspect)
        input.addView(researchRow)
        input.addView(progress)
        input.addView(message)
        input.addView(researchOutput)
        prompt.doAfterTextChanged {
            val ready = !it.isNullOrBlank() && job == null
            inspect.isEnabled = ready
            logitLensBtn.isEnabled = ready
            layerSweepBtn.isEnabled = ready
            clearPromptResults()
        }
        input.isVisible = false
        output.isVisible = false
    }

    fun open(id: Long) {
        session = id
        input.isVisible = true
        output.isVisible = true
        inspect.isEnabled = false
        logitLensBtn.isEnabled = false
        layerSweepBtn.isEnabled = false
        hardResetBtn.isEnabled = true
    }

    fun close() {
        if (!isOpen) return
        session = 0
        job?.cancel()
        job = null
        prompt.isEnabled = true
        progress.isVisible = false
        prompt.setText("")
        input.isVisible = false
        output.isVisible = false
    }

    private fun clearPromptResults() {
        revision++
        plan.clear()
        display(null)
        output.removeAllViews()
        comparison.removeAllViews()
        researchOutput.removeAllViews()
        message.text = ""
    }

    fun picker(chart: LinearLayout, row: NeuronRow, index: EditText, default: Int?) {
        if (default != null) index.setText(default.toString())
        val gains = Spinner(context).apply {
            adapter = ArrayAdapter(context, android.R.layout.simple_spinner_item, gainLabels).apply {
                setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
            }
            minimumHeight = dp(48)
        }
        chart.addView(gains)
        chart.addView(button(R.string.lab_add) {
            val number = index.text.toString().toIntOrNull()
            if (number == null || number !in 0 until row.width || !row[number].isFinite()) {
                index.error = context.getString(R.string.neuron_range)
            } else if (!plan.set(row, number, Gain.entries[gains.selectedItemPosition])) {
                index.error = context.getString(R.string.lab_limit)
            } else {
                renderPlan()
            }
        })
    }

    private fun renderPlan() {
        revision++
        output.removeAllViews()
        comparison.removeAllViews()
        if (plan.changes.isEmpty()) return
        for ((target, gain) in plan.changes) {
            val line = LinearLayout(context).apply { gravity = android.view.Gravity.CENTER_VERTICAL }
            line.addView(label(target.name() + "\n" + gainLabels[gain.ordinal]), LinearLayout.LayoutParams(0, -2, 1f))
            line.addView(button(R.string.lab_restore, outlined = true) {
                plan.restore(target)
                renderPlan()
            }.apply { contentDescription = "$text · ${target.name()}" })
            output.addView(line)
        }
        output.addView(button(R.string.lab_compare) { run(true) }.apply { isEnabled = job == null })
        output.addView(button(R.string.lab_reset, outlined = true) {
            plan.clear()
            renderPlan()
        })
        output.addView(comparison)
    }

    private fun run(compare: Boolean) {
        val source = engine ?: return
        if (job != null || prompt.text.isNullOrBlank()) return
        if (!compare) clearPromptResults()
        val changes = plan.encode()
        if (compare && changes.isEmpty()) return
        val ticket = revision
        val id = session
        val text = prompt.text.toString()
        val note = if (compare) label("").also {
            comparison.removeAllViews()
            comparison.addView(it)
        } else message
        note.setText(R.string.lab_working)
        note.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        progress.isVisible = true
        prompt.isEnabled = false
        inspect.isEnabled = false
        logitLensBtn.isEnabled = false
        layerSweepBtn.isEnabled = false
        // A session change or a new selection invalidates in-flight results.
        job = launch {
            try {
                val data = source.runNeuronLab(id, text, changes)
                currentCoroutineContext().ensureActive()
                if (revision != ticket || session != id || NeuronProbe.session() != id) return@launch
                if (compare) {
                    showComparison(NeuronComparison.parse(data as ByteArray, changes.size / 4))
                } else {
                    val sample = NeuronSnapshot.parse(data as FloatArray) ?: error("missing")
                    message.setText(R.string.lab_pick)
                    display(sample)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: UnsatisfiedLinkError) {
                note.setText(R.string.neuron_unavailable)
            } catch (e: Exception) {
                note.setText(when (e.message) {
                    "prompt" -> R.string.lab_long
                    "busy" -> R.string.lab_busy
                    "missing" -> R.string.neuron_empty
                    "unavailable" -> R.string.lab_unavailable
                    "route" -> R.string.lab_route
                    else -> R.string.lab_failed
                })
            } finally {
                if (session == id && currentCoroutineContext()[Job] == job) {
                    job = null
                    progress.isVisible = false
                    prompt.isEnabled = true
                    val hasText = !prompt.text.isNullOrBlank()
                    inspect.isEnabled = hasText
                    logitLensBtn.isEnabled = hasText
                    layerSweepBtn.isEnabled = hasText
                    if (revision != ticket) renderPlan()
                }
            }
        }
        job?.start()
    }

    private fun showComparison(result: NeuronComparison) {
        comparison.removeAllViews()
        fun heading(id: Int) = comparison.addView(label(context.getString(id)).apply {
            setTypeface(typeface, Typeface.BOLD)
            setPadding(0, dp(14), 0, dp(4))
        })
        fun line(text: String) = comparison.addView(label(text))
        heading(R.string.lab_original)
        line(result.original.ifEmpty { context.getString(R.string.lab_end) })
        heading(R.string.lab_modified)
        line(result.modified.ifEmpty { context.getString(R.string.lab_end) })
        heading(R.string.lab_predictions)
        line(context.getString(R.string.lab_distance, percent(result.distance)))
        for (token in result.tokens) {
            val name = token.piece.replace("\n", "↵").replace(" ", "·").take(24)
            line("#${token.id}  $name    ${percent(token.original)} → ${percent(token.modified)}")
        }
        heading(R.string.lab_hits)
        val targets = plan.changes.map { it.first }
        result.hits.forEachIndexed { i, hit ->
            val expert = if (targets[i].slot == null) "" else " · " + context.getString(R.string.lab_expert, hit.expert)
            line(targets[i].name() + expert + "\n" + number(hit.before) + " → " + number(hit.after))
        }
        val peak = result.layers.maxOfOrNull { it.second } ?: return
        heading(R.string.lab_layers)
        for ((layer, delta) in result.layers) {
            val row = LinearLayout(context).apply { gravity = android.view.Gravity.CENTER_VERTICAL }
            row.addView(label("L$layer"), LinearLayout.LayoutParams(0, -2, 0.2f))
            row.addView(ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
                max = 1000
                progress = if (peak > 0) (delta / peak * max).roundToInt() else 0
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LinearLayout.LayoutParams(0, dp(10), 0.45f))
            row.addView(label("  " + number(delta)), LinearLayout.LayoutParams(0, -2, 0.35f))
            comparison.addView(row)
        }
    }

    private fun NeuronTarget.name(): String = listOfNotNull(
        context.getString(R.string.neuron_layer, layer),
        slot?.let { context.getString(R.string.neuron_slot, it) }, "#$index",
    ).joinToString(" · ")

    private fun label(value: String) = TextView(context).apply {
        text = value
        textSize = 13f
        fontFeatureSettings = "tnum"
        setPadding(0, dp(4), 0, dp(4))
    }

    private fun button(id: Int, outlined: Boolean = false, action: () -> Unit): MaterialButton {
        val style = if (outlined) com.google.android.material.R.attr.materialButtonOutlinedStyle
            else com.google.android.material.R.attr.materialButtonStyle
        return MaterialButton(context, null, style).apply {
            setText(id)
            setOnClickListener { action() }
        }
    }

    private fun number(value: Double) = String.format(Locale.US, "%.5g", value)
    private fun percent(value: Double) = number(value * 100) + "%"
    private fun dp(value: Int) = (value * context.resources.displayMetrics.density).roundToInt()

    private fun runLogitLens() {
        val source = engine ?: return
        if (job != null || prompt.text.isNullOrBlank()) return
        val id = session
        val ticket = ++revision
        val text = prompt.text.toString()
        researchOutput.removeAllViews()
        message.setText(R.string.lab_working)
        progress.isVisible = true
        prompt.isEnabled = false
        inspect.isEnabled = false
        logitLensBtn.isEnabled = false
        layerSweepBtn.isEnabled = false
        job = launch {
            try {
                val infoRaw = source.runNeuronLabJson(id, "info", "{}")
                val layers = NeuronLabResearch.sampledLayers(NeuronLabResearch.parseModelLayerCount(infoRaw), 16)
                val raw = source.runNeuronLabJson(id, "probe", NeuronLabResearch.buildProbePayload(text, layers))
                currentCoroutineContext().ensureActive()
                if (revision != ticket || session != id) return@launch
                showProbeResearch(NeuronLabResearch.parseProbeSummary(raw))
                message.text = ""
            } catch (e: CancellationException) {
                throw e
            } catch (_: UnsatisfiedLinkError) {
                message.setText(R.string.neuron_unavailable)
            } catch (e: Exception) {
                message.text = e.message ?: context.getString(R.string.lab_failed)
            } finally {
                if (session == id && currentCoroutineContext()[Job] == job) {
                    job = null
                    progress.isVisible = false
                    prompt.isEnabled = true
                    val hasText = !prompt.text.isNullOrBlank()
                    inspect.isEnabled = hasText
                    logitLensBtn.isEnabled = hasText
                    layerSweepBtn.isEnabled = hasText
                }
            }
        }
        job?.start()
    }

    private fun runLayerSweep() {
        val source = engine ?: return
        if (job != null || prompt.text.isNullOrBlank()) return
        val id = session
        val ticket = ++revision
        val text = prompt.text.toString()
        researchOutput.removeAllViews()
        message.setText(R.string.lab_working)
        progress.isVisible = true
        prompt.isEnabled = false
        inspect.isEnabled = false
        logitLensBtn.isEnabled = false
        layerSweepBtn.isEnabled = false
        job = launch {
            try {
                val infoRaw = source.runNeuronLabJson(id, "info", "{}")
                val layers = NeuronLabResearch.sampledLayers(NeuronLabResearch.parseModelLayerCount(infoRaw), 12)
                val raw = source.runNeuronLabJson(id, "sweep", NeuronLabResearch.buildLayerSweepPayload(text, layers))
                currentCoroutineContext().ensureActive()
                if (revision != ticket || session != id) return@launch
                showSweepResearch(NeuronLabResearch.parseSweepSummary(raw))
                message.text = ""
            } catch (e: CancellationException) {
                throw e
            } catch (_: UnsatisfiedLinkError) {
                message.setText(R.string.neuron_unavailable)
            } catch (e: Exception) {
                message.text = e.message ?: context.getString(R.string.lab_failed)
            } finally {
                if (session == id && currentCoroutineContext()[Job] == job) {
                    job = null
                    progress.isVisible = false
                    prompt.isEnabled = true
                    val hasText = !prompt.text.isNullOrBlank()
                    inspect.isEnabled = hasText
                    logitLensBtn.isEnabled = hasText
                    layerSweepBtn.isEnabled = hasText
                }
            }
        }
        job?.start()
    }

    private fun runHardReset() {
        val source = engine ?: return
        val id = session
        job?.cancel()
        job = null
        clearPromptResults()
        launch {
            try {
                source.runNeuronLabJson(id, "reset", """{"unload_directions":false}""")
                message.setText(R.string.lab_reset_done)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                message.text = e.message ?: context.getString(R.string.lab_failed)
            } finally {
                progress.isVisible = false
                prompt.isEnabled = true
                val hasText = !prompt.text.isNullOrBlank()
                inspect.isEnabled = hasText
                logitLensBtn.isEnabled = hasText
                layerSweepBtn.isEnabled = hasText
            }
        }.start()
    }

    private fun showProbeResearch(summary: NeuronLabResearch.ProbeSummary) {
        researchOutput.removeAllViews()
        if (summary.logitLens.isNotEmpty()) {
            researchOutput.addView(label(context.getString(R.string.lab_logit_lens_heading)).apply {
                setTypeface(typeface, Typeface.BOLD)
                setPadding(0, dp(10), 0, dp(4))
            })
            for (ll in summary.logitLens) {
                val top = ll.topTokens.firstOrNull()
                val tok = top?.token?.replace("\n", "↵")?.replace(" ", "·")?.take(16) ?: "—"
                val prob = top?.let { percent(it.prob) } ?: "—"
                researchOutput.addView(label("L${ll.layer}  $tok ($prob)  H=${number(ll.entropy)}  KL=${number(ll.klToFinal)}"))
            }
        }
        if (summary.moeRouting.isNotEmpty()) {
            researchOutput.addView(label(context.getString(R.string.lab_moe_router_heading)).apply {
                setTypeface(typeface, Typeface.BOLD)
                setPadding(0, dp(10), 0, dp(4))
            })
            for (mr in summary.moeRouting) {
                val exps = mr.selectedExperts.joinToString(",")
                researchOutput.addView(label("L${mr.layer}  E=[$exps]  H=${number(mr.routerEntropy)}"))
            }
        }
    }

    private fun showSweepResearch(summary: NeuronLabResearch.SweepSummary) {
        researchOutput.removeAllViews()
        researchOutput.addView(label(context.getString(R.string.lab_sweep_heading, summary.targetToken.replace("\n", "↵"))).apply {
            setTypeface(typeface, Typeface.BOLD)
            setPadding(0, dp(10), 0, dp(4))
        })
        val peak = summary.ranked.maxOfOrNull { it.kl } ?: 0.0
        for (row in summary.ranked) {
            val line = LinearLayout(context).apply { gravity = android.view.Gravity.CENTER_VERTICAL }
            line.addView(label(row.label), LinearLayout.LayoutParams(0, -2, 0.18f))
            line.addView(ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
                max = 1000
                progress = if (peak > 0.0) (row.kl / peak * max).roundToInt() else 0
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LinearLayout.LayoutParams(0, dp(10), 0.37f))
            val flip = if (row.top1Flipped) " *" else ""
            val delta = row.targetLogitDelta?.let { " Δ=${number(it)}" } ?: ""
            line.addView(label(" KL=${number(row.kl)}$delta$flip"), LinearLayout.LayoutParams(0, -2, 0.45f))
            researchOutput.addView(line)
        }
    }
}
