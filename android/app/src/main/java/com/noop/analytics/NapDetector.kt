package com.noop.analytics

import com.noop.data.GravitySample
import com.noop.data.HrSample

/*
 * NapDetector.kt — pure, DB-free short-nap candidate detection (Android, #naps).
 *
 * NOOP's [SleepStager] cannot see short daytime naps: a run must exceed minSleepMin = 60 to count,
 * and a daytime-centered window faces an even stricter daytimeMinSleepMin = 90 + HR-dip bar. Anything
 * from a ~5-minute lie-down to a 30-minute nap dies at the 60-min gate. This detector is the additive,
 * ISOLATED short-nap path: it never touches [SleepStager]'s night logic, [AnalyticsEngine]'s daily
 * aggregates, or recovery — a [NapWindow] is a distinct value type from [DetectedSleep].
 *
 * SIGNAL MODEL (calibrated from 3 real WHOOP-4.0 naps + negatives, see PLAN Calibration Log):
 *  - PRIMARY: sustained ultra-stillness. The smoothed per-sample gravity delta (reusing
 *    [WorkoutDetector.activitySeries] + [WorkoutDetector.smoothedIntensity]) stays under
 *    [NapConfig.quietSmoothedG] continuously for >= [NapConfig.minNapMinutes]. Stillness is PRIMARY
 *    because this is the only signal that separates a nap from quiet sitting: quiet-sitting carries
 *    micro-movements (reaches, shifts) every few minutes that pop the smoothed signal above the
 *    threshold and break the sustained run, while a real nap stays continuously still.
 *  - SECONDARY: an HR dip. Used as pass / weak / unavailable EVIDENCE, never a universal hard gate —
 *    a strong (ultra-still) short candidate qualifies on stillness alone even when HR doesn't dip
 *    (the captured 8-min nap's HR sat ~3% ABOVE the corrected resting median, yet it was a real nap).
 *    A merely MODERATE-still run, by contrast, needs the HR dip to confirm — otherwise a still-but-
 *    awake stretch (motionless reading, HR at baseline) would be mislabelled a nap.
 *
 * TWO-PHASE BASELINE: the HR baseline is derived AFTER the still-runs are found, as the median HR
 * over the day EXCLUDING the candidate windows and any high-motion (exercise) stretches. An 8 h or
 * whole-window median that includes the nap itself (and post-nap exercise) is self-depressed/inflated
 * and is the wrong reference — see PLAN Round 1 #3 / Round 2 #1.
 *
 * TRI-STATE, NEVER A SILENT "no": each evaluated still-run is [NapVerdict.NAP], [NapVerdict.NOT_NAP],
 * or [NapVerdict.INCONCLUSIVE]; a device whose gravity is too sparse to trust returns
 * [NapResult.Ineligible] rather than a bogus "none". Missing evidence is reported, not collapsed.
 *
 * PURITY: no Context, no I/O, no wall-clock reads — mirrors [SleepStager]'s pure signature. Active-
 * hours bounds + tz offset are passed IN (the live [com.noop.ble.WhoopBleClient] harness reads them
 * and feeds them down); the detector owns its window math and never imports the ui-layer prefs.
 *
 * Thresholds are PROVISIONAL constants (re-derived per-user at runtime by NapPersonalizer). All
 * `ts`/`start`/`end` are wall-clock unix SECONDS (Long). Outputs are APPROXIMATE, not medical advice.
 */

/** HR-dip evidence strength for one candidate still-run (the SECONDARY nap signal). */
enum class NapHrEvidence {
    /** Mean HR <= baseline x hrDipMult — a clear cardiac dip. */
    PASS,
    /** Some dip (hrDipMult < ratio <= hrWeakMult) — admits a nap only together with stillness. */
    WEAK,
    /** No dip (ratio > hrWeakMult) — HR argues against sleep. */
    CONTRADICTS,
    /** No usable HR evidence (no HR in window / too few samples / no baseline). */
    UNAVAILABLE,
}

/** The verdict for one evaluated ultra-still run. */
enum class NapVerdict {
    /** A short-nap candidate to surface for review. */
    NAP,
    /** Still, but HR clearly argues against sleep (motionless-but-awake) → not surfaced. */
    NOT_NAP,
    /** Strong stillness but HR evidence is unavailable → honestly unjudged (not silently dropped). */
    INCONCLUSIVE,
}

