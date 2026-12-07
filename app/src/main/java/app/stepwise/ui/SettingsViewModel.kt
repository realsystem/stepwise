package app.stepwise.ui

import android.content.Context
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.stepwise.backup.BackupService
import app.stepwise.backup.BackupStore
import app.stepwise.backup.BackupStoreFactory
import app.stepwise.backup.StoredBackup
import app.stepwise.data.AppClock
import app.stepwise.data.Codec
import app.stepwise.data.readBounded
import app.stepwise.data.ConflictPolicy
import app.stepwise.data.Csv
import app.stepwise.data.ImportPlanner
import app.stepwise.data.ImportPreview
import app.stepwise.data.InvalidDocumentException
import app.stepwise.data.StepRepository
import app.stepwise.data.db.ActivityGoal
import app.stepwise.data.db.AppEvent
import app.stepwise.data.db.AppSettings
import app.stepwise.data.db.BackupMetadata
import app.stepwise.data.db.ManualCorrection
import app.stepwise.data.db.StepwiseDatabase
import app.stepwise.google.GoogleAuthorizer
import app.stepwise.health.HealthConnectGateway
import app.stepwise.health.HealthConnectStatus
import app.stepwise.work.WorkScheduler
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import javax.inject.Inject

data class SettingsUi(
    val settings: AppSettings,
    val goal: ActivityGoal?,
    val corrections: List<ManualCorrection>,
    val backups: List<BackupMetadata>,
    val healthStatus: HealthConnectStatus,
    val healthGranted: Boolean,
    val message: String,
    val busy: Boolean,
    val preview: ImportPreview?,
    val remoteBackups: List<StoredBackup>,
    val driveBackups: List<StoredBackup>,
)

