package app.stepwise.data

import androidx.room.withTransaction
import app.stepwise.data.db.ActivityGoal
import app.stepwise.data.db.AppSettings
import app.stepwise.data.db.CollectionStateEntity
import app.stepwise.data.db.DailyActivity
import app.stepwise.data.db.ManualCorrection
import app.stepwise.data.db.PersonalRecord
import app.stepwise.data.db.StepSample
import app.stepwise.data.db.StepwiseDatabase
import app.stepwise.domain.Corrections
import app.stepwise.domain.GoalResolver
import app.stepwise.domain.Metrics
import app.stepwise.domain.Records
import app.stepwise.domain.SourceReconciler
import app.stepwise.domain.SourceStrategy
import app.stepwise.domain.StepSource
import app.stepwise.domain.steps.AccountingEvent
import app.stepwise.domain.steps.AccountingResult
import app.stepwise.domain.steps.CollectionState
import app.stepwise.domain.steps.SensorSample
import app.stepwise.domain.steps.StepAccountant
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import java.time.LocalDate
import java.time.ZoneId
import javax.inject.Inject
import javax.inject.Singleton

/** Single place that changes step data. Every multi-table change runs in one database transaction. */
@Singleton
class StepRepository @Inject constructor(
    private val db: StepwiseDatabase,
    private val clock: AppClock,
) {
    private val daily = db.daily()

    // ----- reads -----

    fun observeDay(day: LocalDate): Flow<DailyActivity?> = daily.observe(day.toEpochDay())
    fun observeRange(from: LocalDate, to: LocalDate) = daily.observeRange(from.toEpochDay(), to.toEpochDay())
    fun observeAll(): Flow<List<DailyActivity>> = daily.observeAll()
    fun observeSettings(): Flow<AppSettings> = db.settings().observe().map { it ?: AppSettings() }
    fun observeCollection(): Flow<CollectionStateEntity> = db.collectionState().observe().map { it ?: CollectionStateEntity() }
    fun observeGoals() = db.goals().observeAll()
    fun observeCorrections() = db.corrections().observeAll()
    fun observeRecords() = db.records().observeAll()

    suspend fun settings(): AppSettings = db.settings().get() ?: AppSettings()
    suspend fun collection(): CollectionStateEntity = db.collectionState().get() ?: CollectionStateEntity()
    suspend fun day(day: LocalDate): DailyActivity? = daily.get(day.toEpochDay())
    suspend fun allDays(): List<DailyActivity> = daily.all()

    suspend fun goalFor(date: LocalDate): Int = GoalResolver.goalFor(db.goals().all(), date)

    // ----- sensor collection -----

    /**
     * Applies one counter reading: stores the raw sample, adds the resulting steps to the affected days and moves
     * the baseline forward, all in one transaction. Safe to call repeatedly with the same sample.
     */
    suspend fun recordSample(sample: SensorSample, zone: ZoneId = clock.zone()): AccountingResult =
        db.withTransaction {
            val entity = db.collectionState().get() ?: CollectionStateEntity()
            val state = if (entity.hasBaseline) CollectionState(entity.lastCumulative, entity.lastTimestampMs, entity.bootId) else null
            val result = StepAccountant.process(state, sample, zone)
            val now = clock.nowMs()

            if (result.event != AccountingEvent.REJECTED) {
                db.samples().insert(
                    StepSample(
                        cumulative = sample.cumulative,
                        timestampMs = sample.timestampMs,
                        bootId = sample.bootId,
                        metadata = result.event.name,
                    ),
                )
            }
            val settings = settings()
            val goals = db.goals().all()
            val touched = result.credits.map { it.date.toEpochDay() }
            for (credit in result.credits) {
                val key = credit.date.toEpochDay()
                val base = daily.get(key) ?: newRow(key, goals)
                val updated = base.copy(
                    sensorSteps = base.sensorSteps + credit.steps,
                    estimatedSteps = base.estimatedSteps + if (credit.estimated) credit.steps else 0,
                    sensorTracked = true,
                )
                daily.upsert(resolve(updated, settings, goals, now, refreshGoal = isTodayOrLater(key)))
            }
            // A reading with no steps still proves that tracking works today: make sure today has a row.
            if (result.event == AccountingEvent.NO_CHANGE || result.event == AccountingEvent.BASELINE) {
                val key = java.time.Instant.ofEpochMilli(sample.timestampMs).atZone(zone).toLocalDate().toEpochDay()
                if (daily.get(key) == null && sample.cumulative >= 0) {
                    daily.upsert(resolve(newRow(key, goals).copy(sensorTracked = true), settings, goals, now, true))
                }
            }

            val next = result.newState
            db.collectionState().upsert(
                entity.copy(
                    hasBaseline = next != null,
                    lastCumulative = next?.lastCumulative ?: entity.lastCumulative,
                    lastTimestampMs = next?.lastTimestampMs ?: entity.lastTimestampMs,
                    bootId = next?.bootId ?: entity.bootId,
                    lastSampleAt = if (result.event == AccountingEvent.REJECTED) entity.lastSampleAt else now,
                    lastEvent = result.event.name,
                    lastError = "",
                    sensorAvailable = true,
                ),
            )
            if (touched.isNotEmpty()) {
                db.settings().upsert(settings.copy(lastDataChange = now))
                refreshRecordsInTransaction()
            }
            result
        }

    suspend fun setTracking(enabled: Boolean) = db.withTransaction {
        val s = collection()
        db.collectionState().upsert(s.copy(trackingEnabled = enabled))
    }

    suspend fun reportSensorProblem(available: Boolean, error: String) = db.withTransaction {
        val s = collection()
        db.collectionState().upsert(s.copy(sensorAvailable = available, lastError = error))
    }

    suspend fun pruneSamples(keepDays: Int = 30): Int =
        db.samples().deleteOlderThan(clock.nowMs() - keepDays * 86_400_000L)

    // ----- manual corrections -----

    /** Sets today's (or any day's) total to [desiredTotal] by adjusting. Returns the new total. */
    suspend fun setTotal(day: LocalDate, desiredTotal: Long, note: String = ""): Long = db.withTransaction {
        val key = day.toEpochDay()
        val goals = db.goals().all()
        val settings = settings()
        val row = daily.get(key) ?: newRow(key, goals)
        val resolved = SourceReconciler.resolve(
            strategy(settings), preferred(settings), row.sensorTracked, row.sensorSteps, row.healthConnectSteps, 0,
        )
        val target = Corrections.adjustmentForTotal(resolved.baseSteps, desiredTotal)
        applyAdjustment(row, target, note, settings, goals).totalSteps
    }

    /** Adds [delta] steps (may be negative). The total never goes below zero. */
    suspend fun adjust(day: LocalDate, delta: Long, note: String = ""): Long = db.withTransaction {
        val key = day.toEpochDay()
        val goals = db.goals().all()
        val settings = settings()
        val row = daily.get(key) ?: newRow(key, goals)
        val resolved = SourceReconciler.resolve(
            strategy(settings), preferred(settings), row.sensorTracked, row.sensorSteps, row.healthConnectSteps, 0,
        )
        val (target, _) = Corrections.applyDelta(resolved.baseSteps, row.manualAdjustment, delta)
        applyAdjustment(row, target, note, settings, goals).totalSteps
    }

    private suspend fun applyAdjustment(
        row: DailyActivity,
        newAdjustment: Long,
        note: String,
        settings: AppSettings,
        goals: List<ActivityGoal>,
    ): DailyActivity {
        val now = clock.nowMs()
        val updated = resolve(row.copy(manualAdjustment = newAdjustment), settings, goals, now, isTodayOrLater(row.epochDay))
        daily.upsert(updated)
        db.corrections().insert(
            ManualCorrection(
                epochDay = row.epochDay,
                delta = newAdjustment - row.manualAdjustment,
                resultingAdjustment = newAdjustment,
                note = note,
                createdAt = now,
            ),
        )
        db.settings().upsert(settings.copy(lastDataChange = now))
        refreshRecordsInTransaction()
        return updated
    }

    // ----- Health Connect -----

    /** Stores Health Connect daily totals and re-resolves each affected day under the current source strategy. */
    suspend fun applyHealthConnectTotals(totals: Map<LocalDate, Long>) = db.withTransaction {
        val settings = settings()
        val goals = db.goals().all()
        val now = clock.nowMs()
        for ((date, steps) in totals) {
            val key = date.toEpochDay()
            val row = daily.get(key) ?: newRow(key, goals)
            daily.upsert(resolve(row.copy(healthConnectSteps = steps), settings, goals, now, isTodayOrLater(key)))
        }
        db.settings().upsert(settings.copy(lastDataChange = now))
        refreshRecordsInTransaction()
    }

    /** Recomputes the resolved totals of every row, for example after the source strategy or stride changed. */
    suspend fun recomputeAll() = db.withTransaction {
        val settings = settings()
        val goals = db.goals().all()
        val now = clock.nowMs()
        daily.upsertAll(daily.all().map { resolve(it, settings, goals, now, refreshGoal = false) })
        refreshRecordsInTransaction()
    }

    // ----- goals and settings -----

    /**
     * Records a new goal that applies from [from] onward (normally today). Older days keep the goal they were
     * recorded with. Rows from [from] on are re-evaluated.
     */
    suspend fun setGoal(from: LocalDate, defaultSteps: Int, weekdayGoals: List<Int?>, minimumSteps: Int?) =
        db.withTransaction {
            require(defaultSteps in 1..200_000) { "goal out of range" }
            db.goals().upsert(
                ActivityGoal(from.toEpochDay(), defaultSteps, GoalResolver.formatWeekdayGoals(weekdayGoals), minimumSteps),
            )
            val settings = settings()
            val goals = db.goals().all()
            val now = clock.nowMs()
            val affected = daily.range(from.toEpochDay(), Long.MAX_VALUE / 4)
            daily.upsertAll(affected.map { resolve(it, settings, goals, now, refreshGoal = true) })
            refreshRecordsInTransaction()
        }

    suspend fun updateSettings(transform: (AppSettings) -> AppSettings) = db.withTransaction {
        db.settings().upsert(transform(settings()))
    }

    suspend fun refreshRecords() = db.withTransaction { refreshRecordsInTransaction() }

    private suspend fun refreshRecordsInTransaction() {
        val computed = Records.compute(daily.all())
        val now = clock.nowMs()
        db.records().deleteAll()
        db.records().upsertAll(computed.map { (type, v) -> PersonalRecord(type, v.first, v.second, now) })
    }

    suspend fun deleteAllData() {
        db.clearAllTables()
    }

    // ----- helpers -----

    private fun strategy(s: AppSettings) = runCatching { SourceStrategy.valueOf(s.sourceStrategy) }.getOrDefault(SourceStrategy.SENSOR_ONLY)
    private fun preferred(s: AppSettings) = runCatching { StepSource.valueOf(s.preferredSource) }.getOrDefault(StepSource.SENSOR)

    private fun isTodayOrLater(epochDay: Long) = epochDay >= clock.today().toEpochDay()

    private fun newRow(epochDay: Long, goals: List<ActivityGoal>) = DailyActivity(
        epochDay = epochDay,
        dailyGoal = GoalResolver.goalFor(goals, LocalDate.ofEpochDay(epochDay)),
    )

    /** Recomputes everything derived from the source values of a row. */
    private fun resolve(
        row: DailyActivity,
        settings: AppSettings,
        goals: List<ActivityGoal>,
        now: Long,
        refreshGoal: Boolean,
    ): DailyActivity {
        val r = SourceReconciler.resolve(
            strategy(settings), preferred(settings), row.sensorTracked, row.sensorSteps,
            row.healthConnectSteps, row.manualAdjustment,
        )
        val goal = if (refreshGoal) GoalResolver.goalFor(goals, LocalDate.ofEpochDay(row.epochDay)) else row.dailyGoal
        return row.copy(
            totalSteps = r.total,
            dataSource = r.source,
            distanceMeters = Metrics.distanceMeters(r.total, settings.heightCm),
            activeMinutes = Metrics.activeMinutes(r.total),
            dailyGoal = goal,
            goalReached = r.total >= goal,
            lastUpdate = now,
        )
    }
}
