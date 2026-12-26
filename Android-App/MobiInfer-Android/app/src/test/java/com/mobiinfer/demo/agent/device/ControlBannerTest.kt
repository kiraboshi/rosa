package com.mobiinfer.demo.agent.device

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ControlBannerTest {

    @Test
    fun theMarkIsUpFromTheFirstToTheLastOfThem() = runBlocking {
        val mark = FakeBanner()
        assertFalse(mark.up)
        mark.whileControlling {
            assertTrue(mark.up)
            mark.whileControlling {
                // A second under the first does not take the mark down and up again.
                assertEquals(1, mark.shows)
                assertEquals(0, mark.hides)
            }
            // The first still holds it when the second is done.
            assertEquals(0, mark.hides)
            assertTrue(mark.up)
        }
        assertEquals(1, mark.shows)
        assertEquals(1, mark.hides)
        assertFalse(mark.up)
    }

    @Test
    fun whatFailsUnderTheMarkStillLetsItGo() = runBlocking {
        val mark = FakeBanner()
        runCatching { mark.whileControlling<Unit> { throw IllegalStateException("the tap went wrong") } }
        assertEquals(1, mark.shows)
        assertEquals(1, mark.hides)
        assertFalse(mark.up)
    }
}
