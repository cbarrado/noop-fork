package com.noop.ui

import android.content.Context
import java.util.TimeZone

/**
 * InactivityPrefs — settings + the single buzz guard for the inactivity reminder.
 *
 * Mirrors the [NotifPrefs] idiom (flat SharedPreferences keys, getBool/getInt helpers) and
 * deliberately REUSES NotifPrefs for the global gates (master switch, quiet hours, only-when-worn)
 * rather than forking them. The inactivity-specific bits are the threshold / re-nudge cadence / buzz
 * strength and the **active-hours window**, plus the small persisted de-dup state the live path needs.
 *
 * The active-hours window is evaluated against the candidate bout's LOCAL end time, NOT `now`: gravity
 * only reaches the app on the strap's offload flush, so an overnight bout is processed in the morning;
 * a `now`-based check would wrongly admit it. Checking the bout's own end time is what makes
 * "active hours excludes nighttime sleep" actually hold.
 */
object InactivityPrefs {
    private const val FILE = "noop_inactivity_prefs"

    const val ENABLED = "inactivity.enabled"
    const val THRESHOLD_MIN = "inactivity.thresholdMinutes"
    const val RENUDGE_MIN = "inactivity.reNudgeMinutes"
    const val BUZZ_LOOPS = "inactivity.buzzLoops"
    const val ACTIVE_HOURS_ENABLED = "inactivity.activeHoursEnabled"
    const val ACTIVE_START_MIN = "inactivity.activeStartMinutes"
    const val ACTIVE_END_MIN = "inactivity.activeEndMinutes"

    // De-dup / freshness state (persisted so a service/process restart can't re-buzz a replayed window).
    const val LAST_BUZZ_AT = "inactivity.lastBuzzAt"
    const val LAST_BUZZED_BOUT_START = "inactivity.lastBuzzedBoutStart"
    const val LAST_BUZZED_BOUT_END = "inactivity.lastBuzzedBoutEnd"
    const val LAST_PROCESSED_GRAVITY_TS = "inactivity.lastProcessedGravityTs"

    // Defaults.
    const val DEFAULT_THRESHOLD_MIN = 45
    const val DEFAULT_RENUDGE_MIN = 30
    const val DEFAULT_BUZZ_LOOPS = 2
    const val DEFAULT_ACTIVE_START_MIN = 9 * 60
    const val DEFAULT_ACTIVE_END_MIN = 17 * 60

    private fun prefs(ctx: Context) =
        ctx.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun getBool(ctx: Context, key: String, default: Boolean) = prefs(ctx).getBoolean(key, default)
    fun setBool(ctx: Context, key: String, value: Boolean) = prefs(ctx).edit().putBoolean(key, value).apply()
    fun getInt(ctx: Context, key: String, default: Int) = prefs(ctx).getInt(key, default)
    fun setInt(ctx: Context, key: String, value: Int) = prefs(ctx).edit().putInt(key, value).apply()
    fun getLong(ctx: Context, key: String, default: Long) = prefs(ctx).getLong(key, default)
    fun setLong(ctx: Context, key: String, value: Long) = prefs(ctx).edit().putLong(key, value).apply()

    fun enabled(ctx: Context) = getBool(ctx, ENABLED, false)
    fun thresholdMinutes(ctx: Context) = getInt(ctx, THRESHOLD_MIN, DEFAULT_THRESHOLD_MIN)
    fun reNudgeMinutes(ctx: Context) = getInt(ctx, RENUDGE_MIN, DEFAULT_RENUDGE_MIN)
    fun buzzLoops(ctx: Context) = getInt(ctx, BUZZ_LOOPS, DEFAULT_BUZZ_LOOPS)
    fun activeHoursEnabled(ctx: Context) = getBool(ctx, ACTIVE_HOURS_ENABLED, true)
    fun activeStartMinutes(ctx: Context) = getInt(ctx, ACTIVE_START_MIN, DEFAULT_ACTIVE_START_MIN)
    fun activeEndMinutes(ctx: Context) = getInt(ctx, ACTIVE_END_MIN, DEFAULT_ACTIVE_END_MIN)

    // ── Pure helpers (unit-testable without a Context) ───────────────────────

    /** Local minute-of-day [0,1440) for a unix-seconds instant given a tz offset (seconds east of UTC). */
    fun localMinuteOfDay(epochSec: Long, tzOffsetSec: Long): Int =
        (Math.floorMod(epochSec + tzOffsetSec, 86_400L) / 60L).toInt()

    /** Wrap-aware membership: is [minuteOfDay] inside `[startMin, endMin)` (window may cross midnight)? */
    fun windowContains(minuteOfDay: Int, startMin: Int, endMin: Int): Boolean =
        if (startMin <= endMin) minuteOfDay in startMin until endMin
        else (minuteOfDay >= startMin || minuteOfDay < endMin)

    // ── The single buzz guard ────────────────────────────────────────────────

    /**
     * True only when the inactivity reminder may buzz for a bout ending at [boutEndEpochSec]:
     * the feature toggle is on, the global notification master is on, we're not in quiet hours, the
     * strap is worn (when only-when-worn is on), and — when the active-hours window is enabled — the
     * **bout's local end time** falls inside it. All global gates are reused from [NotifPrefs].
     *
     * @param worn the strap worn state (caller passes `ble.state.value.worn`) — kept as a param so the
     *   live BLE path doesn't reach back through the application object and the logic stays testable.
     */
    fun mayBuzzInactivity(ctx: Context, worn: Boolean, boutEndEpochSec: Long): Boolean {
        if (!enabled(ctx)) return false
        if (!NotifPrefs.getBool(ctx, NotifPrefs.MASTER, false)) return false
        if (NotifPrefs.inQuietHours(ctx)) return false
        if (NotifPrefs.getBool(ctx, NotifPrefs.WORN, true) && !worn) return false
        if (activeHoursEnabled(ctx)) {
            val tzOffsetSec = TimeZone.getDefault().getOffset(boutEndEpochSec * 1000L) / 1000L
            val mod = localMinuteOfDay(boutEndEpochSec, tzOffsetSec)
            if (!windowContains(mod, activeStartMinutes(ctx), activeEndMinutes(ctx))) return false
        }
        return true
    }
}
