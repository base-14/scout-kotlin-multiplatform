package io.base14.scout.ios

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class FrameWatcherTest {
    private fun ticker() = IosFrameWatcher.Ticker().apply {
        longTaskMs = 100.0
        frozenMs = 700.0
    }

    // Display link timestamps in seconds; binary fractions, so the lengths come out exact.
    @Test
    fun slowFramesAreJudged() {
        val t = ticker()
        assertNull(t.judge(10.0))
        assertNull(t.judge(10.015625))
        assertEquals(250L to false, t.judge(10.265625))
        assertEquals(1_000L to true, t.judge(11.265625))
    }

    @Test
    fun timeInTheBackgroundIsNoFrame() {
        val t = ticker()
        t.judge(10.0)
        t.pause()
        // The display link may still deliver a frame before the foreground notification.
        assertNull(t.judge(27.5))
        // Back in the foreground: the next frame starts the count again.
        t.resume()
        assertNull(t.judge(27.515625))
        assertNull(t.judge(27.53125))
        assertEquals(750L to true, t.judge(28.28125))
    }
}
