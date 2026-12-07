package app.stepwise.data

import app.stepwise.calendar.ReminderTypes
import app.stepwise.data.db.ActivityGoal
import app.stepwise.data.db.AppSettings
import app.stepwise.data.db.CalendarReminder
import app.stepwise.data.db.DailyActivity
import app.stepwise.data.db.ManualCorrection
import app.stepwise.data.db.NotificationSettings
import app.stepwise.domain.NotificationType
import app.stepwise.domain.SourceStrategy
import app.stepwise.domain.StepSource
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.security.MessageDigest
import java.time.LocalDate
import java.time.format.DateTimeParseException

// ---------------------------------------------------------------- document model

@Serializable
data class DayDto(
    val date: String,
    val totalSteps: Long,
    val sensorSteps: Long = 0,
    val estimatedSteps: Long = 0,
    val sensorTracked: Boolean = false,
    val healthConnectSteps: Long? = null,
    val manualAdjustment: Long = 0,
    val distanceMeters: Double = 0.0,
    val activeMinutes: Int = 0,
    val dailyGoal: Int = 10_000,
    val goalReached: Boolean = false,
    val dataSource: String = "SENSOR",
)

@Serializable
data class GoalDto(val effectiveFrom: String, val defaultSteps: Int, val weekdayGoals: String = "", val minimumSteps: Int? = null)

@Serializable
data class CorrectionDto(val date: String, val delta: Long, val resultingAdjustment: Long, val note: String = "", val createdAt: Long)

@Serializable
data class NotificationDto(val type: String, val enabled: Boolean, val hour: Int, val minute: Int)

@Serializable
data class ReminderDto(val type: String, val enabled: Boolean, val hour: Int, val minute: Int, val dayValue: Int = 1, val title: String = "")

/** User preferences that make sense on another device. Folder and account details are deliberately left out. */
@Serializable
data class SettingsDto(
    val distanceUnit: String = "KM",
    val weightUnit: String = "KG",
    val themeMode: String = "SYSTEM",
    val heightCm: Int = 170,
    val weightKg: Double = 70.0,
    val sourceStrategy: String = "SENSOR_ONLY",
    val preferredSource: String = "SENSOR",
    val lowThresholdSteps: Int = 5_000,
    val inactivityHours: Int = 2,
    val backupFrequency: String = "OFF",
    val backupKeep: Int = 5,
)

@Serializable
data class StepwisePayload(
    val days: List<DayDto> = emptyList(),
    val goals: List<GoalDto> = emptyList(),
    val corrections: List<CorrectionDto> = emptyList(),
    val settings: SettingsDto? = null,
    val notifications: List<NotificationDto> = emptyList(),
    val reminders: List<ReminderDto> = emptyList(),
)

/** File envelope. [payload] is JSON text and [sha256] its checksum, so a truncated or edited file is detected. */
@Serializable
data class StepwiseDocument(
    val format: String = FORMAT,
    val schemaVersion: Int = SCHEMA_VERSION,
    val exportedAt: Long,
    val appVersion: String = "",
    val sha256: String,
    val payload: String,
) {
    companion object {
        const val FORMAT = "stepwise-export"
        const val SCHEMA_VERSION = 1
    }
}

class InvalidDocumentException(message: String) : Exception(message)

/** Reads at most [max] bytes and fails instead of exhausting memory on an oversized file. */
fun java.io.InputStream.readBounded(max: Int = Codec.MAX_FILE_BYTES): ByteArray {
    val out = java.io.ByteArrayOutputStream()
    val buf = ByteArray(8192)
    var total = 0
    while (true) {
        val n = read(buf)
        if (n < 0) break
        total += n
        if (total > max) throw java.io.IOException("The file is too large (over ${max / (1024 * 1024)} MB).")
        out.write(buf, 0, n)
    }
    return out.toByteArray()
}

