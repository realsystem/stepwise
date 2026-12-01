package app.stepwise.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import app.stepwise.data.AppClock
import app.stepwise.data.StepRepository
import app.stepwise.data.db.AppSettings
import app.stepwise.data.db.DailyActivity
import app.stepwise.domain.Metrics
import app.stepwise.domain.SensorHealth
import app.stepwise.domain.SensorHealthState
import app.stepwise.domain.Streaks
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.time.LocalDate
import javax.inject.Inject

data class TodayState(
    val date: LocalDate,
    val isToday: Boolean,
    val row: DailyActivity?,
    val goal: Int,
    val settings: AppSettings,
    val streak: Int,
    val loaded: Boolean,
)

@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class TodayViewModel @Inject constructor(
    private val repo: StepRepository,
    private val clock: AppClock,
    private val scheduler: app.stepwise.work.WorkScheduler,
) : ViewModel() {
    private val date = MutableStateFlow(clock.today())

    val state: StateFlow<TodayState> = date.flatMapLatest { d ->
        combine(repo.observeDay(d), repo.observeSettings(), repo.observeAll(), repo.observeGoals()) { row, settings, all, goals ->
            val today = clock.today()
            TodayState(
                date = d, isToday = d == today, row = row,
                goal = row?.dailyGoal ?: app.stepwise.domain.GoalResolver.goalFor(goals, d),
                settings = settings,
                streak = Streaks.current(all.associateBy { it.epochDay }, today),
                loaded = true,
            )
        }
    }.stateIn(
        viewModelScope, SharingStarted.WhileSubscribed(5_000),
        TodayState(clock.today(), true, null, 10_000, AppSettings(), 0, false),
    )

    fun previousDay() { date.value = date.value.minusDays(1) }
    fun nextDay() { if (date.value < clock.today()) date.value = date.value.plusDays(1) }
    fun goToToday() { date.value = clock.today() }

    fun setTotal(total: Long) = viewModelScope.launch {
        repo.setTotal(date.value, total, "Set to $total")
        scheduler.requestBackupSoon()
    }

    fun adjust(delta: Long) = viewModelScope.launch {
        repo.adjust(date.value, delta)
        scheduler.requestBackupSoon()
    }

    fun setGoal(steps: Int) = viewModelScope.launch {
        // Keep weekday overrides and the minimum target; only the default changes. Past days keep their goal.
        val today = clock.today()
        val current = repo.currentGoalRow()
        repo.setGoal(
            today, steps,
            current?.let { app.stepwise.domain.GoalResolver.parseWeekdayGoals(it.weekdayGoals) } ?: List(7) { null },
            current?.minimumSteps,
        )
    }
}

@Composable
fun TodayScreen(app: AppViewModel, onOpenStats: () -> Unit, onRequestPermission: () -> Unit, vm: TodayViewModel = hiltViewModel()) {
    val s by vm.state.collectAsStateWithLifecycle()
    val health by app.health.collectAsStateWithLifecycle()
    val system by app.system.collectAsStateWithLifecycle()
    val tracking by app.trackingEnabled.collectAsStateWithLifecycle()
    var dialog by remember { mutableStateOf<String?>(null) }

    if (!s.loaded) { LoadingState(); return }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        DayHeader(s, vm)
        if (!system.hasPermission) PermissionCard(onRequestPermission)
        if (!system.hasCounter) {
            SectionCard { Text("This device has no step counter sensor. You can still enter steps by hand or use Health Connect.", style = MaterialTheme.typography.bodyMedium) }
        }
        ProgressSummary(s)
        if (s.row == null) {
            SectionCard {
                Text("No data for this day", style = MaterialTheme.typography.titleSmall)
                Text(
                    if (s.isToday) "Steps appear here once the sensor reports them." else "Nothing was recorded. This is not the same as zero steps.",
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        MetricsCard(s)
        if ((s.row?.estimatedSteps ?: 0) > 0) {
            Text(
                "${Fmt.steps(s.row!!.estimatedSteps)} steps were assigned to this day by splitting a period across midnight (estimate).",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            OutlinedButton(onClick = { dialog = "goal" }, modifier = Modifier.weight(1f)) { Text("Change goal") }
            OutlinedButton(onClick = { dialog = "correct" }, modifier = Modifier.weight(1f)) { Text("Correct steps") }
        }
        Button(onClick = onOpenStats, modifier = Modifier.fillMaxWidth()) { Text("Open statistics") }
        TrackingCard(tracking, health, system, onToggle = app::setTracking)
    }

    when (dialog) {
        "goal" -> NumberInputDialog("Daily goal", s.goal.toString(), "Steps per day", onDismiss = { dialog = null }) {
            if (it in 1..200_000) vm.setGoal(it.toInt()); dialog = null
        }
        "correct" -> NumberInputDialog("Set steps for ${Fmt.date(s.date)}", (s.row?.totalSteps ?: 0).toString(), "Total steps", onDismiss = { dialog = null }) {
            vm.setTotal(it); dialog = null
        }
    }
}

@Composable
private fun DayHeader(s: TodayState, vm: TodayViewModel) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
        IconButton(onClick = vm::previousDay) { Icon(Icons.AutoMirrored.Filled.KeyboardArrowLeft, contentDescription = "Previous day") }
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(if (s.isToday) "Today" else Fmt.dateLong(s.date), style = MaterialTheme.typography.titleLarge)
            if (!s.isToday) {
                androidx.compose.material3.TextButton(onClick = vm::goToToday) { Text("Back to today") }
            }
        }
        IconButton(onClick = vm::nextDay, enabled = !s.isToday) { Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = "Next day") }
    }
}

