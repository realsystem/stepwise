package app.stepwise.calendar

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import app.stepwise.data.FakeClock
import app.stepwise.data.db.CalendarAccount
import app.stepwise.data.db.CalendarReminder
import app.stepwise.data.db.CalendarSync
import app.stepwise.data.db.DailyActivity
import app.stepwise.data.db.PersonalRecord
import app.stepwise.data.db.StepwiseDatabase
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

private class FakeTokens(var token: String? = "token-1", var refreshed: String? = "token-2") : TokenProvider {
    var calls = 0
    var forced = 0
    override suspend fun accessToken(forceRefresh: Boolean): String? {
        calls++
        if (forceRefresh) { forced++; return refreshed }
        return token
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CalendarSyncTest {
    private lateinit var db: StepwiseDatabase
    private lateinit var server: MockWebServer
    private lateinit var tokens: FakeTokens
    private lateinit var engine: CalendarSyncEngine
    private val utc = ZoneId.of("UTC")
    private val day = LocalDate.of(2026, 3, 1)
    private val clock = FakeClock(LocalDateTime.of(2026, 3, 1, 20, 0).atZone(utc).toInstant().toEpochMilli())

    private fun row(date: LocalDate, steps: Long, goal: Int = 10_000) = DailyActivity(
        epochDay = date.toEpochDay(), totalSteps = steps, dailyGoal = goal, goalReached = steps >= goal,
        distanceMeters = steps * 0.7, activeMinutes = (steps / 100).toInt(), sensorTracked = true,
    )

    @Before
    fun setUp() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, StepwiseDatabase::class.java).allowMainThreadQueries().build()
        server = MockWebServer().also { it.start() }
        tokens = FakeTokens()
        engine = newEngine()
        db.calendar().upsertAccount(CalendarAccount(email = "me@example.com", calendarId = "primary", autoSync = true, syncReminders = true))
    }

    private fun newEngine() = CalendarSyncEngine(
        db, clock, CalendarApi(OkHttpClient(), server.url("/calendar/v3").toString().trimEnd('/')), tokens,
    )

    @After
    fun tearDown() {
        db.close()
        server.close()
    }

    private fun ok(body: String = """{"status":"confirmed"}""") = MockResponse.Builder().code(200).body(body).build()
    private fun code(c: Int, body: String = "{}") = MockResponse.Builder().code(c).body(body).build()

    // ----- event content -----
    @Test
    fun eventTitleAndDescriptionContainTheRequestedFields() {
        val r = row(day, 8426)
        val e = EventBuilder.dayEvent(r, listOf(PersonalRecord("BEST_DAY", 8426, day.toEpochDay(), 0)), useMiles = false)
        assertEquals("Walking - 8,426 steps", e["summary"]!!.jsonPrimitive.content)
        val d = e["description"]!!.jsonPrimitive.content
        assertTrue(d.contains("Total steps: 8,426"))
        assertTrue(d.contains("Distance (estimate): 5.90 km"))
        assertTrue(d.contains("Goal: 10,000 steps (84% complete)"))
        assertTrue(d.contains("Active minutes (estimate): 84"))
        assertTrue(d.contains("Personal record"))
        assertEquals("2026-03-01", e["start"]!!.jsonObject["date"]!!.jsonPrimitive.content)
        assertEquals("2026-03-02", e["end"]!!.jsonObject["date"]!!.jsonPrimitive.content) // all-day: end is exclusive
    }

    @Test
    fun eventIdIsDeterministicAndUsesOnlyBase32HexCharacters() {
        val id = EventBuilder.dayEventId(day)
        assertEquals(id, EventBuilder.dayEventId(day))
        assertTrue(id.matches(Regex("[a-v0-9]{5,1024}")))
        assertTrue(EventBuilder.reminderEventId("DAILY_ACTIVITY").matches(Regex("[a-v0-9]{5,1024}")))
        assertNotEquals(id, EventBuilder.dayEventId(day.plusDays(1)))
    }

