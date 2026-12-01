package app.stepwise.ui

import android.app.PendingIntent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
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
import app.stepwise.calendar.ApiResult
import app.stepwise.calendar.CalendarApi
import app.stepwise.calendar.CalendarSyncEngine
import app.stepwise.calendar.SyncOutcome
import app.stepwise.data.AppClock
import app.stepwise.data.StepRepository
import app.stepwise.data.db.CalendarAccount
import app.stepwise.data.db.CalendarSync
import app.stepwise.data.db.DailyActivity
import app.stepwise.data.db.StepwiseDatabase
import app.stepwise.google.AuthStep
import app.stepwise.google.GoogleAuthorizer
import app.stepwise.google.GoogleScopes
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
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.YearMonth
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.util.Locale
import javax.inject.Inject

data class CalendarChoice(val id: String, val name: String)

data class CalendarUi(
    val account: CalendarAccount?,
    val syncs: List<CalendarSync>,
    val choices: List<CalendarChoice>,
    val busy: Boolean,
    val message: String,
    val consent: PendingIntent?,
    val month: YearMonth,
    val days: Map<Long, DailyActivity>,
)

@kotlinx.coroutines.ExperimentalCoroutinesApi
@HiltViewModel
class CalendarViewModel @Inject constructor(
    private val db: StepwiseDatabase,
    private val repo: StepRepository,
    private val engine: CalendarSyncEngine,
    private val api: CalendarApi,
    private val auth: GoogleAuthorizer,
    private val scheduler: WorkScheduler,
    private val clock: AppClock,
) : ViewModel() {
    private val busy = MutableStateFlow(false)
    private val message = MutableStateFlow("")
    private val consent = MutableStateFlow<PendingIntent?>(null)
    private val choices = MutableStateFlow<List<CalendarChoice>>(emptyList())
    private val month = MutableStateFlow(YearMonth.from(clock.today()))

    private val monthDays = month.flatMapLatest { m -> repo.observeRange(m.atDay(1), m.atEndOfMonth()) }

    val state: StateFlow<CalendarUi> = combine(
        db.calendar().observeAccount(), db.calendar().observeSyncs(), choices, busy, message,
    ) { a, s, c, b, m -> listOf<Any?>(a, s, c, b, m) }
        .combine(consent) { l, cons -> l + listOf<Any?>(cons) }
        .combine(month) { l, mo -> l + listOf<Any?>(mo) }
        .combine(monthDays) { l, days ->
            @Suppress("UNCHECKED_CAST")
            CalendarUi(
                account = l[0] as CalendarAccount?, syncs = l[1] as List<CalendarSync>, choices = l[2] as List<CalendarChoice>,
                busy = l[3] as Boolean, message = l[4] as String, consent = l[5] as PendingIntent?, month = l[6] as YearMonth,
                days = days.associateBy { it.epochDay },
            )
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), CalendarUi(null, emptyList(), emptyList(), false, "", null, month.value, emptyMap()))

    fun shiftMonth(by: Long) { month.value = month.value.plusMonths(by) }

    fun connect() = viewModelScope.launch {
        busy.value = true
        message.value = ""
        when (val step = auth.authorize(GoogleScopes.calendar)) {
            is AuthStep.Token -> finishConnect(step.accessToken)
            is AuthStep.NeedsConsent -> consent.value = step.pendingIntent
            is AuthStep.Failed -> message.value = "Could not connect: ${step.message}. Check the Google Cloud setup in the documentation."
        }
        busy.value = false
    }

    fun onConsentResult(data: android.content.Intent?) = viewModelScope.launch {
        consent.value = null
        val token = auth.tokenFromConsent(data)
        if (token == null) message.value = "Access to Google Calendar was not granted." else {
            busy.value = true
            finishConnect(token)
            busy.value = false
        }
    }

    private suspend fun finishConnect(token: String) {
        val result = withContext(Dispatchers.IO) { api.listCalendars(token) }
        when (result) {
            is ApiResult.Ok -> {
                val items = (result.body["items"] as? JsonArray).orEmpty().map { it.jsonObject }
                val list = items.mapNotNull { o ->
                    val id = o["id"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                    CalendarChoice(id, o["summary"]?.jsonPrimitive?.contentOrNull ?: id)
                }
                choices.value = list
                val primary = items.firstOrNull { it["primary"]?.jsonPrimitive?.boolean == true }
                val chosen = list.firstOrNull { it.id == primary?.get("id")?.jsonPrimitive?.contentOrNull } ?: list.firstOrNull()
                val existing = db.calendar().account()
                db.calendar().upsertAccount(
                    (existing ?: CalendarAccount()).copy(
                        email = primary?.get("id")?.jsonPrimitive?.contentOrNull ?: existing?.email.orEmpty(),
                        calendarId = existing?.calendarId?.takeIf { it != "primary" } ?: chosen?.id ?: "primary",
                        calendarName = existing?.calendarName?.takeIf { it.isNotEmpty() } ?: chosen?.name.orEmpty(),
                        connectedAt = clock.nowMs(), needsReauth = false,
                    ),
                )
                message.value = "Connected."
            }
            is ApiResult.Failed -> message.value = "Google Calendar refused the request (${result.code}). ${result.message}"
            else -> message.value = "Could not reach Google Calendar. Try again later."
        }
    }

    fun selectCalendar(c: CalendarChoice) = viewModelScope.launch {
        val a = db.calendar().account() ?: return@launch
        if (a.calendarId != c.id) {
            // A different calendar needs its own events: forget the old sync records so nothing is skipped.
            db.calendar().deleteSyncs()
            db.calendar().upsertAccount(a.copy(calendarId = c.id, calendarName = c.name))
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
        busy.value = false
    }

    fun disconnect() = viewModelScope.launch {
        auth.revokeCalendar()
        engine.disconnect()
        scheduler.cancelCalendarSync()
        choices.value = emptyList()
        message.value = "Disconnected. Events already in Google Calendar were not removed."
    }

    private fun describe(o: SyncOutcome): String = when (o) {
        is SyncOutcome.Done -> "${o.synced} synced, ${o.unchanged} unchanged" + if (o.deletedRemotely > 0) ", ${o.deletedRemotely} deleted in Google Calendar" else ""
        is SyncOutcome.Retry -> "${o.synced} synced; will retry later (${o.reason})"
        SyncOutcome.NeedsReauth -> "Google access expired. Connect again."
        SyncOutcome.NotConnected -> "Not connected."
        is SyncOutcome.Failed -> "Failed: ${o.reason}"
    }
}

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@Composable
fun CalendarScreen(vm: CalendarViewModel = hiltViewModel(), miles: Boolean) {
    val ui by vm.state.collectAsStateWithLifecycle()
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { vm.onConsentResult(it.data) }
    LaunchedEffect(ui.consent) {
        ui.consent?.let { launcher.launch(IntentSenderRequest.Builder(it).build()) }
    }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        MonthGrid(ui, vm)
        GoogleCard(ui, vm)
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
private fun GoogleCard(ui: CalendarUi, vm: CalendarViewModel) {
    val a = ui.account
    SectionCard {
        Text("Google Calendar (optional)", style = MaterialTheme.typography.titleMedium)
        Text(
            "Writes one all-day event per day with your steps. Stepwise works fully without it. Only the calendar events scope is requested.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (a == null) {
            Button(onClick = vm::connect, enabled = !ui.busy) { Text("Connect Google Calendar") }
        } else {
            LabelValue("Account", a.email.ifEmpty { "connected" })
            LabelValue("Calendar", a.calendarName.ifEmpty { a.calendarId })
            if (a.needsReauth) {
                Text("Google access has expired or was revoked.", color = MaterialTheme.colorScheme.error)
                Button(onClick = vm::connect, enabled = !ui.busy) { Text("Connect again") }
            }
            if (ui.choices.size > 1) {
                Text("Choose calendar", style = MaterialTheme.typography.titleSmall)
                ui.choices.forEach { c ->
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(selected = c.id == a.calendarId, onClick = { vm.selectCalendar(c) })
                        Text(c.name)
                    }
                }
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                Text("Sync daily events automatically")
                Switch(checked = a.autoSync, onCheckedChange = vm::setAutoSync)
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                Text("Sync reminders to Calendar")
                Switch(checked = a.syncReminders, onCheckedChange = vm::setSyncReminders)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { vm.syncNow() }, enabled = !ui.busy) { Text("Sync now") }
                OutlinedButton(onClick = { vm.syncNow(history = true) }, enabled = !ui.busy) { Text("Sync history") }
            }
            val deleted = ui.syncs.count { it.status == CalendarSync.STATUS_REMOTE_DELETED && it.kind == "day" }
            if (deleted > 0) {
                Text("$deleted event(s) were deleted in Google Calendar and are not recreated automatically.", style = MaterialTheme.typography.bodySmall)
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
