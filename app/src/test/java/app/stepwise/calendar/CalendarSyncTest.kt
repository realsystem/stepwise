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
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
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

/** In-memory stand-in for the Calendar Provider. Mirrors its rules: deleted events are gone, ids are never reused. */
private class FakeBackend : CalendarBackend {
    var permission = true
    var calendars = mutableListOf(DeviceCalendar(1, "Main", "me@gmail.com", true, true))
    val events = linkedMapOf<Long, EventSpec>()
    private val owner = hashMapOf<Long, Long>()
    private var next = 100L
    var failInsertWith: Exception? = null
    var inserts = 0
    var updates = 0

    private fun check() { if (!permission) throw SecurityException("no permission") }
    override fun hasPermission() = permission
    override fun writableCalendars(): List<DeviceCalendar> { check(); return calendars }
    override fun calendarExists(id: Long): Boolean { check(); return calendars.any { it.id == id } }
    override fun findDay(calendarId: Long, date: LocalDate): Long? {
        check()
        return events.entries.firstOrNull { owner[it.key] == calendarId && it.value.date == date && it.value.description.contains(EventBuilder.DAY_MARKER) }?.key
    }
    override fun findReminder(calendarId: Long, title: String): Long? {
        check()
        return events.entries.firstOrNull { owner[it.key] == calendarId && it.value.isReminder && it.value.title == title }?.key
    }
    override fun insert(calendarId: Long, spec: EventSpec): Long {
        check(); failInsertWith?.let { throw it }
        inserts++; val id = next++; events[id] = spec; owner[id] = calendarId; return id
    }
    override fun update(eventId: Long, spec: EventSpec): Boolean { check(); if (eventId !in events) return false; updates++; events[eventId] = spec; return true }
    override fun delete(eventId: Long): Boolean { check(); owner.remove(eventId); return events.remove(eventId) != null }
    fun userDeletes(id: Long) { events.remove(id) }
    fun insertForeign(calendarId: Long, spec: EventSpec) = insert(calendarId, spec).also { inserts-- }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CalendarSyncTest {
    private lateinit var db: StepwiseDatabase
    private lateinit var backend: FakeBackend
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
        backend = FakeBackend()
        engine = CalendarSyncEngine(db, clock, backend)
        db.calendar().upsertAccount(CalendarAccount(email = "me@gmail.com", calendarId = "1", autoSync = true, syncReminders = true))
    }

    @After fun tearDown() { db.close() }

    // ----- event content -----
    @Test
    fun eventTitleAndDescriptionContainTheRequestedFields() {
        val r = row(day, 8426)
        val e = EventBuilder.dayEvent(r, listOf(PersonalRecord("BEST_DAY", 8426, day.toEpochDay(), 0)), useMiles = false)
        assertEquals("Walking - 8,426 steps", e.title)
        val d = e.description
        assertTrue(d.contains("Total steps: 8,426"))
        assertTrue(d.contains("Distance (estimate): 5.90 km"))
        assertTrue(d.contains("Goal: 10,000 steps (84% complete)"))
        assertTrue(d.contains("Active minutes (estimate): 84"))
        assertTrue(d.contains("Personal record"))
        assertTrue(d.contains(EventBuilder.DAY_MARKER))
        assertEquals(day, e.date)
    }

    @Test fun milesAreUsedWhenSelected() { assertTrue(EventBuilder.description(row(day, 10_000), emptyList(), useMiles = true).contains("mi")) }

    @Test
    fun reminderRulesAreCorrect() {
        val monthly = EventBuilder.reminderEvent(CalendarReminder(ReminderTypes.MONTHLY_REPORT, true, 9, 0, dayValue = 1), day, utc)
        assertEquals("FREQ=MONTHLY;BYMONTHDAY=1", monthly.rrule)
        val weekly = EventBuilder.reminderEvent(CalendarReminder(ReminderTypes.WEEKLY_REPORT, true, 19, 0, dayValue = 7), day, utc)
        assertEquals("FREQ=WEEKLY;BYDAY=SU", weekly.rrule)
        val daily = EventBuilder.reminderEvent(CalendarReminder(ReminderTypes.CUSTOM, true, 7, 30), day, utc)
        assertEquals("FREQ=DAILY", daily.rrule)
        assertEquals(LocalDateTime.of(2026, 3, 1, 7, 30), daily.start)
    }

    @Test
    fun reminderHashIgnoresTheStartDate() {
        val r = CalendarReminder(ReminderTypes.DAILY, true, 18, 0)
        assertEquals(EventBuilder.hash(EventBuilder.reminderEvent(r, day, utc)), EventBuilder.hash(EventBuilder.reminderEvent(r, day.plusDays(5), utc)))
        assertNotEquals(EventBuilder.hash(EventBuilder.reminderEvent(r, day, utc)), EventBuilder.hash(EventBuilder.reminderEvent(r.copy(hour = 19), day, utc)))
    }

