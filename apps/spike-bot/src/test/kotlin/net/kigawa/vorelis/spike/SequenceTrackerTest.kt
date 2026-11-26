package net.kigawa.vorelis.spike

import net.kigawa.vorelis.spike.SequenceTracker.Observation
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class SequenceTrackerTest {
    private val tracker = SequenceTracker()

    @Test
    fun `counts forward gaps and distinguishes late packets from duplicates`() {
        assertEquals(Observation(), tracker.observe(1, 42, 10))
        assertEquals(Observation(missing = 2), tracker.observe(1, 42, 13))
        assertEquals(Observation(outOfOrder = true), tracker.observe(1, 42, 11))
        assertEquals(Observation(duplicate = true), tracker.observe(1, 42, 11))
        assertEquals(Observation(duplicate = true), tracker.observe(1, 42, 13))
        assertEquals(Observation(), tracker.observe(1, 42, 14))
    }

    @Test
    fun `handles wraparound and late packets from before the wrap`() {
        assertEquals(Observation(), tracker.observe(1, 42, 65534))
        assertEquals(Observation(), tracker.observe(1, 42, 65535))
        assertEquals(Observation(), tracker.observe(1, 42, 0))
        assertEquals(Observation(duplicate = true), tracker.observe(1, 42, 65535))
        assertEquals(Observation(missing = 1), tracker.observe(1, 42, 2))
    }

    @Test
    fun `tracks each user and SSRC independently`() {
        assertEquals(Observation(), tracker.observe(1, 42, 1))
        assertEquals(Observation(), tracker.observe(1, 43, 4000))
        assertEquals(Observation(), tracker.observe(2, 42, 5000))
        assertEquals(Observation(), tracker.observe(1, 42, 2))
        assertEquals(Observation(), tracker.observe(1, 43, 4001))
    }
}
