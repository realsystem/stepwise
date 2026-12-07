package app.stepwise.calendar

import app.stepwise.data.AppClock
import app.stepwise.data.db.CalendarAccount
import app.stepwise.data.db.CalendarReminder
import app.stepwise.data.db.CalendarSync
import app.stepwise.data.db.DailyActivity
import app.stepwise.data.db.PersonalRecord
import app.stepwise.data.db.StepwiseDatabase
import app.stepwise.domain.Records
import java.security.MessageDigest
import java.text.NumberFormat
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

/** A calendar on this phone that Stepwise may write to. */
data class DeviceCalendar(val id: Long, val name: String, val account: String, val isGoogle: Boolean, val isPrimary: Boolean) {
    val label get() = if (account.isNotBlank() && account != name) "$name ($account)" else name

    companion object {
        /** The primary calendar of the first Google account, else any Google calendar, else the first writable one. */
        fun pickDefault(list: List<DeviceCalendar>): DeviceCalendar? =
            list.firstOrNull { it.isGoogle && it.isPrimary } ?: list.firstOrNull { it.isGoogle } ?: list.firstOrNull { it.isPrimary } ?: list.firstOrNull()
    }
}

/** What an event should look like. A day event is all-day; a reminder is timed and recurring. */
data class EventSpec(
    val title: String,
    val description: String,
    /** All-day events: the date. */
    val date: LocalDate? = null,
    /** Reminders: first occurrence, zone and recurrence rule (without the "RRULE:" prefix). */
    val start: LocalDateTime? = null,
    val zone: ZoneId? = null,
    val rrule: String? = null,
    val durationMinutes: Int = 15,
) {
    val isReminder get() = rrule != null
}

/**
 * The Android Calendar Provider, as far as the sync needs it. Calls block, so run them on a background thread.
 * Methods throw [SecurityException] when the calendar permission is missing.
 */
interface CalendarBackend {
    fun hasPermission(): Boolean
    fun writableCalendars(): List<DeviceCalendar>
    fun calendarExists(id: Long): Boolean
    /** An existing Stepwise day event on [date] (from an earlier install or sync), so nothing is duplicated. */
    fun findDay(calendarId: Long, date: LocalDate): Long?
    fun findReminder(calendarId: Long, title: String): Long?
    fun insert(calendarId: Long, spec: EventSpec): Long
    /** False when the event no longer exists (deleted by the user). */
    fun update(eventId: Long, spec: EventSpec): Boolean
    fun delete(eventId: Long): Boolean
}

/** Builds the event contents. Pure functions, covered by unit tests. */
object EventBuilder {
    private val n = { v: Long -> NumberFormat.getIntegerInstance(Locale.US).format(v) }

    /** Marks events as ours so an existing one can be found again after a reinstall. */
    const val DAY_MARKER = "Recorded by Stepwise"
    const val REMINDER_MARKER = "Created by Stepwise. Open the app to see your steps."

    fun title(steps: Long) = "Walking - ${n(steps)} steps"

    fun description(row: DailyActivity, records: List<PersonalRecord>, useMiles: Boolean): String {
        val pct = if (row.dailyGoal > 0) row.totalSteps * 100 / row.dailyGoal else 0
        val dist = if (useMiles) "%.2f mi".format(Locale.US, row.distanceMeters / 1609.344)
        else "%.2f km".format(Locale.US, row.distanceMeters / 1000.0)
        val lines = mutableListOf(
            "Total steps: ${n(row.totalSteps)}",
            "Distance (estimate): $dist",
            "Goal: ${n(row.dailyGoal.toLong())} steps ($pct% complete)" + if (row.goalReached) ", goal reached" else "",
            "Active minutes (estimate): ${row.activeMinutes}",
        )
        records.filter { it.epochDay == row.epochDay && it.type == Records.BEST_DAY }.forEach {
            lines += "Personal record: best day so far"
        }
        lines += DAY_MARKER
        return lines.joinToString("\n")
    }

    fun dayEvent(row: DailyActivity, records: List<PersonalRecord>, useMiles: Boolean) = EventSpec(
        title = title(row.totalSteps),
        description = description(row, records, useMiles),
        date = LocalDate.ofEpochDay(row.epochDay),
    )

