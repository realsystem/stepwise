package app.stepwise.domain.steps

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * One reading of Sensor.TYPE_STEP_COUNTER.
 *
 * @param cumulative steps since the last reboot, as reported by the sensor (never "today's steps").
 * @param timestampMs wall-clock time (epoch ms) at which the steps were counted.
 * @param bootId identifier of the current boot (changes after every reboot).
 * @param bootTimeMs wall-clock time (epoch ms) at which the device booted, i.e. when the counter was zero.
 */
data class SensorSample(
    val cumulative: Long,
    val timestampMs: Long,
    val bootId: String,
    val bootTimeMs: Long,
)

/** What is persisted between samples: the last accepted sample. */
data class CollectionState(
    val lastCumulative: Long,
    val lastTimestampMs: Long,
    val bootId: String,
)

/** Steps credited to one local calendar day. [estimated] is true if the steps were split across midnight by time. */
data class DayCredit(val date: LocalDate, val steps: Long, val estimated: Boolean)

enum class AccountingEvent {
    /** First sample ever (or after a state reset): only a baseline is stored, no steps are credited. */
    BASELINE,
    INCREMENT,

    /** No new steps since the previous sample. */
    NO_CHANGE,

    /** Device rebooted since the previous sample. Steps since boot are credited. */
    REBOOT,

    /** Counter went backwards within one boot. Steps since the reset are credited. */
    COUNTER_RESET,

    /** Negative value or a timestamp older than the stored sample: ignored. */
    REJECTED,
}

data class AccountingResult(
    val event: AccountingEvent,
    val credits: List<DayCredit>,
    val newState: CollectionState?,
) {
    val totalSteps: Long get() = credits.sumOf { it.steps }
}

/**
 * Turns cumulative step-counter readings into per-day step credits.
 *
 * Rules:
 *  - Steps are only ever derived from the difference between two readings; the cumulative value is never
 *    treated as a daily total.
 *  - The first reading is a baseline. Steps taken before tracking started are not invented.
 *  - After a reboot (different boot id) the counter restarts at zero, so the new reading itself is the number of
 *    steps since boot. They are attributed to the time between boot and the reading (or the previous reading,
 *    whichever is later). Steps between the last pre-reboot reading and the reboot are lost and not estimated.
 *  - A decrease within one boot is treated like a counter reset.
 *  - When the interval between two readings crosses local midnight, the steps are divided in proportion to the time
 *    spent in each day (exact only if the walking was uniform). Such credits are flagged [DayCredit.estimated].
 *    Days are determined with the supplied time zone, so 23-hour and 25-hour days at a DST change are handled by
 *    real instants, not by adding 24 hours.
 *  - Duplicate or older readings are ignored; the function is pure and does not touch storage.
 */
object StepAccountant {

    fun process(state: CollectionState?, sample: SensorSample, zone: ZoneId): AccountingResult {
        if (sample.cumulative < 0) return rejected(state)
        val baseline = CollectionState(sample.cumulative, sample.timestampMs, sample.bootId)
        if (state == null) return AccountingResult(AccountingEvent.BASELINE, emptyList(), baseline)
        if (sample.timestampMs < state.lastTimestampMs) return rejected(state)

        val sameBoot = state.bootId == sample.bootId
        return when {
            sameBoot && sample.cumulative >= state.lastCumulative -> {
                val delta = sample.cumulative - state.lastCumulative
                if (delta == 0L) {
                    // Nothing was walked up to now; advance the timestamp so a later split starts here.
                    AccountingResult(AccountingEvent.NO_CHANGE, emptyList(), baseline)
                } else {
                    AccountingResult(
                        AccountingEvent.INCREMENT,
                        split(delta, state.lastTimestampMs, sample.timestampMs, zone),
                        baseline,
                    )
                }
            }

            sameBoot -> credit(AccountingEvent.COUNTER_RESET, sample, state.lastTimestampMs, baseline, zone)
            else -> {
                val start = maxOf(state.lastTimestampMs, sample.bootTimeMs)
                credit(AccountingEvent.REBOOT, sample, start, baseline, zone)
            }
        }
    }

    private fun credit(
        event: AccountingEvent,
        sample: SensorSample,
        startMs: Long,
        baseline: CollectionState,
        zone: ZoneId,
    ): AccountingResult {
        val credits = if (sample.cumulative == 0L) {
            emptyList()
        } else {
            split(sample.cumulative, startMs, sample.timestampMs, zone)
        }
        return AccountingResult(event, credits, baseline)
    }

    private fun rejected(state: CollectionState?) = AccountingResult(AccountingEvent.REJECTED, emptyList(), state)

    /** Divide [steps] over the local days touched by [startMs, endMs] in proportion to elapsed time. */
    internal fun split(steps: Long, startMs: Long, endMs: Long, zone: ZoneId): List<DayCredit> {
        val startDate = Instant.ofEpochMilli(startMs).atZone(zone).toLocalDate()
        val endDate = Instant.ofEpochMilli(endMs).atZone(zone).toLocalDate()
        if (endMs <= startMs || startDate == endDate) return listOf(DayCredit(endDate, steps, estimated = false))

        // Time spent in each day, using real day boundaries.
        val dates = generateSequence(startDate) { it.plusDays(1) }.takeWhile { !it.isAfter(endDate) }.toList()
        val millis = dates.map { d ->
            val from = maxOf(startMs, d.atStartOfDay(zone).toInstant().toEpochMilli())
            val to = minOf(endMs, d.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli())
            (to - from).coerceAtLeast(0)
        }
        val total = millis.sum().toDouble()

        // Largest-remainder rounding so the parts add up to exactly [steps].
        val exact = millis.map { steps * (it / total) }
        val floors = exact.map { it.toLong() }.toMutableList()
        var remaining = steps - floors.sum()
        exact.indices.sortedByDescending { exact[it] - floors[it] }.forEach { i ->
            if (remaining > 0) {
                floors[i]++
                remaining--
            }
        }
        return dates.indices.filter { floors[it] > 0 }.map { DayCredit(dates[it], floors[it], estimated = true) }
    }
}
