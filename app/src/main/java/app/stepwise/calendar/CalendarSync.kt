package app.stepwise.calendar

import app.stepwise.data.AppClock
import app.stepwise.data.db.CalendarAccount
import app.stepwise.data.db.CalendarReminder
import app.stepwise.data.db.CalendarSync
import app.stepwise.data.db.DailyActivity
import app.stepwise.data.db.PersonalRecord
import app.stepwise.data.db.StepwiseDatabase
import app.stepwise.domain.Records
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.security.MessageDigest
import java.text.NumberFormat
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

/** Result of one REST call. Distinguishes the cases the sync logic must treat differently. */
sealed interface ApiResult {
    data class Ok(val body: JsonObject) : ApiResult
    data object NotFound : ApiResult
    data object Conflict : ApiResult
    data object Unauthorized : ApiResult
    data class Retryable(val code: Int, val message: String) : ApiResult
    data class Failed(val code: Int, val message: String) : ApiResult
}

/**
 * Minimal Google Calendar v3 client over OkHttp. The base URL is a parameter so tests can use a mock server.
 * The access token is passed per call and never stored.
 */
class CalendarApi(
    private val client: OkHttpClient,
    private val baseUrl: String = "https://www.googleapis.com/calendar/v3",
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val jsonType = "application/json; charset=utf-8".toMediaType()

    fun listCalendars(token: String): ApiResult = call(token, "GET", "/users/me/calendarList?minAccessRole=writer", null)

    fun insert(token: String, calendarId: String, event: JsonObject): ApiResult =
        call(token, "POST", "/calendars/${enc(calendarId)}/events", event)

    fun replace(token: String, calendarId: String, eventId: String, event: JsonObject): ApiResult =
        call(token, "PUT", "/calendars/${enc(calendarId)}/events/${enc(eventId)}", event)

    fun patch(token: String, calendarId: String, eventId: String, event: JsonObject): ApiResult =
        call(token, "PATCH", "/calendars/${enc(calendarId)}/events/${enc(eventId)}", event)

    fun get(token: String, calendarId: String, eventId: String): ApiResult =
        call(token, "GET", "/calendars/${enc(calendarId)}/events/${enc(eventId)}", null)

    fun delete(token: String, calendarId: String, eventId: String): ApiResult =
        call(token, "DELETE", "/calendars/${enc(calendarId)}/events/${enc(eventId)}", null)

    private fun enc(s: String) = java.net.URLEncoder.encode(s, "UTF-8").replace("+", "%20")

    private fun call(token: String, method: String, path: String, body: JsonObject?): ApiResult {
        val req = Request.Builder().url(baseUrl + path)
            .header("Authorization", "Bearer $token")
            .method(method, body?.let { json.encodeToString(JsonObject.serializer(), it).toRequestBody(jsonType) }
                ?: if (method == "GET" || method == "DELETE") null else "".toRequestBody(jsonType))
            .build()
        return try {
            client.newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                when {
                    resp.isSuccessful -> ApiResult.Ok(
                        if (text.isBlank()) JsonObject(emptyMap())
                        else runCatching { json.parseToJsonElement(text).jsonObject }.getOrDefault(JsonObject(emptyMap())),
                    )
                    resp.code == 401 -> ApiResult.Unauthorized
                    resp.code == 404 || resp.code == 410 -> ApiResult.NotFound
                    resp.code == 409 -> ApiResult.Conflict
                    resp.code == 429 || resp.code >= 500 -> ApiResult.Retryable(resp.code, errorMessage(text))
                    resp.code == 403 && isRateLimit(text) -> ApiResult.Retryable(resp.code, errorMessage(text))
                    else -> ApiResult.Failed(resp.code, errorMessage(text))
                }
            }
        } catch (e: IOException) {
            ApiResult.Retryable(0, e.javaClass.simpleName)
        }
    }

    private fun isRateLimit(text: String) = text.contains("rateLimitExceeded") || text.contains("userRateLimitExceeded")

    private fun errorMessage(text: String): String = runCatching {
        json.parseToJsonElement(text).jsonObject["error"]?.jsonObject?.get("message")?.jsonPrimitive?.contentOrNull
    }.getOrNull() ?: "request failed"

    companion object {
        fun parseCalendars(body: JsonObject): List<Pair<String, String>> =
            (body["items"] as? JsonArray).orEmpty().mapNotNull {
                val o = it.jsonObject
                val id = o["id"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                id to (o["summary"]?.jsonPrimitive?.contentOrNull ?: id)
            }
    }
}