/** Why the whole detection could not run (device-level, not per-window). */
enum class NapIneligibleReason {
    /** Gravity is too sparse (WHOOP 5/MG backfill, or heavy off-wrist gaps) for the ultra-still test. */
    SPARSE_GRAVITY,
}

/**
 * The detector's per-candidate feature vector — persisted verbatim on a [com.noop.data] NapCandidate so
 * NapPersonalizer can train on the detector's OWN statistics (never the retired raw per-minute delta).
 */
data class NapFeatures(
    /** Mean of the smoothed motion over the run (the discriminating ultra-still statistic). */
    val smoothedMeanG: Double,
    /** Minimum smoothed motion over the run. */
    val smoothedMinG: Double,
    /** Sustained-quiet duration (minutes). */
    val quietRunMinutes: Double,
    /** Gravity sample density inside the run (samples/min) — the eligibility evidence. */
    val samplesPerMin: Double,
    /** Largest inter-sample gravity gap inside the run (seconds). */
    val maxGapS: Double,
    /** Corrected resting baseline used for the HR ratio (null when no usable baseline). */
    val baselineHr: Double?,
    /** Mean HR inside the run (null when no HR samples). */
    val meanHr: Double?,
    /** meanHr / baselineHr (null when either is unavailable). */
    val hrRatio: Double?,
    /** HR-dip evidence strength. */
    val hrEvidence: NapHrEvidence,
)

/** One evaluated ultra-still run: its window, verdict, and detector features. */
data class NapWindow(
    val start: Long,
    val end: Long,
    val verdict: NapVerdict,
    val features: NapFeatures,
)

/** The detector outcome: either it could not run (Ineligible) or it evaluated every still-run. */
sealed interface NapResult {
    /** The gravity stream was too sparse to trust the ultra-still test at all. */
    data class Ineligible(val reason: NapIneligibleReason) : NapResult

    /**
     * The detector ran. [windows] holds every evaluated ultra-still run with its verdict — possibly
     * empty (= "None": no sustained-still stretch at all in active hours).
     */
    data class Detected(val windows: List<NapWindow>) : NapResult {
        /** The surfaced nap candidates (verdict == NAP). */
        val naps: List<NapWindow> get() = windows.filter { it.verdict == NapVerdict.NAP }

        /** Strong-still runs we could not judge for lack of HR evidence. */
        val inconclusive: List<NapWindow> get() = windows.filter { it.verdict == NapVerdict.INCONCLUSIVE }
    }
}

/**
 * PROVISIONAL nap-detection tunables. Every threshold is a rough seed re-derived per-user at runtime by
 * NapPersonalizer (Phase C) from this user's own confirmed/rejected labels — do NOT treat them as proven.
 * In particular the gravity thresholds are guesses against the detector's SMOOTHED statistic, which is a
 * different quantity from the raw per-minute delta measured during calibration (PLAN Round 1 #1).
 */
