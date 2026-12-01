package app.stepwise.work

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import app.stepwise.data.AppClock
import app.stepwise.data.StepRepository
import app.stepwise.data.db.NotificationSettings
import app.stepwise.data.db.StepwiseDatabase
import app.stepwise.domain.Inactivity
import app.stepwise.domain.NextTrigger
import app.stepwise.domain.NotificationTexts
import app.stepwise.domain.NotificationType
import app.stepwise.domain.PeriodSummaries
import app.stepwise.domain.SensorHealthEvaluator
import app.stepwise.domain.SensorHealthState
import app.stepwise.platform.Notifier
import app.stepwise.platform.StepCollector
import app.stepwise.platform.StepSensorReader
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import dagger.hilt.android.AndroidEntryPoint
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.time.format.TextStyle
import java.util.Locale
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/**
 * All deferrable background work. WorkManager is used for everything: it survives process death and reboot and is
 * the battery-friendly choice. Delivery times are approximate (the system may delay a job by minutes under Doze),
 * which is acceptable for step collection and for notifications; see docs/ARCHITECTURE.md.
 */
@Singleton
class WorkScheduler @Inject constructor(
    @ApplicationContext private val context: Context,
    private val db: StepwiseDatabase,
    private val clock: AppClock,
) {
    private val wm get() = WorkManager.getInstance(context)

    /** Reads the step counter every 15 minutes (the WorkManager minimum). KEEP makes repeated calls free. */
    fun ensureCollection() {
        wm.enqueueUniquePeriodicWork(
            COLLECT, ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<CollectStepsWorker>(15, TimeUnit.MINUTES).build(),
        )
        scheduleMidnightAlarm()
    }

    fun cancelCollection() {
        wm.cancelUniqueWork(COLLECT)
        cancelMidnightAlarm()
    }

    fun collectNow() {
        wm.enqueueUniqueWork(COLLECT_NOW, ExistingWorkPolicy.KEEP, OneTimeWorkRequestBuilder<CollectStepsWorker>().build())
    }

    suspend fun scheduleNotification(type: NotificationType) {
        if (!type.scheduled) return
        val s = db.notificationSettings().get(type.name)
        if (s != null && !s.enabled) {
            wm.cancelUniqueWork(notificationName(type))
            return
        }
        val hour = s?.hour ?: type.defaultHour
        val minute = s?.minute ?: type.defaultMinute
        val enabled = s?.enabled ?: type.defaultEnabled
        if (!enabled) {
            wm.cancelUniqueWork(notificationName(type))
            return
        }
        val at = NextTrigger.compute(type, clock.nowMs(), clock.zone(), hour, minute)
        val delay = (at - clock.nowMs()).coerceAtLeast(1_000)
        wm.enqueueUniqueWork(
            notificationName(type), ExistingWorkPolicy.REPLACE,
            OneTimeWorkRequestBuilder<NotificationWorker>()
                .setInitialDelay(delay, TimeUnit.MILLISECONDS)
                .setInputData(Data.Builder().putString(KEY_TYPE, type.name).build())
                .build(),
        )
    }

    suspend fun scheduleAllNotifications() {
        NotificationType.entries.forEach { scheduleNotification(it) }
    }

    /** Ensures defaults exist in the database so that the settings screen and the scheduler agree. */
    suspend fun seedNotificationSettings() {
        val existing = db.notificationSettings().all().map { it.type }.toSet()
        db.notificationSettings().upsertAll(
            NotificationType.entries.filter { it.name !in existing }
                .map { NotificationSettings(it.name, it.defaultEnabled, it.defaultHour, it.defaultMinute) },
        )
    }

    fun scheduleBackupCheck() {
        wm.enqueueUniquePeriodicWork(
            BACKUP, ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<BackupWorker>(6, TimeUnit.HOURS).build(),
        )
    }

    /** Backup after significant changes, throttled: at most one pending job, delayed by [delayMinutes]. */
    fun requestBackupSoon(delayMinutes: Long = 30) {
        wm.enqueueUniqueWork(
            BACKUP_SOON, ExistingWorkPolicy.KEEP,
            OneTimeWorkRequestBuilder<BackupWorker>().setInitialDelay(delayMinutes, TimeUnit.MINUTES).build(),
        )
    }

    fun requestCalendarSync(delaySeconds: Long = 30) {
        wm.enqueueUniqueWork(
            CALENDAR, ExistingWorkPolicy.KEEP,
            OneTimeWorkRequestBuilder<CalendarSyncWorker>().setInitialDelay(delaySeconds, TimeUnit.SECONDS)
                .setBackoffCriteria(androidx.work.BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES).build(),
        )
    }

    fun schedulePeriodicCalendarSync() {
        wm.enqueueUniquePeriodicWork(
            CALENDAR_PERIODIC, ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<CalendarSyncWorker>(3, TimeUnit.HOURS)
                .setBackoffCriteria(androidx.work.BackoffPolicy.EXPONENTIAL, 15, TimeUnit.MINUTES).build(),
        )
    }

    fun cancelCalendarSync() {
        wm.cancelUniqueWork(CALENDAR)
        wm.cancelUniqueWork(CALENDAR_PERIODIC)
    }

    fun scheduleHealthConnectSync() {
        wm.enqueueUniquePeriodicWork(
            HEALTH, ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<HealthConnectSyncWorker>(1, TimeUnit.HOURS).build(),
        )
    }

    fun cancelHealthConnectSync() = wm.cancelUniqueWork(HEALTH)

    fun healthConnectNow() {
        wm.enqueueUniqueWork(HEALTH_NOW, ExistingWorkPolicy.REPLACE, OneTimeWorkRequestBuilder<HealthConnectSyncWorker>().build())
    }

    fun cancelAll() = wm.cancelAllWork()

    // An inexact alarm shortly after local midnight takes a reading so that the day boundary is close to real time.
    private fun midnightIntent(): PendingIntent = PendingIntent.getBroadcast(
        context, 1, Intent(context, SystemEventReceiver::class.java).setAction(ACTION_MIDNIGHT),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    fun scheduleMidnightAlarm() {
        val today = clock.today()
        val next = today.plusDays(1).atStartOfDay(clock.zone()).toInstant().toEpochMilli() + 30_000
        val am = context.getSystemService(AlarmManager::class.java)
        // setAndAllowWhileIdle is inexact: no exact-alarm permission is needed and Doze batching is respected.
        am.setAndAllowWhileIdle(AlarmManager.RTC, next, midnightIntent())
    }

    private fun cancelMidnightAlarm() {
        context.getSystemService(AlarmManager::class.java).cancel(midnightIntent())
    }

    companion object {
        const val COLLECT = "collect-steps"
        const val COLLECT_NOW = "collect-steps-now"
        const val BACKUP = "backup-periodic"
        const val BACKUP_SOON = "backup-soon"
        const val CALENDAR = "calendar-sync"
        const val CALENDAR_PERIODIC = "calendar-sync-periodic"
        const val HEALTH = "health-connect-sync"
        const val HEALTH_NOW = "health-connect-sync-now"
        const val KEY_TYPE = "type"
        const val ACTION_MIDNIGHT = "app.stepwise.MIDNIGHT"
        fun notificationName(type: NotificationType) = "notification-${type.name}"
    }
}

@HiltWorker
class CollectStepsWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val collector: StepCollector,
    private val repository: StepRepository,
    private val scheduler: WorkScheduler,
) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        collector.collectOnce()
        // Old raw samples are deleted; the daily records stay forever.
        repository.pruneSamples()
        scheduler.scheduleMidnightAlarm()
        return Result.success()
    }
}