    fun reminderEvent(r: CalendarReminder, today: LocalDate, zone: ZoneId): EventSpec {
        val rule = when (r.type) {
            ReminderTypes.WEEKLY_REPORT -> "FREQ=WEEKLY;BYDAY=${weekdayCode(r.dayValue)}"
            ReminderTypes.MONTHLY_REPORT -> "FREQ=MONTHLY;BYMONTHDAY=${r.dayValue.coerceIn(1, 28)}"
            else -> "FREQ=DAILY"
        }
        return EventSpec(
            title = r.title.ifBlank { ReminderTypes.defaultTitle(r.type) },
            description = REMINDER_MARKER,
            start = today.atTime(LocalTime.of(r.hour, r.minute)),
            zone = zone,
            rrule = rule,
        )
    }

    private fun weekdayCode(isoDay: Int) = listOf("MO", "TU", "WE", "TH", "FR", "SA", "SU")[(isoDay - 1).coerceIn(0, 6)]

    /** Content hash. A reminder's first date is left out: it moves with "today" but does not change the reminder. */
    fun hash(spec: EventSpec): String {
        val stable = spec.copy(start = spec.start?.toLocalTime()?.atDate(LocalDate.EPOCH))
        return MessageDigest.getInstance("SHA-256").digest(stable.toString().toByteArray()).joinToString("") { "%02x".format(it) }.take(32)
    }
}

object ReminderTypes {
    const val DAILY = "DAILY_ACTIVITY"
    const val WEEKLY_REPORT = "WEEKLY_REPORT"
    const val MONTHLY_REPORT = "MONTHLY_REPORT"
    const val CUSTOM = "CUSTOM_WALK"
    val all = listOf(DAILY, WEEKLY_REPORT, MONTHLY_REPORT, CUSTOM)

    fun defaultTitle(type: String) = when (type) {
        DAILY -> "Walk today"
        WEEKLY_REPORT -> "Weekly steps report"
        MONTHLY_REPORT -> "Monthly steps report"
        else -> "Go for a walk"
    }
}

sealed interface SyncOutcome {
    /** Everything that needed syncing is synced. */
    data class Done(val synced: Int, val unchanged: Int, val deletedRemotely: Int) : SyncOutcome

    /** More work is waiting; run again later. */
    data class Retry(val synced: Int, val reason: String) : SyncOutcome

    /** The calendar permission was not granted or was taken away. */
    data object NeedsPermission : SyncOutcome
    data object NotConnected : SyncOutcome

    /** The chosen calendar was removed from the phone (for example its account was signed out). */
    data object CalendarMissing : SyncOutcome
    data class Failed(val reason: String) : SyncOutcome
}

/**
 * Idempotent synchronisation of daily events and reminders into a calendar on this phone (Android Calendar Provider).
 * The phone's calendar app or account sync then carries them to Google Calendar or whichever service owns the calendar.
 *
 * Idempotency: a day is only written when its content hash changed; events are tracked by the provider row id; if the
 * record is missing (reinstall, cleared data) an existing Stepwise event for that day is adopted instead of duplicated.
 */
