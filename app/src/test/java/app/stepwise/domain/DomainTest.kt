package app.stepwise.domain

import app.stepwise.data.db.ActivityGoal
import app.stepwise.data.db.DailyActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.YearMonth

class DomainTest {
    private fun row(date: LocalDate, steps: Long, goal: Int = 10_000) = DailyActivity(
        epochDay = date.toEpochDay(), totalSteps = steps, dailyGoal = goal, goalReached = steps >= goal,
        distanceMeters = steps * 0.7, sensorTracked = true,
    )

    private val d = LocalDate.of(2026, 3, 2) // Monday

    // ----- goals -----
    @Test
    fun goalDefaultsToTenThousand() = assertEquals(10_000, GoalResolver.goalFor(emptyList(), d))

    @Test
    fun futureGoalChangeDoesNotApplyToEarlierDays() {
        val history = listOf(ActivityGoal(d.toEpochDay(), 8000), ActivityGoal(d.plusDays(10).toEpochDay(), 12000))
        assertEquals(8000, GoalResolver.goalFor(history, d.plusDays(9)))
        assertEquals(12000, GoalResolver.goalFor(history, d.plusDays(10)))
        assertEquals(10_000, GoalResolver.goalFor(history, d.minusDays(1)))
    }

    @Test
    fun weekdaySpecificGoalOverridesDefault() {
        val g = ActivityGoal(0, 8000, GoalResolver.formatWeekdayGoals(listOf(12000, null, null, null, null, 5000, null)))
        assertEquals(12000, GoalResolver.goalFor(listOf(g), d)) // Monday
        assertEquals(8000, GoalResolver.goalFor(listOf(g), d.plusDays(1))) // Tuesday
        assertEquals(5000, GoalResolver.goalFor(listOf(g), d.plusDays(5))) // Saturday
    }

    @Test
    fun malformedWeekdayGoalsFallBackToDefault() {
        assertEquals(List<Int?>(7) { null }, GoalResolver.parseWeekdayGoals("abc,-5,,x"))
    }

    // ----- corrections -----
    @Test
    fun positiveAndNegativeCorrections() {
        assertEquals(500L to 500L, Corrections.applyDelta(1000, 0, 500))
        assertEquals(-300L to -300L, Corrections.applyDelta(1000, 0, -300))
    }

    @Test
    fun correctionNeverMakesTotalNegative() {
        val (adj, applied) = Corrections.applyDelta(1000, 0, -5000)
        assertEquals(-1000L, adj)
        assertEquals(-1000L, applied)
    }

    @Test
    fun multipleCorrectionsAccumulate() {
        val (a1, _) = Corrections.applyDelta(1000, 0, 200)
        val (a2, _) = Corrections.applyDelta(1000, a1, -50)
        assertEquals(150L, a2)
    }

    @Test
    fun adjustmentForTotalReachesRequestedTotal() {
        assertEquals(-500L, Corrections.adjustmentForTotal(1500, 1000))
        assertEquals(1000L, Corrections.adjustmentForTotal(0, 1000))
        assertEquals(-1500L, Corrections.adjustmentForTotal(1500, -9))
    }

    // ----- sources -----
    @Test
    fun sensorOnlyIgnoresHealthConnect() {
        val r = SourceReconciler.resolve(SourceStrategy.SENSOR_ONLY, StepSource.SENSOR, true, 4000, 9000, 0)
        assertEquals(4000, r.total)
    }

    @Test
    fun healthConnectOnlyIgnoresSensor() {
        val r = SourceReconciler.resolve(SourceStrategy.HEALTH_CONNECT_ONLY, StepSource.SENSOR, true, 4000, 9000, 0)
        assertEquals(9000, r.total)
        assertEquals(DailyActivity.SOURCE_HEALTH_CONNECT, r.source)
    }

    @Test
    fun sourcesAreNeverAdded() {
        val r = SourceReconciler.resolve(SourceStrategy.PREFERRED_WITH_FALLBACK, StepSource.SENSOR, true, 4000, 9000, 0)
        assertEquals(4000, r.total)
    }