object Codec {
    val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; prettyPrint = false }

    fun sha256(text: String): String =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    fun encode(payload: StepwisePayload, exportedAt: Long, appVersion: String = ""): String {
        val text = json.encodeToString(StepwisePayload.serializer(), payload)
        return json.encodeToString(
            StepwiseDocument.serializer(),
            StepwiseDocument(exportedAt = exportedAt, appVersion = appVersion, sha256 = sha256(text), payload = text),
        )
    }

    /** Parses and validates. Throws [InvalidDocumentException] with a user-readable message. */
    fun decode(text: String): StepwisePayload {
        val doc = try {
            json.decodeFromString(StepwiseDocument.serializer(), text)
        } catch (e: Exception) {
            throw InvalidDocumentException("This is not a valid Stepwise file (${e.javaClass.simpleName}).")
        }
        if (doc.format != StepwiseDocument.FORMAT) throw InvalidDocumentException("Unknown file format '${doc.format}'.")
        if (doc.schemaVersion > StepwiseDocument.SCHEMA_VERSION) {
            throw InvalidDocumentException("The file was made by a newer version of Stepwise (schema ${doc.schemaVersion}).")
        }
        if (doc.schemaVersion < 1) throw InvalidDocumentException("Unsupported schema version ${doc.schemaVersion}.")
        if (sha256(doc.payload) != doc.sha256) throw InvalidDocumentException("The file is damaged: the checksum does not match.")
        val payload = try {
            json.decodeFromString(StepwisePayload.serializer(), doc.payload)
        } catch (e: Exception) {
            throw InvalidDocumentException("The file content cannot be read (${e.javaClass.simpleName}).")
        }
        validate(payload)
        return payload
    }

    private fun bad(msg: String): Nothing = throw InvalidDocumentException(msg)

    private fun validate(p: StepwisePayload) {
        if (p.days.size > MAX_DAYS || p.goals.size > MAX_ROWS || p.corrections.size > MAX_ROWS ||
            p.notifications.size > MAX_ROWS || p.reminders.size > MAX_ROWS
        ) bad("The file contains too many entries.")
        p.days.forEach { d ->
            parseDate(d.date) ?: bad("Invalid date '${d.date}'.")
            if (d.totalSteps < 0 || d.sensorSteps < 0 || d.estimatedSteps < 0) bad("Negative steps on ${d.date}.")
            if (d.totalSteps > MAX_STEPS_PER_DAY || d.sensorSteps > MAX_STEPS_PER_DAY || d.estimatedSteps > MAX_STEPS_PER_DAY) bad("Unrealistic step count on ${d.date}.")
            if (d.healthConnectSteps != null && d.healthConnectSteps !in 0..MAX_STEPS_PER_DAY) bad("Unrealistic step count on ${d.date}.")
            if (d.manualAdjustment !in -MAX_STEPS_PER_DAY..MAX_STEPS_PER_DAY) bad("Unrealistic correction on ${d.date}.")
            if (!d.distanceMeters.isFinite() || d.distanceMeters < 0 || d.distanceMeters > 1_000_000) bad("Unrealistic distance on ${d.date}.")
            if (d.activeMinutes !in 0..1_440) bad("Invalid active minutes on ${d.date}.")
            if (d.dailyGoal !in MIN_GOAL..MAX_GOAL) bad("Invalid goal on ${d.date}.")
            if (d.dataSource !in DATA_SOURCES) bad("Unknown data source on ${d.date}.")
        }
        p.goals.forEach { g ->
            parseDate(g.effectiveFrom) ?: bad("Invalid goal date '${g.effectiveFrom}'.")
            if (g.defaultSteps !in MIN_GOAL..MAX_GOAL) bad("Invalid goal value.")
            if (g.minimumSteps != null && g.minimumSteps !in 0..MAX_GOAL) bad("Invalid minimum goal.")
            if (g.weekdayGoals.length > 200) bad("Invalid weekday goals.")
            if (g.weekdayGoals.isNotBlank() && g.weekdayGoals.split(',').any { v -> v.trim().toIntOrNull()?.let { it in 0..MAX_GOAL } != true }) bad("Invalid weekday goals.")
        }
        p.corrections.forEach { c ->
            parseDate(c.date) ?: bad("Invalid correction date '${c.date}'.")
            if (c.delta !in -MAX_STEPS_PER_DAY..MAX_STEPS_PER_DAY || c.resultingAdjustment !in -MAX_STEPS_PER_DAY..MAX_STEPS_PER_DAY) bad("Unrealistic correction.")
            if (c.note.length > MAX_TEXT) bad("A correction note is too long.")
        }
        p.notifications.forEach { n ->
            if (NotificationType.entries.none { it.name == n.type }) bad("Unknown notification type.")
            if (n.hour !in 0..23 || n.minute !in 0..59) bad("Invalid notification time.")
        }
        p.reminders.forEach { r ->
            if (r.type !in ReminderTypes.all) bad("Unknown reminder type.")
            if (r.hour !in 0..23 || r.minute !in 0..59) bad("Invalid reminder time.")
            if (r.dayValue !in 1..31) bad("Invalid reminder day.")
            if (r.title.length > MAX_TEXT) bad("A reminder title is too long.")
        }
        p.settings?.let { s ->
            if (s.distanceUnit !in setOf("KM", "MI") || s.weightUnit !in setOf("KG", "LB") || s.themeMode !in setOf("SYSTEM", "LIGHT", "DARK")) bad("Invalid settings.")
            if (s.heightCm !in 50..272 || !s.weightKg.isFinite() || s.weightKg !in 10.0..700.0) bad("Invalid height or weight.")
            if (SourceStrategy.entries.none { it.name == s.sourceStrategy } || StepSource.entries.none { it.name == s.preferredSource }) bad("Invalid step source.")
            if (s.lowThresholdSteps !in 0..MAX_GOAL || s.inactivityHours !in 1..24) bad("Invalid thresholds.")
            if (s.backupFrequency !in setOf("OFF", "DAILY", "WEEKLY") || s.backupKeep !in 1..100) bad("Invalid backup settings.")
        }
    }

    /** Values a day may carry as its source; anything else (e.g. spreadsheet formulas in a CSV) is not accepted. */
    val DATA_SOURCES = setOf(DailyActivity.SOURCE_SENSOR, DailyActivity.SOURCE_HEALTH_CONNECT, DailyActivity.SOURCE_MANUAL, DailyActivity.SOURCE_IMPORT)
    const val MIN_GOAL = 1
    const val MAX_GOAL = 300_000
    const val MAX_DAYS = 40_000
    const val MAX_ROWS = 1_000
    const val MAX_TEXT = 500
    /** Largest file that is read into memory for import or restore. */
    const val MAX_FILE_BYTES = 20 * 1024 * 1024

    const val MAX_STEPS_PER_DAY = 300_000L

    fun parseDate(text: String): LocalDate? = try { LocalDate.parse(text.trim()) } catch (_: DateTimeParseException) { null }
}

