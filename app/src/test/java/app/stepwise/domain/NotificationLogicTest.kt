package app.stepwise.domain

import app.stepwise.data.db.CollectionStateEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

class NotificationLogicTest {
    private val utc = ZoneId.of("UTC")
    private val la = ZoneId.of("America/Los_Angeles")

    private fun ms(y: Int, mo: Int, d: Int, h: Int, mi: Int = 0, zone: ZoneId = utc) =
        LocalDateTime.of(y, mo, d, h, mi).atZone(zone).toInstant().toEpochMilli()

    private fun local(ms: Long, zone: ZoneId = utc) = Instant.ofEpochMilli(ms).atZone(zone).toLocalDateTime()

    @Test
    fun dailyTriggerIsLaterTodayWhenTimeHasNotPassed() {
        val next = NextTrigger.compute(NotificationType.EVENING_SUMMARY, ms(2026, 3, 3, 12), utc, 20, 0)
        assertEquals(LocalDateTime.of(2026, 3, 3, 20, 0), local(next))
    }

    @Test
    fun dailyTriggerRollsToTomorrowWhenTimeHasPassed() {
        val next = NextTrigger.compute(NotificationType.EVENING_SUMMARY, ms(2026, 3, 3, 21), utc, 20, 0)
        assertEquals(LocalDateTime.of(2026, 3, 4, 20, 0), local(next))
    }

    @Test
    fun triggerAtExactlyNowMovesToNextDayNeverRepeatsNow() {
        val now = ms(2026, 3, 3, 20, 0)
        assertTrue(NextTrigger.compute(NotificationType.EVENING_SUMMARY, now, utc, 20, 0) > now)
    }

    @Test
    fun weeklySummaryIsOnSunday() {
        val next = NextTrigger.compute(NotificationType.WEEKLY_SUMMARY, ms(2026, 3, 3, 12), utc, 19, 0) // Tuesday
        assertEquals(DayOfWeek.SUNDAY, local(next).dayOfWeek)
        assertEquals(LocalDateTime.of(2026, 3, 8, 19, 0), local(next))
    }

    @Test
    fun weeklySummaryOnSundayAfterTimeGoesToNextSunday() {
        val next = NextTrigger.compute(NotificationType.WEEKLY_SUMMARY, ms(2026, 3, 8, 20), utc, 19, 0)
        assertEquals(LocalDateTime.of(2026, 3, 15, 19, 0), local(next))
    }

    @Test
    fun monthlySummaryIsOnTheFirstOfNextMonth() {
        val next = NextTrigger.compute(NotificationType.MONTHLY_SUMMARY, ms(2026, 3, 10, 12), utc, 9, 0)
        assertEquals(LocalDateTime.of(2026, 4, 1, 9, 0), local(next))
    }

    @Test
    fun monthlySummaryAcrossYearEnd() {
        val next = NextTrigger.compute(NotificationType.MONTHLY_SUMMARY, ms(2026, 12, 20, 12), utc, 9, 0)
        assertEquals(LocalDateTime.of(2027, 1, 1, 9, 0), local(next))
    }

    @Test
    fun inactivityChecksRunHourlyInsideTheWindow() {
        val next = NextTrigger.compute(NotificationType.INACTIVITY, ms(2026, 3, 3, 12, 20), utc, 9, 0)
        assertEquals(LocalDateTime.of(2026, 3, 3, 13, 0), local(next))
    }

    @Test
    fun inactivityChecksSkipTheNightAndResumeAtStartHour() {
        val next = NextTrigger.compute(NotificationType.INACTIVITY, ms(2026, 3, 3, 21, 30), utc, 9, 0)
        assertEquals(LocalDateTime.of(2026, 3, 4, 9, 0), local(next))
    }

    @Test
    fun triggerUsesTheLocalTimeZone() {
        val now = ms(2026, 3, 3, 12, zone = la)
        val next = NextTrigger.compute(NotificationType.AFTERNOON_PROGRESS, now, la, 15, 0)
        assertEquals(LocalDateTime.of(2026, 3, 3, 15, 0), local(next, la))
    }

    @Test
    fun triggerDuringDstGapMovesPastTheGap() {
        // 2026-03-08 02:30 does not exist in Los Angeles; the trigger must still be in the future and on that day.
        val now = ms(2026, 3, 8, 0, 30, la)
        val next = NextTrigger.compute(NotificationType.EVENING_SUMMARY, now, la, 2, 30)
        assertTrue(next > now)
        assertEquals(LocalDate.of(2026, 3, 8), local(next, la).toLocalDate())
    }

    @Test
    fun everyScheduledTypeHasANextTriggerInTheFuture() {
        val now = ms(2026, 3, 3, 12)
        NotificationType.entries.filter { it.scheduled }.forEach {
            assertTrue(it.name, NextTrigger.compute(it, now, utc, it.defaultHour, it.defaultMinute) > now)
        }
    }

    @Test
    fun nineNotificationTypesExist() = assertEquals(9, NotificationType.entries.size)

    @Test
    fun eventDrivenTypesAreNotScheduled() {
        assertFalse(NotificationType.GOAL_ACHIEVED.scheduled)
        assertFalse(NotificationType.BACKUP_FAILURE.scheduled)
    }

    // ----- inactivity and health -----
    @Test
    fun inactivityNeedsDataAndLowSteps() {
        assertTrue(Inactivity.isInactive(40))
        assertFalse(Inactivity.isInactive(100))
        assertFalse(Inactivity.isInactive(null))
    }

    private val now = 1_000_000_000_000L
    private fun state(
        tracking: Boolean = true, sensor: Boolean = true, lastSample: Long = now - 60_000, error: String = "",
    ) = CollectionStateEntity(trackingEnabled = tracking, sensorAvailable = sensor, lastSampleAt = lastSample, lastError = error)

    @Test
    fun healthyWhenRecentSample() =
        assertEquals(SensorHealthState.OK, SensorHealthEvaluator.evaluate(state(), true, true, now).state)

    @Test
    fun healthNoSensor() =
        assertEquals(SensorHealthState.NO_SENSOR, SensorHealthEvaluator.evaluate(state(), true, false, now).state)

    @Test
    fun healthNoPermission() =
        assertEquals(SensorHealthState.NO_PERMISSION, SensorHealthEvaluator.evaluate(state(), false, true, now).state)

    @Test
    fun healthDisabled() =
        assertEquals(SensorHealthState.DISABLED, SensorHealthEvaluator.evaluate(state(tracking = false), true, true, now).state)

    @Test
    fun healthStaleAfterThreeHours() {
        val h = SensorHealthEvaluator.evaluate(state(lastSample = now - 4 * 3_600_000L), true, true, now)
        assertEquals(SensorHealthState.STALE, h.state)
    }

    @Test
    fun healthStartingBeforeFirstSample() =
        assertEquals(SensorHealthState.STARTING, SensorHealthEvaluator.evaluate(state(lastSample = 0), true, true, now).state)

    @Test
    fun healthReportsErrors() =
        assertEquals(SensorHealthState.ERROR, SensorHealthEvaluator.evaluate(state(error = "boom"), true, true, now).state)

    // ----- texts -----
    @Test
    fun progressTextShowsPercent() {
        val t = NotificationTexts.progress(NotificationType.AFTERNOON_PROGRESS, 5000, 10000)
        assertTrue(t.text.contains("50%"))
    }

    @Test
    fun eveningTextForMissedGoal() {
        assertTrue(NotificationTexts.evening(7000, 10000, false).text.contains("short"))
        assertTrue(NotificationTexts.evening(12000, 10000, true).text.contains("reached"))
    }
}
