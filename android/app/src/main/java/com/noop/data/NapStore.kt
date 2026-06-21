package com.noop.data

import android.content.Context
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * NapStore — JSON/SharedPreferences persistence for short-nap candidates (#naps). NO Room, NO migration
 * (2026-06-17 decision: avoid the crash-on-launch risk of a Room migration with no Android migration test).
 *
 * Mirrors [MoodStore]'s injected-storage-function pattern so it is unit-testable with in-memory strings
 * (no Robolectric): the primary constructor takes [load]/[save]/[onCorrupt]/[log]; [get] binds the real
 * SharedPreferences. It MUST be used as the app-scoped singleton via [get] so the review card's `setLabel`
 * and the offload hook's `recordOffload` share ONE mutex — otherwise a stale in-memory list could restore a
 * PENDING or lose a just-made label (PLAN Round 3 #2).
 *
 * Durability + atomicity (PLAN Round 3 #1): the candidate list + processing high-water mark + threshold
 * snapshot are ONE JSON object written with a single durable `commit()` under one mutex; every mutation
 * re-reads before writing, so a crash between writes can't desync them and two offloads can't clobber.
 *
 * Identity (PLAN Round 3 #3): a detection matches an existing candidate by interval overlap OR window-
 * center within a drift margin (keyed by deviceId) — NOT a rounded bucket. A PENDING match is updated in
 * place (a nap that grows across offloads or shifts under new thresholds stays ONE row); a CONFIRMED /
 * REJECTED / NOT_SURE match is left untouched (a rejected region is never resurfaced as a new PENDING).
 *
 * Corruption (PLAN Round 3 #5): an ABSENT file is a clean first run; an UNREADABLE one is QUARANTINED
 * (copied aside) BEFORE any overwrite so labels are never silently dropped, and individual records missing
 * required fields are excluded (not defaulted into trainable rows).
 *
 * BACKUP TRADEOFF (verified): [DataBackup] snapshots only the SQLite DB file, NOT SharedPreferences — so
 * nap candidates/labels do NOT round-trip through backup/restore. Accepted: labels are local personalization
 * and re-accumulate. On a DB-only restore with no prefs, the hook initializes the high-water mark so old
 * restored history isn't replayed as fresh naps (PLAN Round 3 #8).
 */
class NapStore(
    private val load: () -> String?,
    private val save: (String) -> Unit,
    private val onCorrupt: (String) -> Unit = {},
    private val log: (String) -> Unit = {},
    private val maxPending: Int = MAX_PENDING,
    private val maxTotal: Int = MAX_TOTAL,
    private val minPerClass: Int = MIN_PER_CLASS,
    private val driftMarginS: Long = DRIFT_MARGIN_S,
) {
    private val mutex = Mutex()

    private data class NapState(
        val candidates: List<NapCandidate>,
        val highWater: Long,
        val snapshot: NapThresholdSnapshot?,
    ) {
        companion object { val EMPTY = NapState(emptyList(), 0L, null) }
    }

    // ── Reads ────────────────────────────────────────────────────────────────────────────────────

    /** Newest sensor ts already folded into the card (0 = never). Drives the offload window. */
    suspend fun highWater(): Long = mutex.withLock { loadState().highWater }

    /** All PENDING candidates (the review-card queue), newest first. */
    suspend fun pending(): List<NapCandidate> = mutex.withLock {
        loadState().candidates.filter { it.label == NapLabel.PENDING }.sortedByDescending { it.start }
    }

    /** Confirmed naps, newest first (for a "Recent naps" read-only list). */
    suspend fun confirmed(): List<NapCandidate> = mutex.withLock {
        loadState().candidates.filter { it.label == NapLabel.CONFIRMED }.sortedByDescending { it.start }
    }

    /** The labelled training cohort (CONFIRMED + REJECTED only). */
    suspend fun trainingData(): List<NapCandidate> = mutex.withLock {
        loadState().candidates.filter { it.isTrainingData }
    }

    /** Every stored candidate (any label). */
    suspend fun all(): List<NapCandidate> = mutex.withLock { loadState().candidates.toList() }

    /** The persisted threshold snapshot, or null before the first personalization pass. */
    suspend fun snapshot(): NapThresholdSnapshot? = mutex.withLock { loadState().snapshot }

    // ── Writes (all atomic, re-read-before-write under one mutex) ──────────────────────────────────

    /**
     * Fold a completed offload's detections into the store and advance the high-water mark — ONE atomic
     * transaction. New windows become PENDING; matches update/skip per the identity policy; [newMax] (the
     * newest sensor ts seen this offload) advances `highWater = max(existing, newMax)` INSIDE the lock.
     */
    suspend fun recordOffload(
        detections: List<NapCandidate>,
        newMax: Long,
        snapshot: NapThresholdSnapshot? = null,
    ) = mutex.withLock {
        val state = loadState()
        val list = state.candidates.toMutableList()
        for (det in detections) upsertOne(list, det)
        val dropped = prune(list)
        saveState(NapState(list, maxOf(state.highWater, newMax), snapshot ?: state.snapshot))
        if (dropped > 0) log("NapStore: pruned $dropped non-training candidate(s) over cap.")
    }

    /** Initialize the high-water mark on a clean first run / post-restore so old history isn't replayed. */
    suspend fun initHighWaterIfUnset(value: Long) = mutex.withLock {
        val state = loadState()
        if (state.highWater <= 0L) saveState(state.copy(highWater = value))
    }

    /** Apply the user's review-card decision. Re-reads before writing so an interleaved offload can't undo it. */
    suspend fun setLabel(id: String, label: NapLabel, nowSec: Long): Boolean = mutex.withLock {
        val state = loadState()
        val idx = state.candidates.indexOfFirst { it.id == id }
        if (idx < 0) return@withLock false
        val list = state.candidates.toMutableList()
        list[idx] = list[idx].copy(label = label, labelledAt = nowSec)
        saveState(state.copy(candidates = list))
        true
    }

    /** Persist a personalization threshold snapshot atomically with the candidates. */
    suspend fun saveSnapshot(snapshot: NapThresholdSnapshot) = mutex.withLock {
        val state = loadState()
        saveState(state.copy(snapshot = snapshot))
    }

    // ── Identity + overlap policy ──────────────────────────────────────────────────────────────────

    private fun matches(a: NapCandidate, b: NapCandidate): Boolean {
        if (a.deviceId != b.deviceId) return false
        val overlap = a.start <= b.end && b.start <= a.end
        val centerClose = Math.abs(a.centerS - b.centerS) <= driftMarginS
        return overlap || centerClose
    }

    private fun upsertOne(list: MutableList<NapCandidate>, det: NapCandidate) {
        val idx = list.indexOfFirst { matches(it, det) }
        if (idx < 0) {
            list.add(det.copy(id = uniqueId(list, det.id)))
            return
        }
        val existing = list[idx]
        // PENDING → refresh boundaries/features in place (keep the stable id/createdAt/label). A CONFIRMED/
        // REJECTED/NOT_SURE region is the user's verdict and is left untouched (no resurrection, no duplicate).
        if (existing.label == NapLabel.PENDING) {
            list[idx] = det.copy(id = existing.id, createdAt = existing.createdAt, label = NapLabel.PENDING)
        }
    }

    /** Ensure a fresh detection's id doesn't collide with a distinct existing row (Round 3 #3 suffix). */
    private fun uniqueId(list: List<NapCandidate>, base: String): String {
        if (list.none { it.id == base }) return base
        var n = 2
        while (list.any { it.id == "$base#$n" }) n++
        return "$base#$n"
    }

    // ── Prune: review-cache retention SEPARATE from training retention (Round 3 #4) ────────────────

    /** Returns the number of rows dropped. Prunes PENDING/NOT_SURE first; never the scarce labelled negatives. */
    private fun prune(list: MutableList<NapCandidate>): Int {
        var dropped = 0
        val nonTraining = list.filter { !it.isTrainingData }
        if (nonTraining.size > maxPending) {
            val drop = nonTraining.sortedBy { it.createdAt }.take(nonTraining.size - maxPending).toHashSet()
            list.removeAll(drop); dropped += drop.size
        }
        if (list.size > maxTotal) {
            // Only beyond the hard total cap do we touch labelled rows, and only the OLDEST ones beyond a
            // per-class floor — so CONFIRMED and (scarce) REJECTED training data survives.
            val confirmed = list.filter { it.label == NapLabel.CONFIRMED }.sortedBy { it.createdAt }
            val rejected = list.filter { it.label == NapLabel.REJECTED }.sortedBy { it.createdAt }
            val overflow = list.size - maxTotal
            val droppable = (confirmed.take(maxOf(0, confirmed.size - minPerClass)) +
                rejected.take(maxOf(0, rejected.size - minPerClass)))
                .sortedBy { it.createdAt }.take(overflow).toHashSet()
            list.removeAll(droppable); dropped += droppable.size
        }
        return dropped
    }

    // ── Tolerant parse / serialize (single atomic blob) ────────────────────────────────────────────

    private fun loadState(): NapState {
        val raw = load() ?: return NapState.EMPTY // absent == clean first run (distinct from corrupt)
        val obj = try {
            JSONObject(raw)
        } catch (e: JSONException) {
            onCorrupt(raw); log("NapStore: quarantined unreadable state.")
            return NapState.EMPTY
        }
        if (obj.optInt("schemaVersion", -1) < 1) {
            onCorrupt(raw); log("NapStore: quarantined state with missing/old schema.")
            return NapState.EMPTY
        }
        val cands = ArrayList<NapCandidate>()
        val arr = obj.optJSONArray("candidates") ?: JSONArray()
        var skipped = 0
        for (i in 0 until arr.length()) {
            val rec = arr.optJSONObject(i)?.let { parseCandidate(it) }
            if (rec != null) cands.add(rec) else skipped++
        }
        if (skipped > 0) log("NapStore: skipped $skipped invalid candidate record(s).")
        val snap = obj.optJSONObject("thresholdSnapshot")?.let { parseSnapshot(it) }
        return NapState(cands, obj.optLong("highWater", 0L), snap)
    }

    /** Returns null for a record missing/ill-typed in a REQUIRED field (excluded, never defaulted-in). */
    private fun parseCandidate(o: JSONObject): NapCandidate? = try {
        if (!o.has("start") || !o.has("end") || !o.has("label") ||
            !o.has("featureVersion") || !o.has("detectorVersion")
        ) {
            null
        } else {
            val label = NapLabel.valueOf(o.getString("label"))
            val start = o.getLong("start")
            val end = o.getLong("end")
            if (end <= start) {
                null
            } else {
                NapCandidate(
                    id = o.optString("id", start.toString()),
                    deviceId = o.optString("deviceId", ""),
                    start = start,
                    end = end,
                    smoothedMeanG = o.optDouble("smoothedMeanG", 0.0),
                    smoothedMinG = o.optDouble("smoothedMinG", 0.0),
                    quietRunMinutes = o.optDouble("quietRunMinutes", 0.0),
                    samplesPerMin = o.optDouble("samplesPerMin", 0.0),
                    maxGapS = o.optDouble("maxGapS", 0.0),
                    baselineHr = if (o.isNull("baselineHr")) null else o.optDouble("baselineHr"),
                    hrRatio = if (o.isNull("hrRatio")) null else o.optDouble("hrRatio"),
                    hrEvidence = o.optString("hrEvidence", "UNAVAILABLE"),
                    featureVersion = o.getInt("featureVersion"),
                    detectorVersion = o.getInt("detectorVersion"),
                    thresholdVersion = o.optInt("thresholdVersion", 0),
                    label = label,
                    createdAt = o.optLong("createdAt", start),
                    labelledAt = o.optLong("labelledAt", 0L),
                )
            }
        }
    } catch (e: JSONException) {
        null
    } catch (e: IllegalArgumentException) {
        null // unknown NapLabel enum name
    }

    private fun parseSnapshot(o: JSONObject): NapThresholdSnapshot? = try {
        val ids = ArrayList<String>()
        o.optJSONArray("trainingCandidateIds")?.let { a -> for (i in 0 until a.length()) ids.add(a.getString(i)) }
        NapThresholdSnapshot(
            thresholdVersion = o.getInt("thresholdVersion"),
            quietSmoothedG = o.getDouble("quietSmoothedG"),
            strongQuietSmoothedG = o.getDouble("strongQuietSmoothedG"),
            hrDipMult = o.getDouble("hrDipMult"),
            hrWeakMult = o.getDouble("hrWeakMult"),
            minNapMinutes = o.getInt("minNapMinutes"),
            trainingCandidateIds = ids,
        )
    } catch (e: JSONException) {
        null
    }

    private fun saveState(state: NapState) {
        val obj = JSONObject()
        obj.put("schemaVersion", SCHEMA_VERSION)
        obj.put("highWater", state.highWater)
        val arr = JSONArray()
        for (c in state.candidates) arr.put(candidateToJson(c))
        obj.put("candidates", arr)
        state.snapshot?.let { obj.put("thresholdSnapshot", snapshotToJson(it)) }
        save(obj.toString())
    }

    private fun candidateToJson(c: NapCandidate) = JSONObject().apply {
        put("id", c.id)
        put("deviceId", c.deviceId)
        put("start", c.start)
        put("end", c.end)
        put("smoothedMeanG", c.smoothedMeanG)
        put("smoothedMinG", c.smoothedMinG)
        put("quietRunMinutes", c.quietRunMinutes)
        put("samplesPerMin", c.samplesPerMin)
        put("maxGapS", c.maxGapS)
        put("baselineHr", c.baselineHr ?: JSONObject.NULL)
        put("hrRatio", c.hrRatio ?: JSONObject.NULL)
        put("hrEvidence", c.hrEvidence)
        put("featureVersion", c.featureVersion)
        put("detectorVersion", c.detectorVersion)
        put("thresholdVersion", c.thresholdVersion)
        put("label", c.label.name)
        put("createdAt", c.createdAt)
        put("labelledAt", c.labelledAt)
    }

    private fun snapshotToJson(s: NapThresholdSnapshot) = JSONObject().apply {
        put("thresholdVersion", s.thresholdVersion)
        put("quietSmoothedG", s.quietSmoothedG)
        put("strongQuietSmoothedG", s.strongQuietSmoothedG)
        put("hrDipMult", s.hrDipMult)
        put("hrWeakMult", s.hrWeakMult)
        put("minNapMinutes", s.minNapMinutes)
        put("trainingCandidateIds", JSONArray(s.trainingCandidateIds))
    }

    companion object {
        const val SCHEMA_VERSION = 1
        const val PREFS_FILE = "noop_nap_prefs"
        const val KEY_STATE = "state"
        const val KEY_QUARANTINE = "state.corrupt"

        /** Two detections are the same nap if their centers fall within this margin (boundary drift). */
        const val DRIFT_MARGIN_S = 600L // 10 min

        /** Soft cap on PENDING/NOT_SURE rows (the review cache); oldest beyond it are pruned. */
        const val MAX_PENDING = 200

        /** Hard cap on total rows; only beyond it are the OLDEST labelled rows (above the floor) pruned. */
        const val MAX_TOTAL = 1000

        /** Floor of CONFIRMED and of REJECTED rows never pruned (scarce training data). */
        const val MIN_PER_CLASS = 30

        @Volatile
        private var instance: NapStore? = null

        /** App-scoped singleton bound to the real prefs (durable `commit`, corrupt-state quarantine). */
        fun get(context: Context): NapStore {
            instance?.let { return it }
            return synchronized(this) {
                instance ?: build(context.applicationContext).also { instance = it }
            }
        }

        private fun build(app: Context): NapStore {
            val prefs = app.getSharedPreferences(PREFS_FILE, Context.MODE_PRIVATE)
            return NapStore(
                load = { prefs.getString(KEY_STATE, null) },
                save = { s -> prefs.edit().putString(KEY_STATE, s).commit() },
                onCorrupt = { raw -> prefs.edit().putString(KEY_QUARANTINE, raw).commit() },
            )
        }
    }
}
