package com.mobiinfer.demo.monitor

import com.mobiinfer.demo.HexagonArch
import com.mobiinfer.demo.LlamaState
import com.mobiinfer.demo.PrefillProgress
import com.mobiinfer.demo.agent.online.ChatRoute
import com.mobiinfer.demo.monitor.MoeWindowStats.PressureTier
import kotlin.math.roundToInt

/**
 * What the pill in the toolbar says.
 *
 * Its first figure is what the model is doing right now, and it stays put
 * while the model does it: how far it has read of the prompt, or how fast it
 * is generating. After it come the other figures of the execution, as many as
 * the pill has room for, in the order that matters for that moment; each is
 * given a turn, so that all of them are seen.
 *
 * The words are [Words]' and come from the screen; which figure, and when, is
 * decided here.
 *
 * A chat switched to the online model is shown by that model's own figures,
 * from its own meter: which model it is, the speed of its answer, the context
 * it was given and the last call. Nothing of the engine's is shown with them;
 * while the phone answers in its place, the engine's figures return.
 */
class EnginePill(private val words: Words) {

    /** The words of the pill, each made by the screen from the app's strings. */
    data class Words(
        val idle: String,
        val loading: String,
        val generating: String,
        val error: String,
        val unloading: String,
        val kvInRam: String,
        val rate: (String) -> String,
        val reading: (String, String) -> String,
        val cached: (String) -> String,
        val context: (String, String) -> String,
        val experts: (String) -> String,
        val window: (Int, Int) -> String,
        val cacheOnFlash: (String) -> String,
        val cacheTrimmed: (String) -> String,
        val free: (String) -> String,
        val thermal: (Int) -> String,
        val lastCall: (Int, String) -> String,
        val firstToken: (String) -> String,
        val npu: (String) -> String,
        /** The online model by its id. */
        val online: (String) -> String,
    )

    enum class Kind {
        /** The figure of the moment: the prompt being read, or the speed of generating. */
        NOW,
        SPEED,
        CACHED,
        CONTEXT,
        EXPERTS,
        WINDOW,
        CACHE,
        FREE,
        LAST,
        FIRST_TOKEN,
        THERMAL,
        NPU,
        /** Which online model the figures are about. */
        MODEL,
    }

    class Item(val kind: Kind, val text: String, val warn: Boolean = false)

    enum class Phase(val turnMs: Long) {
        /** The prompt is being read; its figures move fast, so the rest turn over faster too. */
        READING(2_500L),
        GENERATING(3_000L),
        LOADING(5_000L),
        ERROR(5_000L),
        UNLOADING(5_000L),
        IDLE(5_000L),
    }

    /** The pill's line: its first figure first, then whichever others there was room for. */
    class Line(val phase: Phase, val parts: List<Item>) {
        val text: String get() = parts.joinToString(SEPARATOR) { it.text }
    }

    /** What the pill knows at a moment: from the meter and the engine, and from the dashboard's last reading. */
    data class Facts(
        val state: LlamaState,
        val decode: DecodeMeter.Reading,
        val prefill: PrefillProgress?,
        val contextSize: Int = 0,
        /** The NPU's architecture as the backend tells it, such as v81; null on another backend. */
        val npu: String? = null,
        /** Of the experts asked for, the share that were already in the NPU's window. */
        val expertHitRate: Double? = null,
        /** Slots of the expert window in use, and at its widest. */
        val windowSlots: Pair<Int, Int>? = null,
        val pressure: PressureTier? = null,
        val kvOnFlashBytes: Long? = null,
        val kvTrimmedBytes: Long? = null,
        val freeMb: Long? = null,
        val thermalHeadroomC: Float? = null,
        val lastPromptTokens: Int = 0,
        val lastGenTokens: Int = 0,
        val lastDecodeTps: Double = 0.0,
        /** Of the last call's prompt, the tokens the server already had; told of the online model. */
        val lastCachedTokens: Int = 0,
        /** Set when the chat on screen goes to the online model: its figures are the pill's. */
        val online: OnlineFacts? = null,
    ) {
        /**
         * Tokens of the context window in use: of the call in flight, else of
         * the last one the server finished. The meter's prompt counts the
         * whole prompt, what was cached included. The online model's server
         * tells the size of a prompt only once its call has ended, so the
         * prompt in flight is the last call's whole context, and what has
         * come of the answer since.
         */
        val contextUsed: Int
            get() = when {
                decode.total > 0 -> decode.total + decode.tokens
                online != null && decode.active -> lastPromptTokens + lastGenTokens + decode.tokens
                else -> lastPromptTokens + lastGenTokens
            }

        companion object {
            /**
             * [reading] is the dashboard's last, and may be none yet; what it would have told is then left out.
             * When that reading says the chat goes to the online model, and the phone itself is not generating,
             * the facts are the online model's own.
             */
            fun of(
                state: LlamaState,
                decode: DecodeMeter.Reading,
                prefill: PrefillProgress?,
                reading: EngineTelemetry.Reading?,
            ): Facts {
                reading?.online?.takeIf { it.route == ChatRoute.ONLINE && !decode.active }?.let { online ->
                        val last = online.last
                        return Facts(
                            state = state,
                            decode = online.decode,
                            prefill = null,
                            contextSize = online.settings.contextWindow,
                            lastPromptTokens = last?.promptTokens ?: 0,
                            lastGenTokens = last?.completionTokens ?: 0,
                            lastDecodeTps = last?.tokensPerSecond ?: 0.0,
                            lastCachedTokens = last?.cachedTokens ?: 0,
                            online = online,
                        )
                    }
                val model = reading?.model
                val moe = reading?.moe?.takeIf { it.ready }
                return Facts(
                    state = state,
                    decode = decode,
                    prefill = prefill?.takeIf { it.total > 0 },
                    contextSize = model?.contextSize ?: 0,
                    npu = model?.backend?.let { HexagonArch.fromBackendDescription(it)?.let { arch -> "v${arch.version}" } },
                    expertHitRate = moe?.hitRate,
                    windowSlots = moe?.takeIf { it.moeSlotsMax > 0 }?.let { it.moeSlotsCur to it.moeSlotsMax },
                    pressure = moe?.pressure,
                    kvOnFlashBytes = moe?.kvOffloadedBytes,
                    kvTrimmedBytes = moe?.kvTrimmedBytes,
                    freeMb = reading?.memory?.availableMb,
                    thermalHeadroomC = reading?.thermalHeadroomC,
                    lastPromptTokens = reading?.api?.lastPromptTokens ?: 0,
                    lastGenTokens = reading?.api?.lastGenTokens ?: 0,
                    lastDecodeTps = reading?.api?.lastDecodeTps ?: 0.0,
                )
            }
        }
    }