data class NapConfig(
    /** Smoothed motion (g) ceiling to even be a candidate still-run. PROVISIONAL. */
    val quietSmoothedG: Double = NapDetector.DEFAULT_QUIET_SMOOTHED_G,
    /**
     * Ultra-still smoothed-motion (g) bound. At/below this the stillness is strong enough that the run
     * is a nap on stillness alone (HR may be weak or absent); the captured 8-min nap lives here.
     * PROVISIONAL.
     */
    val strongQuietSmoothedG: Double = NapDetector.DEFAULT_STRONG_QUIET_SMOOTHED_G,
    /** A still run must last at least this long (minutes) to be a nap candidate. PROVISIONAL. */
    val minNapMinutes: Int = NapDetector.DEFAULT_MIN_NAP_MINUTES,
    /** Mean HR <= baseline x this is a clear HR dip (PASS). PROVISIONAL. */
    val hrDipMult: Double = NapDetector.DEFAULT_HR_DIP_MULT,
    /** Mean HR <= baseline x this (but above hrDipMult) is a WEAK dip. PROVISIONAL. */
    val hrWeakMult: Double = NapDetector.DEFAULT_HR_WEAK_MULT,
    /**
     * Trailing rolling-mean window (seconds) for the motion signal — nap-specific, deliberately NOT the
     * 240 s ambulation smoother ([SedentaryDetector.DEFAULT_SMOOTH_WINDOW_S]): a 4-min trailing mean
     * distorts a short nap's entry/exit and washes out the very micro-movements that separate quiet
     * sitting from sleep (PLAN Round 1 #2). PROVISIONAL.
     */
    val napSmoothWindowS: Double = NapDetector.DEFAULT_NAP_SMOOTH_WINDOW_S,
    /** Smoothed motion (g) above which a stretch is "exercise" and excluded from the HR baseline. */
    val baselineActiveThresholdG: Double = NapDetector.DEFAULT_BASELINE_ACTIVE_THRESHOLD_G,
    /** Eligibility floor: fewer than this many gravity samples/min ⇒ SPARSE_GRAVITY. PROVISIONAL. */
    val minSamplesPerMin: Double = NapDetector.DEFAULT_MIN_SAMPLES_PER_MIN,
    /** A gravity gap longer than this (seconds) breaks a still-run; median gap above it ⇒ sparse. */
    val maxGapS: Long = NapDetector.DEFAULT_MAX_GAP_S,
    /** Fewer than this many HR samples inside a run ⇒ HR evidence UNAVAILABLE for it. */
    val minHrSamplesInWindow: Int = NapDetector.DEFAULT_MIN_HR_SAMPLES_IN_WINDOW,
    /** Fewer than this many non-excluded HR samples ⇒ no usable corrected baseline. */
    val minBaselineHrSamples: Int = NapDetector.DEFAULT_MIN_BASELINE_HR_SAMPLES,
    /** Gate candidates to the active-hours window by their CENTER time (a nap, not night sleep). */
    val activeHoursEnabled: Boolean = true,
    /** Active-hours window start, local minute-of-day [0,1440). PROVISIONAL nap default 09:00. */
    val activeStartMinutes: Int = NapDetector.DEFAULT_NAP_ACTIVE_START_MIN,
    /** Active-hours window end, local minute-of-day [0,1440). PROVISIONAL nap default 21:00. */
    val activeEndMinutes: Int = NapDetector.DEFAULT_NAP_ACTIVE_END_MIN,
)

object NapDetector {

    /**
     * Detector identity (PLAN Round 2 #4). [DETECTOR_VERSION] bumps when the detection ALGORITHM changes;
     * [FEATURE_VERSION] bumps when the persisted [NapFeatures] DEFINITION changes. NapPersonalizer only
     * trains across candidates that share the feature version, so a recompute is never silently mixed.
     */
    const val DETECTOR_VERSION: Int = 1
    const val FEATURE_VERSION: Int = 1

    // ── PROVISIONAL thresholds (Step 2 — re-derived per-user by NapPersonalizer, Phase C) ────────────
    //
    // Gravity thresholds are guesses against the detector's SMOOTHED statistic (a trailing rolling mean
    // of per-sample L2 gravity deltas), which is NOT the raw per-minute delta logged during calibration
    // (PLAN Round 1 #1). They are seeds to be re-derived from the detector's own logged features.

    /** Candidate still-run ceiling (smoothed g). Naps smooth well below this; desk-work sits above it. */
    const val DEFAULT_QUIET_SMOOTHED_G: Double = 0.02

    /** Ultra-still bound (smoothed g): below it, stillness alone qualifies a nap regardless of HR. */
    const val DEFAULT_STRONG_QUIET_SMOOTHED_G: Double = 0.008

    /** Short-nap floor (minutes). 5 includes the captured ~8-min nap (2026-06-17 decision). */
    const val DEFAULT_MIN_NAP_MINUTES: Int = 5

    /** Clear HR-dip multiplier (PASS): mean HR at/under baseline x this. Both real naps cleared 0.90. */
    const val DEFAULT_HR_DIP_MULT: Double = 0.90

    /** Weak HR-dip ceiling: a moderate-still run with ratio in (0.90, 0.95] still confirms as a nap. */
    const val DEFAULT_HR_WEAK_MULT: Double = 0.95

    /** Nap-specific motion smoothing window (seconds) — NOT the 240 s ambulation smoother. */
    const val DEFAULT_NAP_SMOOTH_WINDOW_S: Double = 90.0

