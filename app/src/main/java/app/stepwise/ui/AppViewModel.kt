package app.stepwise.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.stepwise.data.AppClock
import app.stepwise.data.StepRepository
import app.stepwise.data.db.AppSettings
import app.stepwise.domain.SensorHealth
import app.stepwise.domain.SensorHealthEvaluator
import app.stepwise.domain.SensorHealthState
import app.stepwise.platform.Notifier
import app.stepwise.platform.StepCollector
import app.stepwise.platform.StepSensorReader
import app.stepwise.work.WorkScheduler
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

data class SystemState(
    val hasPermission: Boolean,
    val hasCounter: Boolean,
    val hasDetector: Boolean,
    val notificationsAllowed: Boolean,
)

@HiltViewModel
class AppViewModel @Inject constructor(
    private val repo: StepRepository,
    private val reader: StepSensorReader,
    private val collector: StepCollector,
    private val scheduler: WorkScheduler,
    private val notifier: Notifier,
    private val clock: AppClock,
) : ViewModel() {

    val settings: StateFlow<AppSettings> = repo.observeSettings().stateIn(viewModelScope, SharingStarted.Eagerly, AppSettings())

    private val _system = MutableStateFlow(readSystem())
    val system: StateFlow<SystemState> = _system

    private val ticker = flow {
        while (true) {
            emit(clock.nowMs())
            delay(60_000)
        }
    }

    val health: StateFlow<SensorHealth> = combine(repo.observeCollection(), _system, ticker) { c, sys, now ->
        SensorHealthEvaluator.evaluate(c, sys.hasPermission, sys.hasCounter, now)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, SensorHealth(SensorHealthState.STARTING, "Starting"))

    val trackingEnabled: StateFlow<Boolean> = combine(repo.observeCollection()) { it[0].trackingEnabled }
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    init {
        viewModelScope.launch {
            scheduler.seedNotificationSettings()
            scheduler.scheduleAllNotifications()
            if (repo.collection().trackingEnabled) {
                scheduler.ensureCollection()
                scheduler.collectNow()
            }
            if (repo.settings().backupFrequency != "OFF") scheduler.scheduleBackupCheck()
            if (repo.calendarAccount()?.autoSync == true) scheduler.schedulePeriodicCalendarSync()
            if (repo.settings().healthConnectEnabled) scheduler.scheduleHealthConnectSync()
        }
    }

    private fun readSystem() = SystemState(reader.hasPermission(), reader.hasCounter(), reader.hasDetector(), notifier.canPost())

    fun refreshSystem() {
        _system.value = readSystem()
    }

    /** Called with the result of the permission request. The first grant switches tracking on. */
    fun onPermissionResult() {
        refreshSystem()
        viewModelScope.launch {
            val s = repo.settings()
            if (_system.value.hasPermission && !s.onboardingDone) {
                repo.updateSettings { it.copy(onboardingDone = true) }
                setTrackingInternal(true)
            }
            scheduler.scheduleAllNotifications()
        }
    }

    fun setTracking(enabled: Boolean) {
        viewModelScope.launch { setTrackingInternal(enabled) }
    }

    private suspend fun setTrackingInternal(enabled: Boolean) {
        repo.setTracking(enabled)
        if (enabled) {
            scheduler.ensureCollection()
            scheduler.collectNow()
        } else {
            scheduler.cancelCollection()
        }
    }

    fun onStart() {
        refreshSystem()
        collector.startLive()
        scheduler.collectNow()
    }

    fun onStop() {
        collector.stopLive()
    }
}