    fun phase(facts: Facts): Phase {
        val decode = facts.decode
        return when {
            // The online model's stream has no reading phase: it is answering, or it is not.
            facts.online != null -> if (decode.active) Phase.GENERATING else Phase.IDLE
            decode.active && facts.prefill != null -> Phase.READING
            decode.active -> Phase.GENERATING
            facts.state is LlamaState.Error -> Phase.ERROR
            facts.state is LlamaState.LoadingModel || facts.state is LlamaState.Initializing -> Phase.LOADING
            facts.state is LlamaState.UnloadingModel -> Phase.UNLOADING
            facts.state is LlamaState.ProcessingSystemPrompt || facts.state is LlamaState.PrefillingImage ||
                facts.state is LlamaState.ProcessingUserPrompt || facts.state is LlamaState.Generating -> Phase.GENERATING

            else -> Phase.IDLE
        }
    }

    /** The line for [facts] at [nowMs]: the figure of the moment, then as many of the others as [roomFor] lets in. */
    fun line(facts: Facts, nowMs: Long, roomFor: (text: String) -> Boolean): Line {
        val phase = phase(facts)
        val first = Item(Kind.NOW, primary(facts, phase), warn = phase == Phase.ERROR)
        val items = when {
            facts.online != null -> online(facts, phase)
            phase == Phase.READING -> listOfNotNull(
                facts.prefill?.tokensPerSecond?.let { Item(Kind.SPEED, words.rate(MonitorFormat.rate(it))) },
                facts.prefill?.cached?.takeIf { it > 0 }?.let { Item(Kind.CACHED, words.cached(MonitorFormat.compact(it.toLong()))) },
                free(facts),
                context(facts),
            )

            phase == Phase.GENERATING -> listOfNotNull(
                context(facts),
                experts(facts),
                window(facts),
                cache(facts),
                free(facts),
                firstToken(facts),
                thermal(facts),
            )

            phase == Phase.IDLE -> listOfNotNull(
                context(facts),
                cache(facts),
                experts(facts),
                window(facts),
                lastCall(facts),
                free(facts),
                facts.npu?.let { Item(Kind.NPU, words.npu(it)) },
                thermal(facts),
            )

            phase == Phase.ERROR -> listOfNotNull(context(facts), cache(facts), free(facts))
            phase == Phase.LOADING -> listOfNotNull(free(facts), thermal(facts))
            else -> emptyList()
        }
        val parts = ArrayList<Item>()
        parts += first
        // Each figure has its turn: the list begins where the clock has got to.
        val turn = if (items.isEmpty()) 0 else ((nowMs / phase.turnMs) % items.size).toInt()
        var text = first.text
        for (item in items.drop(turn) + items.take(turn)) {
            val next = text + SEPARATOR + item.text
            if (!roomFor(next)) break
            parts += item
            text = next
        }
        return Line(phase, parts)
    }

