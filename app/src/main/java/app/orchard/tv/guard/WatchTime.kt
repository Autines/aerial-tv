package app.orchard.tv.guard

import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.edit
import app.orchard.tv.system.DiagLog
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

data class DayWatch(val date: LocalDate, val ms: Long) {
    val minutes: Int get() = (ms / 60_000L).toInt()
}

/**
 * Daily TV watch-time tracker, reminder threshold, and daily limit state.
 * Stored in its own SharedPreferences ("watch_time"), completely independent from Restricted/KidsWatch.
 * Must be mutated on the main thread (Compose state is observed directly by UI).
 */
object WatchTime {
    private const val PREFS = "watch_time"
    private const val KEY_PREFIX_DAY = "day_"
    private const val KEY_TODAY_DATE = "today_date"
    private const val KEY_REMINDER_MINUTES = "reminder_minutes"
    private const val KEY_LIMIT_ENABLED = "limit_enabled"
    private const val KEY_LIMIT_MINUTES = "limit_minutes"
    private const val KEY_WEEKEND_LIMIT_MINUTES = "weekend_limit_minutes"
    private const val KEY_WINDOW_START_MIN = "window_start_min"
    private const val KEY_WINDOW_END_MIN = "window_end_min"
    private const val KEY_WINDOW_WEEKDAYS_ONLY = "window_weekdays_only"
    private const val KEY_REMINDED_DATE = "reminded_date"
    private const val KEY_UNLOCKED_DATE = "unlocked_date"
    private const val KEY_LEFT_HOME_AT = "left_home_at"
    private const val KEY_LEFT_HOME_ELAPSED = "left_home_elapsed"
    private const val DEFAULT_REMINDER_MINUTES = 30
    private const val DEFAULT_LIMIT_MINUTES = 30
    private const val DEFAULT_WEEKEND_LIMIT_MINUTES = 60
    private const val DEFAULT_WINDOW_START_MIN = 16 * 60
    private const val DEFAULT_WINDOW_END_MIN = 24 * 60
    private const val MAX_HISTORY_DAYS = 30
    /** Max gap to recover after a background process kill (avoids counting overnight standby). */
    internal const val MAX_RECOVER_MS = 4 * 60 * 60_000L

    private var app: Context? = null
    private var todayDate: String = ""

    /** Reminder threshold in minutes (minimum 1). */
    var reminderMinutes by mutableStateOf(DEFAULT_REMINDER_MINUTES); private set

    /** Whether the daily watch-time limit is enabled. */
    var limitEnabled by mutableStateOf(false); private set

    /** Weekday daily limit in minutes (Mon-Fri, minimum 1; enforced when [limitEnabled] is true). */
    var limitMinutes by mutableStateOf(DEFAULT_LIMIT_MINUTES); private set

    /** Weekend daily limit in minutes (Sat-Sun, minimum 1; enforced when [limitEnabled] is true). */
    var weekendLimitMinutes by mutableStateOf(DEFAULT_WEEKEND_LIMIT_MINUTES); private set

    /** Active window start in minutes from midnight (0..1410, 30-min steps). Default 16:00. */
    var windowStartMin by mutableStateOf(DEFAULT_WINDOW_START_MIN); private set

    /** Active window end in minutes from midnight (30..1440, 30-min steps). Default 24:00. */
    var windowEndMin by mutableStateOf(DEFAULT_WINDOW_END_MIN); private set

    /** When true, the time window applies on weekdays only (weekends are active all day). */
    var windowWeekdaysOnly by mutableStateOf(true); private set

    /** Milliseconds watched today. */
    var todayMs by mutableStateOf(0L); private set

    /** Whether today's reminder has already been shown. */
    var reminded by mutableStateOf(false); private set

    /** Whether today's limit has been reached and not yet unlocked with PIN. */
    var locked by mutableStateOf(false); private set

    /** Whether the user unlocked today's limit with PIN (stays unlocked until next day). */
    var unlockedToday by mutableStateOf(false); private set

    /** Incremented when daily history changes so Compose views refresh. */
    var historyVersion by mutableStateOf(0); private set

    val todayMinutes: Int get() = (todayMs / 60_000L).toInt()

