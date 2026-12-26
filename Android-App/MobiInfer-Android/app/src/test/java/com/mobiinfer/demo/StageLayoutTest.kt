package com.mobiinfer.demo

import org.junit.Assert.assertEquals
import org.junit.Test

/** How wide the stage beside the chat is, and when there is none. */
class StageLayoutTest {

    @Test
    fun theCoverHasNoStageAndTheInnerScreenHasOne() {
        // A Galaxy Z Fold 8: the cover is about 555 dp wide, the inner screen 1088 by 821 dp.
        assertEquals(0, AdaptiveColumnLayout.stageWidthDp(windowWidthDp = 555, smallestWidthDp = 555))
        // Unfolded and wide: a third would be 362 dp, and the stage never takes more than 340.
        assertEquals(340, AdaptiveColumnLayout.stageWidthDp(windowWidthDp = 1_088, smallestWidthDp = 821))
        // Unfolded and held tall: a third of its width, so the chat keeps about twice the stage's.
        assertEquals(273, AdaptiveColumnLayout.stageWidthDp(windowWidthDp = 821, smallestWidthDp = 821))
    }

    @Test
    fun aThirdOfTheWindowBetweenAFloorAndACeiling() {
        assertEquals(240, AdaptiveColumnLayout.stageWidthDp(windowWidthDp = 600, smallestWidthDp = 800))
        assertEquals(240, AdaptiveColumnLayout.stageWidthDp(windowWidthDp = 700, smallestWidthDp = 800))
        assertEquals(300, AdaptiveColumnLayout.stageWidthDp(windowWidthDp = 900, smallestWidthDp = 800))
        assertEquals(340, AdaptiveColumnLayout.stageWidthDp(windowWidthDp = 1_020, smallestWidthDp = 800))
        assertEquals(340, AdaptiveColumnLayout.stageWidthDp(windowWidthDp = 1_600, smallestWidthDp = 1_600))
    }

    @Test
    fun aNarrowWindowHasNoStageWhateverTheScreenIs() {
        // Split screen on an unfolded phone: the window is a phone's width.
        assertEquals(0, AdaptiveColumnLayout.stageWidthDp(windowWidthDp = 400, smallestWidthDp = 821))
        assertEquals(0, AdaptiveColumnLayout.stageWidthDp(windowWidthDp = 599, smallestWidthDp = 821))
    }

    @Test
    fun aPhoneScreenHasNoStageHoweverWideItsWindow() {
        assertEquals(0, AdaptiveColumnLayout.stageWidthDp(windowWidthDp = 1_024, smallestWidthDp = 599))
    }
}
