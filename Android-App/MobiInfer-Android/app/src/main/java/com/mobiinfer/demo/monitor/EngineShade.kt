package com.mobiinfer.demo.monitor

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.text.TextUtils
import android.util.AttributeSet
import android.util.Log
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.animation.AccelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.annotation.StringRes
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import com.google.android.material.color.MaterialColors
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.mobiinfer.demo.HexagonArch
import com.mobiinfer.demo.LlamaEngine
import com.mobiinfer.demo.LlamaState
import com.mobiinfer.demo.R
import com.mobiinfer.demo.agent.online.ChatRoute
import com.mobiinfer.demo.agent.online.Thinking
import com.mobiinfer.demo.monitor.EngineTelemetry.OwnMemory.Companion.BYTES_PER_MB
import com.mobiinfer.demo.monitor.MonitorFormat.NONE
import com.mobiinfer.demo.monitor.MonitorFormat.bytes
import com.mobiinfer.demo.monitor.MonitorFormat.clock
import com.mobiinfer.demo.monitor.MonitorFormat.count
import com.mobiinfer.demo.monitor.MonitorFormat.percent
import com.mobiinfer.demo.monitor.MonitorFormat.rate
import com.mobiinfer.demo.monitor.MonitorFormat.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/**
 * A live dashboard of what the model engine is doing, dropped from the top of
 * the chat screen the way the notification shade drops.
 *
 * It is read from [EngineTelemetry] every [POLL_MS] while it is open and not
 * at all while closed. It closes on a tap outside, on its close button, on a
 * drag of its handle or header downwards; the screen closes it on Back. The
 * panel takes at most [PANEL_MAX_FRACTION] of the screen; what does not fit
 * scrolls.
 *
 * Two models can answer the app, the phone's own and the online one, and each
 * is told of apart here: the cards of the model on the phone, a card for the
 * online model once a key is saved for it, and the last calls with the model
 * that took each. A chat switched to the online model is headed by that
 * model's stream.
 */
class EngineShade @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : FrameLayout(context, attrs) {

    /** Told each time the shade opens or closes, for the screen's Back handling. */
    var onShowing: ((Boolean) -> Unit)? = null

    val isShowing: Boolean get() = visibility == VISIBLE

    private var scope = newScope()
    private var poll: Job? = null
    private var telemetry: EngineTelemetry? = null

    /** What the two lists were last drawn from, so they are rebuilt only when that changes. */
    private var snapshotStamp: List<Pair<String, Long>>? = null
    private var callStamp: List<CallRecord>? = null

    init {
        LayoutInflater.from(context).inflate(R.layout.view_engine_shade, this, true)
        visibility = GONE
        // A touch on the panel that no row takes is still the shade's, not the chat's behind it.
        isClickable = true
    }

    private val scrim: View = findViewById(R.id.view_engine_scrim)
    private val panel: LinearLayout = findViewById(R.id.layout_engine_panel)
    private val stateView: TextView = findViewById(R.id.tv_engine_state)
    private val rateView: TextView = findViewById(R.id.tv_engine_rate)
    private val unitView: TextView = findViewById(R.id.tv_engine_unit)
    private val turnView: TextView = findViewById(R.id.tv_engine_turn)
    private val sparkline: SparklineView = findViewById(R.id.spark_engine)
    private val prefillLayout: View = findViewById(R.id.layout_engine_prefill)
    private val prefillView: TextView = findViewById(R.id.tv_engine_prefill)
    private val prefillBar: LinearProgressIndicator = findViewById(R.id.bar_engine_prefill)
    private val emptyView: TextView = findViewById(R.id.tv_engine_empty)
    private val scroll: ScrollView = findViewById(R.id.scroll_engine)
    private val cards: LinearLayout = findViewById(R.id.layout_engine_cards)

