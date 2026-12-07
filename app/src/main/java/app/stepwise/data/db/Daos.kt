package app.stepwise.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

@Dao
interface DailyActivityDao {
    @Upsert
    suspend fun upsert(row: DailyActivity)

    @Upsert
    suspend fun upsertAll(rows: List<DailyActivity>)

    @Query("SELECT * FROM daily_activity WHERE epochDay = :day")
    suspend fun get(day: Long): DailyActivity?

    @Query("SELECT * FROM daily_activity WHERE epochDay = :day")
    fun observe(day: Long): Flow<DailyActivity?>

    @Query("SELECT * FROM daily_activity WHERE epochDay BETWEEN :from AND :to ORDER BY epochDay")
    suspend fun range(from: Long, to: Long): List<DailyActivity>

    @Query("SELECT * FROM daily_activity WHERE epochDay BETWEEN :from AND :to ORDER BY epochDay")
    fun observeRange(from: Long, to: Long): Flow<List<DailyActivity>>

    @Query("SELECT * FROM daily_activity ORDER BY epochDay")
    suspend fun all(): List<DailyActivity>

    @Query("SELECT * FROM daily_activity ORDER BY epochDay")
    fun observeAll(): Flow<List<DailyActivity>>

    @Query("SELECT COUNT(*) FROM daily_activity")
    suspend fun count(): Int

    @Query("SELECT MIN(epochDay) FROM daily_activity")
    suspend fun firstDay(): Long?

    @Query("DELETE FROM daily_activity")
    suspend fun deleteAll()
}

@Dao
interface StepSampleDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(sample: StepSample): Long

    @Query("SELECT * FROM step_sample ORDER BY timestampMs DESC LIMIT :limit")
    suspend fun latest(limit: Int): List<StepSample>

    @Query("SELECT COUNT(*) FROM step_sample")
    suspend fun count(): Int

    @Query("SELECT * FROM step_sample WHERE timestampMs <= :ts ORDER BY timestampMs DESC LIMIT 1")
    suspend fun latestAtOrBefore(ts: Long): StepSample?

    @Query("DELETE FROM step_sample WHERE timestampMs < :before")
    suspend fun deleteOlderThan(before: Long): Int

    @Query("DELETE FROM step_sample")
    suspend fun deleteAll()
}

@Dao
interface CollectionStateDao {
    @Upsert
    suspend fun upsert(state: CollectionStateEntity)

    @Query("SELECT * FROM collection_state WHERE id = 1")
    suspend fun get(): CollectionStateEntity?

    @Query("SELECT * FROM collection_state WHERE id = 1")
    fun observe(): Flow<CollectionStateEntity?>

    @Query("DELETE FROM collection_state")
    suspend fun deleteAll()
}

@Dao
interface GoalDao {
    @Upsert
    suspend fun upsert(goal: ActivityGoal)

    @Query("SELECT * FROM activity_goal ORDER BY effectiveFromEpochDay")
    suspend fun all(): List<ActivityGoal>

    @Query("SELECT * FROM activity_goal ORDER BY effectiveFromEpochDay")
    fun observeAll(): Flow<List<ActivityGoal>>

    @Query("SELECT * FROM activity_goal WHERE effectiveFromEpochDay <= :day ORDER BY effectiveFromEpochDay DESC LIMIT 1")
    suspend fun forDay(day: Long): ActivityGoal?

    @Query("DELETE FROM activity_goal")
    suspend fun deleteAll()
}

@Dao
interface CorrectionDao {
    @Insert
    suspend fun insert(c: ManualCorrection): Long

    @Query("SELECT * FROM manual_correction ORDER BY createdAt DESC, id DESC")
    fun observeAll(): Flow<List<ManualCorrection>>

    @Query("SELECT * FROM manual_correction ORDER BY id")
    suspend fun all(): List<ManualCorrection>

    @Query("SELECT * FROM manual_correction WHERE epochDay = :day ORDER BY id")
    suspend fun forDay(day: Long): List<ManualCorrection>

    @Query("DELETE FROM manual_correction")
    suspend fun deleteAll()
}

@Dao
interface NotificationSettingsDao {
    @Upsert
    suspend fun upsert(s: NotificationSettings)

