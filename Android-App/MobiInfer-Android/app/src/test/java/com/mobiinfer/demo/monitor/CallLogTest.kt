package com.mobiinfer.demo.monitor

import com.mobiinfer.demo.LocalServerChatClient.ServerUsage
import com.mobiinfer.demo.LocalServerChatClient.StreamEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** The calls both models took, kept in order and across restarts. */
class CallLogTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val onPhone = ModelRef.onDevice("qwen4-35b-a3b")

    private val online = ModelRef.online("deepseek-flash")

    /** A clock that only moves when told. */
    private class Clock(var nowMs: Long = 1_700_000_400_000L) {
        var nanoMs: Long = 0L
        fun advance(ms: Long) {
            nowMs += ms
            nanoMs += ms
        }
    }

    private class Call(
        val model: ModelRef,
        val atMs: Long,
        val ok: Boolean = true,
        val fellBack: Boolean = false,
        val promptTokens: Int = 0,
        val completionTokens: Int = 0,
    )

    private fun CallLog.note(call: Call) = record(
        CallRecord(call.model, call.atMs, durationMs = 1_000L, firstTokenMs = 100L, promptTokens = call.promptTokens, completionTokens = call.completionTokens, ok = call.ok, fellBack = call.fellBack),
    )

    @Test
    fun theNewestIsFirst() {
        val log = CallLog()
        log.note(Call(onPhone, atMs = 1L))
        log.note(Call(online, atMs = 2L))
        log.note(Call(onPhone, atMs = 3L))

        assertEquals(listOf(3L, 2L, 1L), log.recent().map { it.atMs })
        assertEquals(listOf(3L, 2L), log.recent(2).map { it.atMs })
        assertEquals(3L, log.latest.value!!.atMs)
    }

    @Test
    fun onlyTheLastTwoHundredAreKept() {
        val log = CallLog()
        for (at in 1L..(CallLog.MAX_RECORDS + 5L)) log.note(Call(onPhone, at))

        val kept = log.recent()
        assertEquals(CallLog.MAX_RECORDS, kept.size)
        // The oldest five are gone, the newest is last asked for first.
        assertEquals(6L, kept.last().atMs)
        assertEquals(CallLog.MAX_RECORDS + 5L, kept.first().atMs)
    }

    @Test
    fun theCallsSurviveARestart() {
        val file = File(tempFolder.root, CallLog.FILE_NAME)
        val clock = Clock()
        CallLog(file, clock = { clock.nowMs }).apply {
            // The online model failed, and the phone stood in.
            note(Call(online, atMs = clock.nowMs, ok = false))
            note(Call(onPhone, atMs = clock.nowMs + 1, promptTokens = 7_000, completionTokens = 212))
            markFellBack()
        }

        val reloaded = CallLog(file).recent()
        assertEquals(listOf(ModelKind.ON_DEVICE, ModelKind.ONLINE), reloaded.map { it.model.kind })
        val stoodIn = reloaded[0]
        assertEquals(onPhone, stoodIn.model)
        assertEquals(7_000, stoodIn.promptTokens)
        assertEquals(212, stoodIn.completionTokens)
        assertTrue(stoodIn.fellBack)
        assertTrue(reloaded[1].ok.not())
        // The newest is still the one the log tells of first.
        assertEquals(stoodIn, CallLog(file).latest.value)
    }

    @Test
    fun theFileHoldsWhatIsKeptOnceItHoldsTwiceAsMuch() {
        val file = File(tempFolder.root, CallLog.FILE_NAME)
        val log = CallLog(file)
        for (at in 1L..(CallLog.MAX_RECORDS * 2L + 1L)) log.note(Call(onPhone, at))

        assertEquals(CallLog.MAX_RECORDS, file.readLines().size)
        assertEquals(file.readLines().size, log.recent().size)
        // A line is small and says which model took the call.
        val first = file.readLines().first()
        assertTrue(first, first.startsWith("""{"kind":"ON_DEVICE","id":"qwen4-35b-a3b","at":"""))
    }

    @Test
    fun thePhoneCallThatStoodInIsMarked() {
        val log = CallLog()
        log.note(Call(online, atMs = 1L, ok = false))
        log.note(Call(onPhone, atMs = 2L))
        log.markFellBack()

        assertTrue(log.recent().first().fellBack)
        assertTrue(log.latest.value!!.fellBack)
        // Nothing else is touched.
        assertTrue(log.recent()[1].fellBack.not())
    }

    @Test
    fun whenTheNewestIsNotThePhonesNothingIsMarked() {
        val log = CallLog()
        log.note(Call(onPhone, atMs = 1L))
        log.note(Call(online, atMs = 2L))
        log.markFellBack()

        assertTrue(log.recent().none { it.fellBack })

        // Nor in a log that is empty.
        CallLog().markFellBack()
    }

    @Test
    fun theDayIsCountedFromMidnight() {
        val clock = Clock()
        val log = CallLog(clock = { clock.nowMs })
        log.note(Call(onPhone, atMs = clock.nowMs - 25L * 60L * 60L * 1000L))
        assertEquals(0, log.today().size)
        log.note(Call(online, atMs = clock.nowMs))
        log.note(Call(onPhone, atMs = clock.nowMs))
        // As they happened, the oldest first.
        assertEquals(listOf(ModelKind.ONLINE, ModelKind.ON_DEVICE), log.today().map { it.model.kind })
        // At another time, another day.
        clock.advance(48L * 60L * 60L * 1000L)
        assertEquals(0, log.today().size)
    }

    @Test
    fun aCallIsTimedFromItsEvents() {
        val clock = Clock()
        val log = CallLog(clock = { clock.nowMs }, nano = { clock.nanoMs * 1_000_000L })
        val timing = log.time(online)
        clock.advance(800L)
        timing.onEvent(StreamEvent.ReasoningDelta("thinking"))
        clock.advance(400L)
        timing.onEvent(StreamEvent.ContentDelta("Hi"))
        clock.advance(10_800L)
        timing.finished(ServerUsage(promptTokens = 1_200, completionTokens = 512, totalTokens = 1_712, cachedTokens = 1_024, reasoningTokens = 30))

        val call = log.recent().single()
        assertEquals(online, call.model)
        // From the request to its first token, reasoning included, and to the end.
        assertEquals(800L, call.firstTokenMs)
        assertEquals(12_000L, call.durationMs)
        assertEquals(512, call.completionTokens)
        assertEquals(1_024, call.cachedTokens)
        assertEquals(30, call.reasoningTokens)
        // The speed of the answer once it started: 512 tokens in the 11.2 s after the first.
        assertEquals(45.7142857, call.tokensPerSecond!!, 1e-6)
    }

    @Test
    fun aCallThatFailedHasNoTokensAndNoSpeed() {
        val clock = Clock()
        val log = CallLog(clock = { clock.nowMs }, nano = { clock.nanoMs * 1_000_000L })
        val timing = log.time(online)
        clock.advance(2_500L)
        timing.failed()

        val call = log.recent().single()
        assertTrue(call.ok.not())
        assertEquals(2_500L, call.durationMs)
        assertNull(call.firstTokenMs)
        assertNull(call.tokensPerSecond)
        assertEquals(0, call.completionTokens)
    }
}