    private val labelColour = ContextCompat.getColor(context, R.color.on_surface_variant)
    private val valueColour = MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurface, Color.BLACK)
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop

    // The cards and their rows, made once and only written to afterwards.
    private val chipset = line().apply {
        setTextColor(labelColour)
        cards.addView(this)
    }
    private val modelCard = card(R.string.engine_card_model)
    private val modelName = modelCard.row(R.string.engine_row_name)
    private val modelWeights = modelCard.row(R.string.engine_row_weights, wraps = true)
    private val modelVision = modelCard.row(R.string.engine_row_vision, wraps = true)
    private val modelExperts = modelCard.row(R.string.engine_row_experts)
    private val modelFolder = modelCard.row(R.string.engine_row_folder, wraps = true)
    private val modelContext = modelCard.row(R.string.engine_row_context, wraps = true)

    private val neuronCard = card(R.string.neuron_title)
    private val neurons = NeuronPanel(neuronCard) { task ->
        scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) { task() }
    }

    private val kvCard = card(R.string.engine_card_kv)
    private val kvInUse = kvCard.row(R.string.engine_row_in_use)
    private val kvOffload = kvCard.row(R.string.engine_row_offload)
    private val kvOnFlash = kvCard.row(R.string.engine_row_on_flash)
    private val kvTrimmed = kvCard.row(R.string.engine_row_trimmed)
    private val kvSnapshots = kvCard.row(R.string.engine_row_snapshots)
    private val kvSnapshotList = kvCard.list()
    private val kvStore = kvCard.row(R.string.engine_row_store, wraps = true)

    private val expertsCard = card(R.string.engine_card_experts)
    private val expertsWindow = expertsCard.row(R.string.engine_row_window)
    private val expertsAll = expertsCard.row(R.string.engine_row_all)
    private val expertsPool = expertsCard.row(R.string.engine_row_pool)
    private val expertsHits = expertsCard.row(R.string.engine_row_hits)
    private val expertsRead = expertsCard.row(R.string.engine_row_read)
    private val expertsStep = expertsCard.row(R.string.engine_row_step)
    private val expertsPrefetch = expertsCard.row(R.string.engine_row_prefetch)
    private val expertsGather = expertsCard.row(R.string.engine_row_gather)

    private val memoryCard = card(R.string.engine_card_memory)
    private val memoryFree = memoryCard.row(R.string.engine_row_free)
    private val memoryApp = memoryCard.row(R.string.engine_row_app)
    private val memoryPressure = memoryCard.row(R.string.engine_row_pressure)
    private val memoryThermal = memoryCard.row(R.string.engine_row_thermal)

    // Shown once a key is saved for the online model, with or without a model on the phone.
    private val onlineCard = card(R.string.online_card_title)
    private val onlineModel = onlineCard.row(R.string.online_row_model, wraps = true)
    private val onlineEndpoint = onlineCard.row(R.string.online_row_endpoint, wraps = true)
    private val onlineWindow = onlineCard.row(R.string.online_row_window)
    private val onlineRoute = onlineCard.row(R.string.engine_online_route)

    private val traceCard = card(R.string.runtime_inspector)
    private val traceLines = traceCard.list().let { list ->
        line().apply { setTextIsSelectable(true); list.addView(this) }
    }

    private val callsCard = card(R.string.engine_card_calls)
    private val callList = callsCard.list()

    init {
        scrim.setOnClickListener { hide() }
        findViewById<ImageButton>(R.id.btn_engine_close).setOnClickListener { hide() }
        val drag = DragToClose()
        findViewById<View>(R.id.layout_engine_handle).setOnTouchListener(drag)
        findViewById<View>(R.id.layout_engine_header).setOnTouchListener(drag)
    }

    /** Opens the shade over the chat and starts reading [source]. */
    fun show(source: EngineTelemetry) {
        telemetry = source
        if (!isShowing) {
            panel.animate().cancel()
            scrim.animate().cancel()
            visibility = VISIBLE
            // From above the screen's edge; before the first layout the room is the parent's.
            val room = panel.height.takeIf { it > 0 } ?: ((parent as? View)?.height ?: height)
            panel.translationY = -(room * PANEL_MAX_FRACTION)
            scrim.alpha = 0f
            panel.animate().translationY(0f).setDuration(ANIM_MS).setInterpolator(DecelerateInterpolator())
            scrim.animate().alpha(1f).setDuration(ANIM_MS)
            onShowing?.invoke(true)
        }
        startPolling()
    }

    fun hide() {
        if (!isShowing) return
        stopPolling()
        panel.animate().cancel()
        scrim.animate().cancel()
        panel.animate().translationY(-panel.height.toFloat()).setDuration(ANIM_MS).setInterpolator(AccelerateInterpolator())
        scrim.animate().alpha(0f).setDuration(ANIM_MS).withEndAction {
            visibility = GONE
            panel.translationY = 0f
        }
        onShowing?.invoke(false)
    }

    /** Puts [reading] on the shade. */
    fun render(reading: EngineTelemetry.Reading) {
        // A chat switched to the online model is headed by that model's own stream; the phone's cards stay as they are.
        val online = reading.online
        val onOnline = online?.takeIf { it.route == ChatRoute.ONLINE }
        val decode = onOnline?.decode ?: reading.decode
        val state = reading.state
        val active = decode.active
        val prefill = if (onOnline != null) null else reading.prefill?.takeIf { active && it.total > 0 }
        val working = active || (onOnline == null && (state is LlamaState.Generating || state is LlamaState.ProcessingUserPrompt ||
            state is LlamaState.ProcessingSystemPrompt || state is LlamaState.PrefillingImage))

        stateView.setText(
            when {
                onOnline != null -> if (active) R.string.engine_online_generating else R.string.engine_state_idle
                active && decode.prefilling -> R.string.engine_state_reading
                active -> R.string.engine_state_generating
                working -> R.string.engine_state_working
                state is LlamaState.LoadingModel || state is LlamaState.Initializing -> R.string.engine_state_loading
                state is LlamaState.UnloadingModel -> R.string.engine_state_unloading
                state is LlamaState.Error -> R.string.engine_state_error
                reading.model == null -> R.string.engine_state_none
                else -> R.string.engine_state_idle
            },
        )
        stateView.setTextColor(
            ContextCompat.getColor(
                context,
                when {
                    working -> R.color.monitor_dot_serving
                    state is LlamaState.Error -> R.color.monitor_dot_error
                    else -> R.color.on_surface_variant
                },
            ),
        )
        rateView.alpha = if (working) 1f else 0.6f
        when {
            prefill != null -> {
                rateView.text = count(prefill.processed.toLong())
                unitView.text = context.getString(R.string.engine_unit_of, count(prefill.total.toLong()))
            }

            active && !decode.prefilling && decode.tokensPerSecond != null -> {
                rateView.text = rate(decode.tokensPerSecond)
                unitView.setText(R.string.engine_unit_decode)
            }

            onOnline != null -> {
                // Idle, online: the speed of the online model's last call, as its log tells it.
                rateView.text = onOnline.last?.tokensPerSecond?.takeIf { it > 0.0 }?.let { rate(it) } ?: NONE
                unitView.setText(R.string.engine_unit_decode)
            }

            reading.api.lastDecodeTps > 0.0 -> {
                // Idle: the last call's speed, as the server measured it.
                rateView.text = rate(reading.api.lastDecodeTps)
                unitView.setText(R.string.engine_unit_decode)
            }

            else -> {
                rateView.text = NONE
                unitView.setText(R.string.engine_unit_decode)
            }
        }
        turnView.text = when {
            active && decode.firstTokenMs != null ->
                context.getString(R.string.engine_turn, seconds(decode.elapsedMs), count(decode.tokens.toLong()), seconds(decode.firstTokenMs))

            active -> context.getString(R.string.engine_turn_waiting, seconds(decode.elapsedMs))

            onOnline != null -> onOnline.last?.let {
                context.getString(R.string.engine_last_call, count(it.promptTokens.toLong()), count(it.completionTokens.toLong()), seconds(it.durationMs))
            } ?: ""

            reading.api.lastDurationMs > 0L && (reading.api.lastPromptTokens > 0 || reading.api.lastGenTokens > 0) ->
                context.getString(
                    R.string.engine_last_call,
                    count(reading.api.lastPromptTokens.toLong()),
                    count(reading.api.lastGenTokens.toLong()),
                    seconds(reading.api.lastDurationMs),
                )

            else -> ""
        }
        sparkline.setHistory(decode.history)

        prefillLayout.isVisible = prefill != null
        if (prefill != null) {
            prefillView.text = context.getString(
                R.string.engine_prefill_line,
                count(prefill.processed.toLong()),
                count(prefill.total.toLong()),
                count(prefill.cached.toLong()),
                rate(prefill.tokensPerSecond),
            )
            prefillBar.setProgress((prefill.fraction * 100f).toInt(), false)
        }

        // Without a model on the phone there is still the online model's card, and the calls both models took.
        val hasModel = reading.model != null
        renderChipset()
        cards.isVisible = hasModel || online != null || chipset.isVisible || reading.inspector.isNotEmpty()
        scroll.isVisible = cards.isVisible
        emptyView.isVisible = !cards.isVisible
        modelCard.isVisible = hasModel
        neuronCard.isVisible = hasModel
        neurons.refresh(hasModel, telemetry?.engine)
        kvCard.isVisible = hasModel
        expertsCard.isVisible = hasModel
        memoryCard.isVisible = hasModel
        if (hasModel) {
            renderModel(reading)
            renderKv(reading)
            renderExperts(reading)
            renderMemory(reading)
        }
        renderOnline(online)
        traceCard.isVisible = reading.inspector.isNotEmpty()
        val trace = reading.inspector.joinToString("\n")
        if (traceLines.text.toString() != trace) traceLines.text = trace
        renderCalls(reading.calls)
    }

    private fun renderOnline(online: OnlineFacts?) {
        onlineCard.isVisible = online != null
        if (online == null) return
        val settings = online.settings
        onlineModel.text = listOf(settings.model, context.getString(R.string.engine_online_thinking, context.getString(settings.thinking.label())))
            .joinToString(SEPARATOR)
        onlineEndpoint.text = settings.endpoint
        onlineWindow.text = context.getString(R.string.engine_context, count(settings.contextWindow.toLong()))
        onlineRoute.setText(if (online.route == ChatRoute.ONLINE) R.string.engine_online_route_on else R.string.engine_online_route_off)
    }

    private fun renderChipset() {
        val mediaTek = LlamaEngine.isMediaTekDevice()
        val chip = HexagonArch.resolveChipsetLabel(
            LlamaEngine.deviceSocModel, LlamaEngine.getActiveBackendDescription(), mediaTek,
        )
        chipset.isVisible = chip != null
        if (chip == null) return
        val status = when {
            !LlamaEngine.backendProbedFlow.value && !mediaTek -> R.string.home_chipset_checking
            LlamaEngine.htpProbeCrashedFallbackFlow.value -> R.string.htp_probe_crashed_fallback
            LlamaEngine.htpLoadRejectedFlow.value -> R.string.home_chipset_htp_rejected
            !LlamaEngine.getActiveBackend().isHexagonNpu -> R.string.home_chipset_standard
            else -> R.string.home_chipset_htp
        }
        chipset.text = context.getString(R.string.home_chipset_summary, chip, context.getString(status))
    }

    private fun renderModel(reading: EngineTelemetry.Reading) {
        val model = reading.model ?: return
        modelName.text = listOf(model.name, model.quant.takeIf { it.isNotBlank() }, model.backend.takeIf { it.isNotBlank() })
            .filterNotNull()
            .joinToString(SEPARATOR)
        modelWeights.text = file(model.weights)
        modelVision.text = file(model.vision)
        modelExperts.text = model.experts
            ?.let { context.getString(R.string.engine_experts_streamed, bytes(it.bytes)) }
            ?: context.getString(R.string.engine_experts_none)
        modelFolder.text = model.directory
        modelContext.text = listOfNotNull(
            if (model.requestedContextSize > 0 && model.requestedContextSize != model.contextSize) {
                context.getString(R.string.engine_context_asked, count(model.contextSize.toLong()), count(model.requestedContextSize.toLong()))
            } else {
                context.getString(R.string.engine_context, count(model.contextSize.toLong()))
            },
            context.getString(if (model.elasticResize == true) R.string.engine_elastic_on else R.string.engine_elastic_off),
            model.memoryBudgetMb?.let { context.getString(R.string.engine_budget, it.toString()) },
            if (model.kvPaged) context.getString(R.string.engine_kv_paged) else null,
        ).joinToString(SEPARATOR)
    }

    private fun file(file: ModelFile?): String = file?.let { it.name + SEPARATOR + bytes(it.bytes) } ?: NONE

    private fun renderKv(reading: EngineTelemetry.Reading) {
        val moe = reading.moe
        val contextSize = reading.model?.contextSize ?: 0
        kvInUse.text = when {
            reading.api.lastPromptTokens > 0 && contextSize > 0 ->
                context.getString(R.string.engine_in_use, count(reading.api.lastPromptTokens.toLong()), count(contextSize.toLong()))

            contextSize > 0 -> context.getString(R.string.engine_context, count(contextSize.toLong()))
            else -> NONE
        }
        kvOffload.text = when (moe?.offload) {
            null -> NONE
            MoeWindowStats.KvOffload.STREAMING -> context.getString(R.string.engine_offload_streaming)
            MoeWindowStats.KvOffload.IDLE_EVICT -> context.getString(R.string.engine_offload_idle)
            MoeWindowStats.KvOffload.NONE -> context.getString(R.string.engine_offload_none)
        }
        kvOnFlash.text = bytes(moe?.kvOffloadedBytes)
        kvTrimmed.text = if (moe == null) NONE else context.getString(R.string.engine_trimmed, bytes(moe.kvTrimmedBytes), bytes(moe.lastKvTrimmedBytes))

        val store = reading.kvStore
        kvSnapshots.text = context.getString(R.string.engine_snapshots, store.entryCount, store.maxEntries, bytes(store.totalBytes), bytes(store.maxBytes))
        val stamp = reading.snapshots.map { it.key to it.lastUsedMs }
        if (stamp != snapshotStamp) {
            snapshotStamp = stamp
            kvSnapshotList.removeAllViews()
            for (entry in reading.snapshots.take(MAX_SNAPSHOT_ROWS)) {
                val at = clock(entry.lastUsedMs)
                kvSnapshotList.addView(
                    line().apply {
                        text = if (entry.draftBytes > 0L) {
                            context.getString(R.string.engine_snapshot_draft, count(entry.tokens.toLong()), bytes(entry.bytes), bytes(entry.draftBytes), at)
                        } else {
                            context.getString(R.string.engine_snapshot, count(entry.tokens.toLong()), bytes(entry.bytes), at)
                        }
                    },
                )
            }
        }
        kvStore.text = reading.snapshotDirectory
    }

    private fun renderExperts(reading: EngineTelemetry.Reading) {
        val moe = reading.moe?.takeIf { it.ready }
        expertsCard.isVisible = moe != null && reading.model?.experts != null
        if (moe == null) return
        expertsWindow.text = if (moe.moeSlotsMax > 0) {
            context.getString(R.string.engine_window, moe.moeSlotsCur, moe.moeSlotsMax, bytes(moe.windowBytes))
        } else {
            bytes(moe.windowBytes)
        }
        expertsAll.text = bytes(moe.fullBytes)
        expertsPool.text = bytes(moe.poolBytes)
        expertsHits.text = if (moe.uniqueExperts > 0L) {
            context.getString(R.string.engine_hits, count(moe.uniqueExperts - moe.missExperts), count(moe.uniqueExperts), percent(moe.hitRate))
        } else {
            NONE
        }
        expertsRead.text = bytes(moe.streamerBytesRead)
        expertsStep.text = moe.lastStepMs?.let { context.getString(R.string.engine_ms, rate(it)) } ?: NONE
        expertsPrefetch.text = context.getString(R.string.engine_prefetch, rate(moe.streamerPrefetchIoUs / 1000.0), rate(moe.streamerAcquireStallUs / 1000.0))
        expertsGather.text = if (moe.streamerQsaGatherCalls > 0L) {
            context.getString(R.string.engine_gather, rate(moe.streamerQsaGatherUs / 1000.0), moe.streamerQsaGatherCalls)
        } else {
            NONE
        }
    }

    private fun renderMemory(reading: EngineTelemetry.Reading) {
        val memory = reading.memory
        memoryFree.text = bytes(memory.availableMb?.let { it * BYTES_PER_MB })
        memoryApp.text = memory.pssMb?.let {
            context.getString(R.string.engine_app_memory, bytes(it * BYTES_PER_MB), bytes(memory.javaHeapMb * BYTES_PER_MB), bytes(memory.nativeHeapMb * BYTES_PER_MB))
        } ?: NONE
        memoryPressure.setText(
            when (reading.moe?.pressure) {
                MoeWindowStats.PressureTier.KV_TRIM -> R.string.engine_pressure_kv_trim
                MoeWindowStats.PressureTier.KV_FLASH_OFFLOAD -> R.string.engine_pressure_flash
                MoeWindowStats.PressureTier.MOE_EXPERT_SHRINK -> R.string.engine_pressure_experts
                else -> R.string.engine_pressure_none
            },
        )
        memoryThermal.text = reading.thermalHeadroomC?.let { context.getString(R.string.engine_degrees, it.roundToInt()) } ?: NONE
    }

    /** The last calls, each saying which model took it: the phone's or the online one's. */
    private fun renderCalls(calls: List<CallRecord>) {
        if (calls == callStamp) return
        callStamp = calls
        callList.removeAllViews()
        if (calls.isEmpty()) {
            callList.addView(line().apply { setText(R.string.engine_calls_none) })
        }
        for (call in calls) {
            callList.addView(line().apply { text = call.line(context) })
        }
    }

    private fun startPolling() {
        stopPolling()
        val source = telemetry ?: return
        poll = scope.launch {
            while (isActive) {
                try {
                    render(source.read())
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "The dashboard could not be read: ${e.message}")
                }
                delay(POLL_MS)
            }
        }
    }

    private fun stopPolling() {
        poll?.cancel()
        poll = null
    }

    private fun newScope() = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val params = panel.layoutParams as FrameLayout.LayoutParams
        // The panel takes what it needs, up to a share of the screen; the rest of it scrolls.
        params.height = ViewGroup.LayoutParams.WRAP_CONTENT
        // On a wide screen the sheet stands at its end, no wider than a sheet needs to be, so the chat stays in view beside it.
        params.width = MeasureSpec.getSize(widthMeasureSpec).coerceAtMost(dp(PANEL_MOST_DP))
        params.gravity = Gravity.TOP or Gravity.END
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        val cap = (MeasureSpec.getSize(heightMeasureSpec) * PANEL_MAX_FRACTION).toInt()
        if (panel.measuredHeight > cap) {
            params.height = cap
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (!scope.isActive) scope = newScope()
        if (isShowing) startPolling()
    }

    override fun onDetachedFromWindow() {
        neurons.refresh(false)
        scope.cancel()
        super.onDetachedFromWindow()
    }

    /** Dragging the handle or the header down closes the shade; a shorter drag springs back. */
    private inner class DragToClose : View.OnTouchListener {
        private var downY = 0f
        private var dragging = false

        override fun onTouch(view: View, event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> downY = event.rawY

                MotionEvent.ACTION_MOVE -> {
                    val moved = event.rawY - downY
                    if (!dragging && moved > touchSlop) {
                        dragging = true
                        panel.animate().cancel()
                        panel.parent?.requestDisallowInterceptTouchEvent(true)
                    }
                    if (dragging) panel.translationY = moved.coerceAtLeast(0f)
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val wasDragging = dragging
                    dragging = false
                    if (wasDragging) {
                        if (event.actionMasked == MotionEvent.ACTION_UP && panel.translationY > panel.height * DISMISS_FRACTION) {
                            hide()
                        } else {
                            panel.animate().translationY(0f).setDuration(ANIM_MS).setInterpolator(DecelerateInterpolator())
                        }
                    } else {
                        view.performClick()
                    }
                }
            }
            return true
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density + 0.5f).toInt()

    /** A titled card at the end of the shade's cards. */
    private fun card(@StringRes title: Int): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        background = ContextCompat.getDrawable(context, R.drawable.bg_monitor_metric_card)
        setPadding(dp(12), dp(10), dp(12), dp(10))
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(8)
        }
        addView(
            TextView(context).apply {
                setText(title)
                textSize = 13f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(ContextCompat.getColor(context, R.color.primary))
                setPadding(0, 0, 0, dp(2))
            },
        )
        cards.addView(this)
    }

    /** A label and its value on one line of this card; the value's view is returned. */
    private fun LinearLayout.row(@StringRes label: Int, wraps: Boolean = false): TextView {
        val line = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(5)
            }
        }
        line.addView(
            TextView(context).apply {
                setText(label)
                textSize = 12f
                setTextColor(labelColour)
                maxLines = if (wraps) 2 else 1
                ellipsize = TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.4f)
            },
        )
        val value = TextView(context).apply {
            textSize = 12f
            setTextColor(valueColour)
            fontFeatureSettings = "tnum"
            maxLines = if (wraps) 3 else 2
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.6f)
        }
        line.addView(value)
        this.addView(line)
        return value
    }

    /** A place under a card's rows for lines that come and go. */
    private fun LinearLayout.list(): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
    }.also { this.addView(it) }

    /** One such line. */
    private fun line(): TextView = TextView(context).apply {
        textSize = 12f
        setTextColor(valueColour)
        fontFeatureSettings = "tnum"
        setPadding(0, dp(4), 0, 0)
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
    }

    companion object {
        private const val TAG = "MobiInferDash"
        const val POLL_MS = 1000L
        const val PANEL_MAX_FRACTION = 0.88f

        /** The sheet's most width: on a screen wider than that it leaves the chat in view beside it. */
        const val PANEL_MOST_DP = 560

        /** Between what a row brings together, as the chat's own metric lines have it. */
        private const val SEPARATOR = " · "
        private const val ANIM_MS = 220L
        private const val DISMISS_FRACTION = 0.25f
        private const val MAX_SNAPSHOT_ROWS = 8

        /** Calls listed on the shade, the newest first. */
        const val MAX_CALL_ROWS = 8
    }
}
