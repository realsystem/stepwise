package app.stepwise

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorManager
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.stepwise.data.AppClock
import app.stepwise.data.StepRepository
import app.stepwise.data.db.StepwiseDatabase
import app.stepwise.domain.steps.SensorSample
import app.stepwise.platform.StepSensorReader
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalDate
import java.time.ZoneId

/**
 * Tests that need a real Android runtime. They are compiled by `./gradlew assembleDebugAndroidTest` and run with
 * `./gradlew connectedDebugAndroidTest` on a device or emulator. The sensor test is skipped on devices without a
 * step counter; step counting itself must also be verified by walking with a physical phone.
 */
@RunWith(AndroidJUnit4::class)
class DeviceTests {
    private lateinit var context: Context
    private lateinit var db: StepwiseDatabase
    private val utc = ZoneId.of("UTC")
    private val clock = object : AppClock {
        var now = 1_800_000_000_000L
        override fun nowMs() = now
        override fun zone() = utc
    }

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.deleteDatabase("device-test.db")
        db = Room.databaseBuilder(context, StepwiseDatabase::class.java, "device-test.db").build()
    }

    @After
    fun tearDown() {
        db.close()
        context.deleteDatabase("device-test.db")
    }

    @Test
    fun databaseSurvivesCloseAndReopen() = runBlocking {
        val repo = StepRepository(db, clock)
        repo.recordSample(SensorSample(0, clock.now, "b", 0), utc)
        clock.now += 60_000
        repo.recordSample(SensorSample(500, clock.now, "b", 0), utc)
        db.close()
        db = Room.databaseBuilder(context, StepwiseDatabase::class.java, "device-test.db").build()
        val today = java.time.Instant.ofEpochMilli(clock.now).atZone(utc).toLocalDate()
        assertEquals(500, StepRepository(db, clock).day(today)!!.totalSteps)
    }

    @Test
    fun migrationListCoversEverySchemaVersion() {
        assertEquals(StepwiseDatabase.VERSION - 1, StepwiseDatabase.MIGRATIONS.size)
    }

    @Test
    fun stepCounterReadingIsPlausibleWhenPermissionGranted() = runBlocking {
        val reader = StepSensorReader(context, clock)
        assumeTrue("device has no step counter", reader.hasCounter())
        assumeTrue("ACTIVITY_RECOGNITION not granted to the test app", reader.hasPermission())
        val sample = reader.readOnce(15_000)
        assertNotNull(sample)
        assertTrue(sample!!.cumulative >= 0)
        assertTrue(sample.bootTimeMs <= System.currentTimeMillis())
        assertTrue(LocalDate.now().year >= 2024)
    }

    @Test
    fun sensorAvailabilityIsReported() {
        val sm = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
        val counter = sm.getDefaultSensor(Sensor.TYPE_STEP_COUNTER) != null
        assertEquals(counter, StepSensorReader(context, clock).hasCounter())
    }
}
