package app.stepwise.domain

import app.stepwise.data.db.ActivityGoal
import app.stepwise.data.db.DailyActivity
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.YearMonth
import java.time.temporal.IsoFields
import java.time.temporal.TemporalAdjusters

enum class SourceStrategy { SENSOR_ONLY, HEALTH_CONNECT_ONLY, PREFERRED_WITH_FALLBACK }
enum class StepSource { SENSOR, HEALTH_CONNECT }

/** Resolves the step goal that applies on a date from the goal history. Past goals are never rewritten. */
object GoalResolver {
    const val DEFAULT_GOAL = 10_000

    /** Goal in effect on [date]: the latest goal row effective on or before it, with weekday overrides. */
    fun goalFor(history: List<ActivityGoal>, date: LocalDate): Int {
        val g = history.filter { it.effectiveFromEpochDay <= date.toEpochDay() }
            .maxByOrNull { it.effectiveFromEpochDay } ?: return DEFAULT_GOAL
        return weekdayGoal(g, date.dayOfWeek) ?: g.defaultSteps
    }

    fun weekdayGoal(g: ActivityGoal, day: DayOfWeek): Int? =
        parseWeekdayGoals(g.weekdayGoals)[day.value - 1]

    fun parseWeekdayGoals(text: String): List<Int?> {
        val parts = text.split(",")
        return List(7) { i -> parts.getOrNull(i)?.trim()?.toIntOrNull()?.takeIf { it > 0 } }
    }

    fun formatWeekdayGoals(values: List<Int?>): String =
        if (values.all { it == null }) "" else values.joinToString(",") { it?.toString() ?: "" }
}

/** Distance and calories are estimates from user-provided height and weight, not measurements. */
object Metrics {
    /** Average stride is about 41.5% of body height. */
    fun strideMeters(heightCm: Int): Double = heightCm * 0.415 / 100.0

    fun distanceMeters(steps: Long, heightCm: Int): Double = steps * strideMeters(heightCm)

    /** Walking costs roughly 0.5 kcal per kg of body weight per km. */
    fun calories(steps: Long, heightCm: Int, weightKg: Double): Double =
        distanceMeters(steps, heightCm) / 1000.0 * weightKg * 0.5

    /** About 100 steps per minute is brisk walking; used to estimate active minutes. */
    fun activeMinutes(steps: Long): Int = (steps / 100).toInt()

    fun metersToKm(m: Double) = m / 1000.0
    fun metersToMiles(m: Double) = m / 1609.344
    fun kgToLb(kg: Double) = kg * 2.2046226218
    fun lbToKg(lb: Double) = lb / 2.2046226218
}

object SourceReconciler {
    data class Result(val baseSteps: Long, val total: Long, val source: String)

    /**
     * Picks exactly one source for the day (never adds sensor and Health Connect together) and then applies the
     * manual adjustment. A day without any data and without adjustment yields total 0 with source SENSOR.
     */
    fun resolve(
        strategy: SourceStrategy,
        preferred: StepSource,
        sensorTracked: Boolean,
        sensorSteps: Long,
        healthConnectSteps: Long?,
        adjustment: Long,
    ): Result {
        val sensorAvailable = sensorTracked
        val hcAvailable = healthConnectSteps != null
        val use: StepSource? = when (strategy) {
            SourceStrategy.SENSOR_ONLY -> if (sensorAvailable) StepSource.SENSOR else null
            SourceStrategy.HEALTH_CONNECT_ONLY -> if (hcAvailable) StepSource.HEALTH_CONNECT else null
            SourceStrategy.PREFERRED_WITH_FALLBACK -> {
                val first = preferred
                val second = if (preferred == StepSource.SENSOR) StepSource.HEALTH_CONNECT else StepSource.SENSOR
                listOf(first, second).firstOrNull { if (it == StepSource.SENSOR) sensorAvailable else hcAvailable }
            }
        }
        val base = when (use) {
            StepSource.SENSOR -> sensorSteps
            StepSource.HEALTH_CONNECT -> healthConnectSteps ?: 0
            null -> 0
        }
        val source = when (use) {
            StepSource.SENSOR -> DailyActivity.SOURCE_SENSOR
            StepSource.HEALTH_CONNECT -> DailyActivity.SOURCE_HEALTH_CONNECT
            null -> if (adjustment != 0L) DailyActivity.SOURCE_MANUAL else DailyActivity.SOURCE_SENSOR
        }
        return Result(base, (base + adjustment).coerceAtLeast(0), source)
    }
}

object Corrections {
    /**
     * New adjustment after applying [delta], limited so the total never becomes negative.
     * Returns the effective delta that was applied.
     */
    fun applyDelta(baseSteps: Long, currentAdjustment: Long, delta: Long): Pair<Long, Long> {
        val minAdjustment = -baseSteps
        val target = (currentAdjustment + delta).coerceAtLeast(minAdjustment)
        return target to (target - currentAdjustment)
    }

