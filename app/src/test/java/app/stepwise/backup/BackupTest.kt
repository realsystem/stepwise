package app.stepwise.backup

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import app.stepwise.data.Codec
import app.stepwise.data.ConflictPolicy
import app.stepwise.data.Csv
import app.stepwise.data.FakeClock
import app.stepwise.data.ImportPlanner
import app.stepwise.data.InvalidDocumentException
import app.stepwise.data.StepRepository
import app.stepwise.data.StepwiseDocument
import app.stepwise.data.db.StepwiseDatabase
import app.stepwise.domain.steps.SensorSample
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

/** In-memory store. [failOnFinalize] simulates a crash between writing the temp file and renaming it. */
class MemoryStore : BackupStore {
    override val label = "Memory"
    val files = linkedMapOf<String, ByteArray>()
    var failOnFinalize = false
    var corruptOnWrite = false
    private var counter = 0

    override fun createTemp(name: String, bytes: ByteArray): String {
        val id = "id${counter++}"
        files[id] = if (corruptOnWrite) bytes.copyOf(bytes.size / 2) else bytes
        names[id] = name
        return id
    }

    val names = mutableMapOf<String, String>()
    override fun read(id: String) = files[id] ?: throw IOException("missing")
    override fun finalize(id: String, finalName: String): String {
        if (failOnFinalize) throw IOException("simulated crash")
        names[id] = finalName
        return id
    }
    override fun delete(id: String) { files.remove(id); names.remove(id) }
    override fun list() = files.keys.map { StoredBackup(it, names[it]!!, files[it]!!.size.toLong(), 0) }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BackupTest {
    private val utc = ZoneId.of("UTC")
    private lateinit var db: StepwiseDatabase
    private lateinit var clock: FakeClock
    private lateinit var repo: StepRepository
    private lateinit var service: BackupService
    private lateinit var store: MemoryStore

    private fun ms(d: Int, h: Int) = LocalDateTime.of(2026, 3, d, h, 0).atZone(utc).toInstant().toEpochMilli()
    private fun sample(c: Long, ts: Long) = SensorSample(c, ts, "b1", 0)

    @Before
    fun setUp() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, StepwiseDatabase::class.java).allowMainThreadQueries().build()
        clock = FakeClock(ms(1, 12))
        repo = StepRepository(db, clock)
        service = BackupService(repo, db, clock, "test")
        store = MemoryStore()
        repo.recordSample(sample(0, ms(1, 9)), utc)
        repo.recordSample(sample(4000, ms(1, 10)), utc)
        repo.adjust(LocalDate.of(2026, 3, 1), 250, "note")
        repo.setGoal(LocalDate.of(2026, 3, 1), 8000, List(7) { null }, null)
    }

    @After
    fun tearDown() = db.close()

    @Test
    fun backupIsCreatedValidatedAndRecorded() = runTest {
        val result = service.create(store, keep = 5)
        assertTrue(BackupNames.isBackup(result.name))
        assertEquals(1, store.list().size)
        val meta = db.backups().latest(1).single()
        assertEquals("OK", meta.status)
        assertEquals(result.sha256, meta.sha256)
        assertTrue(repo.settings().lastBackupAt > 0)
    }

    @Test
    fun restoreReplacesAllDataWithTheBackupContent() = runTest {
        service.create(store, 5)
        val backup = service.listBackups(store).single()
        repo.adjust(LocalDate.of(2026, 3, 1), 9999, "later change")
        repo.deleteAllData()
        assertEquals(0, db.daily().count())
        val n = service.restore(store, backup)
        assertEquals(1, n)
        assertEquals(4250, repo.day(LocalDate.of(2026, 3, 1))!!.totalSteps)
        assertEquals(1, db.corrections().all().size)
        assertEquals(8000, repo.goalFor(LocalDate.of(2026, 3, 5)))
    }

    @Test
    fun restoreRestoresAdjustmentHistory() = runTest {
        service.create(store, 5)
        repo.deleteAllData()
        service.restore(store, service.listBackups(store).single())
        val c = db.corrections().all().single()
        assertEquals(250, c.delta)
        assertEquals("note", c.note)
    }

    @Test
    fun interruptedBackupLeavesNoValidBackupAndNoTempFile() = runTest {
        store.failOnFinalize = true
        assertThrows(IOException::class.java) { kotlinx.coroutines.runBlocking { service.create(store, 5) } }
        assertTrue(service.listBackups(store).isEmpty())
        assertTrue(store.files.isEmpty()) // the temp file was removed
        assertEquals("FAILED", db.backups().latest(1).single().status)
    }

    @Test
    fun truncatedWriteIsDetectedBeforeItBecomesABackup() = runTest {
        store.corruptOnWrite = true
        assertThrows(IOException::class.java) { kotlinx.coroutines.runBlocking { service.create(store, 5) } }
        assertTrue(service.listBackups(store).isEmpty())
    }

    @Test
    fun oldBackupsArePrunedKeepingTheNewest() = runTest {
        repeat(4) { i ->
            clock.now = ms(2 + i, 8)
            service.create(store, keep = 2)
        }
        val names = service.listBackups(store).map { it.name }
        assertEquals(2, names.size)
        assertTrue(names[0] > names[1]) // newest first
        assertTrue(names[0].contains("20260305"))
    }

    @Test
    fun leftoverTempFilesAreCleanedOnNextBackup() = runTest {
        store.createTemp("stepwise-20260101-000000.tmp", byteArrayOf(1, 2, 3))
        service.create(store, 5)
        assertFalse(store.list().any { BackupNames.isTemp(it.name) })
    }

    @Test
    fun corruptedBackupCannotBeRestored() = runTest {
        service.create(store, 5)
        val b = service.listBackups(store).single()
        val bytes = store.files[b.id]!!
        store.files[b.id] = bytes.copyOf(bytes.size - 20)
        assertThrows(InvalidDocumentException::class.java) { service.inspect(store, b) }
    }

    @Test
    fun editedBackupFailsTheChecksum() = runTest {
        service.create(store, 5)
        val b = service.listBackups(store).single()
        val text = String(store.files[b.id]!!, Charsets.UTF_8).replace("4250", "9250")
        store.files[b.id] = text.toByteArray()
        val e = assertThrows(InvalidDocumentException::class.java) { service.inspect(store, b) }
        assertTrue(e.message!!.contains("checksum"))
    }

    // ----- codec -----
    @Test
    fun invalidJsonIsRejectedWithAMessage() {
        assertThrows(InvalidDocumentException::class.java) { Codec.decode("not json at all") }
        assertThrows(InvalidDocumentException::class.java) { Codec.decode("""{"foo":1}""") }
        assertThrows(InvalidDocumentException::class.java) { Codec.decode("") }
    }

    private fun doc(version: Int, payload: String, format: String = StepwiseDocument.FORMAT) =
        Codec.json.encodeToString(
            StepwiseDocument.serializer(),
            StepwiseDocument(format = format, schemaVersion = version, exportedAt = 1, sha256 = Codec.sha256(payload), payload = payload),
        )

    @Test
    fun newerSchemaVersionIsRejectedClearly() {
        val e = assertThrows(InvalidDocumentException::class.java) { Codec.decode(doc(99, """{"days":[]}""")) }
        assertTrue(e.message!!.contains("newer"))
    }

    @Test
    fun unknownFormatIsRejected() {
        assertThrows(InvalidDocumentException::class.java) { Codec.decode(doc(1, """{"days":[]}""", format = "other")) }
    }

    @Test
    fun olderPayloadWithMissingFieldsGetsDefaults() {
        // A version-1 payload written before optional fields existed still loads: missing values use defaults.
        val p = Codec.decode(doc(1, """{"days":[{"date":"2026-03-01","totalSteps":1234}]}"""))
        val d = p.days.single()
        assertEquals(1234, d.totalSteps)
        assertEquals(10_000, d.dailyGoal)
        assertEquals("SENSOR", d.dataSource)
    }

    @Test
    fun unrealisticOrInvalidValuesAreRejected() {
        assertThrows(InvalidDocumentException::class.java) { Codec.decode(doc(1, """{"days":[{"date":"2026-03-01","totalSteps":-5}]}""")) }
        assertThrows(InvalidDocumentException::class.java) { Codec.decode(doc(1, """{"days":[{"date":"2026-13-45","totalSteps":5}]}""")) }
        assertThrows(InvalidDocumentException::class.java) { Codec.decode(doc(1, """{"days":[{"date":"2026-03-01","totalSteps":9999999}]}""")) }
    }

    // ----- export and import -----
    @Test
    fun csvExportContainsAllRequiredColumns() = runTest {
        val csv = Csv.export(repo.allDays())
        val lines = csv.trim().lines()
        assertEquals("Date,Steps,Distance_km,Active_minutes,Goal,Goal_completed,Manual_adjustment,Data_source", lines[0])
        val f = lines[1].split(',')
        assertEquals("2026-03-01", f[0])
        assertEquals("4250", f[1])
        assertEquals("250", f[6])
        assertEquals("SENSOR", f[7])
    }

    @Test
    fun csvRoundTripKeepsTotals() = runTest {
        val csv = Csv.export(repo.allDays())
        val parsed = Csv.parse(csv)
        assertTrue(parsed.errors.isEmpty())
        assertEquals(4250, parsed.days.single().totalSteps)
    }

    @Test
    fun csvWithBadLinesReportsThemAndKeepsTheGoodOnes() {
        val r = Csv.parse("Date,Steps\n2026-03-01,100\nbad,5\n2026-03-02,-4\n2026-03-03,abc\n2026-03-04,250\n")
        assertEquals(listOf("2026-03-01", "2026-03-04"), r.days.map { it.date })
        assertEquals(3, r.errors.size)
        assertTrue(r.errors[0].contains("Line 3"))
    }

    @Test
    fun csvMissingHeaderColumnsIsAnError() {
        assertTrue(Csv.parse("foo,bar\n1,2").errors.isNotEmpty())
        assertTrue(Csv.parse("").errors.isNotEmpty())
    }

    @Test
    fun importPreviewSeparatesNewIdenticalAndConflicting() = runTest {
        val incoming = Csv.parse("Date,Steps\n2026-03-01,4250\n2026-03-02,100\n2026-03-01,4250\n").days +
            Csv.parse("Date,Steps\n2026-03-05,777\n").days
        val preview = ImportPlanner.plan(repo.allDays(), incoming)
        assertEquals(2, preview.newDays.size) // 03-02 and 03-05
        assertEquals(1, preview.identical.size) // 03-01 matches
        assertTrue(preview.errors.any { it.contains("duplicate") })
        val conflicting = ImportPlanner.plan(repo.allDays(), Csv.parse("Date,Steps\n2026-03-01,1\n").days)
        assertEquals(1, conflicting.conflicts.size)
    }

    @Test
    fun importKeepsExistingDaysByDefaultAndOverwritesOnRequest() = runTest {
        val preview = ImportPlanner.plan(repo.allDays(), Csv.parse("Date,Steps\n2026-03-01,1\n2026-03-09,500\n").days)
        assertEquals(1, repo.importDays(preview, ConflictPolicy.KEEP_EXISTING))
        assertEquals(4250, repo.day(LocalDate.of(2026, 3, 1))!!.totalSteps)
        assertEquals(500, repo.day(LocalDate.of(2026, 3, 9))!!.totalSteps)
        assertEquals(1, repo.importDays(preview.copy(newDays = emptyList()), ConflictPolicy.OVERWRITE))
        assertEquals(1, repo.day(LocalDate.of(2026, 3, 1))!!.totalSteps)
    }

    @Test
    fun jsonExportRoundTripPreservesDaysAndSettings() = runTest {
        val text = Codec.encode(repo.exportPayload(), clock.nowMs())
        val back = Codec.decode(text)
        assertEquals(1, back.days.size)
        assertEquals(StepwiseDocument.SCHEMA_VERSION, Codec.json.decodeFromString(StepwiseDocument.serializer(), text).schemaVersion)
        assertEquals(clock.nowMs(), Codec.json.decodeFromString(StepwiseDocument.serializer(), text).exportedAt)
        assertEquals("KM", back.settings!!.distanceUnit)
    }

    @Test
    fun duplicateDaysInsideARestoreAreMerged() = runTest {
        val payload = repo.exportPayload()
        val doubled = payload.copy(days = payload.days + payload.days)
        repo.deleteAllData()
        repo.restore(doubled, replace = true)
        assertEquals(1, db.daily().count())
    }

    @Test
    fun mergeRestoreOnlyAddsMissingDays() = runTest {
        val payload = repo.exportPayload()
        repo.adjust(LocalDate.of(2026, 3, 1), 100)
        val added = repo.restore(payload, replace = false)
        assertEquals(0, added)
        assertEquals(4350, repo.day(LocalDate.of(2026, 3, 1))!!.totalSteps)
    }
}
