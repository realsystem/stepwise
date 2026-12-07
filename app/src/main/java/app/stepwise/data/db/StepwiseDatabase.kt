package app.stepwise.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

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
        AppEvent::class,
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
    abstract fun events(): AppEventDao

    companion object {
        const val VERSION = 2
        const val NAME = "stepwise.db"

        /**
         * Every schema change must add a migration here. Destructive migration is deliberately not enabled: a
         * missing migration fails loudly instead of deleting years of history.
         */
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `app_settings` ADD COLUMN `advancedMode` INTEGER NOT NULL DEFAULT 0")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `app_event` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `at` INTEGER NOT NULL, " +
                        "`kind` TEXT NOT NULL, `title` TEXT NOT NULL, `text` TEXT NOT NULL, `delivered` INTEGER NOT NULL)",
                )
            }
        }

        val MIGRATIONS: Array<Migration> = arrayOf(MIGRATION_1_2)

        fun build(context: Context): StepwiseDatabase =
            Room.databaseBuilder(context, StepwiseDatabase::class.java, NAME)
                .addMigrations(*MIGRATIONS)
                .build()
    }
}
