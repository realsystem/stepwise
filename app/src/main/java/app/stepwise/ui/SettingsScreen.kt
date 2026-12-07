package app.stepwise.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.layout.FlowRow
import androidx.health.connect.client.PermissionController
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.stepwise.backup.StoredBackup
import app.stepwise.data.ConflictPolicy
import app.stepwise.data.db.AppEvent
import app.stepwise.data.db.AppSettings
import app.stepwise.domain.GoalResolver
import app.stepwise.domain.Metrics
import app.stepwise.domain.SourceStrategy
import app.stepwise.health.HealthConnectStatus
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.format.TextStyle
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(vm: SettingsViewModel = hiltViewModel()) {
    val ui by vm.state.collectAsStateWithLifecycle()
    val s = ui.settings
    val loc = currentLocale()
    var dialog by remember { mutableStateOf<String?>(null) }
    var restoreTarget by remember { mutableStateOf<StoredBackup?>(null) }

    val exportCsv = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/csv")) { it?.let(vm::exportCsv) }
    val exportJson = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { it?.let(vm::exportJson) }
    val import = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { it?.let(vm::previewImport) }
    val folder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { it?.let(vm::chooseBackupFolder) }
    val healthPermission = rememberLauncherForActivityResult(PermissionController.createRequestPermissionResultContract()) { vm.onHealthPermissionResult() }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (ui.message.isNotEmpty()) {
            SectionCard {
                Text(ui.message)
                TextButton(onClick = vm::clearMessage) { Text("Dismiss") }
            }
        }

        // ---- goals
        SectionCard {
            Text("Daily goal", style = MaterialTheme.typography.titleMedium)
            val g = ui.goal
            LabelValue("Default goal", Fmt.steps(g?.defaultSteps ?: GoalResolver.DEFAULT_GOAL))
            LabelValue("Minimum target", g?.minimumSteps?.let { Fmt.steps(it) } ?: "not set")
            val week = GoalResolver.parseWeekdayGoals(g?.weekdayGoals.orEmpty())
            DayOfWeek.entries.forEachIndexed { i, d ->
                week[i]?.let { LabelValue(d.getDisplayName(TextStyle.FULL, loc), Fmt.steps(it)) }
            }
            OutlinedButton(onClick = { dialog = "goals" }) { Text("Edit goals") }
            Text("A change applies from today. Earlier days keep the goal they had.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }

        // ---- units, body, theme
        SectionCard {
            Text("Units and appearance", style = MaterialTheme.typography.titleMedium)
            ChipRow("Distance", listOf("KM" to "km", "MI" to "miles"), s.distanceUnit) { vm.update { c -> c.copy(distanceUnit = it) } }
            ChipRow("Weight", listOf("KG" to "kg", "LB" to "lb"), s.weightUnit) { vm.update { c -> c.copy(weightUnit = it) } }
            ChipRow("Theme", listOf("SYSTEM" to "System", "LIGHT" to "Light", "DARK" to "Dark"), s.themeMode) { vm.update { c -> c.copy(themeMode = it) } }
            LabelValue("Height", "${s.heightCm} cm")
            LabelValue("Weight", if (s.weightUnit == "LB") "%.0f lb".format(Metrics.kgToLb(s.weightKg)) else "%.0f kg".format(s.weightKg))
            OutlinedButton(onClick = { dialog = "body" }) { Text("Edit height and weight") }
            Text("Height and weight are only used to estimate distance and calories. They never leave the device.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            LabelValue("Low-activity threshold", "${Fmt.steps(s.lowThresholdSteps)} steps")
            OutlinedButton(onClick = { dialog = "threshold" }) { Text("Edit threshold") }
            LabelValue("Inactivity window", "${s.inactivityHours} h")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(1, 2, 3, 4).forEach { h -> FilterChip(selected = s.inactivityHours == h, onClick = { vm.update { it.copy(inactivityHours = h) } }, label = { Text("$h h") }) }
            }
        }

        // ---- step source + health connect
        SectionCard {
            Text("Step source", style = MaterialTheme.typography.titleMedium)
            ChipRow(
                "Use", listOf(
                    SourceStrategy.SENSOR_ONLY.name to "Phone sensor only",
                    SourceStrategy.HEALTH_CONNECT_ONLY.name to "Health Connect only",
                    SourceStrategy.PREFERRED_WITH_FALLBACK.name to "Preferred with fallback",
                ), s.sourceStrategy,
            ) { vm.updateAndRecompute { c -> c.copy(sourceStrategy = it) } }
            if (s.sourceStrategy == SourceStrategy.PREFERRED_WITH_FALLBACK.name) {
                ChipRow("Preferred", listOf("SENSOR" to "Phone sensor", "HEALTH_CONNECT" to "Health Connect"), s.preferredSource) {
                    vm.updateAndRecompute { c -> c.copy(preferredSource = it) }
                }
            }
            Text(
                "Exactly one source is used for each day. The two are never added together, so steps are not counted twice.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            when (ui.healthStatus) {
                HealthConnectStatus.AVAILABLE -> {
                    LabelValue("Health Connect", if (ui.healthGranted) "permission granted" else "permission needed")
                    if (s.healthConnectOrigins.isNotEmpty()) LabelValue("Data from", s.healthConnectOrigins.replace(",", ", "))
                    if (!ui.healthGranted) Button(onClick = { healthPermission.launch(vm.healthPermissions()) }) { Text("Allow reading steps") }
                    else OutlinedButton(onClick = vm::syncHealthNow) { Text("Sync now") }
                    Text("Stepwise only reads steps from Health Connect. It never writes to it. Recent history (about 30 days) is available.", style = MaterialTheme.typography.bodySmall)
                }
                HealthConnectStatus.UPDATE_REQUIRED -> Text("Health Connect needs an update from the Play Store.")
                else -> Text("Health Connect is not installed or not supported on this device. It is optional.")
            }
        }

        // ---- backup
        SectionCard {
            Text("Backup", style = MaterialTheme.typography.titleMedium)
            LabelValue("Folder", if (s.backupTreeUri.isEmpty()) "not chosen" else "chosen")
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { folder.launch(null) }) { Text("Choose folder") }
                Button(onClick = vm::backupNow, enabled = !ui.busy) { Text("Back up now") }
            }
            ChipRow("Automatic", listOf("OFF" to "Off", "DAILY" to "Daily", "WEEKLY" to "Weekly"), s.backupFrequency) { vm.setBackupFrequency(it) }
            ChipRow("Keep", listOf("3" to "3", "5" to "5", "10" to "10"), s.backupKeep.toString()) { v -> vm.update { it.copy(backupKeep = v.toInt()) } }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                Column(Modifier.weight(1f).padding(end = 12.dp)) {
                    Text("Also back up to Google Drive")
                    Text("Saved in a hidden app folder.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Switch(checked = s.backupToDrive, onCheckedChange = vm::setDriveBackup)
            }
            LabelValue("Last backup", if (s.lastBackupAt == 0L) "never" else java.text.DateFormat.getDateTimeInstance().format(java.util.Date(s.lastBackupAt)))
            ui.backups.firstOrNull { it.status == "FAILED" }?.let {
                Text("Last failure: ${it.error}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
            if (ui.remoteBackups.isNotEmpty()) {
                Text("Backups in the folder", style = MaterialTheme.typography.titleSmall)
                ui.remoteBackups.forEach { b ->
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                        Text(b.name, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                        TextButton(onClick = { restoreTarget = b }) { Text("Restore") }
                    }
                }
            }
        }

        // ---- export / import
        SectionCard {
            Text("Export and import", style = MaterialTheme.typography.titleMedium)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { exportCsv.launch("stepwise-export.csv") }) { Text("Export CSV") }
                OutlinedButton(onClick = { exportJson.launch("stepwise-export.json") }) { Text("Export JSON") }
                OutlinedButton(onClick = { import.launch(arrayOf("text/csv", "text/comma-separated-values", "application/json", "text/plain", "application/octet-stream")) }) { Text("Import file") }
            }
            Text("Imports show a preview first and never replace existing days unless you choose to.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }

        // ---- corrections
        SectionCard {
            Text("Manual corrections", style = MaterialTheme.typography.titleMedium)
            if (ui.corrections.isEmpty()) Text("No corrections yet.", style = MaterialTheme.typography.bodyMedium)
            ui.corrections.take(20).forEach { c ->
                LabelValue(
                    Fmt.date(LocalDate.ofEpochDay(c.epochDay)),
                    (if (c.delta >= 0) "+" else "") + Fmt.steps(c.delta) + if (c.note.isNotBlank()) "  ${c.note}" else "",
                )
            }
        }

        // ---- advanced mode
        SectionCard {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                Column(Modifier.weight(1f)) {
                    Text("Advanced mode", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "Extra tools for troubleshooting. Off by default.",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(checked = s.advancedMode, onCheckedChange = vm::setAdvancedMode)
            }
            if (s.advancedMode) {
                val events by vm.events.collectAsStateWithLifecycle()
                Text("Notification log", style = MaterialTheme.typography.titleSmall)
                Text(
                    "Notifications this app has sent in the last ${AppEvent.RETENTION_DAYS} days, newest first. Only recorded while advanced mode is on. It stays on this device.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (events.isEmpty()) {
                    Text("Nothing recorded yet.", style = MaterialTheme.typography.bodyMedium)
                } else {
                    val fmt = remember { java.time.format.DateTimeFormatter.ofLocalizedDateTime(java.time.format.FormatStyle.MEDIUM, java.time.format.FormatStyle.SHORT) }
                    events.forEach { e ->
                        Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                            Text(
                                java.time.Instant.ofEpochMilli(e.at).atZone(java.time.ZoneId.systemDefault()).format(fmt) +
                                    if (e.delivered) "" else "  (blocked by Android settings)",
                                style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text(e.title, style = MaterialTheme.typography.bodyLarge)
                            Text(e.text, style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                    OutlinedButton(onClick = vm::clearEvents) { Text("Clear log") }
                }
            }
        }

        // ---- privacy, about
        SectionCard {
            Text("Privacy", style = MaterialTheme.typography.titleMedium)
            Text(
                "Your steps stay on this device. Stepwise has no ads, no analytics and no account. Basic tracking works offline.\n\n" +
                    "Permissions: physical activity (read the step counter), notifications (reminders and summaries), " +
                    "network (only for the optional Google Drive backup), and calendar (only if you connect a calendar on this phone).\n\n" +
                    "Network connections, all optional and started by you: www.googleapis.com (Drive backup only). Nothing else.",
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        SectionCard {
            Text("About", style = MaterialTheme.typography.titleMedium)
            Text("Stepwise ${app.stepwise.BuildConfig.VERSION_NAME}. Free and open source (MIT License).")
            Text(
                "Open-source libraries: AndroidX (Apache 2.0), Jetpack Compose (Apache 2.0), Room (Apache 2.0), WorkManager (Apache 2.0), " +
                    "Hilt/Dagger (Apache 2.0), Vico charts (Apache 2.0), kotlinx.coroutines and kotlinx.serialization (Apache 2.0), OkHttp (Apache 2.0), " +
                    "Google Play services auth and Health Connect client (Apache 2.0).",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        SectionCard {
            Text("Delete data", style = MaterialTheme.typography.titleMedium)
            Text("Removes every step record, goal, setting and sync record from this device.", style = MaterialTheme.typography.bodyMedium)
            OutlinedButton(onClick = { dialog = "delete" }) { Text("Delete all data") }
        }
    }

    // ---- dialogs
    when (dialog) {
        "goals" -> GoalDialog(ui, onDismiss = { dialog = null }) { d, w, m -> vm.saveGoals(d, w, m); dialog = null }
        "body" -> BodyDialog(s, onDismiss = { dialog = null }) { h, kg -> vm.updateAndRecompute { it.copy(heightCm = h, weightKg = kg) }; dialog = null }
        "threshold" -> NumberInputDialog("Low-activity threshold", s.lowThresholdSteps.toString(), "Steps", onDismiss = { dialog = null }) {
            vm.update { c -> c.copy(lowThresholdSteps = it.toInt().coerceIn(0, 100_000)) }; dialog = null
        }
        "delete" -> ConfirmDialog("Delete all data?", "This cannot be undone. Export or back up first if you want to keep your history.", "Delete", { dialog = null }) {
            vm.deleteAll(); dialog = null
        }
    }
    restoreTarget?.let { b ->
        ConfirmDialog("Restore backup?", "All current data will be replaced by the content of ${b.name}.", "Restore", { restoreTarget = null }) {
            vm.restore(b); restoreTarget = null
        }
    }
    ui.preview?.let { p ->
        AlertDialog(
            onDismissRequest = vm::cancelImport,
            title = { Text("Import preview") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("New days: ${p.newDays.size}")
                    Text("Already present and identical: ${p.identical.size}")
                    Text("Different from existing days: ${p.conflicts.size}")
                    p.errors.take(5).forEach { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                    if (p.conflicts.isNotEmpty()) Text("Keeping existing days is the safe default.", style = MaterialTheme.typography.bodySmall)
                }
            },
            confirmButton = {
                Row {
                    TextButton(onClick = { vm.applyImport(ConflictPolicy.KEEP_EXISTING) }) { Text("Add new only") }
                    if (p.conflicts.isNotEmpty()) TextButton(onClick = { vm.applyImport(ConflictPolicy.OVERWRITE) }) { Text("Overwrite") }
                }
            },
            dismissButton = { TextButton(onClick = vm::cancelImport) { Text("Cancel") } },
        )
    }
}

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun ChipRow(label: String, options: List<Pair<String, String>>, selected: String, onSelect: (String) -> Unit) {
    Column {
        Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            options.forEach { (key, text) -> FilterChip(selected = selected == key, onClick = { onSelect(key) }, label = { Text(text) }) }
        }
    }
}

@Composable
private fun GoalDialog(ui: SettingsUi, onDismiss: () -> Unit, onSave: (Int, List<Int?>, Int?) -> Unit) {
    val g = ui.goal
    var default by remember { mutableStateOf((g?.defaultSteps ?: GoalResolver.DEFAULT_GOAL).toString()) }
    var minimum by remember { mutableStateOf(g?.minimumSteps?.toString().orEmpty()) }
    val initial = GoalResolver.parseWeekdayGoals(g?.weekdayGoals.orEmpty())
    val week = remember { mutableStateOf(initial.map { it?.toString().orEmpty() }) }
    val loc = currentLocale()
    val d = default.toIntOrNull()
    val valid = d != null && d in 1..200_000 && week.value.all { it.isBlank() || it.toIntOrNull() in 1..200_000 } &&
        (minimum.isBlank() || minimum.toIntOrNull() in 1..200_000)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Goals") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                NumField("Default daily goal", default) { default = it }
                NumField("Minimum target (optional)", minimum) { minimum = it }
                Text("Different goal for a weekday (leave empty to use the default)", style = MaterialTheme.typography.bodySmall)
                DayOfWeek.entries.forEachIndexed { i, day ->
                    NumField(day.getDisplayName(TextStyle.FULL, loc), week.value[i]) { v ->
                        week.value = week.value.toMutableList().also { it[i] = v }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(enabled = valid, onClick = {
                onSave(d!!, week.value.map { it.toIntOrNull() }, minimum.toIntOrNull())
            }) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun NumField(label: String, value: String, onChange: (String) -> Unit) {
    OutlinedTextField(
        value = value, onValueChange = { onChange(it.filter(Char::isDigit).take(6)) }, label = { Text(label) }, singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun BodyDialog(s: AppSettings, onDismiss: () -> Unit, onSave: (Int, Double) -> Unit) {
    var height by remember { mutableStateOf(s.heightCm.toString()) }
    val lb = s.weightUnit == "LB"
    var weight by remember { mutableStateOf((if (lb) Metrics.kgToLb(s.weightKg) else s.weightKg).toInt().toString()) }
    val h = height.toIntOrNull()
    val w = weight.toIntOrNull()
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Height and weight") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                NumField("Height (cm)", height) { height = it }
                NumField(if (lb) "Weight (lb)" else "Weight (kg)", weight) { weight = it }
            }
        },
        confirmButton = {
            TextButton(enabled = h != null && h in 100..250 && w != null && w in 20..400, onClick = {
                onSave(h!!, if (lb) Metrics.lbToKg(w!!.toDouble()) else w!!.toDouble())
            }) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