    @Test
    fun defaultCalendarIsThePrimaryOfTheFirstGoogleAccount() {
        val list = listOf(
            DeviceCalendar(1, "Phone", "Local", false, true),
            DeviceCalendar(2, "Holidays", "me@gmail.com", true, false),
            DeviceCalendar(3, "me@gmail.com", "me@gmail.com", true, true),
        )
        assertEquals(3L, DeviceCalendar.pickDefault(list)!!.id)
        assertEquals(2L, DeviceCalendar.pickDefault(list.filter { it.id != 3L })!!.id)
        assertEquals(1L, DeviceCalendar.pickDefault(list.filter { it.id == 1L })!!.id)
        assertNull(DeviceCalendar.pickDefault(emptyList()))
    }

    // ----- days -----
    @Test
    fun aNewDayCreatesOneEventAndRecordsIt() = runTest {
        db.daily().upsert(row(day, 8000))
        assertEquals(SyncOutcome.Done(1, 0, 0), engine.syncDays())
        assertEquals(1, backend.events.size)
        val s = db.calendar().sync("day:${day.toEpochDay()}")!!
        assertEquals(CalendarSync.STATUS_SYNCED, s.status)
        assertEquals(backend.events.keys.single().toString(), s.eventId)
    }

    @Test
    fun syncingTwiceCreatesNoDuplicateAndSendsNothing() = runTest {
        db.daily().upsert(row(day, 8000))
        engine.syncDays()
        assertEquals(SyncOutcome.Done(0, 1, 0), engine.syncDays())
        assertEquals(1, backend.events.size)
        assertEquals(0, backend.updates)
    }

    @Test
    fun changedStepsUpdateTheSameEvent() = runTest {
        db.daily().upsert(row(day, 8000)); engine.syncDays()
        db.daily().upsert(row(day, 9500))
        assertEquals(SyncOutcome.Done(1, 0, 0), engine.syncDays())
        assertEquals(1, backend.events.size)
        assertEquals("Walking - 9,500 steps", backend.events.values.single().title)
    }

    @Test
    fun anExistingStepwiseEventIsAdoptedAfterReinstall() = runTest {
        // Left by an earlier Google Calendar sync or an earlier install: same date, our marker, no sync record.
        backend.insertForeign(1, EventBuilder.dayEvent(row(day, 100), emptyList(), false))
        db.daily().upsert(row(day, 8000))
        assertEquals(SyncOutcome.Done(1, 0, 0), engine.syncDays())
        assertEquals(1, backend.events.size)
        assertEquals("Walking - 8,000 steps", backend.events.values.single().title)
    }

    @Test
    fun aDayDeletedByTheUserIsNotRecreatedUntilRestored() = runTest {
        db.daily().upsert(row(day, 8000)); engine.syncDays()
        backend.userDeletes(backend.events.keys.single())
        db.daily().upsert(row(day, 9000)) // changed content, so it is attempted again
        assertEquals(SyncOutcome.Done(0, 0, 1), engine.syncDays())
        assertEquals(0, backend.events.size)
        assertEquals(SyncOutcome.Done(0, 0, 1), engine.syncDays()) // stays deleted
        assertEquals(SyncOutcome.Done(1, 0, 0), engine.syncDays(restoreDeleted = true))
        assertEquals(1, backend.events.size)
    }

    @Test
    fun onlyTheLastTwoWeeksAreSyncedUnlessHistoryIsRequested() = runTest {
        db.daily().upsert(row(day, 8000))
        db.daily().upsert(row(day.minusDays(30), 7000))
        assertEquals(SyncOutcome.Done(1, 0, 0), engine.syncDays())
        assertEquals(SyncOutcome.Done(1, 1, 0), engine.syncDays(allHistory = true))
        assertEquals(2, backend.events.size)
    }

    @Test
    fun maxItemsLimitsOneRunAndAsksForAnother() = runTest {
        for (i in 0 until 5) db.daily().upsert(row(day.minusDays(i.toLong()), 1000L + i))
        val first = engine.syncDays(maxItems = 2)
        assertEquals(SyncOutcome.Retry(2, "more items waiting"), first)
        assertEquals(SyncOutcome.Done(3, 2, 0), engine.syncDays(maxItems = 10))
        assertEquals(5, backend.events.size)
    }

    @Test
    fun aFailureOnOneDayIsRecordedAndDoesNotStopTheRest() = runTest {
        db.daily().upsert(row(day, 8000)); db.daily().upsert(row(day.minusDays(1), 7000))
        backend.failInsertWith = java.io.IOException("provider busy")
        val out = engine.syncDays()
        assertEquals(SyncOutcome.Done(0, 0, 0), out)
        assertEquals(CalendarSync.STATUS_FAILED, db.calendar().sync("day:${day.toEpochDay()}")!!.status)
        assertEquals("provider busy", db.calendar().sync("day:${day.toEpochDay()}")!!.error)
        backend.failInsertWith = null
        assertEquals(SyncOutcome.Done(0, 0, 0), engine.syncDays()) // same content failed: not hammered
        assertEquals(SyncOutcome.Done(2, 0, 0), engine.syncDays(allHistory = true))
    }

