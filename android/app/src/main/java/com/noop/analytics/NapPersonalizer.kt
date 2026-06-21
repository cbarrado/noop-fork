package com.noop.analytics

import com.noop.data.NapCandidate
import com.noop.data.NapLabel
import com.noop.data.NapThresholdSnapshot
import kotlin.math.abs
import kotlin.math.ceil

/*
 * NapPersonalizer.kt — transparent, on-device personalization of the nap-detection thresholds (#naps).
 *
 * NOT a black-box model: it reads the user's OWN confirmed/rejected candidates and, per feature, finds a
 * threshold that separates the two label clusters. Cold-start (or too few labels) returns the PROVISIONAL
 * constants unchanged. The whole thing is pure (analytics layer): no Context, no I/O — the caller reads the
 * labelled cohort from NapStore, calls [personalize], and persists the returned snapshot.
 *
 * ROBUSTNESS (PLAN Round 2 #5): a bare midpoint lets one bad label dominate, so this uses
 *  - a MINIMUM number of labels PER CLASS before moving any threshold off its provisional,
 *  - ROBUST QUANTILES (p10/p90, not min/max) of each cluster,
 *  - a SEPARABILITY gate — a threshold only moves on a feature whose clusters actually separate,
 *  - HARD GLOBAL BOUNDS + a per-pass step limit (hysteresis) so a threshold can't lurch or run away.
 *
 * COMPATIBILITY (PLAN Round 2 #4): only candidates whose feature/detector versions match the running
 * detector are trained on — features from an older detector are not comparable and are excluded.
 */

/** The personalization outcome: the config to run, its version, whether it left the provisionals, and the cohort. */
data class NapPersonalizationResult(
    val config: NapConfig,
    val snapshot: NapThresholdSnapshot,
    val movedFromProvisional: Boolean,
)

object NapPersonalizer {

    /** Minimum CONFIRMED and minimum REJECTED labels before any threshold leaves its provisional value. */
    const val DEFAULT_MIN_PER_CLASS: Int = 3

    // ── Hard global bounds — a derived threshold is always clamped into these (Round 2 #5) ───────────
    const val QUIET_SMOOTHED_G_MIN: Double = 0.005
    const val QUIET_SMOOTHED_G_MAX: Double = 0.05
    const val HR_DIP_MULT_MIN: Double = 0.80
    const val HR_DIP_MULT_MAX: Double = 0.95
    const val MIN_NAP_MINUTES_MIN: Int = 3
    const val MIN_NAP_MINUTES_MAX: Int = 15

    // ── Per-pass step limits (hysteresis): a threshold can move at most this far from `base` per pass ──
    const val QUIET_STEP: Double = 0.01
    const val HR_DIP_STEP: Double = 0.03
    const val MIN_NAP_STEP_MIN: Int = 2

    /** A move smaller than this (relative to base) is treated as noise and not adopted. */
    private const val QUIET_EPS: Double = 0.001
    private const val HR_EPS: Double = 0.005