    /** Adjustment that makes the total equal [desiredTotal]. */
    fun adjustmentForTotal(baseSteps: Long, desiredTotal: Long): Long = desiredTotal.coerceAtLeast(0) - baseSteps
}

enum class Period { DAY, WEEK, MONTH, YEAR, ALL }

data class DateRange(val from: LocalDate, val to: LocalDate) {
    val days: Int get() = (to.toEpochDay() - from.toEpochDay() + 1).toInt()
}

object Periods {
    fun rangeFor(period: Period, anchor: LocalDate, firstDataDay: LocalDate?): DateRange = when (period) {
        Period.DAY -> DateRange(anchor, anchor)
        Period.WEEK -> DateRange(
            anchor.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)),
            anchor.with(TemporalAdjusters.nextOrSame(DayOfWeek.SUNDAY)),
        )
        Period.MONTH -> DateRange(anchor.withDayOfMonth(1), anchor.withDayOfMonth(anchor.lengthOfMonth()))
        Period.YEAR -> DateRange(anchor.withDayOfYear(1), anchor.withDayOfYear(anchor.lengthOfYear()))
        Period.ALL -> DateRange(firstDataDay ?: anchor, maxOf(anchor, firstDataDay ?: anchor))
    }

    /** The equivalent period immediately before, or null for ALL. */
    fun previous(period: Period, range: DateRange): DateRange? = when (period) {
        Period.DAY -> DateRange(range.from.minusDays(1), range.from.minusDays(1))
        Period.WEEK -> DateRange(range.from.minusWeeks(1), range.to.minusWeeks(1))
        Period.MONTH -> {
            val m = YearMonth.from(range.from).minusMonths(1)
            DateRange(m.atDay(1), m.atEndOfMonth())
        }
        Period.YEAR -> DateRange(range.from.minusYears(1), range.from.minusYears(1).withDayOfYear(range.from.minusYears(1).lengthOfYear()))
        Period.ALL -> null
    }

    fun shift(period: Period, anchor: LocalDate, direction: Int): LocalDate = when (period) {
        Period.DAY -> anchor.plusDays(direction.toLong())
        Period.WEEK -> anchor.plusWeeks(direction.toLong())
        Period.MONTH -> anchor.plusMonths(direction.toLong())
        Period.YEAR -> anchor.plusYears(direction.toLong())
        Period.ALL -> anchor
    }
}

data class PeriodStats(
    val range: DateRange,
    val totalSteps: Long,
    val daysWithData: Int,
    /** Days in the range (up to today) that have no record at all. They are not counted as zero. */
    val missingDays: Int,
    val averageSteps: Long?,
    val highestDay: DailyActivity?,
    val lowestDay: DailyActivity?,
    val goalDays: Int,
    val goalPercent: Int?,
    val distanceMeters: Double,
)

data class Comparison(val previous: PeriodStats, val deltaSteps: Long, val deltaPercent: Int?)

data class MonthTotal(val month: YearMonth, val steps: Long, val days: Int)

data class Analytics(
    val weekdayAverages: Map<DayOfWeek, Long>,
    val weekdayAverage: Long?,
    val weekendAverage: Long?,
    val monthlyTotals: List<MonthTotal>,
    val bestMonth: MonthTotal?,
    val bestYear: Pair<Int, Long>?,
    val longestStreak: Int,
    val currentStreak: Int,
    val daysAboveGoal: Int,
    val daysBelowThreshold: Int,
    val lifetimeSteps: Long,
    val lifetimeDistanceMeters: Double,
)

object Stats {
    fun forRange(rows: List<DailyActivity>, range: DateRange, today: LocalDate): PeriodStats {
        val inRange = rows.filter { it.epochDay in range.from.toEpochDay()..range.to.toEpochDay() }
        val total = inRange.sumOf { it.totalSteps }
        val goalDays = inRange.count { it.goalReached }
        val lastCounted = minOf(range.to, today)
        val expected = if (lastCounted.isBefore(range.from)) 0 else
            (lastCounted.toEpochDay() - range.from.toEpochDay() + 1).toInt()
        return PeriodStats(
            range = range,
            totalSteps = total,
            daysWithData = inRange.size,
            missingDays = (expected - inRange.size).coerceAtLeast(0),
            averageSteps = if (inRange.isEmpty()) null else total / inRange.size,
            highestDay = inRange.maxByOrNull { it.totalSteps },
            lowestDay = inRange.minByOrNull { it.totalSteps },
            goalDays = goalDays,
            goalPercent = if (inRange.isEmpty()) null else goalDays * 100 / inRange.size,
            distanceMeters = inRange.sumOf { it.distanceMeters },
        )
    }

    fun compare(current: PeriodStats, previous: PeriodStats): Comparison {
        val delta = current.totalSteps - previous.totalSteps
        val pct = if (previous.totalSteps > 0) (delta * 100 / previous.totalSteps).toInt() else null
        return Comparison(previous, delta, pct)
    }