    @Test
    fun preferredSourceFallsBackWhenMissing() {
        val noSensor = SourceReconciler.resolve(SourceStrategy.PREFERRED_WITH_FALLBACK, StepSource.SENSOR, false, 0, 9000, 0)
        assertEquals(9000, noSensor.total)
        val noHc = SourceReconciler.resolve(SourceStrategy.PREFERRED_WITH_FALLBACK, StepSource.HEALTH_CONNECT, true, 4000, null, 0)
        assertEquals(4000, noHc.total)
    }

    @Test
    fun adjustmentAppliesOnTopOfChosenSource() {
        assertEquals(4100, SourceReconciler.resolve(SourceStrategy.SENSOR_ONLY, StepSource.SENSOR, true, 4000, null, 100).total)
        assertEquals(0, SourceReconciler.resolve(SourceStrategy.SENSOR_ONLY, StepSource.SENSOR, true, 50, null, -500).total)
    }

    // ----- statistics -----
    @Test
    fun weekRangeIsMondayToSunday() {
        val r = Periods.rangeFor(Period.WEEK, LocalDate.of(2026, 3, 4), null)
        assertEquals(LocalDate.of(2026, 3, 2), r.from)
        assertEquals(LocalDate.of(2026, 3, 8), r.to)
    }

    @Test
    fun previousPeriodsAreEquivalent() {
        val month = Periods.rangeFor(Period.MONTH, LocalDate.of(2026, 3, 15), null)
        val prev = Periods.previous(Period.MONTH, month)!!
        assertEquals(LocalDate.of(2026, 2, 1), prev.from)
        assertEquals(LocalDate.of(2026, 2, 28), prev.to)
        assertNull(Periods.previous(Period.ALL, month))
    }

    @Test
    fun dailyTotalsAndAverageUseOnlyDaysWithData() {
        val rows = listOf(row(d, 6000), row(d.plusDays(2), 12000))
        val s = Stats.forRange(rows, Periods.rangeFor(Period.WEEK, d, null), today = d.plusDays(6))
        assertEquals(18000, s.totalSteps)
        assertEquals(9000L, s.averageSteps)
        assertEquals(2, s.daysWithData)
        assertEquals(5, s.missingDays) // 7 days elapsed, 2 have data; missing days are not zero
    }

    @Test
    fun missingDaysAreNotCountedInTheFuture() {
        val s = Stats.forRange(listOf(row(d, 6000)), Periods.rangeFor(Period.WEEK, d, null), today = d)
        assertEquals(0, s.missingDays)
    }

    @Test
    fun bestAndWorstDay() {
        val rows = listOf(row(d, 6000), row(d.plusDays(1), 15000), row(d.plusDays(2), 800))
        val s = Stats.forRange(rows, Periods.rangeFor(Period.WEEK, d, null), d.plusDays(6))
        assertEquals(15000, s.highestDay!!.totalSteps)
        assertEquals(800, s.lowestDay!!.totalSteps)
    }

    @Test
    fun goalCompletionCountAndPercent() {
        val rows = listOf(row(d, 10000), row(d.plusDays(1), 9999), row(d.plusDays(2), 12000), row(d.plusDays(3), 3000))
        val s = Stats.forRange(rows, Periods.rangeFor(Period.WEEK, d, null), d.plusDays(6))
        assertEquals(2, s.goalDays)
        assertEquals(50, s.goalPercent)
    }

    @Test
    fun emptyRangeHasNoAverage() {
        val s = Stats.forRange(emptyList(), Periods.rangeFor(Period.MONTH, d, null), d)
        assertNull(s.averageSteps)
        assertNull(s.goalPercent)
        assertNull(s.highestDay)
    }

    @Test
    fun comparisonWithPreviousPeriod() {
        val cur = Stats.forRange(listOf(row(d, 12000)), Periods.rangeFor(Period.WEEK, d, null), d.plusDays(6))
        val prevRange = Periods.previous(Period.WEEK, cur.range)!!
        val prev = Stats.forRange(listOf(row(d.minusDays(7), 10000)), prevRange, d.plusDays(6))
        val c = Stats.compare(cur, prev)
        assertEquals(2000, c.deltaSteps)
        assertEquals(20, c.deltaPercent)
    }

