package app.orchard.tv.guard

import android.content.Context
import android.os.SystemClock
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

    private fun epochOf(date: LocalDate, hour: Int = 18, minute: Int = 0): Long =
        date.atTime(hour, minute).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()

    @Test
    fun reminderMinOneAndResetsOnChange() {
        val now = epochOf(LocalDate.of(2030, 1, 4))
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
        val now = epochOf(LocalDate.of(2030, 1, 4))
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
        val day1 = LocalDate.of(2030, 1, 4)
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
        val now = System.currentTimeMillis()
        val curElapsed = SystemClock.elapsedRealtime()
        // Advance Robolectric clock by 120s to simulate same-boot process kill.
        val leftAt = now - 120_000L
        val leftElapsed = (curElapsed - 120_000L).coerceAtLeast(1L)
        if (curElapsed <= 120_000L) {
            org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(130))
        }
        val afterElapsed = SystemClock.elapsedRealtime()
        WatchTime.markLeftHome(System.currentTimeMillis() - 120_000L, afterElapsed - 120_000L)

        // Simulate process kill & fresh init on the SAME boot.
        val appField = WatchTime::class.java.getDeclaredField("app")
        appField.isAccessible = true
        appField.set(WatchTime, null)
        val dateField = WatchTime::class.java.getDeclaredField("todayDate")
        dateField.isAccessible = true
        dateField.set(WatchTime, "")

        WatchTime.init(ctx)
        assertTrue("Expected >= 119s recovered, got ${WatchTime.todayMs}", WatchTime.todayMs >= 119_000L)
        assertTrue(WatchTime.todayMinutes >= 1)
    }

    @Test
    fun doesNotRecoverTimeAcrossReboot() {
        // Simulate left_home recorded BEFORE a reboot (leftElapsed > current elapsedRealtime).
        val twoHoursAgo = System.currentTimeMillis() - 2 * 3600_000L
        val preRebootElapsed = SystemClock.elapsedRealtime() + 500_000L
        WatchTime.markLeftHome(twoHoursAgo, preRebootElapsed)

        val appField = WatchTime::class.java.getDeclaredField("app")
        appField.isAccessible = true
        appField.set(WatchTime, null)
        val dateField = WatchTime::class.java.getDeclaredField("todayDate")
        dateField.isAccessible = true
        dateField.set(WatchTime, "")

        WatchTime.init(ctx)
        assertEquals(0L, WatchTime.todayMs)
    }

    @Test
    fun weekdayAndWeekendLimitsApplySeparately() {
        // 2030-01-04 is Friday (weekday); 2030-01-05 is Saturday (weekend).
        val friday = epochOf(LocalDate.of(2030, 1, 4))
        val saturday = epochOf(LocalDate.of(2030, 1, 5))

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

    @Test
    fun timeWindowSkipsOutsideCountingAndUnlocksAfterEnd() {
        val friday = LocalDate.of(2030, 1, 4) // weekday
        val saturday = LocalDate.of(2030, 1, 5) // weekend

        WatchTime.enableLimit(true)
        WatchTime.setLimit(2)
        WatchTime.setWeekendLimit(5)
        WatchTime.setWindowStart(16 * 60) // 16:00
        WatchTime.setWindowEnd(22 * 60)   // 22:00
        WatchTime.updateWindowWeekdaysOnly(true)

        // Friday 10:00 (before 16:00): outside window -> NOT counted, NOT locked.
        val friMorning = epochOf(friday, 10, 0)
        assertFalse(WatchTime.isInActiveWindow(friMorning))
        WatchTime.count(180_000L, friMorning)
        assertEquals(0L, WatchTime.todayMs)
        assertFalse(WatchTime.locked)

        // Friday 15:40 -> msUntilWindowStart should be ~20 min.
        val friBefore = epochOf(friday, 15, 40)
        assertEquals(20 * 60_000L, WatchTime.msUntilWindowStart(friBefore))

        // Friday 17:00 (inside 16:00-22:00): counted and locks at 2 min.
        val friEvening = epochOf(friday, 17, 0)
        assertTrue(WatchTime.isInActiveWindow(friEvening))
        WatchTime.count(120_000L, friEvening)
        assertEquals(120_000L, WatchTime.todayMs)
        assertTrue(WatchTime.locked)

        // Friday 22:30 (after 22:00): outside window -> automatically unlocks and stops counting.
        val friLate = epochOf(friday, 22, 30)
        assertFalse(WatchTime.isInActiveWindow(friLate))
        WatchTime.count(60_000L, friLate)
        assertEquals(120_000L, WatchTime.todayMs)
        assertFalse(WatchTime.locked)

        // Saturday 10:00 with windowWeekdaysOnly=true: active all day!
        val satMorning = epochOf(saturday, 10, 0)
        assertTrue(WatchTime.isInActiveWindow(satMorning))
        WatchTime.count(60_000L, satMorning)
        assertEquals(60_000L, WatchTime.todayMs)
    }
}
