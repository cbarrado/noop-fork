package com.noop.analytics

import com.noop.data.GravitySample
import com.noop.data.HrSample
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Behavioral isolation guard (PLAN Step 7 / Round 2 #8): the SAME biometric day that [NapDetector] reads
 * as a short nap must remain INVISIBLE to the sleep + workout pipelines that feed the daily / recovery /
 * strain aggregates. The structural guarantee (the nap feature is referenced only by its own files + the
 * offload hook + the review card, and persists to its OWN prefs) is verified by grep; THIS test is the
 * behavioral half — it proves a flagged nap does not become a [DetectedSleep] or an [ExerciseSession].
 */
class NapIsolationTest {

    private val dev = "test-device"

    private fun MutableList<GravitySample>.gravBlock(startS: Long, durS: Long, intensity: Double): Long {
        var t = startS; var i = 0
        while (t < startS + durS) {
            add(GravitySample(dev, t, if (i % 2 == 0) 0.0 else intensity, 0.0, 1.0)); t += 1L; i++
        }
        return startS + durS
    }

    private fun MutableList<HrSample>.hrBlock(startS: Long, durS: Long, bpm: Int) {
        var t = startS
        while (t < startS + durS) { add(HrSample(dev, t, bpm)); t += 1L }
    }

    /** A daytime ~25-min nap (well under SleepStager's 60-/90-min gates) bordered by desk-work. */
    private fun napDay(): Pair<List<GravitySample>, List<HrSample>> {
        val g = ArrayList<GravitySample>(); val h = ArrayList<HrSample>()
        var t = g.gravBlock(13 * 3600L, 30 * 60L, 0.05); h.hrBlock(13 * 3600L, 30 * 60L, 65) // awake desk
        val napStart = t
        t = g.gravBlock(t, 25 * 60L, 0.004); h.hrBlock(napStart, 25 * 60L, 54)               // the nap
        g.gravBlock(t, 30 * 60L, 0.05); h.hrBlock(t, 30 * 60L, 65)                            // awake desk
        return g to h
    }

    @Test fun nap_isFlaggedByNapDetector() {
        val (g, h) = napDay()
        val r = NapDetector.detectNapCandidates(g, h)
        assertTrue(r is NapResult.Detected)
        assertEquals("the nap path sees it", 1, (r as NapResult.Detected).naps.size)
    }

    @Test fun sameNapDay_producesNoSleepSession() {
        val (g, h) = napDay()
        // SleepStager's 60-min (and 90-min daytime) gates keep the 25-min nap out → it can NEVER enter the
        // sleep aggregates / recovery scoring. A flagged nap is invisible to the sleep pipeline.
        val sleep = SleepStager.detectSleep(hr = h, gravity = g, tzOffsetSeconds = 0L)
        assertTrue("a short nap is not a sleep session", sleep.isEmpty())
    }

    @Test fun sameNapDay_producesNoWorkout() {
        val (g, h) = napDay()
        // The still, low-HR nap (and the sub-motion-threshold desk-work) is not exercise → no
        // ExerciseSession → it can't leak into strain/effort either.
        val workouts = WorkoutDetector.detect(hr = h, gravity = g)
        assertTrue("a still nap is not a workout", workouts.isEmpty())
    }
}
