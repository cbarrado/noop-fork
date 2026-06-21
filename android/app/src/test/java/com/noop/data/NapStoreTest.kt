package com.noop.data

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tests for [NapStore] — the JSON/SharedPreferences nap persistence (no Room). Storage is an in-memory
 * string so the contract is exercised without Robolectric; a fresh [NapStore] over the same `blob`
 * simulates a process restart. Covers the PLAN Round 3 hardening: stable identity / overlap policy,
 * atomic high-water advance, corrupt-quarantine (never silent-drop), and prune-preserves-negatives.
 */
class NapStoreTest {

    private class Mem {
        var blob: String? = null
        var corrupt: String? = null
        fun store(maxPending: Int = 200, maxTotal: Int = 1000, minPerClass: Int = 30) =
            NapStore(
                load = { blob },
                save = { blob = it },
                onCorrupt = { corrupt = it },
                maxPending = maxPending, maxTotal = maxTotal, minPerClass = minPerClass,
            )
    }

    private fun cand(
        id: String,
        start: Long,
        durMin: Int = 10,
        label: NapLabel = NapLabel.PENDING,
        createdAt: Long = start,
        dev: String = "d1",
    ) = NapCandidate(
        id = id, deviceId = dev, start = start, end = start + durMin * 60L,
        smoothedMeanG = 0.005, smoothedMinG = 0.003, quietRunMinutes = durMin.toDouble(),
        samplesPerMin = 60.0, maxGapS = 1.0, baselineHr = 65.0, hrRatio = 0.83, hrEvidence = "PASS",
        featureVersion = 1, detectorVersion = 1, thresholdVersion = 1,
        label = label, createdAt = createdAt, labelledAt = 0L,
    )

    @Test fun synthesizedNap_upsertsOnePending() = runBlocking {
        val mem = Mem(); val store = mem.store()
        store.recordOffload(listOf(cand("d1:1000", 1000)), newMax = 1600)
        assertEquals(1, store.pending().size)
        assertEquals(1600, store.highWater())
    }

    @Test fun reRunningSameWindow_doesNotDuplicate() = runBlocking {
        val mem = Mem(); val store = mem.store()
        store.recordOffload(listOf(cand("d1:1000", 1000)), newMax = 1600)
        store.recordOffload(listOf(cand("d1:1000", 1000)), newMax = 1600) // replayed identical window
        assertEquals("stable identity → no duplicate", 1, store.all().size)
    }

    @Test fun boundaryShiftedReDetection_updatesInPlace() = runBlocking {
        val mem = Mem(); val store = mem.store()
        store.recordOffload(listOf(cand("d1:1000", 1000, durMin = 10)), newMax = 1600)
        // A re-detection whose thresholds shifted the window (overlaps the first) must NOT spawn a 2nd row.
        store.recordOffload(listOf(cand("d1:1100", 1100, durMin = 12)), newMax = 1820)
        assertEquals(1, store.all().size)
    }

    @Test fun rejectedRegion_isNotResurfacedByNewDetection() = runBlocking {
        val mem = Mem(); val store = mem.store()
        store.recordOffload(listOf(cand("d1:1000", 1000)), newMax = 1600)
        assertTrue(store.setLabel("d1:1000", NapLabel.REJECTED, nowSec = 2000))
        // The same region re-offloads — it must stay REJECTED, not reappear as a fresh PENDING.
        store.recordOffload(listOf(cand("d1:1000", 1000)), newMax = 1600)
        assertEquals(1, store.all().size)
        assertTrue(store.pending().isEmpty())
        assertEquals(NapLabel.REJECTED, store.all().single().label)
    }

    @Test fun setLabel_persistsAcrossReload() = runBlocking {
        val mem = Mem()
        mem.store().recordOffload(listOf(cand("d1:1000", 1000)), newMax = 1600)
        assertTrue(mem.store().setLabel("d1:1000", NapLabel.CONFIRMED, nowSec = 2000))
        // A fresh store over the same blob (a process restart) sees the confirmed label.
        val reloaded = mem.store()
        assertEquals(1, reloaded.confirmed().size)
        assertTrue(reloaded.pending().isEmpty())
    }