    @Upsert
    suspend fun upsertAll(s: List<NotificationSettings>)

    @Query("SELECT * FROM notification_settings")
    suspend fun all(): List<NotificationSettings>

    @Query("SELECT * FROM notification_settings")
    fun observeAll(): Flow<List<NotificationSettings>>

    @Query("SELECT * FROM notification_settings WHERE type = :type")
    suspend fun get(type: String): NotificationSettings?

    @Query("UPDATE notification_settings SET lastSentKey = :key WHERE type = :type")
    suspend fun markSent(type: String, key: String)

    @Query("DELETE FROM notification_settings")
    suspend fun deleteAll()
}

@Dao
interface AppSettingsDao {
    @Upsert
    suspend fun upsert(s: AppSettings)

    @Query("SELECT * FROM app_settings WHERE id = 1")
    suspend fun get(): AppSettings?

    @Query("SELECT * FROM app_settings WHERE id = 1")
    fun observe(): Flow<AppSettings?>

    @Query("DELETE FROM app_settings")
    suspend fun deleteAll()
}

@Dao
interface CalendarDao {
    @Upsert
    suspend fun upsertAccount(a: CalendarAccount)

    @Query("SELECT * FROM calendar_account WHERE id = 1")
    suspend fun account(): CalendarAccount?

    @Query("SELECT * FROM calendar_account WHERE id = 1")
    fun observeAccount(): Flow<CalendarAccount?>

    @Query("DELETE FROM calendar_account")
    suspend fun deleteAccount()

    @Upsert
    suspend fun upsertSync(s: CalendarSync)

    @Query("SELECT * FROM calendar_sync WHERE key = :key")
    suspend fun sync(key: String): CalendarSync?

    @Query("SELECT * FROM calendar_sync WHERE kind = :kind")
    suspend fun syncsOfKind(kind: String): List<CalendarSync>

    @Query("SELECT * FROM calendar_sync ORDER BY lastAttemptAt DESC")
    fun observeSyncs(): Flow<List<CalendarSync>>

    @Query("DELETE FROM calendar_sync")
    suspend fun deleteSyncs()

    @Upsert
    suspend fun upsertReminder(r: CalendarReminder)

    @Query("SELECT * FROM calendar_reminder")
    suspend fun reminders(): List<CalendarReminder>

    @Query("SELECT * FROM calendar_reminder")
    fun observeReminders(): Flow<List<CalendarReminder>>

    @Query("DELETE FROM calendar_reminder")
    suspend fun deleteReminders()
}

@Dao
interface PersonalRecordDao {
    @Upsert
    suspend fun upsertAll(r: List<PersonalRecord>)

    @Query("SELECT * FROM personal_record")
    suspend fun all(): List<PersonalRecord>

    @Query("SELECT * FROM personal_record")
    fun observeAll(): Flow<List<PersonalRecord>>

    @Query("DELETE FROM personal_record")
    suspend fun deleteAll()
}

@Dao
interface BackupDao {
    @Insert
    suspend fun insert(b: BackupMetadata): Long

    @Query("SELECT * FROM backup_metadata ORDER BY createdAt DESC LIMIT :limit")
    fun observeLatest(limit: Int): Flow<List<BackupMetadata>>

    @Query("SELECT * FROM backup_metadata ORDER BY createdAt DESC LIMIT :limit")
    suspend fun latest(limit: Int): List<BackupMetadata>

    @Query("DELETE FROM backup_metadata WHERE id = :id")
    suspend fun delete(id: Long)

    @Query("DELETE FROM backup_metadata")
    suspend fun deleteAll()
}

@Dao
interface AppEventDao {
    @Insert
    suspend fun insert(e: AppEvent)

    @Query("SELECT * FROM app_event ORDER BY at DESC, id DESC")
    fun observeAll(): Flow<List<AppEvent>>

    @Query("DELETE FROM app_event WHERE at < :before")
    suspend fun deleteOlderThan(before: Long)

    @Query("DELETE FROM app_event WHERE id NOT IN (SELECT id FROM app_event ORDER BY at DESC, id DESC LIMIT :keep)")
    suspend fun trimTo(keep: Int)

    @Query("DELETE FROM app_event")
    suspend fun deleteAll()
}