    @Test
    fun milesAreUsedWhenSelected() {
        val d = EventBuilder.description(row(day, 10_000), emptyList(), useMiles = true)
        assertTrue(d.contains("mi"))
    }

    // ----- creation, update, duplicates -----
    @Test
    fun newDayIsInsertedOnceWithTheStoredEventId() = runTest {
        db.daily().upsert(row(day, 8000))
        server.enqueue(ok())
        val out = engine.syncDays()
        assertEquals(SyncOutcome.Done(1, 0, 0), out)
        val req = server.takeRequest()
        assertEquals("POST", req.method)
        assertEquals("Bearer token-1", req.headers["Authorization"])
        val rec = db.calendar().sync("day:${day.toEpochDay()}")!!
        assertEquals(CalendarSync.STATUS_SYNCED, rec.status)
        assertEquals(EventBuilder.dayEventId(day), rec.eventId)
    }

    @Test
    fun secondSyncWithUnchangedDataSendsNothing() = runTest {
        db.daily().upsert(row(day, 8000))
        server.enqueue(ok())
        engine.syncDays()
        server.takeRequest()
        val out = engine.syncDays()
        assertEquals(SyncOutcome.Done(0, 1, 0), out)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun changedStepsUpdateTheExistingEventInsteadOfCreatingAnother() = runTest {
        db.daily().upsert(row(day, 8000))
        server.enqueue(ok())
        engine.syncDays(); server.takeRequest()
        db.daily().upsert(row(day, 9500))
        server.enqueue(ok())
        engine.syncDays()
        val req = server.takeRequest()
        assertEquals("PATCH", req.method)
        assertTrue(req.url.encodedPath.endsWith(EventBuilder.dayEventId(day)))
    }

    @Test
    fun noDuplicateAfterRestartWhenTheLocalRecordWasLost() = runTest {
        // First run created the event but the app died before saving the record. A new engine (restart) inserts
        // again, Google answers 409 because the deterministic id exists, and the engine overwrites it.
        db.daily().upsert(row(day, 8000))
        server.enqueue(code(409, """{"error":{"message":"The requested identifier already exists."}}"""))
        server.enqueue(ok())
        val restarted = newEngine()
        val out = restarted.syncDays()
        assertEquals(SyncOutcome.Done(1, 0, 0), out)
        assertEquals("POST", server.takeRequest().method)
        val second = server.takeRequest()
        assertEquals("PUT", second.method)
        assertEquals(2, server.requestCount)
    }

    @Test
    fun noDuplicateAfterNetworkFailureAndRetry() = runTest {
        db.daily().upsert(row(day, 8000))
        server.enqueue(code(503))
        val first = engine.syncDays()
        assertTrue(first is SyncOutcome.Retry)
        assertEquals(CalendarSync.STATUS_PENDING, db.calendar().sync("day:${day.toEpochDay()}")!!.status)
        server.enqueue(ok())
        assertEquals(SyncOutcome.Done(1, 0, 0), engine.syncDays())
        // Both attempts used the same deterministic id.
        assertEquals(2, server.requestCount)
        assertEquals(1, db.calendar().syncsOfKind("day").size)
    }

    // ----- retry, backoff, rate limits -----
    @Test
    fun serverErrorAsksForRetryAndKeepsTheDayPending() = runTest {
        db.daily().upsert(row(day, 8000))
        server.enqueue(code(500))
        val out = engine.syncDays()
        assertTrue(out is SyncOutcome.Retry)
        assertEquals(1, db.calendar().sync("day:${day.toEpochDay()}")!!.attempts)
    }

    @Test
    fun rateLimitIsTreatedAsTemporary() = runTest {
        db.daily().upsert(row(day, 8000))
        server.enqueue(code(403, """{"error":{"errors":[{"reason":"rateLimitExceeded"}],"message":"Rate Limit Exceeded"}}"""))
        assertTrue(engine.syncDays() is SyncOutcome.Retry)
    }

    @Test
    fun permanentErrorMarksFailedAndIsNotRetriedForTheSameContent() = runTest {
        db.daily().upsert(row(day, 8000))
        server.enqueue(code(400, """{"error":{"message":"Bad request"}}"""))
        engine.syncDays()
        assertEquals(CalendarSync.STATUS_FAILED, db.calendar().sync("day:${day.toEpochDay()}")!!.status)
        val before = server.requestCount
        engine.syncDays()
        assertEquals(before, server.requestCount)
    }

    // ----- tokens and account -----
    @Test
    fun expiredTokenIsRefreshedOnceAndTheCallRepeated() = runTest {
        db.daily().upsert(row(day, 8000))
        server.enqueue(code(401))
        server.enqueue(ok())
        val out = engine.syncDays()
        assertEquals(SyncOutcome.Done(1, 0, 0), out)
        assertEquals(1, tokens.forced)
        assertEquals("Bearer token-1", server.takeRequest().headers["Authorization"])
        assertEquals("Bearer token-2", server.takeRequest().headers["Authorization"])
    }

    @Test
    fun tokenThatCannotBeRefreshedMarksTheAccountForReauthorization() = runTest {
        db.daily().upsert(row(day, 8000))
        tokens.refreshed = null
        server.enqueue(code(401))
        assertEquals(SyncOutcome.NeedsReauth, engine.syncDays())
        assertTrue(db.calendar().account()!!.needsReauth)
        // Further syncs do nothing until the user reconnects.
        assertEquals(SyncOutcome.NeedsReauth, engine.syncDays())
        assertEquals(1, server.requestCount)
    }

    @Test
    fun noTokenAtAllMeansReauthorization() = runTest {
        db.daily().upsert(row(day, 8000))
        tokens.token = null
        assertEquals(SyncOutcome.NeedsReauth, engine.syncDays())
        assertEquals(0, server.requestCount)
    }

    @Test
    fun disconnectedAccountDoesNothing() = runTest {
        db.calendar().deleteAccount()
        db.daily().upsert(row(day, 8000))
        assertEquals(SyncOutcome.NotConnected, engine.syncDays())
        assertEquals(SyncOutcome.NotConnected, engine.syncReminders())
        assertEquals(0, server.requestCount)
    }

    @Test
    fun disconnectRemovesLocalSyncStateButNotTheDailyData() = runTest {
        db.daily().upsert(row(day, 8000))
        server.enqueue(ok())
        engine.syncDays()
        engine.disconnect()
        assertEquals(null, db.calendar().account())
        assertTrue(db.calendar().syncsOfKind("day").isEmpty())
        assertEquals(1, db.daily().count())
    }

    // ----- remote deletion -----
    @Test
    fun eventDeletedInGoogleCalendarIsDetectedAndNotRecreatedAutomatically() = runTest {
        db.daily().upsert(row(day, 8000))
        server.enqueue(ok()); engine.syncDays(); server.takeRequest()
        db.daily().upsert(row(day, 9000))
        server.enqueue(code(404))
        val out = engine.syncDays()
        assertEquals(SyncOutcome.Done(0, 0, 1), out)
        assertEquals(CalendarSync.STATUS_REMOTE_DELETED, db.calendar().sync("day:${day.toEpochDay()}")!!.status)
        server.takeRequest()
        // Next automatic run leaves it alone.
        engine.syncDays()
        assertEquals(2, server.requestCount)
    }

    @Test
    fun cancelledEventCountsAsDeleted() = runTest {
        db.daily().upsert(row(day, 8000))
        server.enqueue(ok()); engine.syncDays()
        db.daily().upsert(row(day, 9000))
        server.enqueue(ok("""{"status":"cancelled"}"""))
        assertEquals(SyncOutcome.Done(0, 0, 1), engine.syncDays())
    }

    @Test
    fun userCanRestoreDeletedEvents() = runTest {
        db.daily().upsert(row(day, 8000))
        server.enqueue(ok()); engine.syncDays()
        db.daily().upsert(row(day, 9000))
        server.enqueue(code(404)); engine.syncDays()
        server.enqueue(ok())
        val out = engine.syncDays(restoreDeleted = true)
        assertEquals(SyncOutcome.Done(1, 0, 0), out)
        assertEquals(CalendarSync.STATUS_SYNCED, db.calendar().sync("day:${day.toEpochDay()}")!!.status)
    }

    // ----- history and limits -----
    @Test
    fun historySyncCoversOldDaysAndBatchesLargeBacklogs() = runTest {
        clock.now = LocalDateTime.of(2026, 3, 1, 20, 0).atZone(utc).toInstant().toEpochMilli()
        (0 until 5).forEach { db.daily().upsert(row(day.minusDays(30L + it), 5000)) }
        // Without allHistory, days older than 14 days are skipped.
        assertEquals(SyncOutcome.Done(0, 0, 0), engine.syncDays())
        repeat(3) { server.enqueue(ok()) }
        val out = engine.syncDays(maxItems = 3, allHistory = true)
        assertTrue(out is SyncOutcome.Retry)
        assertEquals(3, db.calendar().syncsOfKind("day").count { it.status == CalendarSync.STATUS_SYNCED })
    }

    // ----- reminders -----
    @Test
    fun enabledReminderIsCreatedAsRecurringEvent() = runTest {
        db.calendar().upsertReminder(CalendarReminder(ReminderTypes.WEEKLY_REPORT, true, 19, 0, dayValue = 7))
        server.enqueue(ok())
        val out = engine.syncReminders()
        assertEquals(SyncOutcome.Done(1, 0, 0), out)
        val body = server.takeRequest().body!!.utf8()
        assertTrue(body.contains("RRULE:FREQ=WEEKLY;BYDAY=SU"))
        assertTrue(body.contains("popup"))
    }

    @Test
    fun disabledReminderIsRemovedFromTheCalendar() = runTest {
        db.calendar().upsertReminder(CalendarReminder(ReminderTypes.DAILY, true, 18, 0))
        server.enqueue(ok()); engine.syncReminders(); server.takeRequest()
        db.calendar().upsertReminder(CalendarReminder(ReminderTypes.DAILY, false, 18, 0))
        server.enqueue(code(204, ""))
        engine.syncReminders()
        assertEquals("DELETE", server.takeRequest().method)
        assertEquals(CalendarSync.STATUS_REMOTE_DELETED, db.calendar().sync("reminder:${ReminderTypes.DAILY}")!!.status)
    }

    @Test
    fun reminderDeletedByUserIsRecreatedWhileStillEnabled() = runTest {
        db.calendar().upsertReminder(CalendarReminder(ReminderTypes.DAILY, true, 18, 0))
        server.enqueue(ok()); engine.syncReminders(); server.takeRequest()
        db.calendar().upsertReminder(CalendarReminder(ReminderTypes.DAILY, true, 19, 0)) // changed, so it is sent again
        server.enqueue(code(404))
        server.enqueue(ok())
        assertEquals(SyncOutcome.Done(1, 0, 0), engine.syncReminders())
    }

    @Test
    fun monthlyAndDailyRulesAreCorrect() {
        val monthly = EventBuilder.reminderEvent(CalendarReminder(ReminderTypes.MONTHLY_REPORT, true, 9, 0, dayValue = 1), day, utc)
        assertTrue(monthly.toString().contains("RRULE:FREQ=MONTHLY;BYMONTHDAY=1"))
        val daily = EventBuilder.reminderEvent(CalendarReminder(ReminderTypes.CUSTOM, true, 7, 30), day, utc)
        assertTrue(daily.toString().contains("RRULE:FREQ=DAILY"))
        assertTrue(daily.toString().contains("2026-03-01T07:30:00"))
    }

    @Test
    fun calendarListIsParsed() {
        val body = kotlinx.serialization.json.Json.parseToJsonElement(
            """{"items":[{"id":"a@x.com","summary":"Main","primary":true},{"id":"b","summary":"Work"}]}""",
        ).jsonObject
        assertEquals(listOf("a@x.com" to "Main", "b" to "Work"), CalendarApi.parseCalendars(body))
    }
}
