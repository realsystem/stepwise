package app.stepwise.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimePicker
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import app.stepwise.calendar.ReminderTypes
import app.stepwise.data.db.CalendarReminder
import app.stepwise.data.db.NotificationSettings
import app.stepwise.data.db.StepwiseDatabase
import app.stepwise.domain.NotificationType
import app.stepwise.work.WorkScheduler
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.time.DayOfWeek
import java.time.format.TextStyle
import java.util.Locale
import javax.inject.Inject

data class RemindersUi(val notifications: List<NotificationSettings>, val reminders: List<CalendarReminder>)

@HiltViewModel
class RemindersViewModel @Inject constructor(
    private val db: StepwiseDatabase,
    private val scheduler: WorkScheduler,
) : ViewModel() {
    val state: StateFlow<RemindersUi> = combine(db.notificationSettings().observeAll(), db.calendar().observeReminders()) { n, r ->
        val byType = n.associateBy { it.type }
        val notifications = NotificationType.entries.map {
            byType[it.name] ?: NotificationSettings(it.name, it.defaultEnabled, it.defaultHour, it.defaultMinute)
        }
        val rByType = r.associateBy { it.type }
        val reminders = ReminderTypes.all.map { rByType[it] ?: defaultReminder(it) }
        RemindersUi(notifications, reminders)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), RemindersUi(emptyList(), emptyList()))

    private fun defaultReminder(type: String) = when (type) {
        ReminderTypes.DAILY -> CalendarReminder(type, false, 18, 0)
        ReminderTypes.WEEKLY_REPORT -> CalendarReminder(type, false, 19, 0, dayValue = 7)
        ReminderTypes.MONTHLY_REPORT -> CalendarReminder(type, false, 9, 0, dayValue = 1)
        else -> CalendarReminder(type, false, 7, 30)
    }

    fun setNotification(type: NotificationType, enabled: Boolean? = null, hour: Int? = null, minute: Int? = null) = viewModelScope.launch {
        val cur = db.notificationSettings().get(type.name)
            ?: NotificationSettings(type.name, type.defaultEnabled, type.defaultHour, type.defaultMinute)
        db.notificationSettings().upsert(cur.copy(enabled = enabled ?: cur.enabled, hour = hour ?: cur.hour, minute = minute ?: cur.minute))
        scheduler.scheduleNotification(type)
    }

    fun setReminder(r: CalendarReminder) = viewModelScope.launch {
        db.calendar().upsertReminder(r)
        scheduler.requestCalendarSync(10)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RemindersScreen(canNotify: Boolean, onRequestNotifications: () -> Unit, vm: RemindersViewModel = hiltViewModel()) {
    val ui by vm.state.collectAsStateWithLifecycle()
    val loc = currentLocale()
    var picking by remember { mutableStateOf<Pair<String, Pair<Int, Int>>?>(null) } // key to (hour, minute)

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (!canNotify) {
            SectionCard {
                Text("Notifications are off", style = MaterialTheme.typography.titleSmall)
                Text("Allow notifications so that summaries and reminders can be shown. They are created on this device and need no internet.", style = MaterialTheme.typography.bodyMedium)
                Button(onClick = onRequestNotifications) { Text("Allow notifications") }
            }
        }
        SectionCard {
            Text("Notifications on this device", style = MaterialTheme.typography.titleMedium)
            Text(
                "Timing is approximate: Android may delay background work by a few minutes to save battery.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            ui.notifications.forEach { n ->
                val type = NotificationType.entries.firstOrNull { it.name == n.type } ?: return@forEach
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                    Column(Modifier.weight(1f)) {
                        Text(type.title)
                        if (type.scheduled) {
                            TextButton(onClick = { picking = n.type to (n.hour to n.minute) }) { Text("%02d:%02d".format(n.hour, n.minute) + detail(type)) }
                        } else {
                            Text("When it happens", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    Switch(checked = n.enabled, onCheckedChange = { vm.setNotification(type, enabled = it) })
                }
            }
        }
        SectionCard {
            Text("Google Calendar reminders", style = MaterialTheme.typography.titleMedium)
            Text(
                "These are separate from the notifications above. They only appear in Google Calendar after you connect it on the Calendar tab.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            ui.reminders.forEach { r ->
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                    Column(Modifier.weight(1f)) {
                        Text(r.title.ifBlank { ReminderTypes.defaultTitle(r.type) })
                        TextButton(onClick = { picking = "cal:${r.type}" to (r.hour to r.minute) }) {
                            Text("%02d:%02d".format(r.hour, r.minute) + when (r.type) {
                                ReminderTypes.WEEKLY_REPORT -> ", ${DayOfWeek.of(r.dayValue).getDisplayName(TextStyle.FULL, loc)}"
                                ReminderTypes.MONTHLY_REPORT -> ", day ${r.dayValue}"
                                else -> ", every day"
                            })
                        }
                    }
                    Switch(checked = r.enabled, onCheckedChange = { vm.setReminder(r.copy(enabled = it)) })
                }
            }
        }
    }

    picking?.let { (key, hm) ->
        val state = rememberTimePickerState(hm.first, hm.second, is24Hour = true)
        AlertDialog(
            onDismissRequest = { picking = null },
            title = { Text("Choose time") },
            text = { TimePicker(state = state) },
            confirmButton = {
                TextButton(onClick = {
                    if (key.startsWith("cal:")) {
                        val t = key.removePrefix("cal:")
                        ui.reminders.firstOrNull { it.type == t }?.let { vm.setReminder(it.copy(hour = state.hour, minute = state.minute)) }
                    } else {
                        vm.setNotification(NotificationType.valueOf(key), hour = state.hour, minute = state.minute)
                    }
                    picking = null
                }) { Text("Save") }
            },
            dismissButton = { TextButton(onClick = { picking = null }) { Text("Cancel") } },
        )
    }
}

private fun detail(type: NotificationType) = when (type) {
    NotificationType.WEEKLY_SUMMARY -> ", Sundays"
    NotificationType.MONTHLY_SUMMARY -> ", first day of the month"
    NotificationType.INACTIVITY -> ", hourly checks until 20:00"
    else -> ", every day"
}
