package app.stepwise.data

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import app.stepwise.data.db.StepwiseDatabase
import app.stepwise.domain.SourceStrategy
import app.stepwise.domain.steps.AccountingEvent
import app.stepwise.domain.steps.SensorSample
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

class FakeClock(var now: Long, private val zone: ZoneId = ZoneId.of("UTC")) : AppClock {
    override fun nowMs() = now
    override fun zone() = zone
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class StepRepositoryTest {
    private val utc = ZoneId.of("UTC")
    private lateinit var context: Context
    private lateinit var db: StepwiseDatabase
    private lateinit var clock: FakeClock
    private lateinit var repo: StepRepository

    private fun ms(d: Int, h: Int, mi: Int = 0) =
        LocalDateTime.of(2026, 3, d, h, mi).atZone(utc).toInstant().toEpochMilli()

    private fun day(d: Int) = LocalDate.of(2026, 3, d)
    private fun sample(cum: Long, ts: Long, boot: String = "b1", bootTime: Long = 0) = SensorSample(cum, ts, boot, bootTime)

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.deleteDatabase("test.db")
        db = open()
        clock = FakeClock(ms(1, 12))
        repo = StepRepository(db, clock)
    }

    private fun open() = Room.databaseBuilder(context, StepwiseDatabase::class.java, "test.db")
        .allowMainThreadQueries().build()

    @After
    fun tearDown() {
        db.close()
        context.deleteDatabase("test.db")
    }

    @Test
    fun firstSampleStoresBaselineAndCreatesTodayRowWithZeroSteps() = runTest {
        repo.recordSample(sample(5000, ms(1, 9)), utc)
        val row = repo.day(day(1))
        assertNotNull(row)
        assertEquals(0, row!!.totalSteps)
        assertTrue(repo.collection().hasBaseline)
    }

    @Test
    fun incrementsAccumulateIntoTheDay() = runTest {
        repo.recordSample(sample(5000, ms(1, 9)), utc)
        repo.recordSample(sample(5300, ms(1, 10)), utc)
        repo.recordSample(sample(5800, ms(1, 11)), utc)
        assertEquals(800, repo.day(day(1))!!.totalSteps)
    }

    @Test
    fun duplicateSampleDoesNotDoubleCount() = runTest {
        repo.recordSample(sample(100, ms(1, 9)), utc)
        repo.recordSample(sample(400, ms(1, 10)), utc)
        repo.recordSample(sample(400, ms(1, 10)), utc)
        assertEquals(300, repo.day(day(1))!!.totalSteps)
        assertEquals(2, db.samples().count()) // the exact duplicate is stored once
    }

    @Test
    fun midnightSplitCreditsBothDaysAndMarksThemEstimated() = runTest {
        repo.recordSample(sample(0, ms(1, 23, 30)), utc)
        repo.recordSample(sample(100, ms(2, 0, 30)), utc)
        assertEquals(50, repo.day(day(1))!!.totalSteps)
        assertEquals(50, repo.day(day(2))!!.totalSteps)
        assertEquals(50, repo.day(day(2))!!.estimatedSteps)
    }

    @Test
    fun rebootDoesNotLoseOrDoubleCount() = runTest {
        repo.recordSample(sample(1000, ms(1, 9)), utc)
        repo.recordSample(sample(1500, ms(1, 10)), utc)
        repo.recordSample(sample(200, ms(1, 12), "b2", ms(1, 11)), utc)
        assertEquals(700, repo.day(day(1))!!.totalSteps)
    }

    @Test
    fun dataSurvivesProcessRestart() = runTest {
        repo.recordSample(sample(100, ms(1, 9)), utc)
        repo.recordSample(sample(900, ms(1, 10)), utc)
        db.close()
        db = open() // new database object on the same file, like a new process
        repo = StepRepository(db, clock)
        assertEquals(800, repo.day(day(1))!!.totalSteps)
        repo.recordSample(sample(1000, ms(1, 11)), utc)
        assertEquals(900, repo.day(day(1))!!.totalSteps)
    }

    @Test
    fun rejectedSampleKeepsBaseline() = runTest {
        repo.recordSample(sample(100, ms(1, 9)), utc)
        val r = repo.recordSample(sample(-5, ms(1, 10)), utc)
        assertEquals(AccountingEvent.REJECTED, r.event)
        assertEquals(100, repo.collection().lastCumulative)
    }

    @Test
    fun manualAdjustmentAddsAndIsRecordedInHistory() = runTest {
        repo.recordSample(sample(0, ms(1, 9)), utc)
        repo.recordSample(sample(1000, ms(1, 10)), utc)
        assertEquals(1500, repo.adjust(day(1), 500, "forgot phone"))
        assertEquals(1200, repo.adjust(day(1), -300))
        val history = db.corrections().forDay(day(1).toEpochDay())
        assertEquals(listOf(500L, -300L), history.map { it.delta })
        assertEquals("forgot phone", history.first().note)
    }

    @Test
    fun negativeAdjustmentCannotMakeTotalNegative() = runTest {
        repo.recordSample(sample(0, ms(1, 9)), utc)
        repo.recordSample(sample(1000, ms(1, 10)), utc)
        assertEquals(0, repo.adjust(day(1), -50_000))
        assertEquals(0, repo.day(day(1))!!.totalSteps)
    }

