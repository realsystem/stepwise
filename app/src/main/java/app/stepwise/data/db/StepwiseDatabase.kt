package app.stepwise.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration

@Database(
    entities = [
        DailyActivity::class,
        StepSample::class,
        CollectionStateEntity::class,
        ActivityGoal::class,
        ManualCorrection::class,
        NotificationSettings::class,
        AppSettings::class,
        CalendarAccount::class,
        CalendarSync::class,
        CalendarReminder::class,
        PersonalRecord::class,
        BackupMetadata::class,
    ],
    version = StepwiseDatabase.VERSION,
    exportSchema = true,
)
abstract class StepwiseDatabase : RoomDatabase() {
    abstract fun daily(): DailyActivityDao
    abstract fun samples(): StepSampleDao
    abstract fun collectionState(): CollectionStateDao
    abstract fun goals(): GoalDao
    abstract fun corrections(): CorrectionDao
    abstract fun notificationSettings(): NotificationSettingsDao
    abstract fun settings(): AppSettingsDao
    abstract fun calendar(): CalendarDao
    abstract fun records(): PersonalRecordDao
    abstract fun backups(): BackupDao

    companion object {
        const val VERSION = 1
        const val NAME = "stepwise.db"

        /**
         * Every schema change must add a migration here. Destructive migration is deliberately not enabled: a
         * missing migration fails loudly instead of deleting years of history.
         */
        val MIGRATIONS: Array<Migration> = emptyArray()

        fun build(context: Context): StepwiseDatabase =
            Room.databaseBuilder(context, StepwiseDatabase::class.java, NAME)
                .addMigrations(*MIGRATIONS)
                .build()
    }
}