    @Test fun label_survivesAConcurrentOffloadReDetection() = runBlocking {
        // Round 3 #2: an offload re-reading a stale list could restore PENDING / lose the label. Each
        // mutation re-reads under the lock, so a re-detection after a confirm leaves it CONFIRMED.
        val mem = Mem(); val store = mem.store()
        store.recordOffload(listOf(cand("d1:1000", 1000)), newMax = 1600)
        store.setLabel("d1:1000", NapLabel.CONFIRMED, nowSec = 2000)
        store.recordOffload(listOf(cand("d1:1000", 1000)), newMax = 1600)
        assertEquals(NapLabel.CONFIRMED, store.all().single().label)
    }

    @Test fun highWater_advancesMonotonicallyAndPersistsWithCandidates() = runBlocking {
        val mem = Mem(); val store = mem.store()
        store.recordOffload(listOf(cand("d1:1000", 1000)), newMax = 1600)
        store.recordOffload(emptyList(), newMax = 1500) // an older/replayed window can't move it back
        assertEquals(1600, store.highWater())
        store.recordOffload(listOf(cand("d1:5000", 5000)), newMax = 5600)
        // One atomic blob: the advanced high-water AND both candidates survive a reload together.
        val reloaded = mem.store()
        assertEquals(5600, reloaded.highWater())
        assertEquals(2, reloaded.all().size)
    }

    @Test fun initHighWater_onlyWhenUnset() = runBlocking {
        val mem = Mem(); val store = mem.store()
        store.initHighWaterIfUnset(9000) // post-restore: don't replay old history
        assertEquals(9000, store.highWater())
        store.initHighWaterIfUnset(1) // already set → no-op
        assertEquals(9000, store.highWater())
    }

    @Test fun absentBlob_isCleanFirstRun() = runBlocking {
        val mem = Mem(); val store = mem.store()
        assertTrue(store.pending().isEmpty())
        assertEquals(0, store.highWater())
        assertNull("absent file is NOT corruption", mem.corrupt)
    }

    @Test fun corruptBlob_isQuarantinedNotSilentlyDropped() = runBlocking {
        val mem = Mem()
        mem.blob = "{ this is not valid json"
        val store = mem.store()
        // Reading quarantines the unreadable blob (preserved for recovery) and reports an empty store —
        // it does NOT silently overwrite-with-empty before saving the corrupt copy aside.
        assertTrue(store.pending().isEmpty())
        assertEquals("the corrupt blob was copied aside", "{ this is not valid json", mem.corrupt)
    }

    @Test fun recordWithoutSchema_isTreatedAsCorrupt() = runBlocking {
        val mem = Mem()
        mem.blob = """{"candidates":[],"highWater":5}""" // no schemaVersion marker
        val store = mem.store()
        assertEquals(0, store.highWater())
        assertEquals("""{"candidates":[],"highWater":5}""", mem.corrupt)
    }

    @Test fun invalidRecord_isExcludedNotDefaulted() = runBlocking {
        val mem = Mem()
        // A valid record + one missing the REQUIRED featureVersion: the bad one is dropped, the good kept.
        mem.blob = """
            {"schemaVersion":1,"highWater":0,"candidates":[
              {"id":"ok","deviceId":"d1","start":1000,"end":1600,"label":"PENDING","featureVersion":1,"detectorVersion":1},
              {"id":"bad","deviceId":"d1","start":2000,"end":2600,"label":"PENDING","detectorVersion":1}
            ]}
        """.trimIndent()
        val store = mem.store()
        val all = store.all()
        assertEquals(1, all.size)
        assertEquals("ok", all.single().id)
    }

    @Test fun prune_dropsOldestPending_butPreservesRejectedNegatives() = runBlocking {
        val mem = Mem(); val store = mem.store(maxPending = 5)
        store.recordOffload(
            listOf(cand("p1", 1000), cand("p2", 2000), cand("p3", 3000)),
            newMax = 3600,
        )
        store.setLabel("p1", NapLabel.REJECTED, nowSec = 4000)
        store.setLabel("p2", NapLabel.REJECTED, nowSec = 4000)
        // Add 5 more PENDING → 6 PENDING > the cap of 5 → the oldest PENDING (p3) is pruned.
        store.recordOffload(
            listOf(cand("p4", 4000), cand("p5", 5000), cand("p6", 6000), cand("p7", 7000), cand("p8", 8000)),
            newMax = 8600,
        )
        val ids = store.all().map { it.id }.toSet()
        assertTrue("scarce REJECTED negatives are preserved", ids.containsAll(listOf("p1", "p2")))
        assertFalse("oldest PENDING is pruned over cap", ids.contains("p3"))
        assertEquals(2, store.all().count { it.label == NapLabel.REJECTED })
    }
}