/** Builds the calendar payloads. Pure functions, covered by unit tests. */
object EventBuilder {
    private val n = { v: Long -> NumberFormat.getIntegerInstance(Locale.US).format(v) }

    /**
     * Event ids must use only base32hex characters (a-v, 0-9). The date makes the id deterministic, so inserting
     * the same day twice (after a restart, a lost response or a reinstall) hits "409 already exists" instead of
     * creating a duplicate.
     */
    fun dayEventId(date: LocalDate): String = "stpd" + date.format(DateTimeFormatter.BASIC_ISO_DATE)

    fun reminderEventId(type: String): String = "stpr" + type.toByteArray().joinToString("") { "%02x".format(it) }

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
        lines += "Recorded by Stepwise"
        return lines.joinToString("\n")
    }

    fun dayEvent(row: DailyActivity, records: List<PersonalRecord>, useMiles: Boolean): JsonObject {
        val date = LocalDate.ofEpochDay(row.epochDay)
        return buildJsonObject {
            put("id", dayEventId(date))
            put("status", "confirmed")
            put("summary", title(row.totalSteps))
            put("description", description(row, records, useMiles))
            putJsonObject("start") { put("date", date.toString()) }
            putJsonObject("end") { put("date", date.plusDays(1).toString()) }
            put("transparency", "transparent")
            putJsonObject("reminders") { put("useDefault", false) }
            putJsonObject("extendedProperties") {
                putJsonObject("private") {
                    put("stepwise", "day")
                    put("epochDay", row.epochDay.toString())
                }
            }
        }
    }

    fun reminderEvent(r: CalendarReminder, today: LocalDate, zone: ZoneId): JsonObject {
        val time = LocalTime.of(r.hour, r.minute)
        val rule = when (r.type) {
            ReminderTypes.WEEKLY_REPORT -> "RRULE:FREQ=WEEKLY;BYDAY=${weekdayCode(r.dayValue)}"
            ReminderTypes.MONTHLY_REPORT -> "RRULE:FREQ=MONTHLY;BYMONTHDAY=${r.dayValue.coerceIn(1, 28)}"
            else -> "RRULE:FREQ=DAILY"
        }
        val start = today.atTime(time)
        val summary = r.title.ifBlank { ReminderTypes.defaultTitle(r.type) }
        return buildJsonObject {
            put("id", reminderEventId(r.type))
            put("status", "confirmed")
            put("summary", summary)
            put("description", "Created by Stepwise. Open the app to see your steps.")
            putJsonObject("start") { put("dateTime", start.toString() + ":00"); put("timeZone", zone.id) }
            putJsonObject("end") { put("dateTime", start.plusMinutes(15).toString() + ":00"); put("timeZone", zone.id) }
            putJsonArray("recurrence") { add(JsonPrimitive(rule)) }
            putJsonObject("reminders") {
                put("useDefault", false)
                putJsonArray("overrides") {
                    add(buildJsonObject { put("method", "popup"); put("minutes", 0) })
                }
            }
            putJsonObject("extendedProperties") { putJsonObject("private") { put("stepwise", "reminder") } }
        }
    }

    private fun weekdayCode(isoDay: Int) = listOf("MO", "TU", "WE", "TH", "FR", "SA", "SU")[(isoDay - 1).coerceIn(0, 6)]

    fun hash(event: JsonObject): String =
        MessageDigest.getInstance("SHA-256").digest(event.toString().toByteArray()).joinToString("") { "%02x".format(it) }.take(32)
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

/** Supplies a short-lived OAuth access token. Implemented with Google Identity Services in the app. */
interface TokenProvider {
    /** A valid access token for the calendar scopes, or null if the user must grant access again. */
    suspend fun accessToken(forceRefresh: Boolean = false): String?
}

sealed interface SyncOutcome {
    /** Everything that needed syncing is synced. */
    data class Done(val synced: Int, val unchanged: Int, val deletedRemotely: Int) : SyncOutcome

