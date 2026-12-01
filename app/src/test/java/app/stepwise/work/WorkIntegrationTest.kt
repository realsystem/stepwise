package app.stepwise.work

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.ListenableWorker
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.Data
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import app.stepwise.data.FakeClock
import app.stepwise.data.StepRepository
import app.stepwise.data.db.NotificationSettings
import app.stepwise.data.db.StepwiseDatabase
import app.stepwise.domain.NotificationType
import app.stepwise.domain.steps.SensorSample
import app.stepwise.health.HealthConnectGateway
import app.stepwise.health.HealthReadResult
import app.stepwise.health.HealthSync
import app.stepwise.health.HealthSyncOutcome
import app.stepwise.platform.Notifier
import app.stepwise.platform.StepSensorReader
import app.stepwise.widget.WidgetDataLoader
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WorkIntegrationTest {
    private val utc = ZoneId.of("UTC")
    private lateinit var context: Context
    private lateinit var db: StepwiseDatabase
    private lateinit var clock: FakeClock
    private lateinit var repo: StepRepository
    private lateinit var scheduler: WorkScheduler
    private lateinit var notifier: Notifier

    private fun ms(d: Int, h: Int, mi: Int = 0) = LocalDateTime.of(2026, 3, d, h, mi).atZone(utc).toInstant().toEpochMilli()
    private fun sample(c: Long, ts: Long) = SensorSample(c, ts, "b1", 0)

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        WorkManagerTestInitHelper.initializeTestWorkManager(context, Configuration.Builder().build())
        db = Room.inMemoryDatabaseBuilder(context, StepwiseDatabase::class.java).allowMainThreadQueries().build()
        clock = FakeClock(ms(3, 20, 5))
        repo = StepRepository(db, clock)
        scheduler = WorkScheduler(context, db, clock)
        notifier = Notifier(context, repo, db, clock)
        shadowOf(context as android.app.Application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
    }

    @After
    fun tearDown() = db.close()

    private fun notifications() = shadowOf(context.getSystemService(NotificationManager::class.java)).allNotifications

    private fun worker(type: NotificationType): NotificationWorker {
        val factory = object : WorkerFactory() {
            override fun createWorker(appContext: Context, workerClassName: String, workerParameters: WorkerParameters): ListenableWorker =
                NotificationWorker(appContext, workerParameters, repo, StepSensorReader(appContext, clock), notifier, scheduler, clock)
        }
        return TestListenableWorkerBuilder<NotificationWorker>(context)
            .setWorkerFactory(factory)
            .setInputData(Data.Builder().putString(WorkScheduler.KEY_TYPE, type.name).build())
            .build()
    }

    private suspend fun stepsToday(steps: Long) {
        repo.recordSample(sample(0, ms(3, 9)), utc)
        repo.recordSample(sample(steps, ms(3, 19)), utc)
    }

    // ----- scheduling -----
    @Test
    fun scheduleCreatesOneUniqueJobPerEnabledType() = runTest {
        scheduler.seedNotificationSettings()
        scheduler.scheduleAllNotifications()
        val wm = WorkManager.getInstance(context)
        NotificationType.entries.filter { it.scheduled }.forEach { t ->
            val infos = wm.getWorkInfosForUniqueWork(WorkScheduler.notificationName(t)).get()
            if (t.defaultEnabled) {
                assertEquals(t.name, 1, infos.size)
                assertEquals(WorkInfo.State.ENQUEUED, infos.single().state)
            } else {
                assertTrue(t.name, infos.isEmpty() || infos.all { it.state == WorkInfo.State.CANCELLED })
            }
        }
    }

    @Test
    fun reschedulingReplacesInsteadOfDuplicating() = runTest {
        scheduler.scheduleNotification(NotificationType.EVENING_SUMMARY)
        scheduler.scheduleNotification(NotificationType.EVENING_SUMMARY)
        val infos = WorkManager.getInstance(context).getWorkInfosForUniqueWork(WorkScheduler.notificationName(NotificationType.EVENING_SUMMARY)).get()
        assertEquals(1, infos.count { it.state == WorkInfo.State.ENQUEUED })
    }

    @Test
    fun disablingANotificationCancelsItsJob() = runTest {
        scheduler.scheduleNotification(NotificationType.EVENING_SUMMARY)
        db.notificationSettings().upsert(NotificationSettings(NotificationType.EVENING_SUMMARY.name, false, 20, 0))
        scheduler.scheduleNotification(NotificationType.EVENING_SUMMARY)
        val infos = WorkManager.getInstance(context).getWorkInfosForUniqueWork(WorkScheduler.notificationName(NotificationType.EVENING_SUMMARY)).get()
        assertTrue(infos.none { it.state == WorkInfo.State.ENQUEUED })
    }

    @Test
    fun collectionIsScheduledOncePeriodically() {
        scheduler.ensureCollection()
        scheduler.ensureCollection()
        val infos = WorkManager.getInstance(context).getWorkInfosForUniqueWork(WorkScheduler.COLLECT).get()
        assertEquals(1, infos.size)
    }

    // ----- delivery -----
    @Test
    fun eveningSummaryIsPostedOnceEvenIfTheWorkerRunsTwice() = runTest {
        stepsToday(4200)
        val w = worker(NotificationType.EVENING_SUMMARY)
        assertEquals(ListenableWorker.Result.success(), w.doWork())
        assertEquals(1, notifications().size)
        w.doWork()
        assertEquals(1, notifications().size) // duplicate suppressed
        assertTrue(notifications().single().extras.getString("android.text")!!.contains("4,200"))
    }

    @Test
    fun disabledNotificationIsNotPosted() = runTest {
        stepsToday(4200)
        db.notificationSettings().upsert(NotificationSettings(NotificationType.EVENING_SUMMARY.name, false, 20, 0))
        worker(NotificationType.EVENING_SUMMARY).doWork()
        assertEquals(0, notifications().size)
    }

    @Test
    fun noNotificationWithoutPermission() = runTest {
        shadowOf(context as android.app.Application).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        stepsToday(4200)
        worker(NotificationType.EVENING_SUMMARY).doWork()
        assertEquals(0, notifications().size)
    }

    @Test
    fun workerAlwaysPlansTheNextRun() = runTest {
        stepsToday(100)
        worker(NotificationType.EVENING_SUMMARY).doWork()
        val infos = WorkManager.getInstance(context).getWorkInfosForUniqueWork(WorkScheduler.notificationName(NotificationType.EVENING_SUMMARY)).get()
        assertEquals(1, infos.count { it.state == WorkInfo.State.ENQUEUED })
    }

    @Test
    fun goalAchievedIsPostedOnlyOncePerDay() = runTest {
        stepsToday(12_000)
        notifier.checkGoalReached()
        notifier.checkGoalReached()
        assertEquals(1, notifications().size)
        assertTrue(notifications().single().extras.getString("android.title")!!.contains("Goal"))
    }

    @Test
    fun goalNotificationNotSentBelowGoal() = runTest {
        stepsToday(3000)
        notifier.checkGoalReached()
        assertEquals(0, notifications().size)
    }

    @Test
    fun sensorWarningFiresWhenTrackingOnButNoReadings() = runTest {
        repo.setTracking(true)
        worker(NotificationType.SENSOR_WARNING).doWork()
        // Robolectric has no permission/sensor state matching a healthy device, so a warning is expected.
        assertEquals(1, notifications().size)
    }

    // ----- widget data -----
    @Test
    fun widgetShowsRealDatabaseValues() = runTest {
        stepsToday(6500)
        val d = WidgetDataLoader.load(repo, clock)
        assertTrue(d.hasData)
        assertEquals(6500, d.steps)
        assertEquals(10_000, d.goal)
        assertEquals(65, d.percent)
        assertEquals(0.65f, d.fraction, 0.001f)
    }

    @Test
    fun widgetEmptyStateUsesTheGoalAndReportsNoData() = runTest {
        repo.setGoal(LocalDate.of(2026, 3, 1), 7000, List(7) { null }, null)
        val d = WidgetDataLoader.load(repo, clock)
        assertFalse(d.hasData)
        assertEquals(0, d.steps)
        assertEquals(7000, d.goal)
        assertEquals(0, d.percent)
    }

    @Test
    fun widgetProgressIsCappedAtOneHundredPercentOfTheBar() = runTest {
        stepsToday(25_000)
        val d = WidgetDataLoader.load(repo, clock)
        assertEquals(1f, d.fraction, 0.0001f)
        assertEquals(250, d.percent)
    }

    @Test
    fun widgetFollowsNewData() = runTest {
        stepsToday(1000)
        assertEquals(1000, WidgetDataLoader.load(repo, clock).steps)
        repo.recordSample(sample(2500, ms(3, 20)), utc)
        assertEquals(2500, WidgetDataLoader.load(repo, clock).steps)
    }

    // ----- health connect permission handling -----
    @Test
    fun revokedHealthPermissionChangesNothingAndDisablesTheSetting() = runTest {
        repo.updateSettings { it.copy(healthConnectEnabled = true) }
        val gateway = mockk<HealthConnectGateway>()
        coEvery { gateway.readRecent(any()) } returns HealthReadResult.PermissionMissing
        assertEquals(HealthSyncOutcome.NeedsPermission, HealthSync.run(gateway, repo))
        assertFalse(repo.settings().healthConnectEnabled)
        assertEquals(0, db.daily().count())
    }

    @Test
    fun healthTotalsAreStoredAndAttributed() = runTest {
        val gateway = mockk<HealthConnectGateway>()
        coEvery { gateway.readRecent(any()) } returns HealthReadResult.Totals(mapOf(LocalDate.of(2026, 3, 2) to 8000L), setOf("com.example.fit"))
        assertEquals(HealthSyncOutcome.Synced(1), HealthSync.run(gateway, repo))
        assertEquals(8000L, repo.day(LocalDate.of(2026, 3, 2))!!.healthConnectSteps)
        assertEquals("com.example.fit", repo.settings().healthConnectOrigins)
    }

    @Test
    fun healthUnavailableAndErrorsAreHandled() = runTest {
        val gateway = mockk<HealthConnectGateway>()
        coEvery { gateway.readRecent(any()) } returns HealthReadResult.Unavailable
        assertEquals(HealthSyncOutcome.Unavailable, HealthSync.run(gateway, repo))
        coEvery { gateway.readRecent(any()) } returns HealthReadResult.Error("boom")
        assertEquals(HealthSyncOutcome.Retry, HealthSync.run(gateway, repo))
    }

    @Test
    fun inactivityReminderUsesSampleHistory() = runTest {
        clock.now = ms(3, 14, 0)
        repo.recordSample(sample(1000, ms(3, 11, 55)), utc)
        repo.recordSample(sample(1020, ms(3, 13, 55)), utc)
        assertNotNull(repo.stepsInWindow(ms(3, 12, 0)))
        assertEquals(20L, repo.stepsInWindow(ms(3, 12, 0)))
    }

    @Test
    fun inactivityWindowWithoutSamplesIsUnknown() = runTest {
        assertEquals(null, repo.stepsInWindow(ms(3, 12, 0)))
    }
}
