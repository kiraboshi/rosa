package com.mobiinfer.demo.monitor

import com.mobiinfer.demo.LlamaState
import com.mobiinfer.demo.LocalApiTelemetrySnapshot
import com.mobiinfer.demo.PrefillProgress
import com.mobiinfer.demo.ModelPrefsStore
import com.mobiinfer.demo.agent.online.ChatRoute
import com.mobiinfer.demo.agent.online.OnlineSettings
import com.mobiinfer.demo.monitor.DecodeMeter.Companion.HISTORY_SECONDS
import com.mobiinfer.demo.monitor.EnginePill.Kind
import com.mobiinfer.demo.monitor.EnginePill.Phase
import com.mobiinfer.demo.monitor.MoeWindowStats.PressureTier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** What the pill says, and when: its words are plain here, so that its choices stand out. */
class EnginePillTest {

    private val words = EnginePill.Words(
        idle = "idle",
        loading = "loading",
        generating = "generating",
        error = "error",
        unloading = "unloading",
        kvInRam = "KV in RAM",
        rate = { "$it t/s" },
        reading = { processed, total -> "reading $processed / $total" },
        cached = { "$it cached" },
        context = { used, window -> "ctx $used/$window" },
        experts = { "NPU cache $it" },
        window = { slots, widest -> "window $slots/$widest" },
        cacheOnFlash = { "KV $it on flash" },
        cacheTrimmed = { "KV trimmed $it" },
        free = { "$it free" },
        thermal = { "$it °C headroom" },
        lastCall = { tokens, speed -> "last $tokens tok · $speed t/s" },
        firstToken = { "first token $it" },
        npu = { "NPU $it" },
        online = { "online · $it" },
    )

    private val pill = EnginePill(words)

    private val everything = EnginePill.Facts(
        state = LlamaState.ModelReady,
        decode = DecodeMeter.Reading.NONE,
        prefill = null,
        contextSize = 65_536,
        npu = "v81",
        expertHitRate = 0.97,
        windowSlots = 69 to 120,
        pressure = PressureTier.MOE_EXPERT_SHRINK,
        kvOnFlashBytes = 0L,
        kvTrimmedBytes = 0L,
        freeMb = 1_165L,
        thermalHeadroomC = 9.4f,
        lastPromptTokens = 7_189,
        lastGenTokens = 212,
        lastDecodeTps = 14.2,
    )

    /** A call that has read its prompt and is generating: the first token came 1.4 s in. */
    private fun generating(tokens: Int = 40, elapsedMs: Long = 4_200L) = everything.copy(
        decode = DecodeMeter.Reading(
            active = true,
            prefilling = false,
            processed = 7_000,
            total = 7_000,
            cached = 6_900,
            tokens = tokens,
            tokensPerSecond = 14.2,
            firstTokenMs = 1_400L,
            elapsedMs = elapsedMs,
            history = emptyList(),
        ),
    )

    private val roomy: (String) -> Boolean = { true }

    private fun texts(facts: EnginePill.Facts, nowMs: Long = 0L, roomFor: (String) -> Boolean = roomy) =
        pill.line(facts, nowMs, roomFor).parts.map { it.text }

    private fun reading(processed: Int, total: Int, cached: Int, elapsedMs: Long) = DecodeMeter.Reading(
        active = true, prefilling = true, processed = processed, total = total, cached = cached, tokens = 0,
        tokensPerSecond = null, firstTokenMs = null, elapsedMs = elapsedMs, history = List(HISTORY_SECONDS) { 0 },
    )

    @Test
    fun whileThePromptIsReadItsProgressLeadsAndTheRestFollow() {
        val progress = PrefillProgress(processed = 3_200, total = 7_000, cached = 1_900, elapsedMs = 5_000)
        val facts = everything.copy(decode = reading(3_200, 7_000, 1_900, 5_000), prefill = progress)

        assertEquals(Phase.READING, pill.phase(facts))
        // Only what was not cached counts for the speed: 1,300 tokens in 5 s. The prompt in flight counts for the context.
        assertEquals(
            listOf("reading 3.1K / 6.8K", "260.0 t/s", "1.9K cached", "1.1 GB free", "ctx 6.8K/64K"),
            texts(facts),
        )
    }

