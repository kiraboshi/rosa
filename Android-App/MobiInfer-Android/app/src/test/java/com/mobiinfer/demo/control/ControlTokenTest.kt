package com.mobiinfer.demo.control

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class ControlTokenTest {

    @Test
    fun aTokenIsMadeWithItsShapeAndNoOther() {
        val token = ControlToken.generate()
        assertTrue(ControlToken.valid(token))
        assertEquals(ControlToken.LENGTH, token.length)
        assertTrue(token.startsWith(ControlToken.PREFIX))
        assertTrue(token.drop(ControlToken.PREFIX.length).all { it in "0123456789abcdef" })
        assertNotEquals(token, ControlToken.generate())
    }

    @Test
    fun onlyTheBearerWordCarriesIt() {
        assertEquals("mctl-x", ControlToken.presented("Bearer mctl-x"))
        assertEquals("mctl-x", ControlToken.presented("  bearer   mctl-x "))
        assertNull(ControlToken.presented("Basic mctl-x"))
        assertNull(ControlToken.presented("Bearer "))
        assertNull(ControlToken.presented("mctl-x"))
        assertNull(ControlToken.presented(null))
    }

    @Test
    fun onlyTheWholeTokenMatches() {
        val token = ControlToken.generate()
        assertTrue(ControlToken.matches(token, token))
        assertFalse(ControlToken.matches(token.dropLast(1), token))
        assertFalse(ControlToken.matches(token + "0", token))
        assertFalse(ControlToken.matches(token.uppercase(Locale.ROOT), token))
        assertFalse(ControlToken.matches(null, token))
        assertFalse(ControlToken.matches(token, null))
    }

    @Test
    fun anExpectedTokenThatIsNotShapedLikeOneRefusesEverything() {
        val other = ControlToken.generate()
        assertFalse(ControlToken.matches(other, "short"))
        assertFalse(ControlToken.matches(other, ""))
        assertFalse(ControlToken.matches(other, "not a token " + other))
    }

    @Test
    fun theHintIsTheLastFourCharacters() {
        val token = ControlToken.generate()
        assertEquals(token.takeLast(4), ControlToken.hint(token))
    }
}

class ControlHostProblemTest {

    private val own = listOf("127.0.0.1", "127.0.0.1:8765", "127.0.0.1:18765", "localhost", "localhost:8765", "LOCALHOST:8765", "[::1]", "[::1]:8765")

    @Test
    fun aCallerOnThePhoneOrThroughForwardingIsLetThrough() {
        for (host in own) assertNull(host, controlHostProblem(host, null))
    }

    @Test
    fun aPageThatResolvesItsOwnNameToThePhoneIsRefused() {
        assertEquals("host_refused", controlHostProblem("evil.example:8765", null))
        assertEquals("host_refused", controlHostProblem("evil.example", null))
        assertEquals("host_refused", controlHostProblem("192.168.1.4:8765", null))
    }

    @Test
    fun aBrowserIsRefusedWhateverTheHostSays() {
        assertEquals("origin_refused", controlHostProblem("127.0.0.1:8765", "https://evil.example"))
        assertEquals("origin_refused", controlHostProblem("127.0.0.1:8765", "null"))
    }

    @Test
    fun aRequestWithNoHostIsRefused() {
        assertEquals("host_required", controlHostProblem(null, null))
        assertEquals("host_required", controlHostProblem(" ", null))
    }
}

class DenialWindowTest {

    @Test
    fun wrongTokensAreCountedForAMinuteAndNoLonger() {
        val window = DenialWindow(3, 60_000)
        assertFalse(window.denied(0))
        assertFalse(window.denied(1_000))
        assertEquals(2, window.count)
        assertTrue(window.denied(2_000))
        // The oldest have fallen out of the window: fewer than three have been shown within the minute.
        assertFalse(window.denied(62_000))
        assertEquals(2, window.count)
    }

    @Test
    fun theRightTokenForgetsTheWrongOnes() {
        val window = DenialWindow(2, 60_000)
        window.denied(0)
        window.passed()
        assertFalse(window.denied(1))
        assertEquals(1, window.count)
    }
}
