package com.mobiinfer.demo.monitor

import com.mobiinfer.demo.LocalServerChatClient.ServerTimings
import com.mobiinfer.demo.LocalServerChatClient.ServerUsage
import com.mobiinfer.demo.LocalServerChatClient.StreamEvent
import com.mobiinfer.demo.monitor.DecodeMeter.Companion.HISTORY_SECONDS
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The clock is a variable the tests move, so rates come out exact. */
class DecodeMeterTest {

    private var now = 0L
    private val meter = DecodeMeter { now }

    @Test
    fun beforeAnyCall() {
        val reading = meter.reading()
        assertFalse(reading.active)
        assertFalse(reading.prefilling)
        assertEquals(0, reading.tokens)
        assertNull(reading.tokensPerSecond)
        assertNull(reading.firstTokenMs)
        // No call ever began, so no time has passed in one.
        assertEquals(0L, reading.elapsedMs)
        assertEquals(HISTORY_SECONDS, reading.history.size)
        assertTrue(reading.history.all { it == 0 })
    }

    @Test
    fun thePromptIsBeingRead() {
        now = 1_000L
        meter.requestStarted()
        now = 4_000L
        meter.onEvent(StreamEvent.PrefillProgress(processed = 2100, total = 7000, cache = 1900, timeMs = 3000))
        val reading = meter.reading()
        assertTrue(reading.active)
        assertTrue(reading.prefilling)
        assertEquals(2100, reading.processed)
        assertEquals(7000, reading.total)
        assertEquals(1900, reading.cached)
        assertEquals(0, reading.tokens)
        assertNull(reading.firstTokenMs)
        assertEquals(3_000L, reading.elapsedMs)
    }

    @Test
    fun whatWasAlreadyCachedStaysKnownWithThePrompt() {
        meter.requestStarted()
        meter.onEvent(StreamEvent.PrefillProgress(processed = 1900, total = 7000, cache = 1900))
        meter.token()
        // Kept after the reading of the prompt is over, while the dashboard counts the context.
        assertEquals(1900, meter.reading().cached)
        assertEquals(7000, meter.reading().total)
        meter.finished()
        assertEquals(1900, meter.reading().cached)
        // A progress note with no total changes nothing.
        meter.onEvent(StreamEvent.PrefillProgress(processed = 50, total = 0, cache = 50))
        assertEquals(1900, meter.reading().cached)
        meter.requestStarted()
        assertEquals(0, meter.reading().cached)
    }

    @Test
    fun theFirstTokenAndTheLiveRate() {
        now = 10_000L
        meter.requestStarted()
        now = 13_000L
        meter.token()
        // Fourteen more in the 1.4 s after it.
        repeat(14) {
            now += 100L
            meter.token()
        }
        val reading = meter.reading()
        assertFalse(reading.prefilling)
        assertEquals(15, reading.tokens)
        assertEquals(3_000L, reading.firstTokenMs)
        // Over the time since the first token, 1.4 s.
        assertEquals(15.0 * 1000.0 / 1400.0, reading.tokensPerSecond!!, 1e-9)
    }

    @Test
    fun tooSoonAfterTheFirstTokenForARate() {
        now = 0L
        meter.requestStarted()
        now = 500L
        meter.token()
        now = 700L
        meter.token()
        // 200 ms after the first token is under the least a rate needs.
        assertNull(meter.reading().tokensPerSecond)
        now = 1_000L
        // Both tokens lie in the 500 ms since the first.
        assertEquals(4.0, meter.reading().tokensPerSecond!!, 1e-9)
    }

    @Test
    fun theRateIsTakenOverTheLastSecondsOnly() {
        now = 0L
        meter.requestStarted()
        // A burst of 60 right away.
        repeat(60) { meter.token() }
        now = DecodeMeter.RATE_WINDOW_MS + 1_000L
        // Nothing in the last three seconds: the rate has fallen to nothing.
        assertEquals(0.0, meter.reading().tokensPerSecond!!, 1e-6)
        now += 1_000L
        meter.token()
        // One token in the last three seconds' worth of window... which is at most the time since the first token.
        val reading = meter.reading()
        assertEquals(61, reading.tokens)
        assertEquals(1_000.0 / DecodeMeter.RATE_WINDOW_MS, reading.tokensPerSecond!!, 1e-6)
    }