    @Test
    fun whileGeneratingTheSpeedLeadsAndStays() {
        val facts = generating()

        assertEquals(Phase.GENERATING, pill.phase(facts))
        assertEquals(
            listOf("14.2 t/s", "ctx 6.9K/64K", "NPU cache 97%", "window 69/120", "KV in RAM", "1.1 GB free", "first token 1.4 s", "9 °C headroom"),
            texts(facts),
        )
        // The same call a moment on: the speed is still first, whatever else is known since.
        assertEquals("14.2 t/s", texts(facts, nowMs = 9_000L).first())
    }

    @Test
    fun untilThereIsASpeedThePillSaysSo() {
        val facts = everything.copy(
            decode = DecodeMeter.Reading(
                active = true, prefilling = false, processed = 7_000, total = 7_000, cached = 6_900, tokens = 2,
                tokensPerSecond = null, firstTokenMs = 900L, elapsedMs = 1_000L, history = emptyList(),
            ),
        )
        assertEquals("generating", texts(facts).first())
    }

    @Test
    fun asManyFiguresAsThereIsRoomForNoMore() {
        val facts = generating()
        // Room for the speed and one figure of that length, and not for the next.
        assertEquals(listOf("14.2 t/s", "ctx 6.9K/64K"), texts(facts, roomFor = { it.length <= 24 }))
        // Room for the speed alone.
        assertEquals(listOf("14.2 t/s"), texts(facts, roomFor = { it.length <= 9 }))
        // Nothing was laid out yet: still the figure of the moment.
        assertEquals(listOf("14.2 t/s"), texts(facts, roomFor = { false }))
    }

    @Test
    fun eachFigureHasItsTurn() {
        val facts = generating()
        val turn = Phase.GENERATING.turnMs
        // The line begins where the clock has got to in the list, and goes round it.
        assertEquals(listOf("14.2 t/s", "NPU cache 97%", "window 69/120", "KV in RAM", "1.1 GB free", "first token 1.4 s", "9 °C headroom", "ctx 6.9K/64K"), texts(facts, nowMs = turn))
        assertEquals("window 69/120", texts(facts, nowMs = 2 * turn)[1])
        assertEquals("ctx 6.9K/64K", texts(facts, nowMs = 7 * turn)[1])
        // With room for one, each turn shows the next figure.
        val one = { now: Long -> texts(facts, now, roomFor = { it.length <= 25 })[1] }
        assertEquals("ctx 6.9K/64K", one(0L))
        assertEquals("NPU cache 97%", one(turn))
        assertEquals("window 69/120", one(2 * turn))
    }

    @Test
    fun theWaitForTheFirstTokenIsNewsOnlyWhileTheCallIsYoung() {
        val young = generating(elapsedMs = 12_000L)
        assertTrue(texts(young).contains("first token 1.4 s"))
        // Ten seconds short of the limit: still told.
        assertTrue(texts(generating(elapsedMs = EnginePill.FIRST_TOKEN_FOR_MS + 1_400L - 10_000L)).contains("first token 1.4 s"))
        // At the limit it is history.
        assertFalse(texts(generating(elapsedMs = EnginePill.FIRST_TOKEN_FOR_MS + 1_400L)).contains("first token 1.4 s"))
        // A call still waiting for its first token has none to tell.
        assertFalse(texts(everything.copy(decode = reading(7_000, 7_000, 6_900, 2_000), prefill = PrefillProgress(7_000, 7_000, 6_900, 2_000))).any { it.startsWith("first token") })
    }

    @Test
    fun idleTheLastCallAndTheFiguresThatDoNotMove() {
        assertEquals(Phase.IDLE, pill.phase(everything))
        assertEquals(
            listOf("idle", "ctx 7.2K/64K", "KV in RAM", "NPU cache 97%", "window 69/120", "last 212 tok · 14.2 t/s", "1.1 GB free", "NPU v81", "9 °C headroom"),
            texts(everything),
        )
        // A call in flight counts its own prompt and what it has generated so far.
        assertEquals("ctx 7.0K/64K", texts(generating(tokens = 212)).first { it.startsWith("ctx") })
        // With no last call to tell of, and no NPU behind it, those are left out.
        val bare = everything.copy(lastGenTokens = 0, lastDecodeTps = 0.0, npu = null)
        assertFalse(texts(bare).any { it.startsWith("last") || it.startsWith("NPU v") })
    }

