package app.stepwise.domain

import app.stepwise.data.db.CollectionStateEntity
import app.stepwise.data.db.DailyActivity
import java.text.NumberFormat
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.Locale

enum class NotificationType(
    val title: String,
    val defaultEnabled: Boolean,
    val defaultHour: Int,
    val defaultMinute: Int,
    /** Event-driven types have no schedule; they are posted when something happens. */
    val scheduled: Boolean,
) {
    GOAL_ACHIEVED("Daily goal achieved", true, 0, 0, false),
    MORNING_PROGRESS("Morning progress", false, 10, 0, true),
    AFTERNOON_PROGRESS("Afternoon progress", true, 15, 0, true),
    INACTIVITY("Inactivity reminder", false, 9, 0, true),
    EVENING_SUMMARY("Evening summary", true, 20, 0, true),
    WEEKLY_SUMMARY("Weekly summary", true, 19, 0, true),
    MONTHLY_SUMMARY("Monthly summary", true, 9, 0, true),
    SENSOR_WARNING("Sensor collection warning", true, 12, 0, true),
    BACKUP_FAILURE("Backup failure warning", true, 0, 0, false),
}

object NextTrigger {
    /** First moment strictly after [now] at which a scheduled notification of this type should fire. */
    fun compute(type: NotificationType, now: Long, zone: ZoneId, hour: Int, minute: Int): Long {
        val local = Instant.ofEpochMilli(now).atZone(zone)
        val time = LocalTime.of(hour.coerceIn(0, 23), minute.coerceIn(0, 59))
        return when (type) {
            NotificationType.WEEKLY_SUMMARY -> nextWeekday(local, DayOfWeek.SUNDAY, time)
            NotificationType.MONTHLY_SUMMARY -> nextMonthStart(local, time)
            NotificationType.INACTIVITY -> nextInactivityCheck(local, time)
            else -> nextDaily(local, time)
        }.toInstant().toEpochMilli()
    }

    private fun at(date: LocalDate, time: LocalTime, zone: ZoneId): ZonedDateTime =
        // ZonedDateTime resolves times skipped by a DST gap to the first valid moment after the gap.
        ZonedDateTime.of(LocalDateTime.of(date, time), zone)

    private fun nextDaily(now: ZonedDateTime, time: LocalTime): ZonedDateTime {
        val today = at(now.toLocalDate(), time, now.zone)
        return if (today.isAfter(now)) today else at(now.toLocalDate().plusDays(1), time, now.zone)
    }

    private fun nextWeekday(now: ZonedDateTime, day: DayOfWeek, time: LocalTime): ZonedDateTime {
        var date = now.toLocalDate()
        while (true) {
            val candidate = at(date, time, now.zone)
            if (date.dayOfWeek == day && candidate.isAfter(now)) return candidate
            date = date.plusDays(1)
        }
    }

    /** First day of a month at [time]; the summary then covers the month that just ended. */
    private fun nextMonthStart(now: ZonedDateTime, time: LocalTime): ZonedDateTime {
        val thisMonth = at(now.toLocalDate().withDayOfMonth(1), time, now.zone)
        return if (thisMonth.isAfter(now)) thisMonth else at(now.toLocalDate().withDayOfMonth(1).plusMonths(1), time, now.zone)
    }

    /** Inactivity checks run hourly from the configured start hour until 20:00. */
    private fun nextInactivityCheck(now: ZonedDateTime, start: LocalTime): ZonedDateTime {
        val endHour = 20
        var candidate = now.truncatedTo(java.time.temporal.ChronoUnit.HOURS).plusHours(1)
        repeat(48) {
            val h = candidate.hour
            if (h in start.hour..endHour) return candidate
            candidate = candidate.plusHours(1)
        }
        return at(now.toLocalDate().plusDays(1), start, now.zone)
    }
}

data class NotificationContent(val title: String, val text: String)

object NotificationTexts {
    private fun n(v: Long): String = NumberFormat.getIntegerInstance(Locale.getDefault()).format(v)

    fun goalAchieved(steps: Long, goal: Int) =
        NotificationContent("Goal reached", "${n(steps)} steps today. Your goal of ${n(goal.toLong())} is done.")