    @Test
    fun comparisonWithEmptyPreviousHasNoPercent() {
        val cur = Stats.forRange(listOf(row(d, 12000)), Periods.rangeFor(Period.WEEK, d, null), d)
        val prev = Stats.forRange(emptyList(), Periods.rangeFor(Period.WEEK, d.minusDays(7), null), d)
        assertNull(Stats.compare(cur, prev).deltaPercent)
    }

    @Test
    fun monthlyAndYearlyAggregation() {
        val rows = listOf(
            row(LocalDate.of(2025, 12, 31), 3000), row(LocalDate.of(2026, 1, 1), 4000),
            row(LocalDate.of(2026, 1, 2), 5000), row(LocalDate.of(2026, 2, 1), 1000),
        )
        val a = Stats.analytics(rows, LocalDate.of(2026, 2, 1), 5000)
        assertEquals(listOf(YearMonth.of(2025, 12), YearMonth.of(2026, 1), YearMonth.of(2026, 2)), a.monthlyTotals.map { it.month })
        assertEquals(YearMonth.of(2026, 1), a.bestMonth!!.month)
        assertEquals(2026 to 10000L, a.bestYear)
        assertEquals(13000, a.lifetimeSteps)
    }

    @Test
    fun weekdayVersusWeekend() {
        val sat = LocalDate.of(2026, 3, 7)
        val rows = listOf(row(d, 6000), row(d.plusDays(1), 8000), row(sat, 12000), row(sat.plusDays(1), 10000))
        val a = Stats.analytics(rows, sat.plusDays(1), 5000)
        assertEquals(7000L, a.weekdayAverage)
        assertEquals(11000L, a.weekendAverage)
        assertEquals(6000L, a.weekdayAverages[DayOfWeek.MONDAY])
    }

    @Test
    fun daysAboveGoalAndBelowThreshold() {
        val rows = listOf(row(d, 10001), row(d.plusDays(1), 10000), row(d.plusDays(2), 2000), row(d.plusDays(3), 4999))
        val a = Stats.analytics(rows, d.plusDays(3), 5000)
        assertEquals(1, a.daysAboveGoal)
        assertEquals(2, a.daysBelowThreshold)
    }

    // ----- streaks and records -----
    @Test
    fun longestAndCurrentStreak() {
        val rows = listOf(
            row(d, 11000), row(d.plusDays(1), 12000), row(d.plusDays(2), 13000), row(d.plusDays(3), 100),
            row(d.plusDays(4), 11000), row(d.plusDays(5), 11000),
        )
        val a = Stats.analytics(rows, d.plusDays(5), 5000)
        assertEquals(3, a.longestStreak)
        assertEquals(2, a.currentStreak)
    }

    @Test
    fun missingDayBreaksStreak() {
        val rows = listOf(row(d, 11000), row(d.plusDays(2), 11000))
        assertEquals(1, Stats.analytics(rows, d.plusDays(2), 5000).longestStreak)
    }

    @Test
    fun unfinishedTodayDoesNotBreakCurrentStreak() {
        val rows = listOf(row(d, 11000), row(d.plusDays(1), 11000), row(d.plusDays(2), 300))
        assertEquals(2, Stats.analytics(rows, d.plusDays(2), 5000).currentStreak)
    }

    @Test
    fun personalRecords() {
        val rows = listOf(row(d, 5000), row(d.plusDays(1), 15000), row(d.plusDays(2), 11000))
        val r = Records.compute(rows)
        assertEquals(15000L, r[Records.BEST_DAY]!!.first)
        assertEquals(31000L, r[Records.BEST_WEEK]!!.first)
        assertEquals(2L, r[Records.LONGEST_STREAK]!!.first)
        assertTrue(Records.compute(emptyList()).isEmpty())
    }

    // ----- estimates -----
    @Test
    fun distanceAndCaloriesAreDerivedFromBodyData() {
        assertEquals(0.7055, Metrics.strideMeters(170), 1e-4)
        assertEquals(7055.0, Metrics.distanceMeters(10_000, 170), 1.0)
        assertEquals(246.9, Metrics.calories(10_000, 170, 70.0), 0.5)
        assertEquals(100, Metrics.activeMinutes(10_000))
    }
}