    fun init(context: Context) {
        if (app != null) return
        app = context.applicationContext
        val prefs = prefs() ?: return
        reminderMinutes = prefs.getInt(KEY_REMINDER_MINUTES, DEFAULT_REMINDER_MINUTES).coerceAtLeast(1)
        val rawLimit = prefs.getInt(KEY_LIMIT_MINUTES, DEFAULT_LIMIT_MINUTES)
        val rawWeekend = prefs.getInt(KEY_WEEKEND_LIMIT_MINUTES, DEFAULT_WEEKEND_LIMIT_MINUTES)
        limitEnabled = prefs.getBoolean(KEY_LIMIT_ENABLED, false)
        limitMinutes = if (rawLimit <= 0) DEFAULT_LIMIT_MINUTES else rawLimit.coerceAtLeast(1)
        weekendLimitMinutes = if (rawWeekend <= 0) DEFAULT_WEEKEND_LIMIT_MINUTES else rawWeekend.coerceAtLeast(1)
        val rawStart = prefs.getInt(KEY_WINDOW_START_MIN, DEFAULT_WINDOW_START_MIN).coerceIn(0, 1410)
        val rawEnd = prefs.getInt(KEY_WINDOW_END_MIN, DEFAULT_WINDOW_END_MIN).coerceIn(30, 1440)
        windowStartMin = rawStart
        windowEndMin = rawEnd.coerceAtLeast((rawStart + 30).coerceAtMost(1440))
        windowWeekdaysOnly = prefs.getBoolean(KEY_WINDOW_WEEKDAYS_ONLY, true)

        val now = System.currentTimeMillis()
        val storedDate = prefs.getString(KEY_TODAY_DATE, "") ?: ""
        val current = todayKey(now)
        todayDate = if (storedDate.isEmpty() || isNewDay(storedDate, current)) current else storedDate
        todayMs = prefs.getLong(KEY_PREFIX_DAY + todayDate, 0L).coerceAtLeast(0L)
        reminded = prefs.getString(KEY_REMINDED_DATE, "") == todayDate
        unlockedToday = prefs.getString(KEY_UNLOCKED_DATE, "") == todayDate
        if (storedDate != todayDate) {
            prefs.edit { putString(KEY_TODAY_DATE, todayDate) }
            pruneOldDays(prefs, now)
        }
        // Recover watch time if Android killed Aerial's process while the user was in another app,
        // but NEVER across a TV reboot/power-off (elapsedRealtime resets to 0 on boot).
        val leftAt = prefs.getLong(KEY_LEFT_HOME_AT, 0L)
        val leftElapsed = prefs.getLong(KEY_LEFT_HOME_ELAPSED, 0L)
        if (leftAt > 0L) {
            val curElapsed = SystemClock.elapsedRealtime()
            val wallGap = now - leftAt
            val elapsedGap = curElapsed - leftElapsed
            val sameBoot = leftElapsed > 0L && elapsedGap > 0L && kotlin.math.abs(wallGap - elapsedGap) <= 60_000L
            if (sameBoot && elapsedGap in 1L..MAX_RECOVER_MS) {
                val effective = effectiveRecoverMs(now, elapsedGap)
                if (effective > 0L) {
                    DiagLog.i("watch_time: recovered ${effective / 1000}s after process restart")
                    count(effective, now)
                }
            } else {
                DiagLog.i("watch_time: skipped recovery (reboot or stale gap: wall=${wallGap}ms elapsed=${elapsedGap}ms)")
            }
            prefs.edit {
                remove(KEY_LEFT_HOME_AT)
                remove(KEY_LEFT_HOME_ELAPSED)
            }
        }
        recomputeLock(now)
    }

    /** Records when the user left Aerial Home (or last ticked while watching) to survive process kill. */
    fun markLeftHome(
        now: Long = System.currentTimeMillis(),
        elapsed: Long = SystemClock.elapsedRealtime(),
    ) {
        prefs()?.edit {
            putLong(KEY_LEFT_HOME_AT, now)
            putLong(KEY_LEFT_HOME_ELAPSED, elapsed)
        }
    }

    /** Clears the away timestamp (on returning to Home, screen off, or shutdown). */
    fun clearLeftHome() {
        prefs()?.edit {
            remove(KEY_LEFT_HOME_AT)
            remove(KEY_LEFT_HOME_ELAPSED)
        }
    }

    /** Advances today's watch time (only inside active window when limit is enabled) and handles rollover. */
    fun count(watchedMs: Long, now: Long = System.currentTimeMillis()) {
        rollDay(now)
        if (watchedMs > 0L && isInActiveWindow(now)) {
            todayMs += watchedMs
            prefs()?.edit { putLong(KEY_PREFIX_DAY + todayDate, todayMs) }
            historyVersion++
        }
        recomputeLock(now)
    }

