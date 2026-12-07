package app.stepwise.data.db

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/** One row per local calendar day that has data. A missing row means "no data", never "zero steps". */
@Entity(tableName = "daily_activity")
data class DailyActivity(
    @PrimaryKey val epochDay: Long,
    /** Steps derived from the hardware step counter for this day. */
    val sensorSteps: Long = 0,
    /** Part of [sensorSteps] that was attributed to this day by splitting an interval across midnight. */
    val estimatedSteps: Long = 0,
    /** True once the sensor has delivered at least one credit for this day. */
    val sensorTracked: Boolean = false,
    /** Daily total read from Health Connect, or null when not read. */
    val healthConnectSteps: Long? = null,
    val manualAdjustment: Long = 0,
    /** Resolved total: the chosen source plus [manualAdjustment], never negative. */
    val totalSteps: Long = 0,
    /** Estimate from the stride length setting, not a measurement. */
    val distanceMeters: Double = 0.0,
    /** Estimate (steps at a typical walking cadence), not a measurement. */
    val activeMinutes: Int = 0,
    /** The goal that applied on this day when it was last updated. Historic rows are not rewritten by goal changes. */
    val dailyGoal: Int = 10_000,
    val goalReached: Boolean = false,
    /** SENSOR, HEALTH_CONNECT or MANUAL (a manual-only day). */
    val dataSource: String = SOURCE_SENSOR,
    val lastUpdate: Long = 0,
) {
    companion object {
        const val SOURCE_SENSOR = "SENSOR"
        const val SOURCE_HEALTH_CONNECT = "HEALTH_CONNECT"
        const val SOURCE_MANUAL = "MANUAL"
        const val SOURCE_IMPORT = "IMPORT"
    }
}

/** A raw reading of the cumulative step counter. Kept for a limited time; daily totals are the permanent record. */
@Entity(
    tableName = "step_sample",
    indices = [Index(value = ["bootId", "cumulative", "timestampMs"], unique = true), Index("timestampMs")],
)
data class StepSample(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val cumulative: Long,
    val timestampMs: Long,
    val bootId: String,
    val source: String = "STEP_COUNTER",
    /** Free text such as the accounting event that this sample produced. */
    val metadata: String = "",
)

/** Single row (id = 1): the last accepted reading and the state of collection. */
@Entity(tableName = "collection_state")
data class CollectionStateEntity(
    @PrimaryKey val id: Int = 1,
    val hasBaseline: Boolean = false,
    val lastCumulative: Long = 0,
    val lastTimestampMs: Long = 0,
    val bootId: String = "",
    val trackingEnabled: Boolean = false,
    val sensorAvailable: Boolean = true,
    val lastSampleAt: Long = 0,
    val lastEvent: String = "",
    val lastError: String = "",
)

/** A goal setting that is valid from [effectiveFromEpochDay] until the next row. */
@Entity(tableName = "activity_goal")
data class ActivityGoal(
    @PrimaryKey val effectiveFromEpochDay: Long,
    val defaultSteps: Int = 10_000,
    /** Seven comma-separated values Monday..Sunday; an empty entry means "use the default". */
    val weekdayGoals: String = "",
    /** Optional lower "minimum activity" target. */
    val minimumSteps: Int? = null,
)

@Entity(tableName = "manual_correction", indices = [Index("epochDay")])
data class ManualCorrection(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val epochDay: Long,
    val delta: Long,
    val resultingAdjustment: Long,
    val note: String = "",
    val createdAt: Long,
)

@Entity(tableName = "notification_settings")
data class NotificationSettings(
    @PrimaryKey val type: String,
    val enabled: Boolean,
    val hour: Int,
    val minute: Int,
    /** Key of the last delivery (for example the epoch day), used to avoid duplicates. */
    val lastSentKey: String = "",
)

/** Single row (id = 1). */
@Entity(tableName = "app_settings")
data class AppSettings(
    @PrimaryKey val id: Int = 1,
    val distanceUnit: String = "KM",
    val weightUnit: String = "KG",
    val themeMode: String = "SYSTEM",
    val heightCm: Int = 170,
    val weightKg: Double = 70.0,
    val sourceStrategy: String = "SENSOR_ONLY",
    val preferredSource: String = "SENSOR",
    val lowThresholdSteps: Int = 5_000,
    val inactivityHours: Int = 2,
    val backupFrequency: String = "OFF",
    val backupTreeUri: String = "",
    val backupToDrive: Boolean = false,
    val backupKeep: Int = 5,
    val lastDataChange: Long = 0,
    val lastBackupAt: Long = 0,
    val onboardingDone: Boolean = false,
    /** Package names of the apps that contributed to the last Health Connect read (source attribution). */
    val healthConnectOrigins: String = "",
    val healthConnectEnabled: Boolean = false,
    /** Advanced mode: extra diagnostics such as the activity log. Off by default. */
    @ColumnInfo(defaultValue = "0") val advancedMode: Boolean = false,
)

@Entity(tableName = "calendar_account")
data class CalendarAccount(
    @PrimaryKey val id: Int = 1,
    val email: String = "",
    val calendarId: String = "primary",
    val calendarName: String = "",
    val autoSync: Boolean = false,
    val syncReminders: Boolean = false,
    val connectedAt: Long = 0,
    val needsReauth: Boolean = false,
)

/** Sync record for one calendar item: key is "day:<epochDay>" or "reminder:<type>". */
@Entity(tableName = "calendar_sync", indices = [Index("kind")])
data class CalendarSync(
    @PrimaryKey val key: String,
    val kind: String,
    val eventId: String = "",
    val contentHash: String = "",
    val status: String = STATUS_PENDING,
    val attempts: Int = 0,
    val lastAttemptAt: Long = 0,
    val lastSyncedAt: Long = 0,
    val error: String = "",
) {
    companion object {
        const val STATUS_PENDING = "PENDING"
        const val STATUS_SYNCED = "SYNCED"
        const val STATUS_FAILED = "FAILED"
        const val STATUS_REMOTE_DELETED = "REMOTE_DELETED"
    }
}

/** Calendar reminder configuration (reminders created as Google Calendar events). */
@Entity(tableName = "calendar_reminder")
data class CalendarReminder(
    @PrimaryKey val type: String,
    val enabled: Boolean,
    val hour: Int,
    val minute: Int,
    /** ISO day of week 1..7 for weekly reminders, day of month for monthly. */
    val dayValue: Int = 1,
    val title: String = "",
)

@Entity(tableName = "personal_record")
data class PersonalRecord(
    @PrimaryKey val type: String,
    val value: Long,
    /** The epoch day on which the record ended (or was set). */
    val epochDay: Long,
    val setAt: Long,
)

@Entity(tableName = "backup_metadata")
data class BackupMetadata(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val createdAt: Long,
    val destination: String,
    val name: String,
    val sizeBytes: Long = 0,
    val sha256: String = "",
    val status: String,
    val schemaVersion: Int,
    val error: String = "",
)

/**
 * One line of the advanced-mode activity log. Only written while advanced mode is on, kept for [RETENTION_DAYS] days.
 * [kind] leaves room for other event sources later; today it is always NOTIFICATION.
 */
@Entity(tableName = "app_event")
data class AppEvent(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val at: Long,
    val kind: String,
    val title: String,
    val text: String,
    /** False when Android was not allowing the app to show the notification. */
    val delivered: Boolean = true,
) {
    companion object {
        const val KIND_NOTIFICATION = "NOTIFICATION"
        const val RETENTION_DAYS = 7
        const val MAX_ROWS = 500
    }
}
