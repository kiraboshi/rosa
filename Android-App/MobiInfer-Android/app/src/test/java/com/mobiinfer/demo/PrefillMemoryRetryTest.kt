package com.mobiinfer.demo

import com.mobiinfer.demo.LocalServerChatClient.LocalServerHttpException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException

/** A turn tried once more when the phone ran short of memory for its prefill, and in no other case. */
class PrefillMemoryRetryTest {

    private class Ledger {
        val events = ArrayList<String>()
        var attempts = 0

        fun reset() {
            events.clear()
            attempts = 0
        }
    }

    private fun shortage(layer: Int) = LocalServerHttpException(
        503,
        """{"error":{"code":503,"message":"Shared MoE prefill pool could not allocate or map the buffer for layer $layer, group 0 (requested 147 expert slots). Memory safety limit reached: 663 MiB available, 694 MiB reserved, 32 MiB per chunk (rounded up). Free memory or shorten the prompt, then retry."}}""",
    )

    private fun retry(ledger: Ledger) = PrefillMemoryRetry(
        release = { ledger.events += "release" },
        wait = { ledger.events += "wait" },
    )

    @Test
    fun aTurnRefusedForWantOfMemoryIsMadeAgainAfterTheAppLetsGo() = runBlocking {
        val ledger = Ledger()
        val answer = retry(ledger).attempt {
            ledger.attempts++
            if (ledger.attempts == 1) throw shortage(0)
            "the answer"
        }

        assertEquals("the answer", answer)
        // Let go first, then give the system its moment, then ask again.
        assertEquals(listOf("release", "wait"), ledger.events)
        assertEquals(2, ledger.attempts)
    }

    @Test
    fun itIsMadeAgainOnceOnly() = runBlocking {
        val ledger = Ledger()
        val second = shortage(0)
        try {
            retry(ledger).attempt {
                ledger.attempts++
                throw if (ledger.attempts == 1) shortage(0) else second
            }
            fail("the second refusal is the caller's")
        } catch (e: LocalServerHttpException) {
            assertSame(second, e)
        }
        assertEquals(2, ledger.attempts)
        assertEquals(listOf("release", "wait"), ledger.events)
    }

    @Test
    fun aTurnThatHasShownSomethingIsNeverMadeAgain() = runBlocking {
        val ledger = Ledger()
        val refused = shortage(0)
        try {
            val retry = retry(ledger)
            retry.attempt {
                ledger.attempts++
                retry.showing()
                throw refused
            }
            fail("a turn half shown cannot be shown again from its start")
        } catch (e: LocalServerHttpException) {
            assertSame(refused, e)
        }
        assertEquals(1, ledger.attempts)
        assertTrue(ledger.events.isEmpty())
    }

    @Test
    fun anyOtherFailureIsTheCallersAtOnce() = runBlocking {
        val ledger = Ledger()
        val others = listOf(
            LocalServerHttpException(503, """{"error":{"code":503,"message":"Model is loading"}}"""),
            LocalServerHttpException(500, """{"error":{"code":500,"message":"Shared MoE prefill pool could not allocate"}}"""),
            LocalServerHttpException(400, """{"error":{"code":400,"message":"Context size has been exceeded."}}"""),
            IOException("connection reset"),
        )
        for (problem in others) {
            ledger.reset()
            try {
                retry(ledger).attempt {
                    ledger.attempts++
                    throw problem
                }
                fail("should have thrown $problem")
            } catch (e: Exception) {
                assertSame(problem, e)
            }
            assertEquals(problem.message, 1, ledger.attempts)
            assertTrue(problem.message, ledger.events.isEmpty())
        }
    }

    @Test
    fun aStoppedTurnIsLeftStopped() = runBlocking {
        val ledger = Ledger()
        try {
            retry(ledger).attempt {
                ledger.attempts++
                throw CancellationException("Generation cancelled")
            }
            fail("should have been cancelled")
        } catch (e: CancellationException) {
            assertEquals("Generation cancelled", e.message)
        }
        assertEquals(1, ledger.attempts)
        assertTrue(ledger.events.isEmpty())
    }

    @Test
    fun lettingGoThatFailsDoesNotKeepTheTurnFromBeingTriedAgain() = runBlocking {
        val ledger = Ledger()
        val answer = PrefillMemoryRetry(
            release = {
                ledger.events += "release"
                throw IllegalStateException("the WebView was let go of already")
            },
            wait = { ledger.events += "wait" },
        ).attempt {
            ledger.attempts++
            if (ledger.attempts == 1) throw shortage(0)
            "still answered"
        }

        assertEquals("still answered", answer)
        assertEquals(2, ledger.attempts)
    }
}