    // ----- permission and connection -----
    @Test
    fun missingPermissionIsReportedAndNothingIsWritten() = runTest {
        db.daily().upsert(row(day, 8000))
        backend.permission = false
        assertEquals(SyncOutcome.NeedsPermission, engine.syncDays())
        assertEquals(SyncOutcome.NeedsPermission, engine.syncReminders())
        assertTrue(backend.events.isEmpty())
    }

    @Test
    fun permissionRevokedDuringTheRunIsReported() = runTest {
        db.daily().upsert(row(day, 8000))
        val flaky = object : CalendarBackend by backend {
            override fun insert(calendarId: Long, spec: EventSpec): Long = throw SecurityException("revoked")
        }
        assertEquals(SyncOutcome.NeedsPermission, CalendarSyncEngine(db, clock, flaky).syncDays())
    }

    @Test
    fun notConnectedWhenThereIsNoAccountOrTheOldGoogleIdIsStillStored() = runTest {
        db.calendar().deleteAccount()
        assertEquals(SyncOutcome.NotConnected, engine.syncDays())
        assertEquals(SyncOutcome.NotConnected, engine.syncReminders())
        db.calendar().upsertAccount(CalendarAccount(calendarId = "primary"))
        assertEquals(SyncOutcome.NotConnected, engine.syncDays())
    }

    @Test
    fun aRemovedCalendarIsReported() = runTest {
        db.daily().upsert(row(day, 8000))
        backend.calendars.clear()
        assertEquals(SyncOutcome.CalendarMissing, engine.syncDays())
    }

    @Test
    fun disconnectForgetsTheAccountButLeavesEventsInTheCalendar() = runTest {
        db.daily().upsert(row(day, 8000)); engine.syncDays()
        engine.disconnect()
        assertNull(db.calendar().account())
        assertNull(db.calendar().sync("day:${day.toEpochDay()}"))
        assertEquals(1, backend.events.size)
    }

    // ----- reminders -----
    @Test
    fun enabledReminderCreatesARecurringEventOnce() = runTest {
        db.calendar().upsertReminder(CalendarReminder(ReminderTypes.WEEKLY_REPORT, true, 19, 0, dayValue = 7))
        assertEquals(SyncOutcome.Done(1, 0, 0), engine.syncReminders())
        assertEquals("FREQ=WEEKLY;BYDAY=SU", backend.events.values.single().rrule)
        assertEquals(SyncOutcome.Done(0, 1, 0), engine.syncReminders())
        assertEquals(1, backend.events.size)
    }

    @Test
    fun remindersStayUnchangedOnALaterDay() = runTest {
        db.calendar().upsertReminder(CalendarReminder(ReminderTypes.DAILY, true, 18, 0))
        engine.syncReminders()
        clock.now += 3 * 86_400_000L
        assertEquals(SyncOutcome.Done(0, 1, 0), engine.syncReminders())
    }

    @Test
    fun disabledReminderIsRemovedFromTheCalendar() = runTest {
        db.calendar().upsertReminder(CalendarReminder(ReminderTypes.DAILY, true, 18, 0)); engine.syncReminders()
        db.calendar().upsertReminder(CalendarReminder(ReminderTypes.DAILY, false, 18, 0))
        engine.syncReminders()
        assertTrue(backend.events.isEmpty())
        assertEquals(CalendarSync.STATUS_REMOTE_DELETED, db.calendar().sync("reminder:${ReminderTypes.DAILY}")!!.status)
    }

    @Test
    fun reminderDeletedByUserIsRecreatedWhileStillEnabled() = runTest {
        db.calendar().upsertReminder(CalendarReminder(ReminderTypes.DAILY, true, 18, 0)); engine.syncReminders()
        backend.userDeletes(backend.events.keys.single())
        db.calendar().upsertReminder(CalendarReminder(ReminderTypes.DAILY, true, 19, 0))
        assertEquals(SyncOutcome.Done(1, 0, 0), engine.syncReminders())
        assertEquals(1, backend.events.size)
    }

    @Test
    fun reminderSyncOffRemovesEventsEvenIfEnabled() = runTest {
        db.calendar().upsertReminder(CalendarReminder(ReminderTypes.DAILY, true, 18, 0)); engine.syncReminders()
        db.calendar().upsertAccount(db.calendar().account()!!.copy(syncReminders = false))
        engine.syncReminders()
        assertTrue(backend.events.isEmpty())
    }
}