    /** Smoothed motion (g) above which a stretch is treated as exercise for baseline exclusion. */
    const val DEFAULT_BASELINE_ACTIVE_THRESHOLD_G: Double = 0.15

    /** Dense-gravity eligibility floor (samples/min). WHOOP 4.0 streams ~60/min; 5/MG backfill is sparse. */
    const val DEFAULT_MIN_SAMPLES_PER_MIN: Double = 20.0

    /** Inter-sample gravity gap (seconds) that breaks a still-run; a median gap above it ⇒ sparse. */
    const val DEFAULT_MAX_GAP_S: Long = 30L

    /** Minimum HR samples inside a run for its HR evidence to be usable. */
    const val DEFAULT_MIN_HR_SAMPLES_IN_WINDOW: Int = 5

    /** Minimum non-excluded HR samples for a usable corrected baseline. */
    const val DEFAULT_MIN_BASELINE_HR_SAMPLES: Int = 10

    /** Default nap active-hours window — daytime + evening (a still stretch at 03:00 is night sleep). */
    const val DEFAULT_NAP_ACTIVE_START_MIN: Int = 9 * 60   // 09:00
    const val DEFAULT_NAP_ACTIVE_END_MIN: Int = 21 * 60    // 21:00

    // ── Public API ───────────────────────────────────────────────────────────────────────────────

    /**
     * Detect short-nap candidates from the 1 Hz gravity (+ optional HR) store.
     *
     * @param gravity gravity stream (wall-clock unix seconds). < 2 samples → an empty [NapResult.Detected].
     * @param hr heart-rate stream (optional; absent/sparse HR makes a strong-still run INCONCLUSIVE).
     * @param tzOffsetSeconds wall-clock UTC offset (seconds east) for the local active-hours test, like
     *   [SleepStager.detectSleep]. Defaults to 0 so the pure function + tests stay UTC.
     * @param config PROVISIONAL thresholds + active-hours window (the harness feeds the personalized set).
     * @param baselineHrOverride optional pinned resting baseline; when null the detector computes the
     *   corrected two-phase baseline itself (median HR excluding candidate + exercise stretches).
     */
    fun detectNapCandidates(
        gravity: List<GravitySample>,
        hr: List<HrSample> = emptyList(),
        tzOffsetSeconds: Long = 0L,
        config: NapConfig = NapConfig(),
        baselineHrOverride: Double? = null,
    ): NapResult {
        val grav = gravity.sortedBy { it.ts }
        if (grav.size < 2) return NapResult.Detected(emptyList())

        // Eligibility: the ultra-still test is only trustworthy on a dense, low-gap stream.
        if (!isDenseEnough(grav, config)) return NapResult.Ineligible(NapIneligibleReason.SPARSE_GRAVITY)

        val motion = WorkoutDetector.activitySeries(grav)
        val smoothed = WorkoutDetector.smoothedIntensity(motion, config.napSmoothWindowS)
        val ts = motion.map { it.ts }

        // Phase 1: ultra-still candidate runs (smoothed < quietSmoothedG, sustained, gaps break the run).
        val stillRuns = buildStillRuns(ts, smoothed, config)
        if (stillRuns.isEmpty()) return NapResult.Detected(emptyList())

        // Active-hours gate on each run's CENTER (a nap is daytime/evening; a 03:00 stretch is sleep).
        val gated = stillRuns.filter { inActiveHours(it, config, tzOffsetSeconds) }
        if (gated.isEmpty()) return NapResult.Detected(emptyList())

        // Phase 2: corrected baseline = median HR EXCLUDING the candidate windows + exercise stretches.
        val hrS = hr.sortedBy { it.ts }
        val baseline = baselineHrOverride ?: correctedBaselineHr(hrS, ts, smoothed, gated, config)

        val windows = gated.map { run -> evaluateRun(run, ts, smoothed, hrS, baseline, config) }
        return NapResult.Detected(windows)
    }

    // ── Phase 1: ultra-still runs ──────────────────────────────────────────────────────────────────

    /** A half-open index range [from, to] over the motion timeline that stayed sustained-quiet. */
    internal data class StillRun(val from: Int, val to: Int, val start: Long, val end: Long)

