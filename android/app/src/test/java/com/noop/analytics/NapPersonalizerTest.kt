package com.noop.analytics

import com.noop.data.NapCandidate
import com.noop.data.NapLabel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tests for [NapPersonalizer] — transparent threshold adaptation. Covers the PLAN's required cases
 * (cold-start → provisionals; the 3 captured naps CONFIRMED + the 12:45 quiet-sitting REJECTED separate
 * cleanly; a single-class set falls back) plus the Round 2 #5 robustness: per-class minimum, hard bounds,
 * outlier resilience, and bounded per-pass movement under oscillating labels.
 */
class NapPersonalizerTest {

    private var idSeq = 0
    private fun c(
        label: NapLabel,
        smoothedMean: Double,
        hrRatio: Double = 0.85,
        durMin: Double = 15.0,
        featureVersion: Int = 1,
        detectorVersion: Int = 1,
    ) = NapCandidate(
        id = "c${idSeq++}", deviceId = "d1", start = 1000, end = (1000 + durMin * 60).toLong(),
        smoothedMeanG = smoothedMean, smoothedMinG = smoothedMean * 0.5, quietRunMinutes = durMin,
        samplesPerMin = 60.0, maxGapS = 1.0, baselineHr = 65.0, hrRatio = hrRatio, hrEvidence = "PASS",
        featureVersion = featureVersion, detectorVersion = detectorVersion, thresholdVersion = 0,
        label = label, createdAt = 1000,
    )

    @Test fun coldStart_returnsProvisionals() {
        val r = NapPersonalizer.personalize(emptyList())
        assertFalse(r.movedFromProvisional)
        assertEquals(NapConfig().quietSmoothedG, r.config.quietSmoothedG, 1e-9)
        assertEquals(NapConfig().hrDipMult, r.config.hrDipMult, 1e-9)
    }

    @Test fun singleClass_fallsBackToProvisionals() {
        val onlyConfirmed = listOf(c(NapLabel.CONFIRMED, 0.004), c(NapLabel.CONFIRMED, 0.010), c(NapLabel.CONFIRMED, 0.012))
        val r = NapPersonalizer.personalize(onlyConfirmed, minPerClass = 1)
        assertFalse("no negatives → can't separate → provisionals", r.movedFromProvisional)
        assertEquals(NapConfig().quietSmoothedG, r.config.quietSmoothedG, 1e-9)
    }

    @Test fun threeNapsPlusQuietSitting_thresholdsKeepNapsRejectQuietSitting() {
        // The 3 captured naps (low smoothed-stillness) CONFIRMED + the 12:45 quiet-sitting (higher
        // stillness, micro-movements) REJECTED. The HR ratios overlap (a low-resting-HR user), so the
        // separation MUST come from stillness, not HR — exactly what the detector relies on.
        val naps = listOf(
            c(NapLabel.CONFIRMED, smoothedMean = 0.004, hrRatio = 0.83),
            c(NapLabel.CONFIRMED, smoothedMean = 0.010, hrRatio = 0.88),
            c(NapLabel.CONFIRMED, smoothedMean = 0.012, hrRatio = 1.03),
        )
        val quietSitting = c(NapLabel.REJECTED, smoothedMean = 0.05, hrRatio = 0.86, durMin = 15.0)
        val r = NapPersonalizer.personalize(naps + quietSitting, minPerClass = 1)
        assertTrue(r.movedFromProvisional)
        // Apply the derived quiet ceiling: every nap stays below it, the quiet-sitting stays above it.
        for (n in naps) assertTrue("nap ${n.smoothedMeanG} kept", n.smoothedMeanG < r.config.quietSmoothedG)
        assertTrue("12:45 rejected", quietSitting.smoothedMeanG >= r.config.quietSmoothedG)
        assertEquals("version bumps on a real move", 1, r.snapshot.thresholdVersion)
        assertEquals(naps.size + 1, r.snapshot.trainingCandidateIds.size)
    }

    @Test fun incompatibleFeatureVersion_excludedFromTraining() {
        // Old-detector features aren't comparable → ignored; what remains is single-class → provisionals.
        val stale = listOf(
            c(NapLabel.CONFIRMED, 0.004, featureVersion = 0),
            c(NapLabel.REJECTED, 0.05, featureVersion = 0),
        )
        val r = NapPersonalizer.personalize(stale, minPerClass = 1)
        assertFalse(r.movedFromProvisional)
    }

    @Test fun imbalance20to1_staysWithinHardBounds() {
        val many = (1..20).map { c(NapLabel.CONFIRMED, 0.004 + it * 0.0002) }
        val one = c(NapLabel.REJECTED, 0.05)
        val r = NapPersonalizer.personalize(many + one, minPerClass = 1)
        assertTrue(r.config.quietSmoothedG in NapPersonalizer.QUIET_SMOOTHED_G_MIN..NapPersonalizer.QUIET_SMOOTHED_G_MAX)
        assertTrue(r.config.hrDipMult in NapPersonalizer.HR_DIP_MULT_MIN..NapPersonalizer.HR_DIP_MULT_MAX)
    }

    @Test fun outlierRejectionOverlappingNaps_doesNotMoveThreshold() {
        // Naps and (one contradictory) rejection overlap on every feature → no separable feature → no move.
        val naps = listOf(c(NapLabel.CONFIRMED, 0.004), c(NapLabel.CONFIRMED, 0.010), c(NapLabel.CONFIRMED, 0.012))
        val outliers = listOf(c(NapLabel.REJECTED, 0.003), c(NapLabel.REJECTED, 0.005), c(NapLabel.REJECTED, 0.006))
        val r = NapPersonalizer.personalize(naps + outliers, minPerClass = 1)
        assertFalse("overlap on all features → stay provisional", r.movedFromProvisional)
        assertEquals(NapConfig().quietSmoothedG, r.config.quietSmoothedG, 1e-9)
    }

    @Test fun oscillatingLabels_moveBoundedPerPassByHysteresis() {
        val naps = listOf(c(NapLabel.CONFIRMED, 0.004), c(NapLabel.CONFIRMED, 0.010), c(NapLabel.CONFIRMED, 0.012))
        val rejects = listOf(c(NapLabel.REJECTED, 0.05), c(NapLabel.REJECTED, 0.05), c(NapLabel.REJECTED, 0.05))
        var cfg = NapConfig()
        var ver = 0
        var prev = cfg.quietSmoothedG
        repeat(4) {
            val r = NapPersonalizer.personalize(naps + rejects, base = cfg, baseVersion = ver, minPerClass = 1)
            assertTrue(
                "each pass moves at most one hysteresis step",
                Math.abs(r.config.quietSmoothedG - prev) <= NapPersonalizer.QUIET_STEP + 1e-9,
            )
            prev = r.config.quietSmoothedG
            cfg = r.config
            ver = r.snapshot.thresholdVersion
        }
    }
}
