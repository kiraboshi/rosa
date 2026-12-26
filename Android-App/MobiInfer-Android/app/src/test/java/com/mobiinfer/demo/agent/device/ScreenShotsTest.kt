package com.mobiinfer.demo.agent.device

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The arithmetic of shrinking a picture; the bitmaps themselves exist only on a phone. */
class ScreenShotsTest {

    @Test
    fun aPictureIsReadAtASizeTheDecoderManagesAndThenScaledToTheLimit() {
        assertEquals(1, ScreenShots.sampleSize(768, 100))
        assertEquals(1, ScreenShots.sampleSize(769, 100))
        // The cover screen: half size is still above the limit, a quarter is not.
        assertEquals(2, ScreenShots.sampleSize(2532, 1080))
        // The unfolded screen.
        assertEquals(2, ScreenShots.sampleSize(2172, 1812))
        assertEquals(4, ScreenShots.sampleSize(4000, 2000))
    }

    @Test
    fun theLongestSideEndsAtTheLimit() {
        assertEquals(1f, ScreenShots.scaleFor(768, 100), 0.0001f)
        assertEquals(1f, ScreenShots.scaleFor(100, 50), 0.0001f)
        assertEquals(0.5f, ScreenShots.scaleFor(1536, 768), 0.0001f)
        assertEquals(0.768f, ScreenShots.scaleFor(1000, 500), 0.0001f)
    }

    @Test
    fun whatWasReadAtOnceStillLandsOnTheLimit() {
        // A sample size always leaves the longest side at or above the limit, so the scaling only ever shrinks.
        for ((width, height) in listOf(2532 to 1080, 2172 to 1812, 1080 to 2340, 1440 to 3120, 4000 to 2000)) {
            val sample = ScreenShots.sampleSize(width, height)
            val read = maxOf(width, height) / sample
            assertTrue(read >= ScreenShots.MAX_EDGE)
            assertTrue(read < ScreenShots.MAX_EDGE * 4)
            val scale = ScreenShots.scaleFor(width / sample, height / sample)
            assertEquals(ScreenShots.MAX_EDGE, Math.round(read * scale))
        }
    }
}