    fun markReminded(now: Long = System.currentTimeMillis()) {
        rollDay(now)
        if (reminded) return
        reminded = true
        prefs()?.edit { putString(KEY_REMINDED_DATE, todayDate) }
    }

    fun setReminder(minutes: Int) {
        val clamped = minutes.coerceAtLeast(1)
        if (reminderMinutes == clamped) return
        reminderMinutes = clamped
        reminded = false
        prefs()?.edit {
            putInt(KEY_REMINDER_MINUTES, clamped)
            remove(KEY_REMINDED_DATE)
        }
    }

    fun enableLimit(enabled: Boolean) {
        if (limitEnabled == enabled) return
        limitEnabled = enabled
        if (enabled && unlockedToday) {
            unlockedToday = false
            prefs()?.edit {
                putBoolean(KEY_LIMIT_ENABLED, true)
                remove(KEY_UNLOCKED_DATE)
            }
        } else {
            prefs()?.edit { putBoolean(KEY_LIMIT_ENABLED, enabled) }
        }
        recomputeLock()
    }

    fun setLimit(minutes: Int) {
        if (minutes <= 0) {
            enableLimit(false)
            return
        }
        val clamped = minutes.coerceAtLeast(1)
        if (limitMinutes == clamped && !unlockedToday) return
        limitMinutes = clamped
        unlockedToday = false
        prefs()?.edit {
            putInt(KEY_LIMIT_MINUTES, clamped)
            remove(KEY_UNLOCKED_DATE)
        }
        recomputeLock()
    }

    fun setWeekendLimit(minutes: Int) {
        if (minutes <= 0) {
            enableLimit(false)
            return
        }
        val clamped = minutes.coerceAtLeast(1)
        if (weekendLimitMinutes == clamped && !unlockedToday) return
        weekendLimitMinutes = clamped
        unlockedToday = false
        prefs()?.edit {
            putInt(KEY_WEEKEND_LIMIT_MINUTES, clamped)
            remove(KEY_UNLOCKED_DATE)
        }
        recomputeLock()
    }

    /** Returns the active limit in minutes for the given day (weekday vs weekend). */
    fun activeLimitMinutes(now: Long = System.currentTimeMillis()): Int {
        val dow = localDate(now).dayOfWeek
        return if (dow == DayOfWeek.SATURDAY || dow == DayOfWeek.SUNDAY) weekendLimitMinutes else limitMinutes
    }

    fun setWindowStart(minutes: Int) {
        val maxStart = (windowEndMin - 30).coerceAtLeast(0)
        val clamped = minutes.coerceIn(0, maxStart)
        if (windowStartMin == clamped) return
        windowStartMin = clamped
        prefs()?.edit { putInt(KEY_WINDOW_START_MIN, clamped) }
        recomputeLock()
    }

    fun setWindowEnd(minutes: Int) {
        val minEnd = (windowStartMin + 30).coerceAtMost(1440)
        val clamped = minutes.coerceIn(minEnd, 1440)
        if (windowEndMin == clamped) return
        windowEndMin = clamped
        prefs()?.edit { putInt(KEY_WINDOW_END_MIN, clamped) }
        recomputeLock()
    }

    fun updateWindowWeekdaysOnly(weekdaysOnly: Boolean) {
        if (windowWeekdaysOnly == weekdaysOnly) return
        windowWeekdaysOnly = weekdaysOnly
        prefs()?.edit { putBoolean(KEY_WINDOW_WEEKDAYS_ONLY, weekdaysOnly) }
        recomputeLock()
    }

    /** Whether [now] is inside the counting/limiting time window. When limit is off, always true. */
    fun isInActiveWindow(now: Long = System.currentTimeMillis()): Boolean {
        if (!limitEnabled) return true
        val zdt = Instant.ofEpochMilli(now).atZone(ZoneId.systemDefault())
        val dow = zdt.dayOfWeek
        if (windowWeekdaysOnly && (dow == DayOfWeek.SATURDAY || dow == DayOfWeek.SUNDAY)) return true
        val minOfDay = zdt.hour * 60 + zdt.minute
        return minOfDay >= windowStartMin && minOfDay < windowEndMin
    }