// ---------------------------------------------------------------- mapping

fun DailyActivity.toDto() = DayDto(
    date = LocalDate.ofEpochDay(epochDay).toString(), totalSteps = totalSteps, sensorSteps = sensorSteps,
    estimatedSteps = estimatedSteps, sensorTracked = sensorTracked, healthConnectSteps = healthConnectSteps,
    manualAdjustment = manualAdjustment, distanceMeters = distanceMeters, activeMinutes = activeMinutes,
    dailyGoal = dailyGoal, goalReached = goalReached, dataSource = dataSource,
)

fun DayDto.toEntity(now: Long) = DailyActivity(
    epochDay = LocalDate.parse(date).toEpochDay(), sensorSteps = sensorSteps, estimatedSteps = estimatedSteps,
    sensorTracked = sensorTracked, healthConnectSteps = healthConnectSteps, manualAdjustment = manualAdjustment,
    totalSteps = totalSteps, distanceMeters = distanceMeters, activeMinutes = activeMinutes, dailyGoal = dailyGoal,
    goalReached = goalReached, dataSource = dataSource, lastUpdate = now,
)

fun AppSettings.toDto() = SettingsDto(
    distanceUnit, weightUnit, themeMode, heightCm, weightKg, sourceStrategy, preferredSource, lowThresholdSteps,
    inactivityHours, backupFrequency, backupKeep,
)

// ---------------------------------------------------------------- CSV

object Csv {
    val HEADER = "Date,Steps,Distance_km,Active_minutes,Goal,Goal_completed,Manual_adjustment,Data_source"

    fun export(days: List<DailyActivity>): String = buildString {
        append(HEADER).append('\n')
        days.sortedBy { it.epochDay }.forEach { d ->
            append(LocalDate.ofEpochDay(d.epochDay)).append(',')
                .append(d.totalSteps).append(',')
                .append("%.3f".format(java.util.Locale.US, d.distanceMeters / 1000.0)).append(',')
                .append(d.activeMinutes).append(',')
                .append(d.dailyGoal).append(',')
                .append(d.goalReached).append(',')
                .append(d.manualAdjustment).append(',')
                .append(d.dataSource).append('\n')
        }
    }

    data class ParseResult(val days: List<DayDto>, val errors: List<String>)

