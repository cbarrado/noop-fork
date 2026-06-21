package com.noop.ui

import com.noop.data.NapCandidate
import com.noop.data.NapLabel
import com.noop.data.NapStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * NapReviewViewModel — the review-card state holder for short naps (#naps).
 *
 * Deliberately a PLAIN class (not an AndroidViewModel) over an injected [NapStore] so the review logic is
 * unit-testable with an in-memory store — this repo has no Robolectric / Compose-test infra, so the
 * ViewModel IS the testable seam and the Compose card is a thin render shell. The action methods are
 * `suspend`; the Compose layer launches them in a `rememberCoroutineScope`, a test awaits them directly.
 *
 * Every action re-reads the store after writing, so the surfaced lists always reflect the persisted truth
 * (and an offload that ran concurrently can't leave the card showing a stale row).
 */
class NapReviewViewModel(
    private val store: NapStore,
    private val now: () -> Long = { System.currentTimeMillis() / 1000L },
) {
    private val _pending = MutableStateFlow<List<NapCandidate>>(emptyList())

    /** The PENDING review queue (newest first). */
    val pending: StateFlow<List<NapCandidate>> = _pending.asStateFlow()

    private val _recent = MutableStateFlow<List<NapCandidate>>(emptyList())

    /** Confirmed naps for the read-only "Recent naps" list (newest first). */
    val recent: StateFlow<List<NapCandidate>> = _recent.asStateFlow()

    /** Reload both lists from the store. Call on screen entry and after every label change. */
    suspend fun refresh() {
        _pending.value = store.pending()
        _recent.value = store.confirmed()
    }

    /** "Yes, a nap" — permanent positive training label. */
    suspend fun confirm(id: String) = setLabel(id, NapLabel.CONFIRMED)

    /** "Not a nap" — the scarce, valuable negative training label. */
    suspend fun reject(id: String) = setLabel(id, NapLabel.REJECTED)

    /** "Not sure" — dismiss from the queue WITHOUT becoming training data (PLAN Round 2 #7). */
    suspend fun notSure(id: String) = setLabel(id, NapLabel.NOT_SURE)

    /** Undo / correct a label — return the row to the PENDING queue so it can be re-decided. */
    suspend fun undo(id: String) = setLabel(id, NapLabel.PENDING)

    private suspend fun setLabel(id: String, label: NapLabel) {
        store.setLabel(id, label, now())
        refresh()
    }
}
