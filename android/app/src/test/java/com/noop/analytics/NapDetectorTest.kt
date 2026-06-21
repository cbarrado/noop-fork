package com.noop.analytics

import com.noop.data.GravitySample
import com.noop.data.HrSample
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tests for [NapDetector] — the pure short-nap candidate detector.
 *
 * Fixtures are synthesized from the 3 real WHOOP-4.0 captures + negatives in the PLAN Calibration Log,
 * but built against the detector's OWN smoothed statistic (a trailing rolling mean of per-sample L2
 * gravity deltas), NOT the retired raw per-minute delta (PLAN Round 1 #1). A gravity block alternates
 * x ∈ {0, intensity} at 1 Hz, so every per-sample delta is `intensity` and the steady-state smoothed
 * motion equals `intensity` — letting each fixture target a precise stillness level.
 *
 * Coverage: the 3 captures (incl. the ultra-still 8-min nap that beats a flat HR), the key negatives
 * (quiet-sitting with micro-movements, still-but-awake), boundary/duration at 5/8/15/19/30 min with
 * pre/post movement, the active-hours edges, the tri-state INCONCLUSIVE cases, sparse → Ineligible, and
 * two naps in one window.
 */
class NapDetectorTest {

    private val dev = "test-device"

    /** Append a 1 Hz gravity block over [startS, startS+durS); x alternates {0, intensity}. Returns the end. */
    private fun MutableList<GravitySample>.gravBlock(startS: Long, durS: Long, intensity: Double): Long {
        var t = startS
        var i = 0
        while (t < startS + durS) {
            add(GravitySample(deviceId = dev, ts = t, x = if (i % 2 == 0) 0.0 else intensity, y = 0.0, z = 1.0))
            t += 1L; i++
        }
        return startS + durS
    }

    /** Append HR samples of [bpm] over [startS, startS+durS) at [cad]-second cadence. */
    private fun MutableList<HrSample>.hrBlock(startS: Long, durS: Long, bpm: Int, cad: Long = 1L) {
        var t = startS
        while (t < startS + durS) { add(HrSample(deviceId = dev, ts = t, bpm = bpm)); t += cad }
    }

    private data class Day(
        val grav: List<GravitySample>,
        val hr: List<HrSample>,
        val napStart: Long,
        val napEnd: Long,
    )

    /**
     * A day with [preMin] of desk-work, a nap of [napDurMin], then [postMin] of desk-work. Desk-work sits
     * at 0.05 g smoothed (not still, not exercise); the nap at [napIntensity]. HR is [awakeBpm] awake and
     * [napBpm] during the nap (at [napHrCad] cadence). [dayStartSec] anchors the start in LOCAL seconds.
     */
    private fun napDay(
        napDurMin: Int,
        napIntensity: Double = 0.004,
        napBpm: Int = 54,
        awakeBpm: Int = 65,
        preMin: Int = 20,
        postMin: Int = 15,
        napHrCad: Long = 1L,
        includeAwakeHr: Boolean = true,
        dayStartSec: Long = 13 * 3600L,
    ): Day {
        val g = ArrayList<GravitySample>()
        val h = ArrayList<HrSample>()
        var t = g.gravBlock(dayStartSec, preMin * 60L, 0.05)
        val napStart = t
        t = g.gravBlock(t, napDurMin * 60L, napIntensity)
        val napEnd = t
        g.gravBlock(t, postMin * 60L, 0.05)
        if (includeAwakeHr) {
            h.hrBlock(dayStartSec, preMin * 60L, awakeBpm)
            h.hrBlock(napEnd, postMin * 60L, awakeBpm)
        }
        h.hrBlock(napStart, napDurMin * 60L, napBpm, napHrCad)
        return Day(g, h, napStart, napEnd)
    }

    private fun detected(r: NapResult): NapResult.Detected {
        assertTrue("expected Detected, got $r", r is NapResult.Detected)
        return r as NapResult.Detected
    }

    // ── The 3 captured naps ────────────────────────────────────────────────────────────────────────

    @Test fun capturedNap20Min_flaggedAsNap() {
        val day = napDay(napDurMin = 20, napIntensity = 0.004, napBpm = 54) // capture #1
        val d = detected(NapDetector.detectNapCandidates(day.grav, day.hr))
        assertEquals("exactly one nap", 1, d.naps.size)
        val nap = d.naps.single()
        assertEquals(NapVerdict.NAP, nap.verdict)
        assertEquals("clear HR dip (54/65 ≈ 0.83)", NapHrEvidence.PASS, nap.features.hrEvidence)
        // Boundaries track the true window within the smoother's lag (~1 min), not just "flagged".
        assertTrue("start ${nap.start} ~ ${day.napStart}", Math.abs(nap.start - day.napStart) <= 120)
        assertTrue("end ${nap.end} ~ ${day.napEnd}", Math.abs(nap.end - day.napEnd) <= 120)
    }

    @Test fun capturedNap33Min_moderateStillWithHrDip_flagged() {
        // Capture #2: less still (~0.012 smoothed) but a real HR dip (57/65 ≈ 0.88) confirms the nap.
        val day = napDay(napDurMin = 33, napIntensity = 0.012, napBpm = 57)
        val nap = detected(NapDetector.detectNapCandidates(day.grav, day.hr)).naps.single()
        assertEquals(NapVerdict.NAP, nap.verdict)
        assertTrue("moderate-still", nap.features.smoothedMeanG > NapDetector.DEFAULT_STRONG_QUIET_SMOOTHED_G)
        assertEquals(NapHrEvidence.PASS, nap.features.hrEvidence)
    }

    @Test fun capturedShortNap8Min_ultraStill_flaggedDespiteFlatHr() {
        // Capture #3 (PLAN Round 2 #1): an 8-min nap whose HR (~67) sits ABOVE the corrected resting
        // median (~65) because heavy exercise followed it. Stillness is PRIMARY: an ultra-still run is a
        // nap even when HR doesn't dip — and the two-phase baseline must EXCLUDE that post-nap exercise
        // (otherwise the 8 h median ~96 would make the ratio look like a dip for the wrong reason).
        val g = ArrayList<GravitySample>()
        val h = ArrayList<HrSample>()
        var t = g.gravBlock(13 * 3600L, 30 * 60L, 0.05); h.hrBlock(13 * 3600L, 30 * 60L, 65) // awake desk
        val napStart = t
        t = g.gravBlock(t, 8 * 60L, 0.003); h.hrBlock(napStart, 8 * 60L, 67)                  // ultra-still nap
        val napEnd = t
        g.gravBlock(t, 20 * 60L, 0.3); h.hrBlock(t, 20 * 60L, 130)                            // exercise after

        val nap = detected(NapDetector.detectNapCandidates(g, h)).naps.single()
        assertEquals(NapVerdict.NAP, nap.verdict)
        assertTrue("ultra-still", nap.features.smoothedMeanG <= NapDetector.DEFAULT_STRONG_QUIET_SMOOTHED_G)
        assertTrue("HR did NOT gate it (ratio > 1)", (nap.features.hrRatio ?: 0.0) > 1.0)
        assertNotNull(nap.features.baselineHr)
        assertTrue("baseline excludes post-nap exercise → ~65, not ~96 (got ${nap.features.baselineHr})",
            nap.features.baselineHr!! in 58.0..72.0)
        assertTrue("start tracks", Math.abs(nap.start - napStart) <= 120)
        assertTrue("end tracks", Math.abs(nap.end - napEnd) <= 120)
    }

    // ── Negatives ──────────────────────────────────────────────────────────────────────────────────

    @Test fun quietSittingWithMicroMovements_rejected() {
        // PLAN's KEY discrimination fixture (12:45): mostly still (0.004) but a 0.10 micro-movement burst
        // every 100 s — the smoother pops above the quiet ceiling at each burst, so no sustained ≥5-min
        // still run forms. HR (56) WOULD pass the HR gate, proving stillness (not HR) does the rejecting.
        val g = ArrayList<GravitySample>()
        val h = ArrayList<HrSample>()
        var t = 13 * 3600L
        val end = t + 30 * 60L
        var sinceBurst = 0L
        var i = 0
        while (t < end) {
            val inBurst = sinceBurst in 0..20L && t > 13 * 3600L + 100 // a 20 s burst every 100 s
            val intensity = if (inBurst) 0.10 else 0.004
            g.add(GravitySample(dev, t, if (i % 2 == 0) 0.0 else intensity, 0.0, 1.0))
            h.add(HrSample(dev, t, 56))
            t += 1L; i++; sinceBurst = (sinceBurst + 1) % 100
        }
        val d = detected(NapDetector.detectNapCandidates(g, h))
        assertTrue("quiet-sitting with micro-movements is not a nap", d.naps.isEmpty())
    }

    @Test fun stillButHrNotDipped_rejectedAsNotNap() {
        // Negative 16:03: moderately still (~0.015) but HR stays at baseline (ratio ≈ 1.0). A moderate-
        // still run needs the HR dip to confirm; without it the run is motionless-but-awake → NOT_NAP.
        val day = napDay(napDurMin = 15, napIntensity = 0.015, napBpm = 65, awakeBpm = 65)
        val d = detected(NapDetector.detectNapCandidates(day.grav, day.hr))
        assertTrue("no nap surfaced", d.naps.isEmpty())
        val w = d.windows.single()
        assertEquals(NapVerdict.NOT_NAP, w.verdict)
        assertEquals(NapHrEvidence.CONTRADICTS, w.features.hrEvidence)
    }

    @Test fun deskWork_rejected() {
        val g = ArrayList<GravitySample>()
        val h = ArrayList<HrSample>()
        g.gravBlock(13 * 3600L, 40 * 60L, 0.08); h.hrBlock(13 * 3600L, 40 * 60L, 70)
        assertTrue("continuous desk-work is never still enough", detected(NapDetector.detectNapCandidates(g, h)).naps.isEmpty())
    }

    @Test fun activeBlock_rejected() {
        val g = ArrayList<GravitySample>()
        val h = ArrayList<HrSample>()
        g.gravBlock(13 * 3600L, 30 * 60L, 0.30); h.hrBlock(13 * 3600L, 30 * 60L, 95)
        assertTrue("a workout is never a nap", detected(NapDetector.detectNapCandidates(g, h)).naps.isEmpty())
    }

    // ── (a) Duration + boundaries with pre/post movement ───────────────────────────────────────────

    @Test fun durationAndBoundaries_acrossNapLengths() {
        for (durMin in intArrayOf(5, 8, 15, 19, 30)) {
            val day = napDay(napDurMin = durMin, napIntensity = 0.004, napBpm = 54)
            val naps = detected(NapDetector.detectNapCandidates(day.grav, day.hr)).naps
            assertEquals("$durMin-min nap → exactly one", 1, naps.size)
            val nap = naps.single()
            assertTrue("$durMin-min start ${nap.start} ~ ${day.napStart}", Math.abs(nap.start - day.napStart) <= 120)
            assertTrue("$durMin-min end ${nap.end} ~ ${day.napEnd}", Math.abs(nap.end - day.napEnd) <= 120)
            val trueDurS = day.napEnd - day.napStart
            val gotDurS = nap.end - nap.start
            assertTrue("$durMin-min duration $gotDurS ~ $trueDurS", gotDurS in (trueDurS - 180)..(trueDurS + 60))
        }
    }

    // ── (b) Active-hours edges (gate by the run's CENTER) ──────────────────────────────────────────

    @Test fun activeHours_defaultCenterInWindow_flagged() {
        val day = napDay(napDurMin = 20, dayStartSec = 13 * 3600L) // center ~13:30, in 09:00–21:00
        assertEquals(1, detected(NapDetector.detectNapCandidates(day.grav, day.hr)).naps.size)
    }

    @Test fun activeHours_nightCenterExcludedByDefault_butKeptWhenDisabled() {
        // Nap centered ~03:00 (dayStart 02:30 for a 20-min nap at +20min): outside the default 09–21.
        val day = napDay(napDurMin = 20, dayStartSec = (2 * 3600L + 30 * 60L) - 20 * 60L)
        assertTrue("03:00 is night — not a nap under the default window",
            detected(NapDetector.detectNapCandidates(day.grav, day.hr)).naps.isEmpty())
        // With active-hours gating OFF the same still+dip stretch is surfaced.
        val off = NapConfig(activeHoursEnabled = false)
        assertEquals(1, detected(NapDetector.detectNapCandidates(day.grav, day.hr, config = off)).naps.size)
    }

    @Test fun activeHours_crossMidnightWindow() {
        val cfg = NapConfig(activeStartMinutes = 22 * 60, activeEndMinutes = 6 * 60)
        // Center ~02:00 → inside a 22:00–06:00 window.
        val night = napDay(napDurMin = 20, dayStartSec = (2 * 3600L) - 20 * 60L - 600L)
        assertEquals("02:00 inside 22–06", 1,
            detected(NapDetector.detectNapCandidates(night.grav, night.hr, config = cfg)).naps.size)
        // Center ~13:30 → outside it.
        val day = napDay(napDurMin = 20, dayStartSec = 13 * 3600L)
        assertTrue("13:30 outside 22–06",
            detected(NapDetector.detectNapCandidates(day.grav, day.hr, config = cfg)).naps.isEmpty())
    }

    @Test fun activeHours_straddlingEdge_centerDecides() {
        // Nap spanning 20:40–21:00 (center 20:50, inside 09–21) is kept; 21:00–21:20 (center 21:10) is not.
        val inside = napDay(napDurMin = 20, dayStartSec = (20 * 3600L + 40 * 60L) - 20 * 60L)
        assertEquals("center 20:50 inside", 1,
            detected(NapDetector.detectNapCandidates(inside.grav, inside.hr)).naps.size)
        val outside = napDay(napDurMin = 20, dayStartSec = (21 * 3600L) - 20 * 60L)
        assertTrue("center 21:10 outside",
            detected(NapDetector.detectNapCandidates(outside.grav, outside.hr)).naps.isEmpty())
    }

    // ── (c) No / few / null HR evidence → INCONCLUSIVE (never a silent "none") ──────────────────────

    @Test fun noHr_strongStillRunIsInconclusive() {
        val day = napDay(napDurMin = 15, napIntensity = 0.004, includeAwakeHr = false)
        val w = detected(NapDetector.detectNapCandidates(day.grav, hr = emptyList())).windows.single()
        assertEquals(NapVerdict.INCONCLUSIVE, w.verdict)
        assertEquals(NapHrEvidence.UNAVAILABLE, w.features.hrEvidence)
    }

    @Test fun tooFewHrSamplesInWindow_isInconclusive() {
        // A usable baseline exists (dense awake HR before the nap, outside the run), but only 3 HR samples
        // land deep INSIDE the nap window — below the per-window floor → that window can't be judged.
        val g = ArrayList<GravitySample>()
        val h = ArrayList<HrSample>()
        var t = g.gravBlock(13 * 3600L, 20 * 60L, 0.05); h.hrBlock(13 * 3600L, 20 * 60L, 65) // awake baseline
        val napStart = t
        t = g.gravBlock(t, 14 * 60L, 0.004)        // ultra-still nap
        g.gravBlock(t, 10 * 60L, 0.05)             // post desk, NO HR (nothing bleeds into the window)
        h.add(HrSample(dev, napStart + 200, 54))
        h.add(HrSample(dev, napStart + 400, 54))
        h.add(HrSample(dev, napStart + 600, 54))   // exactly 3 in-window samples (< 5 floor)
        val w = detected(NapDetector.detectNapCandidates(g, h)).windows.single()
        assertEquals(NapVerdict.INCONCLUSIVE, w.verdict)
        assertEquals(NapHrEvidence.UNAVAILABLE, w.features.hrEvidence)
    }

    @Test fun nullBaseline_isInconclusive() {
        // HR exists ONLY deep inside the nap → every sample is excluded from the baseline (it falls in the
        // candidate window) → no usable baseline → INCONCLUSIVE, even though the run is ultra-still.
        val g = ArrayList<GravitySample>()
        val h = ArrayList<HrSample>()
        var t = g.gravBlock(13 * 3600L, 20 * 60L, 0.05) // pre desk, NO HR
        val napStart = t
        t = g.gravBlock(t, 14 * 60L, 0.004)             // ultra-still nap
        g.gravBlock(t, 10 * 60L, 0.05)                  // post desk, NO HR
        h.hrBlock(napStart + 120, 14 * 60L - 240, 54)   // HR only in [napStart+120, napEnd-120]
        val w = detected(NapDetector.detectNapCandidates(g, h)).windows.single()
        assertEquals(NapVerdict.INCONCLUSIVE, w.verdict)
        assertEquals(NapHrEvidence.UNAVAILABLE, w.features.hrEvidence)
    }

    // ── (d) Sparse gravity → Ineligible ────────────────────────────────────────────────────────────

    @Test fun sparseGravity_isIneligible() {
        // One still sample every 45 s: ~1.3 samples/min (< 20) and a 45 s median gap (> 30) → can't judge.
        val g = ArrayList<GravitySample>()
        var t = 13 * 3600L
        var i = 0
        while (t < 13 * 3600L + 40 * 60L) {
            g.add(GravitySample(dev, t, if (i % 2 == 0) 0.0 else 0.004, 0.0, 1.0)); t += 45L; i++
        }
        val r = NapDetector.detectNapCandidates(g)
        assertTrue("sparse → Ineligible, got $r", r is NapResult.Ineligible)
        assertEquals(NapIneligibleReason.SPARSE_GRAVITY, (r as NapResult.Ineligible).reason)
    }

    // ── (e) Two naps in one window → both returned ─────────────────────────────────────────────────

    @Test fun twoNapsSeparatedByMovement_bothReturned() {
        val g = ArrayList<GravitySample>()
        val h = ArrayList<HrSample>()
        var t = g.gravBlock(13 * 3600L, 20 * 60L, 0.05); h.hrBlock(13 * 3600L, 20 * 60L, 65) // awake
        var s = t; t = g.gravBlock(t, 12 * 60L, 0.004); h.hrBlock(s, 12 * 60L, 54)            // nap 1
        s = t; t = g.gravBlock(t, 8 * 60L, 0.30); h.hrBlock(s, 8 * 60L, 100)                  // walk between
        s = t; t = g.gravBlock(t, 12 * 60L, 0.004); h.hrBlock(s, 12 * 60L, 55)                // nap 2
        g.gravBlock(t, 10 * 60L, 0.05); h.hrBlock(t, 10 * 60L, 65)                            // awake
        assertEquals("both naps surfaced", 2, detected(NapDetector.detectNapCandidates(g, h)).naps.size)
    }
}