    /** Reads files in the export format (and any CSV with at least the Date and Steps columns). */
    fun parse(text: String): ParseResult {
        val lines = text.removePrefix("\uFEFF").lines().filter { it.isNotBlank() }
        if (lines.size > Codec.MAX_DAYS + 1) return ParseResult(emptyList(), listOf("The file has too many rows."))
        if (lines.isEmpty()) return ParseResult(emptyList(), listOf("The file is empty."))
        val header = lines.first().split(',').map { it.trim().lowercase() }
        val iDate = header.indexOf("date")
        val iSteps = header.indexOf("steps")
        if (iDate < 0 || iSteps < 0) return ParseResult(emptyList(), listOf("The header needs at least the columns Date and Steps."))
        fun col(name: String) = header.indexOf(name)
        val iDist = col("distance_km"); val iActive = col("active_minutes"); val iGoal = col("goal")
        val iDone = col("goal_completed"); val iSrc = col("data_source")
        val days = mutableListOf<DayDto>()
        val errors = mutableListOf<String>()
        lines.drop(1).forEachIndexed { idx, line ->
            val n = idx + 2
            val c = line.split(',').map { it.trim() }
            val date = c.getOrNull(iDate)?.let { Codec.parseDate(it) }
            val steps = c.getOrNull(iSteps)?.toLongOrNull()
            when {
                date == null -> errors += "Line $n: invalid date."
                steps == null || steps < 0 -> errors += "Line $n: invalid step count."
                steps > Codec.MAX_STEPS_PER_DAY -> errors += "Line $n: unrealistic step count."
                else -> {
                    val goal = c.getOrNull(iGoal)?.toIntOrNull()?.takeIf { it in Codec.MIN_GOAL..Codec.MAX_GOAL } ?: 10_000
                    days += DayDto(
                        date = date.toString(), totalSteps = steps,
                        // A CSV only carries totals; they are kept as a manual adjustment so that the sensor
                        // columns stay truthful (nothing was measured by this device).
                        manualAdjustment = steps,
                        distanceMeters = ((c.getOrNull(iDist)?.toDoubleOrNull()?.takeIf { it.isFinite() } ?: 0.0) * 1000.0).coerceIn(0.0, 1_000_000.0),
                        activeMinutes = (c.getOrNull(iActive)?.toIntOrNull() ?: 0).coerceIn(0, 1_440),
                        dailyGoal = goal,
                        goalReached = c.getOrNull(iDone)?.toBooleanStrictOrNull() ?: (steps >= goal),
                        dataSource = c.getOrNull(iSrc)?.takeIf { it in Codec.DATA_SOURCES } ?: DailyActivity.SOURCE_IMPORT,
                    )
                }
            }
        }
        return ParseResult(days, errors)
    }
}

// ---------------------------------------------------------------- import planning

enum class ConflictPolicy { KEEP_EXISTING, OVERWRITE }

data class ImportPreview(
    val newDays: List<DayDto>,
    val identical: List<DayDto>,
    /** Pairs of (existing, incoming) that differ on the same date. */
    val conflicts: List<Pair<DailyActivity, DayDto>>,
    val errors: List<String>,
) {
    val total get() = newDays.size + identical.size + conflicts.size
}

object ImportPlanner {
    fun plan(existing: List<DailyActivity>, incoming: List<DayDto>, errors: List<String> = emptyList()): ImportPreview {
        val byDay = existing.associateBy { it.epochDay }
        val deduped = incoming.associateBy { it.date }.values.toList() // the last duplicate within a file wins
        val fresh = mutableListOf<DayDto>()
        val same = mutableListOf<DayDto>()
        val diff = mutableListOf<Pair<DailyActivity, DayDto>>()
        for (d in deduped) {
            val e = byDay[LocalDate.parse(d.date).toEpochDay()]
            when {
                e == null -> fresh += d
                e.totalSteps == d.totalSteps -> same += d
                else -> diff += e to d
            }
        }
        val dupCount = incoming.size - deduped.size
        return ImportPreview(
            fresh, same, diff,
            errors + if (dupCount > 0) listOf("$dupCount duplicate date(s) inside the file were merged.") else emptyList(),
        )
    }
}

// ---------------------------------------------------------------- repository integration

fun goalToDto(g: ActivityGoal) = GoalDto(LocalDate.ofEpochDay(g.effectiveFromEpochDay).toString(), g.defaultSteps, g.weekdayGoals, g.minimumSteps)
fun correctionToDto(c: ManualCorrection) = CorrectionDto(LocalDate.ofEpochDay(c.epochDay).toString(), c.delta, c.resultingAdjustment, c.note, c.createdAt)
fun notificationToDto(n: NotificationSettings) = NotificationDto(n.type, n.enabled, n.hour, n.minute)
fun reminderToDto(r: CalendarReminder) = ReminderDto(r.type, r.enabled, r.hour, r.minute, r.dayValue, r.title)
