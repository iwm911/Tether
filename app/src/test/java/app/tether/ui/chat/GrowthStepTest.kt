package app.tether.ui.chat

import org.junit.Assert.assertEquals
import org.junit.Test

class GrowthStepTest {
    @Test
    fun glidesWhileTheTopStaysOnScreen() {
        assertEquals(GrowthStep.Glide(110), growthStep(shown = 100, natural = 400, stepPx = 10, room = 300))
        assertEquals(GrowthStep.Glide(110), growthStep(shown = 100, natural = 400, stepPx = 10, room = 10))
        assertEquals(GrowthStep.Glide(105), growthStep(shown = 100, natural = 105, stepPx = 10, room = 7))
    }

    @Test
    fun holdsWhenTheTopReachesTheTopOfTheScreen() {
        assertEquals(GrowthStep.Hold(4), growthStep(shown = 100, natural = 400, stepPx = 10, room = 4))
        assertEquals(GrowthStep.Hold(0), growthStep(shown = 100, natural = 400, stepPx = 10, room = 0))
    }

    @Test
    fun keepsFollowingOnceTheUserWentToTheLiveEndOrNothingScrolls() {
        assertEquals(GrowthStep.Glide(110), growthStep(shown = 100, natural = 400, stepPx = 10, room = -50))
        assertEquals(GrowthStep.Glide(110), growthStep(shown = 100, natural = 400, stepPx = 10, room = null))
    }
}

class SettleAtOnceTest {
    @Test
    fun followingAlwaysGlides() {
        assertEquals(false, settleAtOnce(following = true, writing = true))
        assertEquals(false, settleAtOnce(following = true, writing = false))
    }

    @Test
    fun aReplyStillBeingWrittenGlidesEvenWhileHeld() {
        // Reopened mid-stream (not following, still writing): glide, not a per-chunk jump.
        assertEquals(false, settleAtOnce(following = false, writing = true))
    }

    @Test
    fun aHeldLandedRowTakesItsHeightAtOnce() {
        assertEquals(true, settleAtOnce(following = false, writing = false))
    }
}