    /** Milliseconds until today's window starts, if currently before [windowStartMin]; else null. */
    fun msUntilWindowStart(now: Long = System.currentTimeMillis()): Long? {
        if (!limitEnabled || isInActiveWindow(now)) return null
        val zdt = Instant.ofEpochMilli(now).atZone(ZoneId.systemDefault())
        val dow = zdt.dayOfWeek
        if (windowWeekdaysOnly && (dow == DayOfWeek.SATURDAY || dow == DayOfWeek.SUNDAY)) return null
        val msOfDay = (zdt.hour * 3600L + zdt.minute * 60L + zdt.second) * 1_000L + zdt.nano / 1_000_000L
        val startMs = windowStartMin * 60_000L
        return if (msOfDay < startMs) (startMs - msOfDay).coerceAtLeast(1_000L) else null
    }

    fun formatTimeOfDay(minutes: Int): String = "%02d:%02d".format(minutes / 60, minutes % 60)

    private fun effectiveRecoverMs(now: Long, elapsedGap: Long): Long {
        if (!isInActiveWindow(now)) return 0L
        if (!limitEnabled) return elapsedGap
        val zdt = Instant.ofEpochMilli(now).atZone(ZoneId.systemDefault())
        val dow = zdt.dayOfWeek
        if (windowWeekdaysOnly && (dow == DayOfWeek.SATURDAY || dow == DayOfWeek.SUNDAY)) return elapsedGap
        val msOfDay = (zdt.hour * 3600L + zdt.minute * 60L + zdt.second) * 1_000L + zdt.nano / 1_000_000L
        val sinceWindowStart = (msOfDay - windowStartMin * 60_000L).coerceAtLeast(0L)
        return minOf(elapsedGap, sinceWindowStart)
    }

    fun unlock(now: Long = System.currentTimeMillis()) {
        rollDay(now)
        unlockedToday = true
        locked = false
        prefs()?.edit { putString(KEY_UNLOCKED_DATE, todayDate) }
    }

    /** Returns the last [days] days of watch history (newest first, including today). */
    fun history(days: Int = 7, now: Long = System.currentTimeMillis()): List<DayWatch> {
        rollDay(now)
        val prefs = prefs()
        val anchor = runCatching { LocalDate.parse(todayDate) }.getOrElse { localDate(now) }
        val count = days.coerceIn(1, MAX_HISTORY_DAYS)
        return (0 until count).map { offset ->
            val d = anchor.minusDays(offset.toLong())
            val key = d.toString()
            val ms = if (key == todayDate) todayMs else prefs?.getLong(KEY_PREFIX_DAY + key, 0L)?.coerceAtLeast(0L) ?: 0L
            DayWatch(d, ms)
        }
    }

    private fun rollDay(now: Long) {
        val current = todayKey(now)
        if (todayDate.isEmpty()) {
            todayDate = current
            return
        }
        if (!isNewDay(todayDate, current)) return
        DiagLog.i("watch_time: new day $todayDate -> $current")
        todayDate = current
        todayMs = 0L
        reminded = false
        locked = false
        unlockedToday = false
        val prefs = prefs()
        if (prefs != null) {
            prefs.edit {
                putString(KEY_TODAY_DATE, todayDate)
                putLong(KEY_PREFIX_DAY + todayDate, 0L)
                remove(KEY_REMINDED_DATE)
                remove(KEY_UNLOCKED_DATE)
            }
            pruneOldDays(prefs, now)
        }
        historyVersion++
    }

    private fun recomputeLock(now: Long = System.currentTimeMillis()) {
        val lim = activeLimitMinutes(now)
        locked = limitEnabled && isInActiveWindow(now) && lim > 0 && todayMs >= lim * 60_000L && !unlockedToday
    }

    private fun pruneOldDays(prefs: SharedPreferences, now: Long) {
        val cutoff = localDate(now).minusDays((MAX_HISTORY_DAYS - 1).toLong())
        val stale = prefs.all.keys.filter { key ->
            if (!key.startsWith(KEY_PREFIX_DAY)) return@filter false
            val date = runCatching { LocalDate.parse(key.removePrefix(KEY_PREFIX_DAY)) }.getOrNull() ?: return@filter true
            date.isBefore(cutoff)
        }
        if (stale.isNotEmpty()) {
            prefs.edit { stale.forEach { remove(it) } }
        }
    }

    private fun prefs(): SharedPreferences? = app?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun localDate(now: Long): LocalDate =
        Instant.ofEpochMilli(now).atZone(ZoneId.systemDefault()).toLocalDate()

    private fun todayKey(now: Long): String = localDate(now).toString()

    /** Only a strictly later date starts a new day; clock rollbacks keep today's count. */
    private fun isNewDay(stored: String, today: String): Boolean = today > stored
}
