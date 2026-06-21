package com.noop.ui

import com.noop.data.NapCandidate
import com.noop.data.NapLabel
import com.noop.data.NapStore
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tests for [NapReviewViewModel] over an in-memory [NapStore]. Stands in for the Compose-card behaviour
 * the PLAN (Round 2 #7) asked for — this repo has no Compose-test infra, so the review logic is verified
 * at the ViewModel seam: confirm/reject move rows out of the queue, "not sure" excludes from training,
 * undo returns a row to the queue, and labels survive a reload (a process restart).
 */
class NapReviewViewModelTest {

    private class Mem {
        var blob: String? = null
        fun store() = NapStore(load = { blob }, save = { blob = it })
    }

    private fun seedPending(store: NapStore, vararg ids: String) = runBlocking {
        val dets = ids.mapIndexed { i, id ->
            val start = 1000L + i * 10_000L
            NapCandidate(
                id = id, deviceId = "d1", start = start, end = start + 600,
                smoothedMeanG = 0.005, smoothedMinG = 0.003, quietRunMinutes = 10.0,
                samplesPerMin = 60.0, maxGapS = 1.0, baselineHr = 65.0, hrRatio = 0.83, hrEvidence = "PASS",
                featureVersion = 1, detectorVersion = 1, thresholdVersion = 0,
                label = NapLabel.PENDING, createdAt = start,
            )
        }
        store.recordOffload(dets, newMax = dets.maxOf { it.end })
    }

    @Test fun refresh_surfacesPendingQueue() = runBlocking {
        val store = Mem().store()
        seedPending(store, "a", "b")
        val vm = NapReviewViewModel(store) { 9999 }
        vm.refresh()
        assertEquals(2, vm.pending.value.size)
        assertTrue(vm.recent.value.isEmpty())
    }

    @Test fun confirm_movesRowToRecentAndOutOfQueue() = runBlocking {
        val store = Mem().store()
        seedPending(store, "a", "b")
        val vm = NapReviewViewModel(store) { 9999 }
        vm.refresh()
        vm.confirm("a")
        assertEquals(listOf("b"), vm.pending.value.map { it.id })
        assertEquals(listOf("a"), vm.recent.value.map { it.id })
    }

    @Test fun reject_removesFromQueueAndIsHiddenFromRecent() = runBlocking {
        val store = Mem().store()
        seedPending(store, "a")
        val vm = NapReviewViewModel(store) { 9999 }
        vm.refresh()
        vm.reject("a")
        assertTrue("rejected leaves the queue", vm.pending.value.isEmpty())
        assertTrue("rejected is NOT a recent nap", vm.recent.value.isEmpty())
        // ...but it IS retained as negative training data in the store.
        assertEquals(1, store.trainingData().size)
        assertEquals(NapLabel.REJECTED, store.trainingData().single().label)
    }

    @Test fun notSure_dismissesWithoutBecomingTrainingData() = runBlocking {
        val store = Mem().store()
        seedPending(store, "a")
        val vm = NapReviewViewModel(store) { 9999 }
        vm.refresh()
        vm.notSure("a")
        assertTrue(vm.pending.value.isEmpty())
        assertTrue("'not sure' is excluded from training", store.trainingData().isEmpty())
    }

    @Test fun undo_returnsARowToTheQueue() = runBlocking {
        val store = Mem().store()
        seedPending(store, "a")
        val vm = NapReviewViewModel(store) { 9999 }
        vm.refresh()
        vm.confirm("a")
        assertTrue(vm.pending.value.isEmpty())
        vm.undo("a")
        assertEquals(listOf("a"), vm.pending.value.map { it.id })
        assertTrue(vm.recent.value.isEmpty())
    }

    @Test fun labels_persistAcrossReload() = runBlocking {
        val mem = Mem()
        seedPending(mem.store(), "a", "b")
        NapReviewViewModel(mem.store()) { 9999 }.apply { refresh(); confirm("a"); reject("b") }
        // A fresh ViewModel over the same blob (a process restart) sees the persisted decisions.
        val reloaded = NapReviewViewModel(mem.store()) { 9999 }
        reloaded.refresh()
        assertTrue(reloaded.pending.value.isEmpty())
        assertEquals(listOf("a"), reloaded.recent.value.map { it.id })
    }
}