    /**
     * Group contiguous samples whose smoothed motion stays under [NapConfig.quietSmoothedG] into runs of
     * at least [NapConfig.minNapMinutes]. A gap longer than [NapConfig.maxGapS] or an over-threshold
     * sample closes the current run (mirrors [SedentaryDetector.detectSedentaryBouts]'s run structure).
     */
    internal fun buildStillRuns(ts: List<Long>, smoothed: List<Double>, config: NapConfig): List<StillRun> {
        val n = ts.size
        // Onset-latency tolerance: the trailing smoother lags the true edges, so a run is measured a
        // little shorter than the real still stretch — without this a clean 5-min nap bordered by
        // movement (detected as ~4.5 min once the smoother catches up) would fail the floor. Subtract
        // the smoothing window from the gate, exactly as WorkoutDetector.detect does with motionSmoothS.
        val minS = config.minNapMinutes * 60L - config.napSmoothWindowS.toLong()
        val out = ArrayList<StillRun>()
        var runStart = -1
        fun close(endIdx: Int) {
            if (runStart in 0..endIdx) {
                val s = ts[runStart]
                val e = ts[endIdx]
                if (e - s >= minS) out.add(StillRun(runStart, endIdx, s, e))
            }
            runStart = -1
        }
        for (i in 0 until n) {
            if (i > 0 && ts[i] - ts[i - 1] > config.maxGapS) close(i - 1) // data gap ends the run
            if (smoothed[i] >= config.quietSmoothedG) {
                close(i - 1) // motion above the quiet ceiling ends the still run
            } else if (runStart < 0) {
                runStart = i
            }
        }
        close(n - 1)
        return out
    }

    // ── Phase 2: corrected baseline + per-run evaluation ───────────────────────────────────────────

    /**
     * Corrected resting baseline (bpm): median of HR samples that fall NEITHER inside a candidate nap
     * window NOR inside an exercise stretch (smoothed motion above [NapConfig.baselineActiveThresholdG]).
     * Excluding the nap removes the self-depression; excluding exercise removes the inflation. Null when
     * too few samples survive — the honest "no usable baseline" (PLAN Round 1 #3 / Round 2 #1).
     */
    internal fun correctedBaselineHr(
        hr: List<HrSample>,
        ts: List<Long>,
        smoothed: List<Double>,
        candidates: List<StillRun>,
        config: NapConfig,
    ): Double? {
        if (hr.isEmpty()) return null
        val active = activeRuns(ts, smoothed, config)
        val excluded = (candidates.map { it.start to it.end } + active).sortedBy { it.first }
        val kept = ArrayList<Double>(hr.size)
        for (s in hr) {
            if (excluded.any { s.ts in it.first..it.second }) continue
            kept.add(s.bpm.toDouble())
        }
        if (kept.size < config.minBaselineHrSamples) return null
        return HrvAnalyzer.median(kept)
    }

    /** Contiguous (start,end) stretches where the smoothed motion exceeds the exercise threshold. */
    internal fun activeRuns(ts: List<Long>, smoothed: List<Double>, config: NapConfig): List<Pair<Long, Long>> {
        val out = ArrayList<Pair<Long, Long>>()
        var start = -1
        for (i in ts.indices) {
            if (smoothed[i] > config.baselineActiveThresholdG) {
                if (start < 0) start = i
            } else if (start >= 0) {
                out.add(ts[start] to ts[i - 1])
                start = -1
            }
        }
        if (start >= 0) out.add(ts[start] to ts[ts.size - 1])
        return out
    }