@Singleton
class CalendarSyncEngine @Inject constructor(
    private val db: StepwiseDatabase,
    private val clock: AppClock,
    private val backend: CalendarBackend,
) {
    private class Target(val account: CalendarAccount, val calendarId: Long)

    /** Null result means: return [early]. */
    private suspend fun target(): Pair<Target?, SyncOutcome?> {
        val account = db.calendar().account() ?: return null to SyncOutcome.NotConnected
        if (!backend.hasPermission()) return null to SyncOutcome.NeedsPermission
        val id = account.calendarId.toLongOrNull() ?: return null to SyncOutcome.NotConnected
        val exists = try { backend.calendarExists(id) } catch (_: SecurityException) { return null to SyncOutcome.NeedsPermission }
        if (!exists) return null to SyncOutcome.CalendarMissing
        return Target(account, id) to null
    }

    suspend fun syncDays(maxItems: Int = 60, restoreDeleted: Boolean = false, allHistory: Boolean = false): SyncOutcome {
        val (t, early) = target()
        if (t == null) return early!!
        val settings = db.settings().get()
        val useMiles = settings?.distanceUnit == "MI"
        val records = db.records().all()
        val horizon = if (allHistory) Long.MIN_VALUE else clock.today().toEpochDay() - 14
        val rows = db.daily().all().filter { it.epochDay >= horizon }.sortedByDescending { it.epochDay }

        var synced = 0
        var unchanged = 0
        var deleted = 0
        var processed = 0
        var more = false
        for (row in rows) {
            val key = "day:${row.epochDay}"
            val spec = EventBuilder.dayEvent(row, records, useMiles)
            val hash = EventBuilder.hash(spec)
            val existing = db.calendar().sync(key)
            if (existing?.status == CalendarSync.STATUS_SYNCED && existing.contentHash == hash) { unchanged++; continue }
            if (existing?.status == CalendarSync.STATUS_REMOTE_DELETED && !restoreDeleted) { deleted++; continue }
            if (existing?.status == CalendarSync.STATUS_FAILED && existing.contentHash == hash && !restoreDeleted && !allHistory) continue
            if (processed >= maxItems) { more = true; break }
            processed++

            val knownId = if (restoreDeleted) null else existing?.eventId?.toLongOrNull()
            try {
                val id = writeDay(t.calendarId, spec, knownId, existing != null && !restoreDeleted)
                if (id == null) {
                    save(key, "day", existing?.eventId.orEmpty(), hash, CalendarSync.STATUS_REMOTE_DELETED, existing, "Event was deleted in the calendar")
                    deleted++
                } else {
                    save(key, "day", id.toString(), hash, CalendarSync.STATUS_SYNCED, existing, "")
                    synced++
                }
            } catch (_: SecurityException) {
                return SyncOutcome.NeedsPermission
            } catch (e: Exception) {
                save(key, "day", existing?.eventId.orEmpty(), hash, CalendarSync.STATUS_FAILED, existing, e.message ?: e.javaClass.simpleName)
            }
        }
        return if (more) SyncOutcome.Retry(synced, "more items waiting") else SyncOutcome.Done(synced, unchanged, deleted)
    }

    /** Returns the event id, or null when we expected the event to exist and it is gone. */
    private fun writeDay(calendarId: Long, spec: EventSpec, knownId: Long?, expectedToExist: Boolean): Long? {
        if (expectedToExist && knownId != null) return if (backend.update(knownId, spec)) knownId else null
        val adopted = backend.findDay(calendarId, spec.date!!)
        if (adopted != null && backend.update(adopted, spec)) return adopted
        return backend.insert(calendarId, spec)
    }

    /** Creates, updates or removes the reminder events according to the stored configuration. */
    suspend fun syncReminders(): SyncOutcome {
        val (t, early) = target()
        if (t == null) return early!!
        var synced = 0
        var unchanged = 0
        for (r in db.calendar().reminders()) {
            val key = "reminder:${r.type}"
            val existing = db.calendar().sync(key)
            try {
                if (!r.enabled || !t.account.syncReminders) {
                    val id = existing?.eventId?.toLongOrNull()
                    if (existing != null && existing.status != CalendarSync.STATUS_REMOTE_DELETED && id != null) {
                        backend.delete(id)
                        db.calendar().upsertSync(existing.copy(status = CalendarSync.STATUS_REMOTE_DELETED, error = "removed by user", contentHash = ""))
                    }
                    continue
                }
                val spec = EventBuilder.reminderEvent(r, clock.today(), clock.zone())
                val hash = EventBuilder.hash(spec)
                if (existing?.status == CalendarSync.STATUS_SYNCED && existing.contentHash == hash) { unchanged++; continue }
                val known = if (existing?.status == CalendarSync.STATUS_SYNCED) existing.eventId.toLongOrNull() else null
                var id: Long? = null
                if (known != null && backend.update(known, spec)) id = known
                if (id == null) {
                    // Deleted in the calendar but still enabled here, or never created: adopt an existing one or create it.
                    val adopted = backend.findReminder(t.calendarId, spec.title)
                    id = if (adopted != null && backend.update(adopted, spec)) adopted else backend.insert(t.calendarId, spec)
                }
                save(key, "reminder", id.toString(), hash, CalendarSync.STATUS_SYNCED, existing, "")
                synced++
            } catch (_: SecurityException) {
                return SyncOutcome.NeedsPermission
            } catch (e: Exception) {
                save(key, "reminder", existing?.eventId.orEmpty(), "", CalendarSync.STATUS_FAILED, existing, e.message ?: e.javaClass.simpleName)
            }
        }
        return SyncOutcome.Done(synced, unchanged, 0)
    }

    private suspend fun save(key: String, kind: String, eventId: String, hash: String, status: String, old: CalendarSync?, error: String) {
        val now = clock.nowMs()
        db.calendar().upsertSync(
            CalendarSync(
                key = key, kind = kind, eventId = eventId, contentHash = hash, status = status,
                attempts = if (status == CalendarSync.STATUS_SYNCED) 0 else (old?.attempts ?: 0) + 1,
                lastAttemptAt = now, lastSyncedAt = if (status == CalendarSync.STATUS_SYNCED) now else old?.lastSyncedAt ?: 0,
                error = error,
            ),
        )
    }

    /** Forget the connection locally. Events already created stay in the calendar. */
    suspend fun disconnect() {
        db.calendar().deleteAccount()
        db.calendar().deleteSyncs()
    }
}
