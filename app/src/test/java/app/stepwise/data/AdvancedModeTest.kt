package app.stepwise.data

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import app.stepwise.data.db.AppEvent
import app.stepwise.data.db.StepwiseDatabase
import app.stepwise.domain.NotificationContent
import app.stepwise.domain.NotificationType
import app.stepwise.platform.Notifier
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AdvancedModeTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val day = 86_400_000L

    private fun newDb() = Room.inMemoryDatabaseBuilder(context, StepwiseDatabase::class.java).allowMainThreadQueries().build()

    @Test fun advancedModeIsOffByDefault() = runTest {
        val db = newDb()
        assertFalse(StepRepository(db, FakeClock(0)).settings().advancedMode)
        db.close()
    }

    @Test fun nothingIsRecordedWhileAdvancedModeIsOff() = runTest {
        val db = newDb(); val clock = FakeClock(10 * day); val repo = StepRepository(db, clock)
        Notifier(context, repo, db, clock).postOnce(NotificationType.SENSOR_WARNING, "k", NotificationContent("Step counting needs attention", "x"))
        assertTrue(db.events().observeAll().first().isEmpty())
        db.close()
    }

    @Test fun notificationsAreRecordedWhenOnAndOnlyAWeekIsKept() = runTest {
        val db = newDb(); val clock = FakeClock(10 * day); val repo = StepRepository(db, clock)
        repo.updateSettings { it.copy(advancedMode = true) }
        val notifier = Notifier(context, repo, db, clock)
        notifier.postOnce(NotificationType.SENSOR_WARNING, "a", NotificationContent("Step counting needs attention", "No sensor reading for 4 h."))
        clock.now = 17 * day + 1 // eight days after the first one
        notifier.postOnce(NotificationType.EVENING_SUMMARY, "b", NotificationContent("Evening summary", "8,000 steps"))
        val log = db.events().observeAll().first()
        assertEquals(listOf("Evening summary"), log.map { it.title })
        assertEquals(AppEvent.KIND_NOTIFICATION, log.single().kind)
        db.close()
    }

    @Test fun logIsCappedAtMaxRows() = runTest {
        val db = newDb()
        repeat(AppEvent.MAX_ROWS + 20) { db.events().insert(AppEvent(at = it.toLong(), kind = "N", title = "t$it", text = "")) }
        db.events().trimTo(AppEvent.MAX_ROWS)
        val all = db.events().observeAll().first()
        assertEquals(AppEvent.MAX_ROWS, all.size)
        assertEquals("t${AppEvent.MAX_ROWS + 19}", all.first().title)
        db.close()
    }

    /** Builds a real version-1 database from the exported schema and upgrades it, as the phone does on update. */
    @Test fun upgradeFromVersion1KeepsDataAndAddsTheNewParts() = runTest {
        val schema = JSONObject(File("schemas/${StepwiseDatabase::class.java.name}/1.json").readText()).getJSONObject("database")
        val file = context.getDatabasePath("upgrade-test.db").also { it.parentFile?.mkdirs(); it.delete() }
        val raw = android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(file, null)
        val entities = schema.getJSONArray("entities")
        for (i in 0 until entities.length()) {
            val e = entities.getJSONObject(i)
            raw.execSQL(e.getString("createSql").replace("\${TABLE_NAME}", e.getString("tableName")))
            val idx = e.optJSONArray("indices")
            if (idx != null) for (j in 0 until idx.length()) raw.execSQL(idx.getJSONObject(j).getString("createSql").replace("\${TABLE_NAME}", e.getString("tableName")))
        }
        val setup = schema.getJSONArray("setupQueries")
        for (i in 0 until setup.length()) raw.execSQL(setup.getString(i))
        raw.execSQL(
            "INSERT INTO app_settings (id, distanceUnit, weightUnit, themeMode, heightCm, weightKg, sourceStrategy, preferredSource, " +
                "lowThresholdSteps, inactivityHours, backupFrequency, backupTreeUri, backupToDrive, backupKeep, lastDataChange, " +
                "lastBackupAt, onboardingDone, healthConnectOrigins, healthConnectEnabled) " +
                "VALUES (1, 'KM', 'KG', 'SYSTEM', 181, 70.0, 'SENSOR_ONLY', 'SENSOR', 5000, 2, 'OFF', '', 0, 5, 0, 0, 1, '', 0)",
        )
        raw.execSQL("INSERT INTO calendar_account (id, email, calendarId, calendarName, autoSync, syncReminders, connectedAt, needsReauth) VALUES (1, 'me@gmail.com', 'primary', 'Main', 1, 1, 0, 0)")
        raw.execSQL("INSERT INTO calendar_sync (`key`, kind, eventId, contentHash, status, attempts, lastAttemptAt, lastSyncedAt, error) VALUES ('day:1', 'day', 'stpd20260101', 'h', 'SYNCED', 0, 0, 0, '')")
        raw.version = 1
        raw.close()

        val db = Room.databaseBuilder(context, StepwiseDatabase::class.java, "upgrade-test.db")
            .addMigrations(*StepwiseDatabase.MIGRATIONS).allowMainThreadQueries().build()
        val s = db.settings().get()!!
        assertEquals(181, s.heightCm)
        assertFalse(s.advancedMode)
        // Calendar sync moved to the phone's Calendar Provider: the old Google connection and event ids are dropped.
        assertNull(db.calendar().account())
        assertNull(db.calendar().sync("day:1"))
        db.events().insert(AppEvent(at = 1, kind = "N", title = "t", text = "x"))
        assertEquals(1, db.events().observeAll().first().size)
        db.close()
    }
}
