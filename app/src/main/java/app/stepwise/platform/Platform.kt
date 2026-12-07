package app.stepwise.platform

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.glance.appwidget.updateAll
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import app.stepwise.MainActivity
import app.stepwise.R
import app.stepwise.data.AppClock
import app.stepwise.data.StepRepository
import app.stepwise.domain.NotificationContent
import app.stepwise.domain.NotificationType
import app.stepwise.domain.steps.SensorSample
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume

private const val TAG = "Stepwise"

/** Access to the hardware step counter. Collection is pull-based: a reading is taken on demand, no polling service. */
@Singleton
class StepSensorReader @Inject constructor(
    @ApplicationContext private val context: Context,
    private val clock: AppClock,
) {
    private val sensorManager get() = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager

    fun hasCounter(): Boolean = sensorManager.getDefaultSensor(Sensor.TYPE_STEP_COUNTER) != null

    /** The step detector is only reported in the sensor health view. It is never counted, to avoid double counting. */
    fun hasDetector(): Boolean = sensorManager.getDefaultSensor(Sensor.TYPE_STEP_DETECTOR) != null

    fun hasPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACTIVITY_RECOGNITION) == PackageManager.PERMISSION_GRANTED

    fun bootId(): String =
        Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1).toString()

    fun bootTimeMs(): Long = clock.nowMs() - SystemClock.elapsedRealtime()

    /** Convert a sensor timestamp (elapsed realtime, ns) to wall-clock time; falls back to now if it is implausible. */
    internal fun wallTime(eventElapsedNanos: Long): Long {
        val now = clock.nowMs()
        val boot = now - SystemClock.elapsedRealtime()
        val ts = boot + eventElapsedNanos / 1_000_000
        return if (ts in (boot - 60_000)..(now + 5_000)) ts else now
    }

    /** Takes one reading, or returns null if there is no sensor, no permission, or no event within the timeout. */
    suspend fun readOnce(timeoutMs: Long = 10_000): SensorSample? {
        if (!hasPermission()) return null
        val sensor = sensorManager.getDefaultSensor(Sensor.TYPE_STEP_COUNTER) ?: return null
        return withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine { cont: CancellableContinuation<SensorSample?> ->
                val listener = object : SensorEventListener {
                    override fun onSensorChanged(event: SensorEvent) {
                        sensorManager.unregisterListener(this)
                        if (cont.isActive) {
                            cont.resume(
                                SensorSample(event.values[0].toLong(), wallTime(event.timestamp), bootId(), bootTimeMs()),
                            )
                        }
                    }

                    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
                }
                cont.invokeOnCancellation { sensorManager.unregisterListener(listener) }
                if (!sensorManager.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_NORMAL)) {
                    cont.resume(null)
                }
            }
        }
    }

    /** Starts a listener for as long as the UI is visible. Returns a handle that stops it. */
    fun startLive(onSample: (SensorSample) -> Unit): (() -> Unit)? {
        if (!hasPermission()) return null
        val sensor = sensorManager.getDefaultSensor(Sensor.TYPE_STEP_COUNTER) ?: return null
        val listener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                onSample(SensorSample(event.values[0].toLong(), clock.nowMs(), bootId(), bootTimeMs()))
            }

            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
        }
        val ok = sensorManager.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_NORMAL)
        return if (ok) ({ sensorManager.unregisterListener(listener) }) else null
    }
}

/** Collects and stores one reading. Used by background work, receivers and the UI. */
@Singleton
class StepCollector @Inject constructor(
    private val reader: StepSensorReader,
    private val repository: StepRepository,
    private val notifier: Notifier,
    private val widgets: WidgetUpdater,
) {
    private val mutex = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var stopLive: (() -> Unit)? = null
    private var lastLiveWrite = 0L

    /** One reading in the background. Returns true when a reading was stored. */
    suspend fun collectOnce(): Boolean = mutex.withLock {
        val state = repository.collection()
        if (!state.trackingEnabled) return false
        if (!reader.hasCounter()) {
            repository.reportSensorProblem(false, "No step counter sensor")
            return false
        }
        if (!reader.hasPermission()) {
            repository.reportSensorProblem(true, "")
            return false
        }
        val sample = reader.readOnce()
        if (sample == null) {
            repository.reportSensorProblem(true, "The sensor did not deliver a reading")
            return false
        }
        store(sample)
        true
    }

    private suspend fun store(sample: app.stepwise.domain.steps.SensorSample) {
        val result = repository.recordSample(sample)
        if (result.credits.isNotEmpty()) {
            notifier.checkGoalReached()
            widgets.refresh()
        } else {
            widgets.refreshIfStale()
        }
    }

    /** Live updates while the UI is visible so that the dashboard counts in real time. */
    fun startLive() {
        if (stopLive != null) return
        stopLive = reader.startLive { sample ->
            val now = System.currentTimeMillis()
            if (now - lastLiveWrite < 2_000) return@startLive
            lastLiveWrite = now
            scope.launch {
                mutex.withLock {
                    if (repository.collection().trackingEnabled) store(sample)
                }
            }
        }
    }

    fun stopLive() {
        stopLive?.invoke()
        stopLive = null
    }
}

