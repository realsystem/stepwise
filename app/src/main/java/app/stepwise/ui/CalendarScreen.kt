package app.stepwise.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import android.Manifest
import app.stepwise.calendar.CalendarBackend
import app.stepwise.calendar.CalendarSyncEngine
import app.stepwise.calendar.DeviceCalendar
import app.stepwise.calendar.SyncOutcome
import app.stepwise.data.AppClock
import app.stepwise.data.StepRepository
import app.stepwise.data.db.CalendarAccount
import app.stepwise.data.db.CalendarSync
import app.stepwise.data.db.DailyActivity
import app.stepwise.data.db.StepwiseDatabase
import app.stepwise.work.WorkScheduler
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.YearMonth
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.util.Locale
import javax.inject.Inject

data class CalendarUi(
    val account: CalendarAccount?,
    val syncs: List<CalendarSync>,
    val choices: List<DeviceCalendar>,
    val hasPermission: Boolean,
    val busy: Boolean,
    val message: String,
    val month: YearMonth,
    val days: Map<Long, DailyActivity>,
)

@kotlinx.coroutines.ExperimentalCoroutinesApi
@HiltViewModel
class CalendarViewModel @Inject constructor(
    private val db: StepwiseDatabase,
    private val repo: StepRepository,
    private val engine: CalendarSyncEngine,
    private val backend: CalendarBackend,
    private val scheduler: WorkScheduler,
    private val clock: AppClock,
) : ViewModel() {
    private val busy = MutableStateFlow(false)
    private val message = MutableStateFlow("")
    private val choices = MutableStateFlow<List<DeviceCalendar>>(emptyList())
    private val permission = MutableStateFlow(backend.hasPermission())
    private val month = MutableStateFlow(YearMonth.from(clock.today()))

    private val monthDays = month.flatMapLatest { m -> repo.observeRange(m.atDay(1), m.atEndOfMonth()) }

    val state: StateFlow<CalendarUi> = combine(
        db.calendar().observeAccount(), db.calendar().observeSyncs(), choices, busy, message,
    ) { a, s, c, b, m -> listOf<Any?>(a, s, c, b, m) }
        .combine(permission) { l, p -> l + listOf<Any?>(p) }
        .combine(month) { l, mo -> l + listOf<Any?>(mo) }
        .combine(monthDays) { l, days ->
            @Suppress("UNCHECKED_CAST")
            CalendarUi(
                account = l[0] as CalendarAccount?, syncs = l[1] as List<CalendarSync>, choices = l[2] as List<DeviceCalendar>,
                busy = l[3] as Boolean, message = l[4] as String, hasPermission = l[5] as Boolean, month = l[6] as YearMonth,
                days = days.associateBy { it.epochDay },
            )
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), CalendarUi(null, emptyList(), emptyList(), permission.value, false, "", month.value, emptyMap()))

    fun shiftMonth(by: Long) { month.value = month.value.plusMonths(by) }

    /** Re-reads the permission and the calendars on this phone (also after returning from system settings). */
    fun refresh() = viewModelScope.launch {
        permission.value = backend.hasPermission()
        choices.value = if (permission.value) withContext(Dispatchers.IO) { runCatching { backend.writableCalendars() }.getOrDefault(emptyList()) } else emptyList()
    }

    /** Called once the calendar permission is granted: picks the default calendar and connects. */
    fun connect() = viewModelScope.launch {
        busy.value = true
        message.value = ""
        permission.value = backend.hasPermission()
        if (!permission.value) {
            message.value = "Calendar access was not granted. You can allow it in Android settings, under Apps, Stepwise, Permissions."
        } else {
            val list = withContext(Dispatchers.IO) { runCatching { backend.writableCalendars() }.getOrDefault(emptyList()) }
            choices.value = list
            val chosen = DeviceCalendar.pickDefault(list)
            if (chosen == null) {
                message.value = "No writable calendar was found on this phone. Add an account in Android settings or open your calendar app once."
            } else {
                val existing = db.calendar().account()
                db.calendar().upsertAccount(
                    (existing ?: CalendarAccount()).copy(
                        email = chosen.account, calendarId = chosen.id.toString(), calendarName = chosen.label,
                        connectedAt = clock.nowMs(), needsReauth = false,
                    ),
                )
                message.value = "Connected to ${chosen.label}."
            }
        }
        busy.value = false
    }

    fun selectCalendar(c: DeviceCalendar) = viewModelScope.launch {
        val a = db.calendar().account() ?: return@launch
        if (a.calendarId != c.id.toString()) {
            // A different calendar needs its own events: forget the old sync records so nothing is skipped.
            db.calendar().deleteSyncs()
            db.calendar().upsertAccount(a.copy(calendarId = c.id.toString(), calendarName = c.label, email = c.account))
        }
    }

    fun setAutoSync(on: Boolean) = viewModelScope.launch {
        val a = db.calendar().account() ?: return@launch
        db.calendar().upsertAccount(a.copy(autoSync = on))
        if (on) { scheduler.schedulePeriodicCalendarSync(); scheduler.requestCalendarSync(5) } else if (!a.syncReminders) scheduler.cancelCalendarSync()
    }

    fun setSyncReminders(on: Boolean) = viewModelScope.launch {
        val a = db.calendar().account() ?: return@launch
        db.calendar().upsertAccount(a.copy(syncReminders = on))
        if (on) { scheduler.schedulePeriodicCalendarSync(); scheduler.requestCalendarSync(5) }
    }

    fun syncNow(history: Boolean = false, restore: Boolean = false) = viewModelScope.launch {
        busy.value = true
        val out = withContext(Dispatchers.IO) { engine.syncDays(maxItems = if (history) 400 else 60, restoreDeleted = restore, allHistory = history) }
        val rem = withContext(Dispatchers.IO) { if (db.calendar().account()?.syncReminders == true) engine.syncReminders() else null }
        message.value = describe(out) + (rem?.let { " Reminders: ${describe(it)}" } ?: "")
        permission.value = backend.hasPermission()
        busy.value = false
    }

    fun disconnect() = viewModelScope.launch {
        engine.disconnect()
        scheduler.cancelCalendarSync()
        message.value = "Disconnected. Events already in your calendar were not removed."
    }

    private fun describe(o: SyncOutcome): String = when (o) {
        is SyncOutcome.Done -> "${o.synced} synced, ${o.unchanged} unchanged" + if (o.deletedRemotely > 0) ", ${o.deletedRemotely} deleted in the calendar" else ""
        is SyncOutcome.Retry -> "${o.synced} synced; more are waiting, tap Sync now again"
        SyncOutcome.NeedsPermission -> "Calendar permission is missing. Allow it and try again."
        SyncOutcome.CalendarMissing -> "The chosen calendar is no longer on this phone. Choose another one."
        SyncOutcome.NotConnected -> "Not connected."
        is SyncOutcome.Failed -> "Failed: ${o.reason}"
    }
}

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@Composable
fun CalendarScreen(vm: CalendarViewModel = hiltViewModel(), miles: Boolean) {
    val ui by vm.state.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { vm.refresh() }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        MonthGrid(ui, vm)
        DeviceCalendarCard(ui, vm)
    }
}

