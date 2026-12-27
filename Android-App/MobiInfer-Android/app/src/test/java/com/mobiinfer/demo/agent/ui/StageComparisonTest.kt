package com.mobiinfer.demo.agent.ui

import com.mobiinfer.demo.agent.ui.StageComparison.Action
import com.mobiinfer.demo.agent.ui.StageComparison.Route
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class StageComparisonTest {
    private val answer = "Early costs £10. Late costs £8."
    private val output = "Early | costs £10\nLate | costs £8"

    @Test fun eachActionHasItsOwnPermissionAndRoute() = runBlocking {
        for (create in listOf(true, false)) for (update in listOf(true, false)) {
            var grants = 0
            val model = StageComparison(
                { if (it == Action.CREATE) create else update }, { grants++; true },
                { assertEquals(answer, it); output }, { assertEquals(answer, it); output },
            )
            for ((action, enabled) in listOf(Action.CREATE to create, Action.UPDATE to update)) {
                val result = model.generate(action, "<think>private</think>$answer")
                assertEquals(if (enabled) Route.ONLINE else Route.LOCAL, result?.route)
                assertEquals(listOf("Early", "Late"), result?.options?.map { it.title })
            }
            assertEquals(listOf(create, update).count { it }, grants)
        }
    }

    @Test fun decliningOrDisablingWhileAskedNeverCallsOnline() = runBlocking {
        for (allow in listOf(true, false)) {
            var enabled = true
            var sent = false
            val model = StageComparison({ enabled }, { enabled = false; allow }, { sent = true; output }, { output })
            assertEquals(Route.LOCAL_FALLBACK, model.generate(Action.CREATE, answer)?.route)
            assertFalse(sent)
        }
    }

    @Test fun onlineErrorsAndInvalidRowsFallBackOnce() = runBlocking {
        var attempts = 0
        val generator = StageComparison({ true }, { true }, {
            if (++attempts == 1) error("network")
            "Invented | costs £3\nEarly | costs £10"
        }, { output })
        for (action in Action.entries) assertEquals(Route.LOCAL_FALLBACK, generator.generate(action, answer)?.route)
        assertEquals(2, attempts)
    }

    @Test fun rejectsInvalidIncompleteDuplicateOrExecutableContent() {
        for (bad in listOf("", "NONE", "Late | costs £8", "$output\n$output", "$output\n$output\n$output",
            "Early | costs £11\nLate | costs £8", "Early | costs £10\nearly | costs £8",
            "<b>Early</b> | costs £10\nLate | costs £8", "/clear | costs £10\nLate | costs £8")) {
            assertNull(bad, StageComparison.parse(bad, "$answer /clear <b>Early</b>"))
        }
        assertNull(StageComparison.excerpt("<think>$answer"))
        assertNull(StageComparison.parse("Early | £8\nLate | £10", answer))
        assertNull(StageComparison.excerpt("   "))
        assertEquals("x".repeat(2400), StageComparison.excerpt("hidden " + "x".repeat(2400)))
    }

    @Test fun associatesFaresWithTheDescriptiveMentionAfterAnIntroduction() {
        val intro = "You could take Train or Bus. Train costs £10. Bus costs £5."
        val rows = StageComparison.parse("Train | costs £10\nBus | costs £5", intro)
        assertEquals(listOf("costs £10", "costs £5"), rows?.map { it.detail })
        assertNull(StageComparison.parse("Train | costs £5\nBus | costs £10", intro))
    }

    @Test fun cancellationDoesNotStartAnotherModel() {
        var local = false
        val model = StageComparison({ true }, { true }, { throw CancellationException() }, { local = true; output })
        assertThrows(CancellationException::class.java) { runBlocking { model.generate(Action.UPDATE, answer) } }
        assertFalse(local)
    }
}
