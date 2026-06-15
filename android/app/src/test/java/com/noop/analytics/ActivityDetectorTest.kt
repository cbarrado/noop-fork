package com.noop.analytics

import com.noop.data.GravitySample
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tests for [ActivityDetector.detectSedentaryBouts] — the "haven't moved from my seat" model.
 * Cadence is ~3 s (close to real offload data) so the smoothing window behaves realistically.
 */
class ActivityDetectorTest {

    private val dev = "test-device"

    /** A sample at second [sec] with gravity (x, 0, 1). */
    private fun gravS(sec: Long, x: Double) =
        GravitySample(deviceId = dev, ts = sec, x = x, y = 0.0, z = 1.0)

    @Test fun emptyOrSingle_yieldsNothing() {
        assertTrue(ActivityDetector.detectSedentaryBouts(emptyList()).isEmpty())
        assertTrue(ActivityDetector.detectSedentaryBouts(listOf(gravS(0, 0.0))).isEmpty())
    }

    @Test fun sittingThenWalking_yieldsOneBoutEndingAtTheWalk() {
        val g = ArrayList<GravitySample>()
        val cad = 3L
        var t = 0L
        // 30 min "sitting": tiny wrist motion (~0.02 g deltas) — below the move threshold.
        while (t <= 30 * 60) { g.add(gravS(t, if ((t / cad) % 2 == 0L) 0.0 else 0.02)); t += cad }
        // then 8 min "walking": large sustained deltas (~0.5 g) — above the threshold.
        while (t <= 38 * 60) { g.add(gravS(t, if ((t / cad) % 2 == 0L) 0.0 else 0.5)); t += cad }

        val bouts = ActivityDetector.detectSedentaryBouts(g)
        assertEquals(1, bouts.size)
        assertEquals(0L, bouts[0].start)
        // Bout ends shortly after the sit→walk boundary (the smoothed signal takes ~1-2 min to cross).
        assertTrue("bout should end ~30min, got ${bouts[0].end / 60}", bouts[0].end in 27 * 60L..34 * 60L)
    }

    @Test fun isolatedReachesDoNotFragmentIt() {
        // Mostly tiny motion with two isolated big "reaches" — the smoothed signal averages them down,
        // so the sedentary bout stays whole (reaching for coffee shouldn't reset the timer).
        val g = ArrayList<GravitySample>()
        val cad = 3L
        var t = 0L
        while (t <= 30 * 60) {
            val reach = t == 10 * 60L || t == 20 * 60L
            g.add(gravS(t, if (reach) 1.0 else if ((t / cad) % 2 == 0L) 0.0 else 0.02))
            t += cad
        }
        assertEquals("isolated reaches shouldn't fragment the sedentary bout", 1, ActivityDetector.detectSedentaryBouts(g).size)
    }

    @Test fun continuousWalking_yieldsNothing() {
        val g = ArrayList<GravitySample>()
        val cad = 3L
        var t = 0L
        while (t <= 30 * 60) { g.add(gravS(t, if ((t / cad) % 2 == 0L) 0.0 else 0.5)); t += cad }
        assertTrue("continuous walking is never sedentary", ActivityDetector.detectSedentaryBouts(g).isEmpty())
    }

    @Test fun shortStretchUnderThreshold_dropped() {
        // ~10 min sitting then walking → under the 15-min default → no bout.
        val g = ArrayList<GravitySample>()
        val cad = 3L
        var t = 0L
        while (t <= 10 * 60) { g.add(gravS(t, if ((t / cad) % 2 == 0L) 0.0 else 0.02)); t += cad }
        while (t <= 20 * 60) { g.add(gravS(t, if ((t / cad) % 2 == 0L) 0.0 else 0.5)); t += cad }
        assertTrue("a <15min stretch shouldn't count", ActivityDetector.detectSedentaryBouts(g).isEmpty())
    }
}