    /** Evaluate one ultra-still run: compute features, classify HR evidence, decide the verdict. */
    internal fun evaluateRun(
        run: StillRun,
        ts: List<Long>,
        smoothed: List<Double>,
        hr: List<HrSample>,
        baseline: Double?,
        config: NapConfig,
    ): NapWindow {
        val seg = smoothed.subList(run.from, run.to + 1)
        val smoothedMean = seg.sum() / seg.size.toDouble()
        val smoothedMin = seg.minOrNull() ?: smoothedMean
        val durS = (run.end - run.start).toDouble()
        val durMin = durS / 60.0
        val samplesPerMin = if (durMin > 0) (run.to - run.from + 1) / durMin else 0.0
        var maxGap = 0.0
        for (i in (run.from + 1)..run.to) maxGap = maxOf(maxGap, (ts[i] - ts[i - 1]).toDouble())

        val hrSeg = hr.filter { it.ts in run.start..run.end }
        val meanHr = if (hrSeg.isEmpty()) null else hrSeg.sumOf { it.bpm }.toDouble() / hrSeg.size.toDouble()
        val ratio = if (meanHr != null && baseline != null && baseline > 0) meanHr / baseline else null

        val evidence = when {
            baseline == null || meanHr == null || hrSeg.size < config.minHrSamplesInWindow ->
                NapHrEvidence.UNAVAILABLE
            ratio!! <= config.hrDipMult -> NapHrEvidence.PASS
            ratio <= config.hrWeakMult -> NapHrEvidence.WEAK
            else -> NapHrEvidence.CONTRADICTS
        }

        val verdict = when {
            // No usable HR → honestly unjudged, never silently dropped.
            evidence == NapHrEvidence.UNAVAILABLE -> NapVerdict.INCONCLUSIVE
            // Ultra-still: stillness is primary — a nap even when HR doesn't dip (the captured 8-min nap).
            smoothedMean <= config.strongQuietSmoothedG -> NapVerdict.NAP
            // Moderate-still: needs the HR dip to confirm; otherwise it is motionless-but-awake.
            evidence == NapHrEvidence.PASS || evidence == NapHrEvidence.WEAK -> NapVerdict.NAP
            else -> NapVerdict.NOT_NAP
        }

        return NapWindow(
            start = run.start,
            end = run.end,
            verdict = verdict,
            features = NapFeatures(
                smoothedMeanG = smoothedMean,
                smoothedMinG = smoothedMin,
                quietRunMinutes = durMin,
                samplesPerMin = samplesPerMin,
                maxGapS = maxGap,
                baselineHr = baseline,
                meanHr = meanHr,
                hrRatio = ratio,
                hrEvidence = evidence,
            ),
        )
    }

    // ── Eligibility + active-hours (the detector's OWN pure helpers; no ui-layer import) ────────────

    /**
     * True when the gravity stream is dense enough to trust the ultra-still test: at least
     * [NapConfig.minSamplesPerMin] samples/min over its span AND a median inter-sample gap no larger than
     * [NapConfig.maxGapS]. Uses the MEDIAN gap (not the max) so one isolated off-wrist gap — which the
     * run-builder already breaks on — does not declare a whole dense night sparse.
     */
    internal fun isDenseEnough(grav: List<GravitySample>, config: NapConfig): Boolean {
        if (grav.size < 2) return false
        val spanS = (grav.last().ts - grav.first().ts).toDouble()
        if (spanS <= 0) return false
        val perMin = grav.size / (spanS / 60.0)
        if (perMin < config.minSamplesPerMin) return false
        return medianGapS(grav.map { it.ts }) <= config.maxGapS.toDouble()
    }

    /** Median spacing between consecutive timestamps (seconds); 0 for < 2 samples. */
    internal fun medianGapS(times: List<Long>): Double {
        if (times.size < 2) return 0.0
        val gaps = ArrayList<Double>(times.size - 1)
        for (i in 0 until times.size - 1) {
            val g = (times[i + 1] - times[i]).toDouble()
            if (g > 0) gaps.add(g)
        }
        if (gaps.isEmpty()) return 0.0
        gaps.sort()
        return gaps[gaps.size / 2]
    }

    /**
     * True when the run's CENTER, shifted to LOCAL time, lands in the active-hours window (or active-hours
     * gating is off). The center (not the edges) classifies a window straddling a band edge once, by where
     * it mostly sits — matching [SleepStager.isDaytimeCenter]. Reuses the analytics-layer window math
     * ([SedentaryDetector.localMinuteOfDay]/[SedentaryDetector.windowContains]); the ui-layer prefs are
     * never imported here.
     */
    internal fun inActiveHours(run: StillRun, config: NapConfig, tzOffsetSeconds: Long): Boolean {
        if (!config.activeHoursEnabled) return true
        val center = run.start + (run.end - run.start) / 2
        val mod = SedentaryDetector.localMinuteOfDay(center, tzOffsetSeconds)
        return SedentaryDetector.windowContains(mod, config.activeStartMinutes, config.activeEndMinutes)
    }
}
