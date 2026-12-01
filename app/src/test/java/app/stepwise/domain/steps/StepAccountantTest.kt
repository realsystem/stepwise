package app.stepwise.domain.steps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

class StepAccountantTest {
    private val utc = ZoneId.of("UTC")
    private val la = ZoneId.of("America/Los_Angeles")

    private fun ms(y: Int, mo: Int, d: Int, h: Int, mi: Int = 0, zone: ZoneId = utc) =
        LocalDateTime.of(y, mo, d, h, mi).atZone(zone).toInstant().toEpochMilli()

    private fun sample(cum: Long, ts: Long, boot: String = "b1", bootTime: Long = 0) =
        SensorSample(cum, ts, boot, bootTime)

    private fun state(cum: Long, ts: Long, boot: String = "b1") = CollectionState(cum, ts, boot)

    @Test
    fun firstSampleOnlySetsBaseline() {
        val r = StepAccountant.process(null, sample(5000, ms(2026, 3, 1, 10)), utc)
        assertEquals(AccountingEvent.BASELINE, r.event)
        assertTrue(r.credits.isEmpty())
        assertEquals(5000, r.newState!!.lastCumulative)
    }

    @Test
    fun normalIncrementCreditsDifference() {
        val r = StepAccountant.process(state(5000, ms(2026, 3, 1, 10)), sample(5120, ms(2026, 3, 1, 10, 5)), utc)
        assertEquals(AccountingEvent.INCREMENT, r.event)
        assertEquals(listOf(DayCredit(LocalDate.of(2026, 3, 1), 120, false)), r.credits)
        assertEquals(5120, r.newState!!.lastCumulative)
    }

    @Test
    fun duplicateSampleCreditsNothing() {
        val s = state(5000, ms(2026, 3, 1, 10))
        val r = StepAccountant.process(s, sample(5000, ms(2026, 3, 1, 10)), utc)
        assertEquals(AccountingEvent.NO_CHANGE, r.event)
        assertTrue(r.credits.isEmpty())
    }

    @Test
    fun replayingTheSameSampleTwiceDoesNotDoubleCount() {
        val first = StepAccountant.process(state(100, ms(2026, 3, 1, 9)), sample(160, ms(2026, 3, 1, 10)), utc)
        val second = StepAccountant.process(first.newState, sample(160, ms(2026, 3, 1, 10)), utc)
        assertEquals(60, first.totalSteps)
        assertEquals(0, second.totalSteps)
    }

    @Test
    fun negativeSensorValueIsRejectedAndStateKept() {
        val s = state(5000, ms(2026, 3, 1, 10))
        val r = StepAccountant.process(s, sample(-1, ms(2026, 3, 1, 11)), utc)
        assertEquals(AccountingEvent.REJECTED, r.event)
        assertEquals(s, r.newState)
        assertEquals(0, r.totalSteps)
    }

    @Test
    fun olderTimestampIsRejected() {
        val s = state(5000, ms(2026, 3, 1, 10))
        val r = StepAccountant.process(s, sample(5100, ms(2026, 3, 1, 9)), utc)
        assertEquals(AccountingEvent.REJECTED, r.event)
        assertEquals(s, r.newState)
    }

    @Test
    fun rebootCreditsStepsSinceBootNotTheNegativeDifference() {
        val boot = ms(2026, 3, 1, 12)
        val r = StepAccountant.process(
            state(20000, ms(2026, 3, 1, 11), "b1"),
            sample(300, ms(2026, 3, 1, 13), "b2", boot),
            utc,
        )
        assertEquals(AccountingEvent.REBOOT, r.event)
        assertEquals(300, r.totalSteps)
        assertEquals("b2", r.newState!!.bootId)
    }

    @Test
    fun rebootWithZeroStepsCreditsNothing() {
        val r = StepAccountant.process(
            state(20000, ms(2026, 3, 1, 11), "b1"),
            sample(0, ms(2026, 3, 1, 12, 1), "b2", ms(2026, 3, 1, 12)),
            utc,
        )
        assertEquals(AccountingEvent.REBOOT, r.event)
        assertTrue(r.credits.isEmpty())
    }