@Composable
private fun MonthGrid(ui: CalendarUi, vm: CalendarViewModel) {
    SectionCard {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
            IconButton(onClick = { vm.shiftMonth(-1) }) { Icon(Icons.AutoMirrored.Filled.KeyboardArrowLeft, "Previous month") }
            Text(ui.month.format(DateTimeFormatter.ofPattern("MMMM yyyy")), style = MaterialTheme.typography.titleMedium)
            IconButton(onClick = { vm.shiftMonth(1) }, enabled = ui.month < YearMonth.now()) { Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, "Next month") }
        }
        val loc = currentLocale()
        Row(Modifier.fillMaxWidth()) {
            DayOfWeek.entries.forEach {
                Text(it.getDisplayName(TextStyle.NARROW, loc), Modifier.weight(1f), textAlign = TextAlign.Center, style = MaterialTheme.typography.labelSmall)
            }
        }
        val first = ui.month.atDay(1)
        val offset = first.dayOfWeek.value - 1
        val cells = offset + ui.month.lengthOfMonth()
        val rows = (cells + 6) / 7
        for (r in 0 until rows) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                for (c in 0 until 7) {
                    val dayNum = r * 7 + c - offset + 1
                    Box(Modifier.weight(1f).aspectRatio(0.9f).padding(1.dp)) {
                        if (dayNum in 1..ui.month.lengthOfMonth()) {
                            val date = ui.month.atDay(dayNum)
                            val row = ui.days[date.toEpochDay()]
                            val bg = when {
                                row == null -> MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f)
                                row.goalReached -> MaterialTheme.colorScheme.primaryContainer
                                else -> MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.5f)
                            }
                            Column(
                                Modifier.fillMaxSize().clip(RoundedCornerShape(6.dp)).background(bg).padding(2.dp),
                                horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center,
                            ) {
                                Text(dayNum.toString(), fontSize = 11.sp)
                                Text(if (row == null) "-" else compact(row.totalSteps), fontSize = 10.sp)
                            }
                        }
                    }
                }
            }
        }
        Text("Filled days reached the goal. A dash means no data was recorded.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

private fun compact(n: Long) = if (n >= 1000) "%.1fk".format(n / 1000.0) else n.toString()

@Composable
private fun DeviceCalendarCard(ui: CalendarUi, vm: CalendarViewModel) {
    val a = ui.account?.takeIf { it.calendarId.toLongOrNull() != null }
    val permissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { vm.connect() }
    SectionCard {
        Text("Calendar on this phone (optional)", style = MaterialTheme.typography.titleMedium)
        Text(
            "Writes one all-day event per day with your steps into a calendar on this phone. If that calendar belongs to a Google account, " +
                "Google Calendar shows it too. No Google sign-in or internet access is needed by Stepwise. Stepwise works fully without it.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (a == null) {
            Button(
                onClick = { permissions.launch(arrayOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR)) },
                enabled = !ui.busy,
            ) { Text("Connect calendar") }
        } else {
            LabelValue("Calendar", a.calendarName.ifEmpty { a.calendarId })
            if (!ui.hasPermission) {
                Text("Calendar access was turned off for Stepwise.", color = MaterialTheme.colorScheme.error)
                Button(
                    onClick = { permissions.launch(arrayOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR)) },
                    enabled = !ui.busy,
                ) { Text("Allow calendar access") }
            }
            if (ui.choices.size > 1) {
                Text("Choose calendar", style = MaterialTheme.typography.titleSmall)
                ui.choices.forEach { c ->
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(selected = c.id.toString() == a.calendarId, onClick = { vm.selectCalendar(c) })
                        Text(c.label)
                    }
                }
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                Text("Sync daily events automatically", Modifier.weight(1f).padding(end = 12.dp))
                Switch(checked = a.autoSync, onCheckedChange = vm::setAutoSync)
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                Text("Sync reminders to Calendar", Modifier.weight(1f).padding(end = 12.dp))
                Switch(checked = a.syncReminders, onCheckedChange = vm::setSyncReminders)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { vm.syncNow() }, enabled = !ui.busy) { Text("Sync now") }
                OutlinedButton(onClick = { vm.syncNow(history = true) }, enabled = !ui.busy) { Text("Sync history") }
            }
            val deleted = ui.syncs.count { it.status == CalendarSync.STATUS_REMOTE_DELETED && it.kind == "day" }
            if (deleted > 0) {
                Text("$deleted event(s) were deleted in the calendar and are not recreated automatically.", style = MaterialTheme.typography.bodySmall)
                TextButton(onClick = { vm.syncNow(restore = true) }, enabled = !ui.busy) { Text("Restore deleted events") }
            }
            SyncStatus(ui.syncs)
            TextButton(onClick = vm::disconnect) { Text("Disconnect") }
        }
        if (ui.busy) LoadingState()
        if (ui.message.isNotEmpty()) Text(ui.message, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun SyncStatus(syncs: List<CalendarSync>) {
    val days = syncs.filter { it.kind == "day" }
    val synced = days.count { it.status == CalendarSync.STATUS_SYNCED }
    val failed = days.filter { it.status == CalendarSync.STATUS_FAILED }
    val pending = days.count { it.status == CalendarSync.STATUS_PENDING }
    val last = days.maxOfOrNull { it.lastSyncedAt } ?: 0
    LabelValue("Synced days", synced.toString())
    if (pending > 0) LabelValue("Waiting to retry", pending.toString())
    if (failed.isNotEmpty()) {
        LabelValue("Failed", failed.size.toString())
        Text(failed.first().error, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
    }
    LabelValue("Last successful sync", if (last == 0L) "never" else java.text.DateFormat.getDateTimeInstance().format(java.util.Date(last)))
}
