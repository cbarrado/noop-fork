package com.noop.data

/**
 * NapCandidate.kt — the persisted shapes for the short-nap review/learning feature (#naps).
 *
 * These are PLAIN data classes serialized to JSON by [NapStore] (a dedicated SharedPreferences file) —
 * deliberately NOT Room `@Entity` types: the 2026-06-17 decision was to avoid any Room migration (the
 * repo has no Android migration test and a schema mismatch crashes on launch). Feature fields are plain
 * primitives so `com.noop.data` carries NO dependency on `com.noop.analytics` (no package cycle): the
 * BLE offload hook maps `NapDetector`'s `NapWindow` → these primitives.
 */

/** A nap candidate's review state. */
enum class NapLabel {
    /** Detected, awaiting the user's review-card decision. */
    PENDING,
    /** The user confirmed it was a nap. Training data for NapPersonalizer. */
    CONFIRMED,
    /** The user said it was NOT a nap. Scarce, valuable negative training data. */
    REJECTED,
    /** The user wasn't sure — surfaced-then-dismissed, EXCLUDED from training (PLAN Round 2 #7). */
    NOT_SURE,
}

/**
 * One detected short-nap candidate. Persisted verbatim so NapPersonalizer can train on the detector's
 * own features. [featureVersion]/[detectorVersion] pin which detector produced the features so training
 * never mixes incompatible definitions (PLAN Round 2 #4); [thresholdVersion] records the thresholds in
 * effect when it was detected.
 */
data class NapCandidate(
    /** Stable identity assigned once at first detection; never changes (survives boundary drift). */
    val id: String,
    val deviceId: String,
    val start: Long,
    val end: Long,
    // ── Detector features (the personalizer's training inputs) ──
    val smoothedMeanG: Double,
    val smoothedMinG: Double,
    val quietRunMinutes: Double,
    val samplesPerMin: Double,
    val maxGapS: Double,
    /** Corrected resting baseline used for the HR ratio (null when no usable baseline). */
    val baselineHr: Double?,
    /** meanHr / baselineHr (null when HR evidence was unavailable). */
    val hrRatio: Double?,
    /** `NapHrEvidence` name — PASS / WEAK / CONTRADICTS / UNAVAILABLE (display + training context). */
    val hrEvidence: String,
    // ── Versioning (Round 2 #4) ──
    val featureVersion: Int,
    val detectorVersion: Int,
    val thresholdVersion: Int,
    // ── Review state ──
    val label: NapLabel = NapLabel.PENDING,
    /** When first detected (unix seconds) — the prune-oldest ordering key. */
    val createdAt: Long,
    /** When labelled (unix seconds; 0 = not yet). */
    val labelledAt: Long = 0L,
) {
    /** Window center (unix seconds) — the stable-identity anchor. */
    val centerS: Long get() = start + (end - start) / 2

    /** Window length in minutes (for the "Possible nap · Nm" card). */
    val durationMinutes: Double get() = (end - start) / 60.0

    /** A definite confirm/reject — the only rows NapPersonalizer trains on (PENDING/NOT_SURE excluded). */
    val isTrainingData: Boolean get() = label == NapLabel.CONFIRMED || label == NapLabel.REJECTED
}

/**
 * Snapshot of the threshold constants in effect, persisted ATOMICALLY with the candidates (PLAN Round 3
 * #6 — after dropping Room it has no other home). Lets the personalization state survive a restart and
 * records the training cohort so a re-derivation is reproducible.
 */
data class NapThresholdSnapshot(
    val thresholdVersion: Int,
    val quietSmoothedG: Double,
    val strongQuietSmoothedG: Double,
    val hrDipMult: Double,
    val hrWeakMult: Double,
    val minNapMinutes: Int,
    /** Candidate ids folded into the threshold derivation that produced this snapshot. */
    val trainingCandidateIds: List<String> = emptyList(),
)