@Composable
private fun ProgressSummary(s: TodayState) {
    val steps = s.row?.totalSteps ?: 0
    val fraction = if (s.goal > 0) (steps.toFloat() / s.goal).coerceIn(0f, 1f) else 0f
    val pct = if (s.goal > 0) (steps * 100 / s.goal).toInt() else 0
    Box(
        Modifier.fillMaxWidth().padding(vertical = 8.dp)
            .semantics { contentDescription = "${Fmt.steps(steps)} of ${Fmt.steps(s.goal)} steps, $pct percent of the goal" },
        contentAlignment = Alignment.Center,
    ) {
        CircularProgressIndicator(progress = { 1f }, modifier = Modifier.size(220.dp), strokeWidth = 14.dp, color = MaterialTheme.colorScheme.surfaceVariant)
        CircularProgressIndicator(progress = { fraction }, modifier = Modifier.size(220.dp), strokeWidth = 14.dp)
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(Fmt.steps(steps), fontSize = 44.sp, style = MaterialTheme.typography.displaySmall)
            Text("of ${Fmt.steps(s.goal)} steps", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text("$pct%" + if (s.row?.goalReached == true) " - goal reached" else "", style = MaterialTheme.typography.titleSmall)
        }
    }
}

@Composable
private fun MetricsCard(s: TodayState) {
    val row = s.row
    val miles = s.settings.distanceUnit == "MI"
    val steps = row?.totalSteps ?: 0
    SectionCard {
        Text("Estimates", style = MaterialTheme.typography.titleSmall)
        LabelValue("Distance (estimate)", Fmt.distance(row?.distanceMeters ?: 0.0, miles))
        LabelValue("Calories (estimate)", "%.0f kcal".format(Metrics.calories(steps, s.settings.heightCm, s.settings.weightKg)))
        LabelValue("Active minutes (estimate)", (row?.activeMinutes ?: 0).toString())
        LabelValue("Current streak", if (s.streak == 1) "1 day" else "${s.streak} days")
        Text(
            "Distance, calories and active minutes are calculated from your steps, height and weight. They are not measured.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun PermissionCard(onRequest: () -> Unit) {
    SectionCard {
        Text("Physical activity permission needed", style = MaterialTheme.typography.titleSmall)
        Text(
            "Android only lets Stepwise read the step counter after you allow physical activity access. No location is used.",
            style = MaterialTheme.typography.bodyMedium,
        )
        Button(onClick = onRequest) { Text("Allow") }
    }
}

@Composable
private fun TrackingCard(tracking: Boolean, health: SensorHealth, system: SystemState, onToggle: (Boolean) -> Unit) {
    SectionCard {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
            Column(Modifier.weight(1f)) {
                Text("Step tracking", style = MaterialTheme.typography.titleSmall)
                Text(if (tracking) "On" else "Off", style = MaterialTheme.typography.bodyMedium)
            }
            Switch(checked = tracking, onCheckedChange = onToggle, enabled = system.hasPermission && system.hasCounter)
        }
        LabelValue("Sensor health", healthLabel(health.state))
        Text(health.detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        LabelValue("Step counter", if (system.hasCounter) "available" else "not available")
        LabelValue("Step detector", if (system.hasDetector) "available (not used for counting)" else "not available")
    }
}

fun healthLabel(state: SensorHealthState) = when (state) {
    SensorHealthState.OK -> "Working"
    SensorHealthState.STALE -> "No recent readings"
    SensorHealthState.NO_SENSOR -> "No sensor"
    SensorHealthState.NO_PERMISSION -> "Permission missing"
    SensorHealthState.DISABLED -> "Tracking off"
    SensorHealthState.ERROR -> "Error"
    SensorHealthState.STARTING -> "Starting"
}
