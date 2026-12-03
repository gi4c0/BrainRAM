package app.brainram.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HlcTest {
    @Test
    fun monotonicWhenWallClockStalls() {
        var t = 1_000L
        val c = HlcClock(now = { t })
        val a = c.tick(); val b = c.tick()
        t = 900 // clock went backwards
        val d = c.tick()
        assertTrue(a < b && b < d)
        assertEquals("000000000001000-00002-${HlcClock.LOCAL_NODE}", d)
    }

    @Test
    fun observeMovesPastRemote() {
        val c = HlcClock(now = { 5 })
        c.observe("000000000009000-00003-0191e000-0000-7000-8000-000000000001")
        assertTrue(c.tick() > "000000000009000-00003-0191e000-0000-7000-8000-000000000001")
    }

    @Test
    fun withNodeKeepsTime() {
        val h = HlcClock.format(42, 7, HlcClock.LOCAL_NODE)
        assertEquals("000000000000042-00007-dev", HlcClock.withNode(h, "dev"))
    }
}