    /** Some items hit a temporary failure; run again later with backoff. */
    data class Retry(val synced: Int, val reason: String) : SyncOutcome

    /** The user has to authorize again (token revoked or expired and not refreshable). */
    data object NeedsReauth : SyncOutcome
    data object NotConnected : SyncOutcome
    data class Failed(val reason: String) : SyncOutcome
}

/**
 * Idempotent synchronisation of daily events and reminders to Google Calendar.
 *
 * Idempotency comes from deterministic event ids plus the stored sync record: a day is only sent when its content
 * hash changed, an insert that answers 409 is turned into an update, and an update never creates a second event.
 */
@Singleton
class CalendarSyncEngine @Inject constructor(
    private val db: StepwiseDatabase,
    private val clock: AppClock,
    private val api: CalendarApi,
    private val tokens: TokenProvider,
) {
    suspend fun syncDays(maxItems: Int = 60, restoreDeleted: Boolean = false, allHistory: Boolean = false): SyncOutcome {
        val account = db.calendar().account() ?: return SyncOutcome.NotConnected
        if (account.needsReauth) return SyncOutcome.NeedsReauth
        var token = tokens.accessToken() ?: return markReauth(account)
        val settings = db.settings().get()
        val useMiles = settings?.distanceUnit == "MI"
        val records = db.records().all()
        val horizon = if (allHistory) Long.MIN_VALUE else clock.today().toEpochDay() - 14
        val rows = db.daily().all().filter { it.epochDay >= horizon }.sortedByDescending { it.epochDay }

        var synced = 0
        var unchanged = 0
        var deleted = 0
        var processed = 0
        var retryReason: String? = null
        for (row in rows) {
            val key = "day:${row.epochDay}"
            val event = EventBuilder.dayEvent(row, records, useMiles)
            val hash = EventBuilder.hash(event)
            val existing = db.calendar().sync(key)
            if (existing?.status == CalendarSync.STATUS_SYNCED && existing.contentHash == hash) { unchanged++; continue }
            if (existing?.status == CalendarSync.STATUS_REMOTE_DELETED && !restoreDeleted) { deleted++; continue }
            if (existing?.status == CalendarSync.STATUS_FAILED && existing.contentHash == hash && !restoreDeleted && !allHistory) {
                continue // permanent failure for this exact content: do not hammer the API
            }
            if (processed >= maxItems) { retryReason = "more items waiting"; break }
            processed++

            var result = upsert(token, account, row.epochDay, event, existing?.eventId.orEmpty(), existing != null && !restoreDeleted)
            if (result is ApiResult.Unauthorized) {
                token = tokens.accessToken(forceRefresh = true) ?: return markReauth(account)
                result = upsert(token, account, row.epochDay, event, existing?.eventId.orEmpty(), existing != null && !restoreDeleted)
            }
            when (result) {
                is ApiResult.Ok -> {
                    save(key, "day", EventBuilder.dayEventId(LocalDate.ofEpochDay(row.epochDay)), hash, CalendarSync.STATUS_SYNCED, existing, "")
                    synced++
                }
                ApiResult.NotFound -> {
                    save(key, "day", existing?.eventId.orEmpty(), hash, CalendarSync.STATUS_REMOTE_DELETED, existing, "Event was deleted in Google Calendar")
                    deleted++
                }
                is ApiResult.Retryable -> {
                    save(key, "day", existing?.eventId.orEmpty(), hash, CalendarSync.STATUS_PENDING, existing, "${result.code} ${result.message}")
                    retryReason = "${result.code} ${result.message}"
                    break
                }
                is ApiResult.Failed -> save(key, "day", existing?.eventId.orEmpty(), hash, CalendarSync.STATUS_FAILED, existing, "${result.code} ${result.message}")
                ApiResult.Unauthorized -> return markReauth(account)
                ApiResult.Conflict -> save(key, "day", existing?.eventId.orEmpty(), hash, CalendarSync.STATUS_FAILED, existing, "conflict")
            }
        }
        return if (retryReason != null) SyncOutcome.Retry(synced, retryReason) else SyncOutcome.Done(synced, unchanged, deleted)
    }

    /**
     * Insert-or-update for one event. [known] means we have a record that the event exists, so we update directly
     * (and learn about a remote deletion from a 404); otherwise we insert and fall back to replace on 409.
     */
    private fun upsert(token: String, account: CalendarAccount, epochDay: Long, event: JsonObject, knownId: String, known: Boolean): ApiResult {
        val id = EventBuilder.dayEventId(LocalDate.ofEpochDay(epochDay))
        return upsertEvent(token, account.calendarId, id, event, known)
    }

    internal fun upsertEvent(token: String, calendarId: String, eventId: String, event: JsonObject, known: Boolean): ApiResult {
        if (known) {
            val r = api.patch(token, calendarId, eventId, event)
            if (r is ApiResult.Ok && r.body["status"]?.jsonPrimitive?.contentOrNull == "cancelled") return ApiResult.NotFound
            return r
        }
        val inserted = api.insert(token, calendarId, event)
        if (inserted is ApiResult.Conflict) {
            // The id already exists (earlier run, lost response, other install, or a cancelled event): overwrite it.
            return api.replace(token, calendarId, eventId, event)
        }
        return inserted
    }

    /** Creates, updates or removes the reminder events according to the stored configuration. */
    suspend fun syncReminders(): SyncOutcome {
        val account = db.calendar().account() ?: return SyncOutcome.NotConnected
        if (account.needsReauth) return SyncOutcome.NeedsReauth
        val token = tokens.accessToken() ?: return markReauth(account)
        var synced = 0
        var unchanged = 0
        for (r in db.calendar().reminders()) {
            val key = "reminder:${r.type}"
            val existing = db.calendar().sync(key)
            val id = EventBuilder.reminderEventId(r.type)
            if (!r.enabled || !account.syncReminders) {
                if (existing != null && existing.status != CalendarSync.STATUS_REMOTE_DELETED && existing.eventId.isNotEmpty()) {
                    when (val d = api.delete(token, account.calendarId, id)) {
                        is ApiResult.Ok, ApiResult.NotFound -> db.calendar().upsertSync(existing.copy(status = CalendarSync.STATUS_REMOTE_DELETED, error = "removed by user", contentHash = ""))
                        is ApiResult.Retryable -> return SyncOutcome.Retry(synced, "${d.code} ${d.message}")
                        ApiResult.Unauthorized -> return markReauth(account)
                        else -> Unit
                    }
                }
                continue
            }
            val event = EventBuilder.reminderEvent(r, clock.today(), clock.zone())
            val hash = EventBuilder.hash(event)
            if (existing?.status == CalendarSync.STATUS_SYNCED && existing.contentHash == hash) { unchanged++; continue }
            when (val res = upsertEvent(token, account.calendarId, id, event, existing?.status == CalendarSync.STATUS_SYNCED)) {
                is ApiResult.Ok -> { save(key, "reminder", id, hash, CalendarSync.STATUS_SYNCED, existing, ""); synced++ }
                ApiResult.NotFound -> {
                    // Deleted remotely: recreate, because the reminder is still enabled in the app.
                    val again = upsertEvent(token, account.calendarId, id, event, false)
                    if (again is ApiResult.Ok) { save(key, "reminder", id, hash, CalendarSync.STATUS_SYNCED, existing, ""); synced++ }
                    else save(key, "reminder", id, hash, CalendarSync.STATUS_FAILED, existing, "could not recreate")
                }
                is ApiResult.Retryable -> return SyncOutcome.Retry(synced, "${res.code} ${res.message}")
                ApiResult.Unauthorized -> return markReauth(account)
                is ApiResult.Failed -> save(key, "reminder", id, hash, CalendarSync.STATUS_FAILED, existing, "${res.code} ${res.message}")
                ApiResult.Conflict -> save(key, "reminder", id, hash, CalendarSync.STATUS_FAILED, existing, "conflict")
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

    private suspend fun markReauth(account: CalendarAccount): SyncOutcome {
        db.calendar().upsertAccount(account.copy(needsReauth = true))
        return SyncOutcome.NeedsReauth
    }

    /** Forget the account locally. Events already created stay in Google Calendar. */
    suspend fun disconnect() {
        db.calendar().deleteAccount()
        db.calendar().deleteSyncs()
    }
}