    /**
     * Derive personalized thresholds from the labelled cohort.
     *
     * @param labelled the user's candidates (any label; PENDING/NOT_SURE are ignored as non-training).
     * @param base the thresholds currently in effect (the provisionals on cold start, else the last snapshot).
     * @param baseVersion the [NapThresholdSnapshot.thresholdVersion] currently in effect.
     * @param detectorVersion / featureVersion the RUNNING detector's versions — only matching candidates train.
     * @param minPerClass minimum labels per class before any threshold moves (Round 2 #5).
     */
    fun personalize(
        labelled: List<NapCandidate>,
        base: NapConfig = NapConfig(),
        baseVersion: Int = 0,
        detectorVersion: Int = NapDetector.DETECTOR_VERSION,
        featureVersion: Int = NapDetector.FEATURE_VERSION,
        minPerClass: Int = DEFAULT_MIN_PER_CLASS,
    ): NapPersonalizationResult {
        // Compatible training data only: definite confirm/reject AND the running detector's feature defn.
        val train = labelled.filter {
            it.isTrainingData && it.featureVersion == featureVersion && it.detectorVersion == detectorVersion
        }
        val naps = train.filter { it.label == NapLabel.CONFIRMED }
        val rejects = train.filter { it.label == NapLabel.REJECTED }

        // Cold start / single-class / too-few-per-class → keep the provisionals (no overfit on thin data).
        if (naps.size < minPerClass || rejects.size < minPerClass) {
            return NapPersonalizationResult(base, snapshotOf(base, baseVersion, train), movedFromProvisional = false)
        }

        // smoothedMeanG: naps cluster LOW, rejections HIGH (still-but-awake / micro-movement sits higher).
        val quiet = separateLowIsNap(
            napVals = naps.map { it.smoothedMeanG }, rejVals = rejects.map { it.smoothedMeanG },
            base = base.quietSmoothedG, hardMin = QUIET_SMOOTHED_G_MIN, hardMax = QUIET_SMOOTHED_G_MAX,
            maxStep = QUIET_STEP, eps = QUIET_EPS,
        )

        // hrRatio: a real nap dips LOW; only move the HR-dip bar if the clusters actually separate on HR
        // (they often don't — a low-resting-HR user's quiet sitting overlaps the nap dip; then HR is left be).
        val napHr = naps.mapNotNull { it.hrRatio }
        val rejHr = rejects.mapNotNull { it.hrRatio }
        val hrDip = separateLowIsNap(
            napVals = napHr, rejVals = rejHr,
            base = base.hrDipMult, hardMin = HR_DIP_MULT_MIN, hardMax = HR_DIP_MULT_MAX,
            maxStep = HR_DIP_STEP, eps = HR_EPS,
        )

        // quietRunMinutes: naps run LONGER than the spurious short stretches; raise the floor only if separable.
        val minNap = separateMinutesHighIsNap(
            napVals = naps.map { it.quietRunMinutes }, rejVals = rejects.map { it.quietRunMinutes },
            base = base.minNapMinutes,
        )

        val moved = quiet != base.quietSmoothedG || hrDip != base.hrDipMult || minNap != base.minNapMinutes
        val config = base.copy(quietSmoothedG = quiet, hrDipMult = hrDip, minNapMinutes = minNap)
        val version = if (moved) baseVersion + 1 else baseVersion
        return NapPersonalizationResult(config, snapshotOf(config, version, train), movedFromProvisional = moved)
    }

    // ── Per-feature robust separators ──────────────────────────────────────────────────────────────

    /** Low-is-nap: place the threshold between the nap cluster's p90 and the rejection cluster's p10. */
    private fun separateLowIsNap(
        napVals: List<Double>, rejVals: List<Double>,
        base: Double, hardMin: Double, hardMax: Double, maxStep: Double, eps: Double,
    ): Double {
        if (napVals.isEmpty() || rejVals.isEmpty()) return base
        val napHi = quantile(napVals, 0.90)
        val rejLo = quantile(rejVals, 0.10)
        if (napHi >= rejLo) return base // clusters overlap on this feature → don't move it
        val mid = (napHi + rejLo) / 2.0
        val limited = mid.coerceIn(hardMin, hardMax).coerceIn(base - maxStep, base + maxStep)
        return if (abs(limited - base) < eps) base else limited
    }

    /** High-is-nap (minutes): place the floor between the rejections' p90 and the naps' p10, integer minutes. */
    private fun separateMinutesHighIsNap(napVals: List<Double>, rejVals: List<Double>, base: Int): Int {
        if (napVals.isEmpty() || rejVals.isEmpty()) return base
        val napLo = quantile(napVals, 0.10)
        val rejHi = quantile(rejVals, 0.90)
        if (rejHi >= napLo) return base // not separable on duration → keep base
        val mid = (rejHi + napLo) / 2.0
        val limited = mid.toInt()
            .coerceIn(MIN_NAP_MINUTES_MIN, MIN_NAP_MINUTES_MAX)
            .coerceIn(base - MIN_NAP_STEP_MIN, base + MIN_NAP_STEP_MIN)
        return limited
    }

    /** Nearest-rank quantile (q in [0,1]); mirrors [WorkoutDetector.deriveRestingHR]'s ceil-rank idiom. */
    internal fun quantile(values: List<Double>, q: Double): Double {
        if (values.isEmpty()) return 0.0
        val sorted = values.sorted()
        val rank = maxOf(1, ceil(q * sorted.size).toInt())
        return sorted[minOf(rank, sorted.size) - 1]
    }

    private fun snapshotOf(config: NapConfig, version: Int, train: List<NapCandidate>) = NapThresholdSnapshot(
        thresholdVersion = version,
        quietSmoothedG = config.quietSmoothedG,
        strongQuietSmoothedG = config.strongQuietSmoothedG,
        hrDipMult = config.hrDipMult,
        hrWeakMult = config.hrWeakMult,
        minNapMinutes = config.minNapMinutes,
        trainingCandidateIds = train.map { it.id },
    )
}
