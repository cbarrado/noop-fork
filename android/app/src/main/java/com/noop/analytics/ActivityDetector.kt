package com.noop.analytics

import com.noop.data.GravitySample

/*
 * ActivityDetector.kt — gravity-based SEDENTARY ("haven't moved from my seat") detection.
 *
 * The WHOOP 4.0 exposes no step count over BLE, only the wrist accelerometer (and only via the ~15-min
 * historical offload). Sedentary time therefore has to be inferred from gravity. The wrist moves
 * constantly at a desk (typing, reaching), so "wrist stillness" is the wrong signal; what a "time to
 * move" reminder actually needs is the ABSENCE OF AMBULATION (walking around).
 *
 * [detectSedentaryBouts] smooths the per-record gravity delta (reusing [WorkoutDetector.activitySeries])
 * over [smoothWindowS] and calls any stretch where that smoothed signal stays at/under [moveThresholdG]
 * — i.e. no sustained walking — a sedentary bout. Typing and isolated reaches average out and keep the
 * bout alive; sustained walking pushes the smoothed signal over the threshold and ends it. The defaults
 * were calibrated from on-wrist data (desk ≈ 0.05-0.10 g smoothed, walking ≈ 0.2-0.4 g).
 *
 * All `ts`/`start`/`end` are wall-clock unix SECONDS (Long). Outputs are APPROXIMATE, not medical advice.
 */
object ActivityDetector {

    /** Smoothed wrist-motion above this (g) counts as "walking around", ending a sedentary bout. */
    const val defaultMoveThresholdG: Double = 0.15

    /** Rolling-mean window (seconds) for the movement signal — long enough that desk reaches / typing
     *  flurries average out (90 s let isolated reaches fragment a stretch in on-wrist testing), short
     *  enough that sustained walking still crosses the threshold within a minute or two. */
    const val smoothWindowS: Double = 240.0

    /** Break a sedentary bout when the inter-record time gap exceeds this (seconds). Also the freshness
     *  tolerance the live path uses to decide a bout is still "current". */
    const val maxGapS: Long = 20 * 60

    /** Default minimum sedentary-bout length (minutes) when the caller doesn't pass a user threshold. */
    const val defaultMinMinutes: Int = 15

    /**
     * Detect SEDENTARY bouts: stretches where the smoothed wrist-motion stays at/under [moveThresholdG]
     * — the user hasn't walked around — for ≥ [minMinutes]. Typing and the occasional reach stay below
     * the threshold and keep the bout alive; sustained walking ends it, as does a data gap > [maxGapS].
     */
    fun detectSedentaryBouts(
        gravity: List<GravitySample>,
        moveThresholdG: Double = defaultMoveThresholdG,
        minMinutes: Int = defaultMinMinutes,
        smoothWindowSeconds: Double = smoothWindowS,
    ): List<InactivityPeriod> {
        val rows = gravity.sortedBy { it.ts }
        if (rows.size < 2) return emptyList()
        val motion = WorkoutDetector.activitySeries(rows)
        val smoothed = WorkoutDetector.smoothedIntensity(motion, smoothWindowSeconds)
        val ts = motion.map { it.ts }
        val n = ts.size
        val minS = minMinutes * 60L

        val out = ArrayList<InactivityPeriod>()
        var runStart = -1
        fun closeRun(endIdx: Int) {
            if (runStart in 0..endIdx) {
                val s = ts[runStart]
                val e = ts[endIdx]
                if (e - s >= minS) out.add(InactivityPeriod(s, e, (e - s).toDouble()))
            }
            runStart = -1
        }
        for (i in 0 until n) {
            if (i > 0 && ts[i] - ts[i - 1] > maxGapS) closeRun(i - 1) // data gap ends the run
            if (smoothed[i] > moveThresholdG) {
                closeRun(i - 1) // walking-level motion ends the sedentary run
            } else if (runStart < 0) {
                runStart = i
            }
        }
        closeRun(n - 1)
        return out
    }
}