@HiltViewModel
class SettingsViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val repo: StepRepository,
    private val db: StepwiseDatabase,
    private val scheduler: WorkScheduler,
    private val health: HealthConnectGateway,
    private val backupService: BackupService,
    private val storeFactory: BackupStoreFactory,
    private val google: GoogleAuthorizer,
    private val clock: AppClock,
) : ViewModel() {
    private val message = MutableStateFlow("")
    private val busy = MutableStateFlow(false)
    private val preview = MutableStateFlow<ImportPreview?>(null)
    private val healthGranted = MutableStateFlow(false)
    private val folderBackups = MutableStateFlow<List<StoredBackup>>(emptyList())
    private val driveBackups = MutableStateFlow<List<StoredBackup>>(emptyList())

    val state: StateFlow<SettingsUi> = combine(
        repo.observeSettings(), repo.observeGoals(), repo.observeCorrections(), db.backups().observeLatest(10),
        combine(message, busy, preview, healthGranted, folderBackups) { m, b, p, h, f -> arrayOf(m, b, p, h, f) },
    ) { s, goals, corr, backups, extra ->
        @Suppress("UNCHECKED_CAST")
        SettingsUi(
            s, goals.lastOrNull { it.effectiveFromEpochDay <= clock.today().toEpochDay() }, corr, backups,
            health.status(), extra[3] as Boolean, extra[0] as String, extra[1] as Boolean, extra[2] as ImportPreview?,
            extra[4] as List<StoredBackup>, emptyList(),
        )
    }.combine(driveBackups) { ui, d -> ui.copy(driveBackups = d) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), SettingsUi(AppSettings(), null, emptyList(), emptyList(), HealthConnectStatus.UNSUPPORTED, false, "", false, null, emptyList(), emptyList()))

    init { refreshHealth(); refreshBackupList() }

    fun clearMessage() { message.value = "" }

    // ---- settings

    fun update(transform: (AppSettings) -> AppSettings) = viewModelScope.launch { repo.updateSettings(transform) }

    val events: StateFlow<List<AppEvent>> = db.events().observeAll()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /** Turning advanced mode off also forgets the log, so nothing is kept that the user cannot see. */
    fun setAdvancedMode(on: Boolean) = viewModelScope.launch {
        repo.updateSettings { it.copy(advancedMode = on) }
        if (!on) db.events().deleteAll()
    }

    fun clearEvents() = viewModelScope.launch { db.events().deleteAll() }

    /** Body data and source strategy change derived values, so rows are recomputed afterwards. */
    fun updateAndRecompute(transform: (AppSettings) -> AppSettings) = viewModelScope.launch {
        repo.updateSettings(transform)
        repo.recomputeAll()
    }

    fun saveGoals(default: Int, weekdays: List<Int?>, minimum: Int?) = viewModelScope.launch {
        repo.setGoal(clock.today(), default, weekdays, minimum)
        message.value = "Goal saved. It applies from today; earlier days keep their goal."
    }

    // ---- health connect

    fun refreshHealth() = viewModelScope.launch { healthGranted.value = health.hasPermission() }

    fun onHealthPermissionResult() = viewModelScope.launch {
        val ok = health.hasPermission()
        healthGranted.value = ok
        repo.updateSettings { it.copy(healthConnectEnabled = ok) }
        if (ok) { scheduler.scheduleHealthConnectSync(); scheduler.healthConnectNow() } else scheduler.cancelHealthConnectSync()
    }

    fun healthPermissions() = health.permissions

    fun syncHealthNow() { scheduler.healthConnectNow(); message.value = "Health Connect sync started." }

    // ---- export / import

    fun exportCsv(uri: Uri) = write(uri, "CSV export") { Csv.export(repo.allDays()) }

    fun exportJson(uri: Uri) = write(uri, "JSON export") { Codec.encode(repo.exportPayload(), clock.nowMs()) }

    private fun write(uri: Uri, what: String, produce: suspend () -> String) = viewModelScope.launch {
        busy.value = true
        message.value = try {
            val text = produce()
            withContext(Dispatchers.IO) {
                context.contentResolver.openOutputStream(uri, "wt")?.use { it.write(text.toByteArray(Charsets.UTF_8)) }
                    ?: throw IOException("Could not open the file for writing.")
            }
            "$what saved."
        } catch (e: Exception) {
            "$what failed: ${e.message ?: e.javaClass.simpleName}"
        }
        busy.value = false
    }

    fun previewImport(uri: Uri) = viewModelScope.launch {
        busy.value = true
        try {
            val text = withContext(Dispatchers.IO) {
                context.contentResolver.openInputStream(uri)?.use { String(it.readBounded(), Charsets.UTF_8) } ?: throw IOException("Could not read the file.")
            }
            val existing = repo.allDays()
            preview.value = if (text.trimStart().startsWith("{")) {
                ImportPlanner.plan(existing, Codec.decode(text).days)
            } else {
                val parsed = Csv.parse(text)
                ImportPlanner.plan(existing, parsed.days, parsed.errors)
            }
            if (preview.value!!.total == 0) message.value = "Nothing to import. " + preview.value!!.errors.joinToString(" ")
        } catch (e: InvalidDocumentException) {
            message.value = e.message ?: "Invalid file."
        } catch (e: Exception) {
            message.value = "Import failed: ${e.message ?: e.javaClass.simpleName}"
        }
        busy.value = false
    }

    fun cancelImport() { preview.value = null }

    fun applyImport(policy: ConflictPolicy) = viewModelScope.launch {
        val p = preview.value ?: return@launch
        val n = repo.importDays(p, policy)
        preview.value = null
        message.value = "Imported $n day(s)."
        scheduler.requestBackupSoon()
    }

    // ---- backup

    fun chooseBackupFolder(uri: Uri) = viewModelScope.launch {
        context.contentResolver.takePersistableUriPermission(
            uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
        )
        repo.updateSettings { it.copy(backupTreeUri = uri.toString()) }
        refreshBackupList()
    }

    fun setBackupFrequency(f: String) = viewModelScope.launch {
        repo.updateSettings { it.copy(backupFrequency = f) }
        if (f == "OFF") Unit else scheduler.scheduleBackupCheck()
    }

    fun setDriveBackup(on: Boolean) = viewModelScope.launch {
        if (on) {
            if (google.driveToken() == null) {
                message.value = "Google Drive access was not granted. Open the Calendar tab setup notes for the Google configuration."
                return@launch
            }
        }
        repo.updateSettings { it.copy(backupToDrive = on) }
    }

    fun backupNow() = viewModelScope.launch {
        busy.value = true
        val s = repo.settings()
        message.value = try {
            val stores = withContext(Dispatchers.IO) { storeFactory.storesFor(s) }
            if (stores.isEmpty()) throw IOException("Choose a backup folder or turn on Google Drive first.")
            val names = stores.map { st -> withContext(Dispatchers.IO) { backupService.create(st, s.backupKeep) }.name to st.label }
            "Backup created: ${names.joinToString { "${it.first} (${it.second})" }}"
        } catch (e: Exception) {
            "Backup failed: ${e.message ?: e.javaClass.simpleName}"
        }
        refreshBackupList()
        busy.value = false
    }

    fun refreshBackupList() = viewModelScope.launch {
        val s = repo.settings()
        folderBackups.value = if (s.backupTreeUri.isEmpty()) emptyList() else runCatching {
            withContext(Dispatchers.IO) { backupService.listBackups(storeFactory.folderStore(s.backupTreeUri)) }
        }.getOrDefault(emptyList())
    }

    fun restore(backup: StoredBackup) = viewModelScope.launch {
        busy.value = true
        val s = repo.settings()
        message.value = try {
            val store: BackupStore = storeFactory.folderStore(s.backupTreeUri)
            val n = withContext(Dispatchers.IO) { backupService.restore(store, backup, replace = true) }
            "Restored $n day(s) from ${backup.name}."
        } catch (e: InvalidDocumentException) {
            "This backup cannot be restored: ${e.message}"
        } catch (e: Exception) {
            "Restore failed: ${e.message ?: e.javaClass.simpleName}"
        }
        busy.value = false
    }

    // ---- data

    fun deleteAll() = viewModelScope.launch {
        scheduler.cancelAll()
        repo.deleteAllData()
        message.value = "All data was deleted."
    }
}