    fun analytics(rows: List<DailyActivity>, today: LocalDate, lowThreshold: Int): Analytics {
        val byDay = rows.associateBy { it.epochDay }
        val dated = rows.map { LocalDate.ofEpochDay(it.epochDay) to it }
        val weekday = dated.groupBy { it.first.dayOfWeek }.mapValues { (_, v) -> v.sumOf { it.second.totalSteps } / v.size }
        fun avg(pred: (DayOfWeek) -> Boolean): Long? {
            val sel = dated.filter { pred(it.first.dayOfWeek) }
            return if (sel.isEmpty()) null else sel.sumOf { it.second.totalSteps } / sel.size
        }
        val months = dated.groupBy { YearMonth.from(it.first) }
            .map { (m, v) -> MonthTotal(m, v.sumOf { it.second.totalSteps }, v.size) }
            .sortedBy { it.month }
        val years = dated.groupBy { it.first.year }.mapValues { (_, v) -> v.sumOf { it.second.totalSteps } }
        return Analytics(
            weekdayAverages = weekday,
            weekdayAverage = avg { it != DayOfWeek.SATURDAY && it != DayOfWeek.SUNDAY },
            weekendAverage = avg { it == DayOfWeek.SATURDAY || it == DayOfWeek.SUNDAY },
            monthlyTotals = months,
            bestMonth = months.maxByOrNull { it.steps },
            bestYear = years.maxByOrNull { it.value }?.toPair(),
            longestStreak = Streaks.longest(byDay),
            currentStreak = Streaks.current(byDay, today),
            daysAboveGoal = rows.count { it.totalSteps > it.dailyGoal },
            daysBelowThreshold = rows.count { it.totalSteps < lowThreshold },
            lifetimeSteps = rows.sumOf { it.totalSteps },
            lifetimeDistanceMeters = rows.sumOf { it.distanceMeters },
        )
    }
}

/**
 * Streaks count consecutive calendar days on which the goal was reached. A day with no record breaks a streak
 * (data unavailable is not counted as success). Today is allowed to be unfinished: if today has not reached its
 * goal yet, the current streak is the one that ended yesterday.
 */
object Streaks {
    fun current(byDay: Map<Long, DailyActivity>, today: LocalDate): Int {
        var day = today.toEpochDay()
        if (byDay[day]?.goalReached != true) day -= 1
        var n = 0
        while (byDay[day]?.goalReached == true) {
            n++
            day -= 1
        }
        return n
    }

    fun longest(byDay: Map<Long, DailyActivity>): Int {
        var best = 0
        var run = 0
        var prev = Long.MIN_VALUE
        for (day in byDay.keys.sorted()) {
            val ok = byDay.getValue(day).goalReached
            run = if (ok && (run > 0 && day == prev + 1)) run + 1 else if (ok) 1 else 0
            prev = day
            best = maxOf(best, run)
        }
        return best
    }
}

object Records {
    const val BEST_DAY = "BEST_DAY"
    const val BEST_WEEK = "BEST_WEEK"
    const val BEST_MONTH = "BEST_MONTH"
    const val LONGEST_STREAK = "LONGEST_STREAK"

    /** Returns record type to (value, epoch day on which it ended) computed from persisted daily rows. */
    fun compute(rows: List<DailyActivity>): Map<String, Pair<Long, Long>> {
        if (rows.isEmpty()) return emptyMap()
        val out = linkedMapOf<String, Pair<Long, Long>>()
        rows.maxByOrNull { it.totalSteps }?.let { if (it.totalSteps > 0) out[BEST_DAY] = it.totalSteps to it.epochDay }
        val weeks = rows.groupBy {
            val d = LocalDate.ofEpochDay(it.epochDay)
            d.get(IsoFields.WEEK_BASED_YEAR) * 100 + d.get(IsoFields.WEEK_OF_WEEK_BASED_YEAR)
        }
        weeks.maxByOrNull { (_, v) -> v.sumOf { it.totalSteps } }?.let { (_, v) ->
            out[BEST_WEEK] = v.sumOf { it.totalSteps } to v.maxOf { it.epochDay }
        }
        val months = rows.groupBy { YearMonth.from(LocalDate.ofEpochDay(it.epochDay)) }
        months.maxByOrNull { (_, v) -> v.sumOf { it.totalSteps } }?.let { (_, v) ->
            out[BEST_MONTH] = v.sumOf { it.totalSteps } to v.maxOf { it.epochDay }
        }
        val byDay = rows.associateBy { it.epochDay }
        val longest = Streaks.longest(byDay)
        if (longest > 0) {
            // Find the end day of the longest run.
            var run = 0
            var prev = Long.MIN_VALUE
            var endDay = 0L
            for (day in byDay.keys.sorted()) {
                val ok = byDay.getValue(day).goalReached
                run = if (ok && run > 0 && day == prev + 1) run + 1 else if (ok) 1 else 0
                prev = day
                if (run == longest && endDay == 0L) endDay = day
            }
            out[LONGEST_STREAK] = longest.toLong() to endDay
        }
        return out
    }
}
