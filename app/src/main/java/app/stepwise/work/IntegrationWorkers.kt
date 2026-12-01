package app.stepwise.work

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import app.stepwise.backup.BackupService
import app.stepwise.backup.BackupStoreFactory
import app.stepwise.calendar.CalendarSyncEngine
import app.stepwise.calendar.SyncOutcome
import app.stepwise.data.AppClock
import app.stepwise.data.StepRepository
import app.stepwise.domain.NotificationTexts
import app.stepwise.domain.NotificationType
import app.stepwise.health.HealthConnectGateway
import app.stepwise.health.HealthReadResult
import app.stepwise.platform.Notifier
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@HiltWorker
class CalendarSyncWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val engine: CalendarSyncEngine,
    private val repository: StepRepository,
) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val account = repositoryAccount() ?: return Result.success()
        if (!account.autoSync && !account.syncReminders) return Result.success()
        var retry = false
        if (account.autoSync) {
            when (val r = withContext(Dispatchers.IO) { engine.syncDays() }) {
                is SyncOutcome.Retry -> retry = true
                is SyncOutcome.Failed, SyncOutcome.NeedsReauth, SyncOutcome.NotConnected, is SyncOutcome.Done -> Unit
            }
        }
        if (account.syncReminders) {
            if (withContext(Dispatchers.IO) { engine.syncReminders() } is SyncOutcome.Retry) retry = true
        }
        // Exponential backoff is configured on the request; a temporary failure asks WorkManager to run again.
        return if (retry) Result.retry() else Result.success()
    }

    private suspend fun repositoryAccount() = repository.calendarAccount()
}

@HiltWorker
class HealthConnectSyncWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val gateway: HealthConnectGateway,
    private val repository: StepRepository,
) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        return when (val r = gateway.readRecent()) {
            is HealthReadResult.Totals -> {
                repository.applyHealthConnectTotals(r.days)
                repository.updateSettings { it.copy(healthConnectOrigins = r.origins.joinToString(",")) }
                Result.success()
            }
            HealthReadResult.PermissionMissing, HealthReadResult.Unavailable -> Result.success() // nothing to do until granted
            is HealthReadResult.Error -> Result.retry()
        }
    }
}

@HiltWorker
class BackupWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val repository: StepRepository,
    private val factory: BackupStoreFactory,
    private val service: BackupService,
    private val notifier: Notifier,
    private val clock: AppClock,
) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val s = repository.settings()
        val intervalMs = when (s.backupFrequency) {
            "DAILY" -> 24 * 3_600_000L
            "WEEKLY" -> 7 * 24 * 3_600_000L
            else -> return Result.success()
        }
        val now = clock.nowMs()
        val due = now - s.lastBackupAt >= intervalMs
        // Throttle: a change-triggered backup never runs more than once per 6 hours.
        val changedRecently = s.lastDataChange > s.lastBackupAt && now - s.lastBackupAt >= 6 * 3_600_000L
        if (!due && !changedRecently) return Result.success()
        var failure: String? = null
        for (store in factory.storesFor(s)) {
            try {
                service.create(store, s.backupKeep)
            } catch (e: Exception) {
                failure = "${store.label}: ${e.message ?: e.javaClass.simpleName}"
            }
        }
        if (failure != null) {
            notifier.postOnce(NotificationType.BACKUP_FAILURE, "${now / 86_400_000}", NotificationTexts.backupFailure(failure))
        }
        return Result.success()
    }
}