    @Test
    fun counterResetWithinOneBootCreditsStepsSinceReset() {
        val r = StepAccountant.process(state(9000, ms(2026, 3, 1, 10)), sample(40, ms(2026, 3, 1, 11)), utc)
        assertEquals(AccountingEvent.COUNTER_RESET, r.event)
        assertEquals(40, r.totalSteps)
    }

    @Test
    fun midnightIntervalIsSplitByTimeAndFlaggedEstimated() {
        // 23:30 -> 00:30 is one hour, half before and half after midnight.
        val r = StepAccountant.process(state(1000, ms(2026, 3, 1, 23, 30)), sample(1100, ms(2026, 3, 2, 0, 30)), utc)
        assertEquals(
            listOf(
                DayCredit(LocalDate.of(2026, 3, 1), 50, true),
                DayCredit(LocalDate.of(2026, 3, 2), 50, true),
            ),
            r.credits,
        )
    }

    @Test
    fun splitAlwaysSumsToTheOriginalDelta() {
        val r = StepAccountant.process(state(0, ms(2026, 3, 1, 23, 50)), sample(101, ms(2026, 3, 2, 0, 20)), utc)
        assertEquals(101, r.totalSteps)
    }

    @Test
    fun longGapSpanningSeveralDaysSplitsOverEachDay() {
        val r = StepAccountant.process(state(0, ms(2026, 3, 1, 0)), sample(4800, ms(2026, 3, 3, 0)), utc)
        assertEquals(listOf(2400L, 2400L), r.credits.map { it.steps })
        assertEquals(listOf(LocalDate.of(2026, 3, 1), LocalDate.of(2026, 3, 2)), r.credits.map { it.date })
    }

    @Test
    fun timeZoneChangeAssignsDayUsingTheCurrentZone() {
        // 23:30 UTC is 15:30 the same day in Los Angeles, but already the next day in Auckland.
        val ts = ms(2026, 3, 1, 23, 30)
        val r = StepAccountant.process(state(0, ms(2026, 3, 1, 23, 0)), sample(60, ts), la)
        assertEquals(LocalDate.of(2026, 3, 1), r.credits.single().date)
        val r2 = StepAccountant.process(state(0, ms(2026, 3, 1, 23, 0)), sample(60, ts), ZoneId.of("Pacific/Auckland"))
        assertEquals(LocalDate.of(2026, 3, 2), r2.credits.single().date)
    }

    @Test
    fun springForwardDayHasTwentyThreeHours() {
        // US DST starts 2026-03-08 at 02:00 local. 23:00 Mar 7 -> 01:00 Mar 9 local is 25 real hours
        // (1 h on Mar 7, 23 h on Mar 8, 1 h on Mar 9); 2500 steps -> 100 / 2300 / 100.
        val r = StepAccountant.process(
            state(0, ms(2026, 3, 7, 23, zone = la)),
            sample(2500, ms(2026, 3, 9, 1, zone = la)),
            la,
        )
        assertEquals(listOf(100L, 2300L, 100L), r.credits.map { it.steps })
        assertEquals(2500, r.totalSteps)
    }

    @Test
    fun fallBackDayHasTwentyFiveHours() {
        // US DST ends 2026-11-01 at 02:00 local: Nov 1 has 25 hours. 23:00 Oct 31 -> 01:00 Nov 2 is 27 hours.
        val r = StepAccountant.process(
            state(0, ms(2026, 10, 31, 23, zone = la)),
            sample(2700, ms(2026, 11, 2, 1, zone = la)),
            la,
        )
        assertEquals(listOf(100L, 2500L, 100L), r.credits.map { it.steps })
    }

    @Test
    fun rebootAttributionStartsAtBootNotAtThePreviousSample() {
        // Last reading Mar 1 20:00, rebooted Mar 2 00:10, first reading after boot at 00:20 with 100 steps.
        val r = StepAccountant.process(
            state(5000, ms(2026, 3, 1, 20), "b1"),
            sample(100, ms(2026, 3, 2, 0, 20), "b2", ms(2026, 3, 2, 0, 10)),
            utc,
        )
        assertEquals(listOf(DayCredit(LocalDate.of(2026, 3, 2), 100, false)), r.credits)
    }

    @Test
    fun stateStaysNullWhenFirstSampleIsNegative() {
        assertNull(StepAccountant.process(null, sample(-5, 1), utc).newState)
    }
}
