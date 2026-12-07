package app.stepwise.calendar

import android.Manifest
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.provider.CalendarContract.Calendars
import android.provider.CalendarContract.Events
import android.provider.CalendarContract.Reminders
import androidx.core.content.ContextCompat
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.IOException
import java.time.LocalDate
import java.time.ZoneOffset
import javax.inject.Inject
import javax.inject.Singleton

/** [CalendarBackend] on the Android Calendar Provider. Needs the READ_CALENDAR and WRITE_CALENDAR permissions. */
@Singleton
class ProviderBackend @Inject constructor(@ApplicationContext private val context: Context) : CalendarBackend {
    private val resolver get() = context.contentResolver

    override fun hasPermission() = listOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR)
        .all { ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED }

    override fun writableCalendars(): List<DeviceCalendar> {
        val out = mutableListOf<DeviceCalendar>()
        resolver.query(
            Calendars.CONTENT_URI,
            arrayOf(Calendars._ID, Calendars.CALENDAR_DISPLAY_NAME, Calendars.ACCOUNT_NAME, Calendars.ACCOUNT_TYPE, Calendars.OWNER_ACCOUNT, Calendars.IS_PRIMARY),
            "${Calendars.CALENDAR_ACCESS_LEVEL} >= ?", arrayOf(Calendars.CAL_ACCESS_CONTRIBUTOR.toString()),
            "${Calendars.ACCOUNT_NAME}, ${Calendars._ID}",
        )?.use { c ->
            while (c.moveToNext()) {
                val account = c.getString(2).orEmpty()
                val google = c.getString(3) == "com.google"
                out += DeviceCalendar(
                    id = c.getLong(0), name = c.getString(1).orEmpty().ifBlank { account }, account = account, isGoogle = google,
                    // Google marks the primary calendar with isPrimary; some builds only set the owner equal to the account.
                    isPrimary = c.getInt(5) == 1 || (google && c.getString(4) == account),
                )
            }
        }
        return out
    }

    override fun calendarExists(id: Long): Boolean =
        resolver.query(ContentUris.withAppendedId(Calendars.CONTENT_URI, id), arrayOf(Calendars._ID), null, null, null)?.use { it.moveToFirst() } == true

    override fun findDay(calendarId: Long, date: LocalDate): Long? = firstId(
        "${Events.CALENDAR_ID}=? AND ${Events.DTSTART}=? AND ${Events.ALL_DAY}=1 AND ${Events.DELETED}=0 AND ${Events.DESCRIPTION} LIKE ?",
        arrayOf(calendarId.toString(), utcMillis(date).toString(), "%${EventBuilder.DAY_MARKER}%"),
    )

    override fun findReminder(calendarId: Long, title: String): Long? = firstId(
        "${Events.CALENDAR_ID}=? AND ${Events.TITLE}=? AND ${Events.RRULE} IS NOT NULL AND ${Events.DELETED}=0 AND ${Events.DESCRIPTION}=?",
        arrayOf(calendarId.toString(), title, EventBuilder.REMINDER_MARKER),
    )

    override fun insert(calendarId: Long, spec: EventSpec): Long {
        val values = values(spec).apply { put(Events.CALENDAR_ID, calendarId) }
        val uri = resolver.insert(Events.CONTENT_URI, values) ?: throw IOException("The calendar did not accept the event.")
        val id = ContentUris.parseId(uri)
        if (spec.isReminder) setAlert(id)
        return id
    }

    override fun update(eventId: Long, spec: EventSpec): Boolean {
        if (firstId("${Events._ID}=? AND ${Events.DELETED}=0", arrayOf(eventId.toString())) == null) return false
        val values = values(spec)
        if (spec.isReminder) values.putNull(Events.DTEND) else values.putNull(Events.DURATION)
        val rows = resolver.update(ContentUris.withAppendedId(Events.CONTENT_URI, eventId), values, null, null)
        if (rows > 0 && spec.isReminder) setAlert(eventId)
        return rows > 0
    }

    override fun delete(eventId: Long): Boolean = resolver.delete(ContentUris.withAppendedId(Events.CONTENT_URI, eventId), null, null) > 0

    private fun values(spec: EventSpec) = ContentValues().apply {
        put(Events.TITLE, spec.title)
        put(Events.DESCRIPTION, spec.description)
        put(Events.AVAILABILITY, Events.AVAILABILITY_FREE)
        if (spec.isReminder) {
            put(Events.DTSTART, spec.start!!.atZone(spec.zone!!).toInstant().toEpochMilli())
            put(Events.EVENT_TIMEZONE, spec.zone.id)
            put(Events.RRULE, spec.rrule)
            put(Events.DURATION, "PT${spec.durationMinutes}M")
            put(Events.ALL_DAY, 0)
            put(Events.HAS_ALARM, 1)
        } else {
            // All-day events are stored as UTC midnight to UTC midnight so they stay on the same date in every time zone.
            put(Events.DTSTART, utcMillis(spec.date!!))
            put(Events.DTEND, utcMillis(spec.date.plusDays(1)))
            put(Events.EVENT_TIMEZONE, "UTC")
            put(Events.ALL_DAY, 1)
            put(Events.HAS_ALARM, 0)
        }
    }

    /** One pop-up at the start time, replacing whatever the event had. */
    private fun setAlert(eventId: Long) {
        resolver.delete(Reminders.CONTENT_URI, "${Reminders.EVENT_ID}=?", arrayOf(eventId.toString()))
        resolver.insert(
            Reminders.CONTENT_URI,
            ContentValues().apply {
                put(Reminders.EVENT_ID, eventId)
                put(Reminders.MINUTES, 0)
                put(Reminders.METHOD, Reminders.METHOD_ALERT)
            },
        )
    }

    private fun firstId(selection: String, args: Array<String>): Long? =
        resolver.query(Events.CONTENT_URI, arrayOf(Events._ID), selection, args, "${Events._ID} ASC")?.use { if (it.moveToFirst()) it.getLong(0) else null }

    private fun utcMillis(date: LocalDate) = date.atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli()
}
