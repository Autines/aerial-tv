package app.orchard.tv.guard

import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.time.ZoneId

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [23])
class WatchTimeTest {

    private lateinit var ctx: Context

    @Before
    fun setUp() {
        ctx = RuntimeEnvironment.getApplication()
        ctx.getSharedPreferences("watch_time", Context.MODE_PRIVATE).edit().clear().commit()
        // Reset singleton internal state via reflection for clean test isolation.
        val appField = WatchTime::class.java.getDeclaredField("app")
        appField.isAccessible = true
        appField.set(WatchTime, null)
        val dateField = WatchTime::class.java.getDeclaredField("todayDate")
        dateField.isAccessible = true
        dateField.set(WatchTime, "")
        WatchTime.init(ctx)
    }

    private fun epochOf(date: LocalDate): Long =
        date.atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli() + 12 * 3600_000L

    @Test
    fun reminderMinOneAndResetsOnChange() {
        val now = epochOf(LocalDate.of(2026, 12, 18))
        WatchTime.setReminder(0)
        assertEquals(1, WatchTime.reminderMinutes)

        WatchTime.count(60_000L, now)
        WatchTime.markReminded(now)
        assertTrue(WatchTime.reminded)

        WatchTime.setReminder(2)
        assertEquals(2, WatchTime.reminderMinutes)
        assertFalse(WatchTime.reminded)
    }

    @Test
    fun limitLockAndPinUnlockAndDisable() {
        val now = epochOf(LocalDate.of(2026, 12, 18))
        assertFalse(WatchTime.limitEnabled)
        assertFalse(WatchTime.locked)

        WatchTime.enableLimit(true)
        WatchTime.setLimit(2)
        WatchTime.count(60_000L, now)
        assertFalse(WatchTime.locked)

        WatchTime.count(60_000L, now)
        assertTrue(WatchTime.locked)

        // PIN unlock clears lock for the rest of the day.
        WatchTime.unlock(now)
        assertFalse(WatchTime.locked)
        assertTrue(WatchTime.unlockedToday)
        WatchTime.count(60_000L, now)
        assertFalse(WatchTime.locked)

        // Changing limit after PIN unlock clears unlockedToday and re-arms the new limit.
        WatchTime.setLimit(5)
        assertFalse(WatchTime.unlockedToday)
        assertFalse(WatchTime.locked)
        WatchTime.count(120_000L, now)
        assertTrue(WatchTime.locked)

        // Turning off the toggle disables lock immediately while preserving limitMinutes.
        WatchTime.enableLimit(false)
        assertFalse(WatchTime.limitEnabled)
        assertEquals(5, WatchTime.limitMinutes)
        assertFalse(WatchTime.locked)
    }

    @Test
    fun dayRolloverAndClockRollbackAndPrune30Days() {
        val day1 = LocalDate.of(2026, 12, 18)
        val day1Ms = epochOf(day1)
        val prefs = ctx.getSharedPreferences("watch_time", Context.MODE_PRIVATE)
        // Seed an old entry 40 days ago.
        prefs.edit().putLong("day_${day1.minusDays(40)}", 120_000L).commit()

        WatchTime.enableLimit(true)
        WatchTime.setLimit(1)
        WatchTime.count(90_000L, day1Ms)
        assertEquals(90_000L, WatchTime.todayMs)
        assertTrue(WatchTime.locked)

        // Clock rollback to previous day must NOT reset today's count.
        val earlierMs = epochOf(day1.minusDays(1))
        WatchTime.count(10_000L, earlierMs)
        assertEquals(100_000L, WatchTime.todayMs)

        // Next day resets todayMs, locked, reminded, unlockedToday, and prunes >30d entries.
        val day2 = day1.plusDays(1)
        WatchTime.count(0L, epochOf(day2))
        assertEquals(0L, WatchTime.todayMs)
        assertFalse(WatchTime.locked)
        assertFalse(WatchTime.unlockedToday)
        assertFalse(prefs.contains("day_${day1.minusDays(40)}"))

        val hist = WatchTime.history(7, epochOf(day2))
        assertEquals(7, hist.size)
        assertEquals(0L, hist[0].ms)
        assertEquals(100_000L, hist[1].ms)
    }

    @Test
    fun recoversWatchTimeAfterProcessKill() {
        val twoMinAgo = System.currentTimeMillis() - 120_000L
        WatchTime.markLeftHome(twoMinAgo)

        // Simulate process kill & fresh init.
        val appField = WatchTime::class.java.getDeclaredField("app")
        appField.isAccessible = true
        appField.set(WatchTime, null)
        val dateField = WatchTime::class.java.getDeclaredField("todayDate")
        dateField.isAccessible = true
        dateField.set(WatchTime, "")

        WatchTime.init(ctx)
        assertTrue("Expected >= 120s recovered, got ${WatchTime.todayMs}", WatchTime.todayMs >= 119_000L)
        assertTrue(WatchTime.todayMinutes >= 1)
    }

    @Test
    fun weekdayAndWeekendLimitsApplySeparately() {
        // 2026-12-18 is Friday (weekday); 2026-12-19 is Saturday (weekend).
        val friday = epochOf(LocalDate.of(2026, 12, 18))
        val saturday = epochOf(LocalDate.of(2026, 12, 19))

        WatchTime.enableLimit(true)
        WatchTime.setLimit(2)
        WatchTime.setWeekendLimit(5)

        assertEquals(2, WatchTime.activeLimitMinutes(friday))
        assertEquals(5, WatchTime.activeLimitMinutes(saturday))

        WatchTime.count(120_000L, friday)
        assertTrue(WatchTime.locked)

        // On Saturday, 2 minutes is below the 5-minute weekend limit.
        WatchTime.count(120_000L, saturday)
        assertFalse(WatchTime.locked)
        WatchTime.count(180_000L, saturday)
        assertTrue(WatchTime.locked)
    }
}