object NotificationChannels {
    const val PROGRESS = "progress"
    const val ALERTS = "alerts"

    fun create(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(PROGRESS, "Progress and summaries", NotificationManager.IMPORTANCE_DEFAULT),
        )
        nm.createNotificationChannel(
            NotificationChannel(ALERTS, "Warnings", NotificationManager.IMPORTANCE_HIGH),
        )
    }
}

@Singleton
class Notifier @Inject constructor(
    @ApplicationContext private val context: Context,
    private val repository: StepRepository,
    private val db: app.stepwise.data.db.StepwiseDatabase,
    private val clock: AppClock,
) {
    fun canPost(): Boolean {
        val permitted = android.os.Build.VERSION.SDK_INT < 33 ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        return permitted && NotificationManagerCompat.from(context).areNotificationsEnabled()
    }

    @SuppressLint("MissingPermission") // checked in canPost()
    fun post(type: NotificationType, content: NotificationContent) {
        if (!canPost()) return
        NotificationChannels.create(context)
        val open = PendingIntent.getActivity(
            context, 0, Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val channel = if (type == NotificationType.SENSOR_WARNING || type == NotificationType.BACKUP_FAILURE) {
            NotificationChannels.ALERTS
        } else {
            NotificationChannels.PROGRESS
        }
        val n = NotificationCompat.Builder(context, channel)
            .setSmallIcon(R.drawable.ic_stat_steps)
            .setContentTitle(content.title)
            .setContentText(content.text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(content.text))
            .setContentIntent(open)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .build()
        NotificationManagerCompat.from(context).notify(type.ordinal + 1, n)
    }

    /** Advanced mode only: keeps a week of what the app tried to show, so a missed message can be looked up. */
    private suspend fun record(type: NotificationType, content: NotificationContent) {
        if (db.settings().get()?.advancedMode != true) return
        val now = clock.nowMs()
        val events = db.events()
        events.insert(
            app.stepwise.data.db.AppEvent(
                at = now, kind = app.stepwise.data.db.AppEvent.KIND_NOTIFICATION,
                title = content.title, text = content.text, delivered = canPost(),
            ),
        )
        events.deleteOlderThan(now - app.stepwise.data.db.AppEvent.RETENTION_DAYS * 86_400_000L)
        events.trimTo(app.stepwise.data.db.AppEvent.MAX_ROWS)
    }

    /**
     * Posts a notification once per [key]. The check and the mark happen on the same stored row, so a repeated
     * worker run (or a retry after a crash) cannot send a duplicate.
     */
    suspend fun postOnce(type: NotificationType, key: String, content: NotificationContent): Boolean {
        val settings = db.notificationSettings().get(type.name)
        if (settings != null && !settings.enabled) return false
        if (settings?.lastSentKey == key) return false
        db.notificationSettings().upsert(
            (settings ?: app.stepwise.data.db.NotificationSettings(type.name, type.defaultEnabled, type.defaultHour, type.defaultMinute))
                .copy(lastSentKey = key),
        )
        record(type, content)
        post(type, content)
        return true
    }

    /** Sends the "goal achieved" notification the first time today's total reaches the goal. */
    suspend fun checkGoalReached() {
        val today = clock.today()
        val row = repository.day(today) ?: return
        if (row.goalReached) {
            postOnce(
                NotificationType.GOAL_ACHIEVED, today.toEpochDay().toString(),
                app.stepwise.domain.NotificationTexts.goalAchieved(row.totalSteps, row.dailyGoal),
            )
        }
    }
}

@Singleton
class WidgetUpdater @Inject constructor(@ApplicationContext private val context: Context) {
    private var lastUpdate = 0L

    suspend fun refresh() {
        lastUpdate = System.currentTimeMillis()
        runCatching { app.stepwise.widget.StepsWidget().updateAll(context) }
            .onFailure { Log.w(TAG, "widget update failed: ${it.javaClass.simpleName}") }
    }

    /** Avoids refreshing the widget more often than every 15 minutes when nothing changed. */
    suspend fun refreshIfStale() {
        if (System.currentTimeMillis() - lastUpdate > 15 * 60_000) refresh()
    }
}