    /**
     * Every figure there is for [facts], each once, the figure of the moment
     * first. The pill chooses among them by the moment and the room it has;
     * the stage beside the chat, which has room for all of them, shows them all.
     */
    fun figures(facts: Facts): List<Item> {
        val phase = phase(facts)
        // What the server had of the prompt: told while it is read, else by the online model's last call.
        val cached = facts.prefill?.cached?.takeIf { it > 0 }?.let { Item(Kind.CACHED, words.cached(MonitorFormat.compact(it.toLong()))) }
            ?: cachedOfLast(facts)
        return listOf(Item(Kind.NOW, primary(facts, phase), warn = phase == Phase.ERROR)) + listOfNotNull(
            facts.prefill?.tokensPerSecond?.let { Item(Kind.SPEED, words.rate(MonitorFormat.rate(it))) },
            context(facts),
            cached,
            experts(facts),
            window(facts),
            cache(facts),
            firstToken(facts),
            lastCall(facts),
            facts.npu?.let { Item(Kind.NPU, words.npu(it)) },
            free(facts),
            thermal(facts),
        )
    }

    private fun primary(facts: Facts, phase: Phase): String = when (phase) {
        Phase.READING -> facts.prefill
            ?.let { words.reading(MonitorFormat.compact(it.processed.toLong()), MonitorFormat.compact(it.total.toLong())) }
            ?: words.generating

        Phase.GENERATING -> facts.decode.tokensPerSecond?.let { words.rate(MonitorFormat.rate(it)) } ?: words.generating
        Phase.LOADING -> words.loading
        Phase.ERROR -> words.error
        Phase.UNLOADING -> words.unloading
        Phase.IDLE -> words.idle
    }

    private fun context(facts: Facts): Item? = facts.contextSize.takeIf { it > 0 }?.let {
        Item(Kind.CONTEXT, words.context(MonitorFormat.compact(facts.contextUsed.toLong()), MonitorFormat.compact(it.toLong())))
    }

    /** The online model's figures: which model it is, then the context it was given, and the call. */
    private fun online(facts: Facts, phase: Phase): List<Item> = listOfNotNull(
        facts.online?.let { Item(Kind.MODEL, words.online(it.settings.model)) },
        context(facts),
        if (phase == Phase.GENERATING) firstToken(facts) else lastCall(facts),
        // What the server had of the prompt is told only once the call has ended.
        if (phase == Phase.IDLE) cachedOfLast(facts) else null,
    )

    private fun cachedOfLast(facts: Facts): Item? = facts.lastCachedTokens.takeIf { it > 0 }?.let {
        Item(Kind.CACHED, words.cached(MonitorFormat.compact(it.toLong())))
    }

    private fun experts(facts: Facts): Item? =
        facts.expertHitRate?.let { Item(Kind.EXPERTS, words.experts(MonitorFormat.percent(it))) }

    private fun window(facts: Facts): Item? = facts.windowSlots?.let { Item(Kind.WINDOW, words.window(it.first, it.second)) }

    /** Where the KV cache is kept; what native did not tell of it is not guessed at. */
    private fun cache(facts: Facts): Item? {
        val onFlash = facts.kvOnFlashBytes ?: return null
        return when {
            onFlash > 0L -> Item(Kind.CACHE, words.cacheOnFlash(MonitorFormat.bytes(onFlash)))
            facts.pressure == PressureTier.KV_TRIM && (facts.kvTrimmedBytes ?: 0L) > 0L ->
                Item(Kind.CACHE, words.cacheTrimmed(MonitorFormat.bytes(facts.kvTrimmedBytes)))

            else -> Item(Kind.CACHE, words.kvInRam)
        }
    }

    private fun free(facts: Facts): Item? = facts.freeMb?.takeIf { it >= 0L }?.let {
        Item(Kind.FREE, words.free(MonitorFormat.bytes(it * EngineTelemetry.OwnMemory.BYTES_PER_MB)), warn = it < TIGHT_MEMORY_MB)
    }

    private fun thermal(facts: Facts): Item? = facts.thermalHeadroomC?.takeIf { it.isFinite() }?.let {
        Item(Kind.THERMAL, words.thermal(it.roundToInt()), warn = it < TIGHT_THERMAL_C)
    }

    private fun lastCall(facts: Facts): Item? {
        if (facts.lastGenTokens <= 0 || facts.lastDecodeTps <= 0.0) return null
        return Item(Kind.LAST, words.lastCall(facts.lastGenTokens, MonitorFormat.rate(facts.lastDecodeTps)))
    }

    /** The wait for the first token, told only while the call is young: after that it is history. */
    private fun firstToken(facts: Facts): Item? {
        val first = facts.decode.firstTokenMs ?: return null
        if (facts.decode.elapsedMs - first >= FIRST_TOKEN_FOR_MS) return null
        return Item(Kind.FIRST_TOKEN, words.firstToken(MonitorFormat.seconds(first)))
    }

    companion object {
        const val SEPARATOR = " · "

        /**
         * Below this much free on the phone the next large prompt may be
         * refused: the engine keeps about 700 MiB in reserve on a 12 GB phone
         * (694 MiB seen on a Z Fold 8) and will not grow its prefill pool
         * under it. A 16 GB phone keeps up to 1 GiB, so there the mark comes late.
         */
        const val TIGHT_MEMORY_MB = 700L

        /** This close to the heat at which Android slows the phone. */
        const val TIGHT_THERMAL_C = 2f

        /** How long into a call its wait for the first token is still news. */
        const val FIRST_TOKEN_FOR_MS = 20_000L
    }
}