    @Test
    fun theContextCountsThePromptWholeCachedPartIncluded() {
        // The meter's total is the whole prompt; the call generated 40 more.
        assertEquals(7_040, generating().contextUsed)
        // With no call ever counted, the server's own last figures stand.
        assertEquals(7_189 + 212, everything.contextUsed)
    }

    @Test
    fun whereTheKVCacheIsKept() {
        fun cache(kvOnFlashBytes: Long?, pressure: PressureTier, trimmed: Long) =
            texts(everything.copy(kvOnFlashBytes = kvOnFlashBytes, pressure = pressure, kvTrimmedBytes = trimmed)).firstOrNull { it.startsWith("KV") }

        assertEquals("KV 146 MB on flash", cache(146L * 1024 * 1024, PressureTier.KV_FLASH_OFFLOAD, 111L * 1024 * 1024))
        assertEquals("KV trimmed 111 MB", cache(0L, PressureTier.KV_TRIM, 111L * 1024 * 1024))
        assertEquals("KV in RAM", cache(0L, PressureTier.MOE_EXPERT_SHRINK, 111L * 1024 * 1024))
        // Trimmed by nothing is not a trim.
        assertEquals("KV in RAM", cache(0L, PressureTier.KV_TRIM, 0L))
        // What native did not tell is not guessed at.
        assertEquals(null, cache(null, PressureTier.MOE_EXPERT_SHRINK, 0L))
    }

    @Test
    fun whatIsShortIsMarked() {
        val tight = pill.line(everything.copy(freeMb = 664L), 0L, roomy)
        assertEquals("664 MB free", tight.parts.first { it.kind == Kind.FREE }.text)
        assertTrue(tight.parts.first { it.kind == Kind.FREE }.warn)
        assertFalse(pill.line(everything.copy(freeMb = 1_165L), 0L, roomy).parts.first { it.kind == Kind.FREE }.warn)

        val hot = pill.line(everything.copy(thermalHeadroomC = 1.5f), 0L, roomy)
        assertEquals("2 °C headroom", hot.parts.first { it.kind == Kind.THERMAL }.text)
        assertTrue(hot.parts.first { it.kind == Kind.THERMAL }.warn)
        assertFalse(pill.line(everything, 0L, roomy).parts.first { it.kind == Kind.THERMAL }.warn)
        // A phone past its limit is told as it is.
        assertEquals("-1 °C headroom", pill.line(everything.copy(thermalHeadroomC = -1.2f), 0L, roomy).parts.first { it.kind == Kind.THERMAL }.text)
    }

    @Test
    fun theEngineStatesEachHaveTheirFigure() {
        fun state(state: LlamaState) = pill.phase(everything.copy(state = state))
        assertEquals(Phase.LOADING, state(LlamaState.LoadingModel))
        assertEquals(Phase.LOADING, state(LlamaState.Initializing))
        assertEquals(Phase.UNLOADING, state(LlamaState.UnloadingModel))
        assertEquals(Phase.IDLE, state(LlamaState.ModelReady))
        assertEquals(Phase.IDLE, state(LlamaState.Initialized))
        assertEquals(Phase.IDLE, state(LlamaState.Uninitialized))
        // Generating on the engine's older path, which the meter does not see.
        assertEquals(Phase.GENERATING, state(LlamaState.Generating))
        assertEquals(Phase.GENERATING, state(LlamaState.ProcessingUserPrompt))
        assertEquals(Phase.GENERATING, state(LlamaState.ProcessingSystemPrompt))
        assertEquals(Phase.GENERATING, state(LlamaState.PrefillingImage))

        val failed = everything.copy(state = LlamaState.Error(IllegalStateException("refused")))
        assertEquals(Phase.ERROR, pill.phase(failed))
        val line = pill.line(failed, 0L, roomy)
        assertEquals(listOf("error", "ctx 7.2K/64K", "KV in RAM", "1.1 GB free"), line.parts.map { it.text })
        assertTrue(line.parts.first().warn)
        // A call in flight outranks the states it passes through.
        assertEquals(Phase.GENERATING, pill.phase(generating().copy(state = LlamaState.Error(IllegalStateException("old")))))
        assertEquals(Phase.READING, pill.phase(generating().copy(state = LlamaState.LoadingModel, prefill = PrefillProgress(10, 100))))
    }