@HiltWorker
class NotificationWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val repository: StepRepository,
    private val reader: StepSensorReader,
    private val notifier: Notifier,
    private val scheduler: WorkScheduler,
    private val clock: AppClock,
) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val type = inputData.getString(WorkScheduler.KEY_TYPE)?.let { runCatching { NotificationType.valueOf(it) }.getOrNull() }
            ?: return Result.failure()
        try {
            deliver(type)
        } finally {
            // Always plan the next one, even if this delivery failed, so the chain never breaks.
            scheduler.scheduleNotification(type)
        }
        return Result.success()
    }

    private suspend fun deliver(type: NotificationType) {
        val today = clock.today()
        val key = today.toEpochDay().toString()
        val row = repository.day(today)
        val settings = repository.settings()
        when (type) {
            NotificationType.MORNING_PROGRESS, NotificationType.AFTERNOON_PROGRESS -> {
                if (row == null) return
                notifier.postOnce(type, key, NotificationTexts.progress(type, row.totalSteps, row.dailyGoal))
            }
            NotificationType.EVENING_SUMMARY -> {
                if (row == null) return
                notifier.postOnce(type, key, NotificationTexts.evening(row.totalSteps, row.dailyGoal, row.goalReached))
            }
            NotificationType.INACTIVITY -> {
                if (row == null || row.goalReached) return
                val windowStart = clock.nowMs() - settings.inactivityHours * 3_600_000L
                if (Inactivity.isInactive(repository.stepsInWindow(windowStart))) {
                    notifier.postOnce(
                        type, "$key-${clock.nowMs() / 3_600_000}", NotificationTexts.inactivity(settings.inactivityHours),
                    )
                }
            }
            NotificationType.WEEKLY_SUMMARY -> {
                val s = PeriodSummaries.thisWeek(repository.allDays(), today)
                if (s.daysWithData > 0) {
                    notifier.postOnce(type, s.range.from.toString(), NotificationTexts.weekly(s.totalSteps, s.averageSteps, s.goalDays, s.daysWithData))
                }
            }
            NotificationType.MONTHLY_SUMMARY -> {
                val s = PeriodSummaries.lastMonth(repository.allDays(), today)
                if (s.daysWithData > 0) {
                    val name = s.range.from.month.getDisplayName(TextStyle.FULL, Locale.getDefault())
                    notifier.postOnce(type, s.range.from.toString(), NotificationTexts.monthly(name, s.totalSteps, s.averageSteps, s.goalDays, s.daysWithData))
                }
            }
            NotificationType.SENSOR_WARNING -> {
                val h = SensorHealthEvaluator.evaluate(repository.collection(), reader.hasPermission(), reader.hasCounter(), clock.nowMs())
                val bad = h.state == SensorHealthState.NO_PERMISSION || h.state == SensorHealthState.STALE ||
                    h.state == SensorHealthState.NO_SENSOR || h.state == SensorHealthState.ERROR
                if (bad && repository.collection().trackingEnabled) {
                    notifier.postOnce(type, key, NotificationTexts.sensorWarning(h.detail))
                }
            }
            NotificationType.GOAL_ACHIEVED, NotificationType.BACKUP_FAILURE -> Unit
        }
    }
}

/** Boot, time and time-zone changes: take a reading and make sure all schedules exist again. */
@AndroidEntryPoint
class SystemEventReceiver : BroadcastReceiver() {
    @Inject lateinit var scheduler: WorkScheduler
    @Inject lateinit var repository: StepRepository

    override fun onReceive(context: Context, intent: Intent) {
        val pending = goAsync()
        CoroutineScope(Dispatchers.Default).launch {
            try {
                if (repository.collection().trackingEnabled) {
                    scheduler.ensureCollection()
                    scheduler.collectNow()
                }
                scheduler.scheduleAllNotifications()
            } finally {
                pending.finish()
            }
        }
    }
}