    @Test
    fun onceTheCallHasFinishedTheServersCountStands() {
        now = 0L
        meter.requestStarted()
        repeat(12) {
            now += 100L
            meter.token()
        }
        meter.onEvent(
            StreamEvent.Completed(
                finishReason = "stop",
                timings = ServerTimings(predictedN = 14),
                usage = ServerUsage(promptTokens = 7021, completionTokens = 14, totalTokens = 7035, cachedTokens = 1900),
            ),
        )
        now = 99_000L
        val reading = meter.reading()
        assertFalse(reading.active)
        assertEquals(14, reading.tokens)
        assertNull(reading.tokensPerSecond)
        // The clock of the call stopped when it ended.
        assertEquals(1_200L, reading.elapsedMs)
    }

    @Test
    fun aCallWithoutAFinalCountKeepsItsOwn() {
        now = 0L
        meter.requestStarted()
        repeat(3) {
            now += 100L
            meter.token()
        }
        meter.finished()
        assertEquals(3, meter.reading().tokens)
        assertFalse(meter.reading().active)
    }

    @Test
    fun whatACallCutShortHadDoneStillCounts() {
        now = 0L
        meter.requestStarted()
        repeat(5) {
            now += 100L
            meter.token()
        }
        meter.failed()
        val reading = meter.reading()
        assertFalse(reading.active)
        assertEquals(5, reading.tokens)
        assertEquals(500L, reading.elapsedMs)
    }

    @Test
    fun eachKindOfDeltaIsAToken() {
        now = 0L
        meter.requestStarted()
        meter.onEvent(StreamEvent.ReasoningDelta("th"))
        meter.onEvent(StreamEvent.ContentDelta("in"))
        meter.onEvent(StreamEvent.ToolCallDelta(index = 0, argumentsDelta = "{"))
        assertEquals(3, meter.reading().tokens)
        // A progress note is not one, and one with no total changes nothing.
        meter.onEvent(StreamEvent.PrefillProgress(processed = 50, total = 100))
        meter.onEvent(StreamEvent.PrefillProgress(processed = 0, total = 0))
        assertEquals(3, meter.reading().tokens)
        assertEquals(50, meter.reading().processed)
        assertEquals(100, meter.reading().total)
    }

    @Test
    fun aNewCallStartsFromNothing() {
        now = 60_000L
        meter.requestStarted()
        repeat(20) { meter.token() }
        meter.finished()
        now = 70_000L
        meter.requestStarted()
        val reading = meter.reading()
        assertEquals(0, reading.tokens)
        assertEquals(0, reading.processed)
        assertEquals(0, reading.total)
        assertTrue(reading.prefilling)
        // The last call's tokens are not this one's rate.
        assertNull(reading.tokensPerSecond)
    }

    @Test
    fun tokensOutsideACallAreNotCounted() {
        meter.token()
        assertEquals(0, meter.reading().tokens)
        // Ending what never began does not start its clock either.
        meter.finished()
        assertEquals(0L, meter.reading().elapsedMs)
    }

    @Test
    fun eachOfTheLastSixtySeconds() {
        now = 600_000L
        meter.requestStarted()
        repeat(3) {
            now += 100L
            meter.token()
        }
        now = 601_050L
        repeat(2) { meter.token() }
        now = 604_900L
        meter.token()
        val history = meter.reading().history
        assertEquals(HISTORY_SECONDS, history.size)
        // Oldest first: the second that began at 600 s, then 601 s, two empty, then 604 s.
        assertEquals(3, history[HISTORY_SECONDS - 5])
        assertEquals(2, history[HISTORY_SECONDS - 4])
        assertEquals(0, history[HISTORY_SECONDS - 3])
        assertEquals(0, history[HISTORY_SECONDS - 2])
        assertEquals(1, history[HISTORY_SECONDS - 1])
        assertEquals(6, history.sum())
    }

    @Test
    fun tokensOlderThanTheHistoryAreLetGo() {
        now = 0L
        meter.requestStarted()
        repeat(5) { meter.token() }
        now = (HISTORY_SECONDS + 10L) * 1000L
        val reading = meter.reading()
        // The count of the call stays; the per-second picture has moved past them.
        assertEquals(5, reading.tokens)
        assertEquals(0, reading.history.sum())
        assertNotNull(reading.firstTokenMs)
    }
}