    @Test
    fun loadingAndUnloadingSayLittle() {
        val loading = everything.copy(state = LlamaState.LoadingModel)
        assertEquals(listOf("loading", "1.1 GB free", "9 °C headroom"), texts(loading))
        assertEquals(listOf("unloading"), texts(everything.copy(state = LlamaState.UnloadingModel)))
    }

    @Test
    fun nothingKnownYetStillTellsTheMoment() {
        val bare = EnginePill.Facts(state = LlamaState.ModelReady, decode = generating().decode, prefill = null)
        // The meter's own figures need no reading: the speed, and the wait for the first token.
        assertEquals(listOf("14.2 t/s", "first token 1.4 s"), texts(bare))
        assertEquals(listOf("idle"), texts(bare.copy(decode = DecodeMeter.Reading.NONE)))
        // A context of no size is no context.
        assertEquals(listOf("idle"), texts(everything.copy(contextSize = 0, kvOnFlashBytes = null, expertHitRate = null, windowSlots = null, freeMb = null, thermalHeadroomC = null, lastGenTokens = 0, npu = null)))
    }

    @Test
    fun theDashboardReadingIsTakenAsItIs() {
        val nothing = EnginePill.Facts.of(LlamaState.ModelReady, DecodeMeter.Reading.NONE, null, null)
        assertEquals(0, nothing.contextSize)
        assertEquals(null, nothing.npu)
        assertEquals(null, nothing.kvOnFlashBytes)

        val snapshot = EngineTelemetry.Reading(
            atMs = 0L,
            state = LlamaState.ModelReady,
            model = LoadedModel(
                id = "qwen4-35b-a3b-q2k", name = "Qwen4-35B-A3B", quant = "Q2_K", backend = "Hexagon NPU (v81)",
                directory = "/models/qwen4-35b-a3b-q2k", weights = null, vision = null, experts = null,
                contextSize = 65_536, requestedContextSize = 65_536, elasticResize = null, memoryBudgetMb = null, kvPaged = true,
            ),
            prefill = null,
            decode = DecodeMeter.Reading.NONE,
            moe = MoeWindowStats(
                ready = true, uniqueExperts = 1_000L, missExperts = 30L, moeSlotsCur = 69, moeSlotsMax = 120,
                pressureTier = 2, kvOffloadedBytes = 146L * 1024 * 1024, kvTrimmedBytes = 111L * 1024 * 1024,
            ),
            api = LocalApiTelemetrySnapshot(ready = true, lastPromptTokens = 7_189, lastGenTokens = 212, lastDecodeTps = 14.2, memAvailableMb = 664),
            kvStore = ModelPrefsStore.KvSnapshotStats(totalBytes = 0L, maxBytes = 0L, entryCount = 0, maxEntries = 0),
            snapshots = emptyList(),
            snapshotDirectory = "/kv",
            // As `EngineTelemetry.read()` leaves it: the phone's free memory is the server's figure.
            memory = MemoryUse(availableMb = 664L, pssMb = 9_000L, javaHeapMb = 50L, nativeHeapMb = 300L),
            thermalHeadroomC = 1.5f,
        )
        val facts = EnginePill.Facts.of(LlamaState.ModelReady, DecodeMeter.Reading.NONE, null, snapshot)
        assertEquals(65_536, facts.contextSize)
        assertEquals("v81", facts.npu)
        assertEquals(0.97, facts.expertHitRate!!, 1e-9)
        assertEquals(69 to 120, facts.windowSlots)
        assertEquals(PressureTier.KV_FLASH_OFFLOAD, facts.pressure)
        assertEquals(146L * 1024 * 1024, facts.kvOnFlashBytes)
        assertEquals(664L, facts.freeMb)
        assertEquals(1.5f, facts.thermalHeadroomC)
        assertEquals(212, facts.lastGenTokens)
        assertEquals(
            listOf("idle", "ctx 7.2K/64K", "KV 146 MB on flash", "NPU cache 97%", "window 69/120", "last 212 tok · 14.2 t/s", "664 MB free", "NPU v81", "2 °C headroom"),
            texts(facts),
        )
        // Three of those are marked: the phone is short of memory and close to its heat, and... the cache is not: being on flash is its normal place.
        assertEquals(listOf(Kind.FREE, Kind.THERMAL), pill.line(facts, 0L, roomy).parts.filter { it.warn }.map { it.kind })

        // Another backend has no NPU version to give.
        val cpu = snapshot.copy(model = snapshot.model?.copy(backend = "CPU"))
        assertEquals(null, EnginePill.Facts.of(LlamaState.ModelReady, DecodeMeter.Reading.NONE, null, cpu).npu)
        // What native has not answered for is not taken from it.
        assertEquals(null, EnginePill.Facts.of(LlamaState.ModelReady, DecodeMeter.Reading.NONE, null, snapshot.copy(moe = snapshot.moe?.copy(ready = false))).expertHitRate)
        assertEquals(null, EnginePill.Facts.of(LlamaState.ModelReady, DecodeMeter.Reading.NONE, null, snapshot.copy(moe = snapshot.moe?.copy(moeSlotsMax = 0))).windowSlots)
    }