    @Test
    fun adjustmentSurvivesLaterSensorSteps() = runTest {
        repo.recordSample(sample(0, ms(1, 9)), utc)
        repo.recordSample(sample(1000, ms(1, 10)), utc)
        repo.adjust(day(1), 200)
        repo.recordSample(sample(1500, ms(1, 11)), utc)
        assertEquals(1700, repo.day(day(1))!!.totalSteps)
    }

    @Test
    fun setTotalMatchesRequestedValue() = runTest {
        repo.recordSample(sample(0, ms(1, 9)), utc)
        repo.recordSample(sample(1000, ms(1, 10)), utc)
        assertEquals(4000, repo.setTotal(day(1), 4000))
        assertEquals(400, repo.setTotal(day(1), 400))
    }

    @Test
    fun manualCorrectionOnDayWithoutDataCreatesManualRow() = runTest {
        assertEquals(2500, repo.adjust(day(1), 2500))
        assertEquals("MANUAL", repo.day(day(1))!!.dataSource)
    }

    @Test
    fun goalChangeAppliesFromTodayAndKeepsHistory() = runTest {
        clock.now = ms(1, 12)
        repo.recordSample(sample(0, ms(1, 9)), utc)
        repo.recordSample(sample(9000, ms(1, 10)), utc)
        assertFalse(repo.day(day(1))!!.goalReached)
        clock.now = ms(2, 12)
        repo.recordSample(sample(20000, ms(2, 10)), utc) // 11000 on a mixed split; day 2 gets steps
        repo.setGoal(day(2), 5000, List(7) { null }, null)
        assertEquals(10_000, repo.day(day(1))!!.dailyGoal) // history unchanged
        assertEquals(5000, repo.day(day(2))!!.dailyGoal)
        assertEquals(5000, repo.goalFor(day(5)))
        assertEquals(10_000, repo.goalFor(day(1)))
    }

    @Test
    fun goalIsReachedExactlyAtTheGoal() = runTest {
        repo.recordSample(sample(0, ms(1, 9)), utc)
        repo.recordSample(sample(10_000, ms(1, 10)), utc)
        assertTrue(repo.day(day(1))!!.goalReached)
    }

    @Test
    fun healthConnectTotalsDoNotAddToSensorSteps() = runTest {
        repo.recordSample(sample(0, ms(1, 9)), utc)
        repo.recordSample(sample(1000, ms(1, 10)), utc)
        repo.applyHealthConnectTotals(mapOf(day(1) to 5000L))
        assertEquals(1000, repo.day(day(1))!!.totalSteps) // sensor-only strategy
        repo.updateSettings { it.copy(sourceStrategy = SourceStrategy.HEALTH_CONNECT_ONLY.name) }
        repo.recomputeAll()
        assertEquals(5000, repo.day(day(1))!!.totalSteps)
        repo.updateSettings { it.copy(sourceStrategy = SourceStrategy.PREFERRED_WITH_FALLBACK.name) }
        repo.recomputeAll()
        assertEquals(1000, repo.day(day(1))!!.totalSteps) // preferred sensor wins, no summing
    }

    @Test
    fun healthConnectOnlyDayShowsAsHealthConnectSource() = runTest {
        repo.updateSettings { it.copy(sourceStrategy = SourceStrategy.HEALTH_CONNECT_ONLY.name) }
        repo.applyHealthConnectTotals(mapOf(day(1) to 7000L))
        assertEquals("HEALTH_CONNECT", repo.day(day(1))!!.dataSource)
    }

    @Test
    fun missingDayHasNoRowInsteadOfZero() = runTest {
        repo.recordSample(sample(0, ms(1, 9)), utc)
        repo.recordSample(sample(100, ms(1, 10)), utc)
        assertNull(repo.day(day(2)))
    }

    @Test
    fun personalRecordsFollowDailyRows() = runTest {
        repo.recordSample(sample(0, ms(1, 9)), utc)
        repo.recordSample(sample(12_000, ms(1, 10)), utc)
        val best = db.records().all().first { it.type == "BEST_DAY" }
        assertEquals(12_000, best.value)
    }

    @Test
    fun oldSamplesArePrunedButDailyRowsStay() = runTest {
        repo.recordSample(sample(0, ms(1, 9)), utc)
        repo.recordSample(sample(500, ms(1, 10)), utc)
        clock.now = LocalDateTime.of(2026, 6, 1, 0, 0).atZone(utc).toInstant().toEpochMilli()
        assertEquals(2, repo.pruneSamples(30))
        assertEquals(0, db.samples().count())
        assertEquals(500, repo.day(day(1))!!.totalSteps)
    }

    @Test
    fun deleteAllDataRemovesEverything() = runTest {
        repo.recordSample(sample(0, ms(1, 9)), utc)
        repo.recordSample(sample(500, ms(1, 10)), utc)
        repo.deleteAllData()
        assertEquals(0, db.daily().count())
        assertEquals(0, db.samples().count())
        assertFalse(repo.collection().hasBaseline)
    }
}
