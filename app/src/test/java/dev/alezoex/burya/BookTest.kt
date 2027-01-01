package dev.alezoex.burya

import org.junit.Assert.assertEquals
import org.junit.Test

class BookTest {
    @Test fun playbackResumesWithMillisecondPrecisionAndCompletedChaptersRestart() {
        assertEquals(75_803L, playbackStart(75_803, 75_804))
        assertEquals(0L, playbackStart(75_804, 75_804))
        assertEquals(0L, playbackStart(-1, 75_804))
        assertEquals(0L, playbackStart(1, 0))
    }

    @Test fun elapsedTimeUsesWholeSeconds() {
        assertEquals("00:00", formatTime(-1000))
        assertEquals("01:15", formatTime(75_804))
        assertEquals("59:59", formatTime(3_599_999))
        assertEquals("1:00:00", formatTime(3_600_000))
    }

    @Test fun speedUsesRussianDecimalSeparator() {
        assertEquals("1,25×", speedLabel(1.25f))
        assertEquals("1×", speedLabel(1f))
    }
}