    @Test
    fun theLineIsItsPartsJoined() {
        assertEquals("14.2 t/s · ctx 6.9K/64K", pill.line(generating(), 0L) { it.length <= 24 }.text)
    }

    /** The online model's side of a reading: its stream as its meter reads it, and the call it ended last. */
    private fun onlineFacts(active: Boolean, speed: Double? = null, firstTokenMs: Long? = 900L) = OnlineFacts(
        settings = OnlineSettings(model = "deepseek-flash", contextWindow = 131_072),
        route = ChatRoute.ONLINE,
        decode = if (!active) {
            DecodeMeter.Reading.NONE
        } else {
            DecodeMeter.Reading(
                active = true, prefilling = false, processed = 0, total = 0, cached = 0, tokens = 120,
                tokensPerSecond = speed, firstTokenMs = firstTokenMs, elapsedMs = 4_000L, history = emptyList(),
            )
        },
        // 512 tokens in the 11.2 s after its first: 45.7 t/s.
        last = CallRecord(
            model = ModelRef.online("deepseek-flash"), atMs = 0L, durationMs = 12_000L, firstTokenMs = 800L,
            promptTokens = 5_000, completionTokens = 512, cachedTokens = 4_096, reasoningTokens = 100, ok = true,
        ),
    )

    private fun onlineSnapshot(online: OnlineFacts) = EngineTelemetry.Reading(
        atMs = 0L,
        state = LlamaState.Uninitialized,
        model = null,
        prefill = null,
        decode = DecodeMeter.Reading.NONE,
        moe = null,
        api = LocalApiTelemetrySnapshot(ready = false),
        kvStore = ModelPrefsStore.KvSnapshotStats(totalBytes = 0L, maxBytes = 0L, entryCount = 0, maxEntries = 0),
        snapshots = emptyList(),
        snapshotDirectory = "/kv",
        memory = MemoryUse(availableMb = null, pssMb = null, javaHeapMb = 0L, nativeHeapMb = 0L),
        online = online,
    )

    @Test
    fun aChatOnTheOnlineModelIsShownByItsOwnFigures() {
        val idle = EnginePill.Facts.of(LlamaState.Uninitialized, DecodeMeter.Reading.NONE, null, onlineSnapshot(onlineFacts(active = false)))
        // The phone has nothing to say here: no engine state, no NPU, no KV cache. The last call's prompt and answer are the context.
        assertEquals(
            listOf("idle", "online · deepseek-flash", "ctx 5.4K/128K", "last 512 tok · 45.7 t/s", "4.0K cached"),
            texts(idle),
        )
        assertEquals(null, idle.npu)
        assertEquals(null, idle.kvOnFlashBytes)

        // Answering: the speed leads, and what has come of the answer is added to the prompt in flight.
        val stream = EnginePill.Facts.of(
            LlamaState.Uninitialized, DecodeMeter.Reading.NONE, null, onlineSnapshot(onlineFacts(active = true, speed = 38.2)),
        )
        assertEquals(Phase.GENERATING, pill.phase(stream))
        assertEquals(listOf("38.2 t/s", "online · deepseek-flash", "ctx 5.5K/128K", "first token 0.9 s"), texts(stream))

        // Waiting for its first token, and after the wait stopped being news.
        val waiting = onlineFacts(active = true, firstTokenMs = null)
        assertEquals(listOf("generating", "online · deepseek-flash", "ctx 5.5K/128K"), texts(EnginePill.Facts.of(LlamaState.ModelReady, DecodeMeter.Reading.NONE, null, onlineSnapshot(waiting))))
        // A failed call has no speed to tell of.
        val failed = onlineFacts(active = false).let { it.copy(last = it.last?.copy(ok = false, completionTokens = 0)) }
        assertFalse(texts(EnginePill.Facts.of(LlamaState.ModelReady, DecodeMeter.Reading.NONE, null, onlineSnapshot(failed))).any { it.startsWith("last") })
    }

