package com.noop.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure tests for the active-hours logic of [InactivityPrefs] — the part Finding D fixed: eligibility
 * must key off the candidate bout's LOCAL end time, not `now`. (The full SharedPreferences-backed
 * guard is covered by instrumented tests; here we pin the time math + window membership.)
 */
class InactivityGuardTest {

    private fun atLocal(hour: Int, min: Int = 0) = (hour * 3600L + min * 60L) // epochSec, tz 0 → local

    @Test fun localMinuteOfDay_mapsInstantToLocalMinute() {
        assertEquals(8 * 60, InactivityPrefs.localMinuteOfDay(atLocal(8), tzOffsetSec = 0))
        assertEquals(14 * 60, InactivityPrefs.localMinuteOfDay(atLocal(14), tzOffsetSec = 0))
        // A UTC 08:00 instant in UTC+1 reads as 09:00 local.
        assertEquals(9 * 60, InactivityPrefs.localMinuteOfDay(atLocal(8), tzOffsetSec = 3600))
        // Negative offset wraps correctly (UTC 00:30 in UTC-1 → 23:30 the previous local day).
        assertEquals(23 * 60 + 30, InactivityPrefs.localMinuteOfDay(atLocal(0, 30), tzOffsetSec = -3600))
    }

    @Test fun boutEndingBeforeActiveWindow_isExcluded() {
        // An overnight bout ending 08:00, processed on the morning offload, with a 9–17 window.
        val boutEndMin = InactivityPrefs.localMinuteOfDay(atLocal(8), 0)
        assertFalse(InactivityPrefs.windowContains(boutEndMin, 9 * 60, 17 * 60))
    }

    @Test fun boutEndingInsideActiveWindow_isAllowed() {
        val boutEndMin = InactivityPrefs.localMinuteOfDay(atLocal(14), 0)
        assertTrue(InactivityPrefs.windowContains(boutEndMin, 9 * 60, 17 * 60))
    }

    @Test fun wrapAroundWindow_isHandled() {
        // A 22:00–07:00 window (crosses midnight): 23:00 is inside, 10:00 is outside.
        assertTrue(InactivityPrefs.windowContains(23 * 60, 22 * 60, 7 * 60))
        assertFalse(InactivityPrefs.windowContains(10 * 60, 22 * 60, 7 * 60))
    }
}