    fun progress(type: NotificationType, steps: Long, goal: Int): NotificationContent {
        val pct = if (goal > 0) (steps * 100 / goal).toInt() else 0
        val label = if (type == NotificationType.MORNING_PROGRESS) "Morning check-in" else "Afternoon check-in"
        return NotificationContent(label, "${n(steps)} of ${n(goal.toLong())} steps ($pct%).")
    }

    fun inactivity(hours: Int) =
        NotificationContent("Time to move", "Very few steps in the last $hours hours. A short walk would help.")

    fun evening(steps: Long, goal: Int, reached: Boolean) = NotificationContent(
        "Today's summary",
        "${n(steps)} steps. " + if (reached) "Goal of ${n(goal.toLong())} reached." else "${n((goal - steps).coerceAtLeast(0))} short of ${n(goal.toLong())}.",
    )

    fun weekly(total: Long, average: Long?, goalDays: Int, daysWithData: Int) = NotificationContent(
        "Your week",
        "${n(total)} steps" + (average?.let { ", average ${n(it)} a day" } ?: "") +
            ". Goal reached on $goalDays of $daysWithData tracked days.",
    )

    fun monthly(monthName: String, total: Long, average: Long?, goalDays: Int, daysWithData: Int) = NotificationContent(
        "$monthName summary",
        "${n(total)} steps" + (average?.let { ", average ${n(it)} a day" } ?: "") +
            ". Goal reached on $goalDays of $daysWithData tracked days.",
    )

    fun sensorWarning(reason: String) = NotificationContent("Step counting needs attention", reason)

    fun backupFailure(reason: String) = NotificationContent("Backup failed", reason)
}

/** Decides whether an inactivity reminder is due: almost no steps over the last window. */
object Inactivity {
    const val MIN_STEPS = 100

    /** [stepsInWindow] is null when there is not enough data; then no reminder is sent. */
    fun isInactive(stepsInWindow: Long?): Boolean = stepsInWindow != null && stepsInWindow < MIN_STEPS
}

enum class SensorHealthState { OK, STALE, NO_SENSOR, NO_PERMISSION, DISABLED, ERROR, STARTING }

data class SensorHealth(val state: SensorHealthState, val detail: String)

object SensorHealthEvaluator {
    /** Collection runs about every 15 minutes; allow generous slack for Doze before calling it stale. */
    const val STALE_AFTER_MS = 3 * 60 * 60 * 1000L

    fun evaluate(
        state: CollectionStateEntity,
        hasPermission: Boolean,
        hasSensor: Boolean,
        now: Long,
    ): SensorHealth = when {
        !hasSensor || !state.sensorAvailable -> SensorHealth(SensorHealthState.NO_SENSOR, "This device has no step counter sensor.")
        !hasPermission -> SensorHealth(SensorHealthState.NO_PERMISSION, "Physical activity permission is not granted.")
        !state.trackingEnabled -> SensorHealth(SensorHealthState.DISABLED, "Tracking is turned off.")
        state.lastError.isNotEmpty() -> SensorHealth(SensorHealthState.ERROR, state.lastError)
        state.lastSampleAt == 0L -> SensorHealth(SensorHealthState.STARTING, "Waiting for the first sensor reading.")
        now - state.lastSampleAt > STALE_AFTER_MS ->
            SensorHealth(SensorHealthState.STALE, "No sensor reading for ${(now - state.lastSampleAt) / 3_600_000} h. The system may be limiting background work.")
        else -> SensorHealth(SensorHealthState.OK, "Last reading ${(now - state.lastSampleAt) / 60_000} min ago.")
    }
}

object PeriodSummaries {
    /** The weekly summary is sent on Sunday evening and covers the week that ends that day. */
    fun thisWeek(rows: List<DailyActivity>, today: LocalDate): PeriodStats =
        Stats.forRange(rows, Periods.rangeFor(Period.WEEK, today, null), today)

    fun lastMonth(rows: List<DailyActivity>, today: LocalDate): PeriodStats {
        val anchor = today.minusMonths(1)
        return Stats.forRange(rows, Periods.rangeFor(Period.MONTH, anchor, null), today)
    }
}