    @Test
    fun theOnlineFiguresYieldToThePhoneAnsweringInItsPlace() {
        // The online model failed and the phone is generating: the engine's figures are shown, as for any call of the phone's.
        val both = onlineSnapshot(onlineFacts(active = true, speed = 38.2))
        assertEquals(null, EnginePill.Facts.of(LlamaState.ModelReady, generating().decode, null, both).online)
        assertEquals("14.2 t/s", texts(EnginePill.Facts.of(LlamaState.ModelReady, generating().decode, null, both)).first())
        // But a phone idle between its calls does not hide the online model's stream.
        assertEquals("deepseek-flash", EnginePill.Facts.of(LlamaState.ModelReady, DecodeMeter.Reading.NONE, null, both).online?.settings?.model)

        // A chat that stays on the phone is not shown by the online model's figures, key or no key.
        val offRoute = onlineSnapshot(onlineFacts(active = true, speed = 38.2).copy(route = ChatRoute.ON_DEVICE))
        assertEquals(null, EnginePill.Facts.of(LlamaState.ModelReady, DecodeMeter.Reading.NONE, null, offRoute).online)
    }

    @Test
    fun theStageIsGivenEveryFigureHoweverNarrowThePillIs() {
        // While generating, the pill leaves out the last call and the NPU; the stage has room for them.
        assertEquals(
            listOf(
                "14.2 t/s", "ctx 6.9K/64K", "NPU cache 97%", "window 69/120", "KV in RAM", "first token 1.4 s",
                "last 212 tok · 14.2 t/s", "NPU v81", "1.1 GB free", "9 °C headroom",
            ),
            pill.figures(generating()).map { it.text },
        )
        // Reading the prompt adds its speed and what was cached; the wait for the first token has not begun.
        val progress = PrefillProgress(processed = 3_200, total = 7_000, cached = 1_900, elapsedMs = 5_000)
        assertEquals(
            listOf(
                "reading 3.1K / 6.8K", "260.0 t/s", "ctx 6.8K/64K", "1.9K cached", "NPU cache 97%", "window 69/120", "KV in RAM",
                "last 212 tok · 14.2 t/s", "NPU v81", "1.1 GB free", "9 °C headroom",
            ),
            pill.figures(everything.copy(decode = reading(3_200, 7_000, 1_900, 5_000), prefill = progress)).map { it.text },
        )
        // Each figure once, and the marks are kept for the stage to colour them.
        val all = pill.figures(everything.copy(freeMb = 664L, thermalHeadroomC = 9.4f))
        assertEquals(all.size, all.map { it.kind }.toSet().size)
        assertEquals(listOf(Kind.FREE), all.filter { it.warn }.map { it.kind })
        // Nothing known still has the figure of the moment, and then nothing.
        assertEquals(listOf("idle"), pill.figures(EnginePill.Facts(state = LlamaState.ModelReady, decode = DecodeMeter.Reading.NONE, prefill = null)).map { it.text })
    }

    @Test
    fun aCallsSpeedIsCountedFromItsFirstToken() {
        assertEquals(45.7142857, onlineFacts(active = false).last?.tokensPerSecond!!, 1e-6)
        // Without a first token, or without time after it, there is no speed.
        assertEquals(null, onlineFacts(active = false).last?.copy(firstTokenMs = null)?.tokensPerSecond)
        assertEquals(null, onlineFacts(active = false).last?.copy(durationMs = 800L)?.tokensPerSecond)
        assertEquals(null, onlineFacts(active = false).last?.copy(completionTokens = 0)?.tokensPerSecond)
    }
}
