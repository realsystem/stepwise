package app.stepwise.health

import android.content.Context
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.StepsRecord
import androidx.health.connect.client.request.AggregateGroupByPeriodRequest
import androidx.health.connect.client.time.TimeRangeFilter
import app.stepwise.data.AppClock
import dagger.hilt.android.qualifiers.ApplicationContext
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.Period
import javax.inject.Inject
import javax.inject.Singleton

enum class HealthConnectStatus { AVAILABLE, NOT_INSTALLED, UPDATE_REQUIRED, UNSUPPORTED }

sealed interface HealthReadResult {
    data class Totals(val days: Map<LocalDate, Long>, val origins: Set<String>) : HealthReadResult
    data object PermissionMissing : HealthReadResult
    data object Unavailable : HealthReadResult
    data class Error(val message: String) : HealthReadResult
}

/**
 * Read-only access to step totals in Health Connect. Stepwise never writes steps to Health Connect, so its own
 * sensor data cannot come back to it as a second copy. Health Connect's aggregate API already removes overlaps
 * between apps using the user's source priority; Stepwise then selects exactly one source per day (see
 * SourceReconciler) and never adds the two together.
 */
@Singleton
class HealthConnectGateway @Inject constructor(
    @ApplicationContext private val context: Context,
    private val clock: AppClock,
) {
    val readPermission: String = HealthPermission.getReadPermission(StepsRecord::class)
    val permissions: Set<String> = setOf(readPermission)

    fun status(): HealthConnectStatus = when (HealthConnectClient.getSdkStatus(context)) {
        HealthConnectClient.SDK_AVAILABLE -> HealthConnectStatus.AVAILABLE
        HealthConnectClient.SDK_UNAVAILABLE_PROVIDER_UPDATE_REQUIRED -> HealthConnectStatus.UPDATE_REQUIRED
        else -> HealthConnectStatus.NOT_INSTALLED
    }

    private fun client() = HealthConnectClient.getOrCreate(context)

    suspend fun hasPermission(): Boolean = status() == HealthConnectStatus.AVAILABLE &&
        runCatching { client().permissionController.getGrantedPermissions().containsAll(permissions) }.getOrDefault(false)

    /** Daily totals for [from]..[to] inclusive, grouped by local day. */
    suspend fun readDailyTotals(from: LocalDate, to: LocalDate): HealthReadResult {
        if (status() != HealthConnectStatus.AVAILABLE) return HealthReadResult.Unavailable
        return try {
            if (!client().permissionController.getGrantedPermissions().containsAll(permissions)) {
                return HealthReadResult.PermissionMissing
            }
            val groups = client().aggregateGroupByPeriod(
                AggregateGroupByPeriodRequest(
                    metrics = setOf(StepsRecord.COUNT_TOTAL),
                    timeRangeFilter = TimeRangeFilter.between(from.atStartOfDay(), LocalDateTime.of(to.plusDays(1), java.time.LocalTime.MIDNIGHT)),
                    timeRangeSlicer = Period.ofDays(1),
                ),
            )
            val origins = HashSet<String>()
            val days = HashMap<LocalDate, Long>()
            for (g in groups) {
                val steps = g.result[StepsRecord.COUNT_TOTAL] ?: continue // no data for that day: leave it unknown
                days[g.startTime.toLocalDate()] = steps
                g.result.dataOrigins.forEach { origins += it.packageName }
            }
            HealthReadResult.Totals(days, origins)
        } catch (e: SecurityException) {
            HealthReadResult.PermissionMissing
        } catch (e: Exception) {
            HealthReadResult.Error(e.javaClass.simpleName)
        }
    }

    /** Recent history: Health Connect only shares about 30 days from the time permission was granted. */
    suspend fun readRecent(days: Int = 30): HealthReadResult {
        val today = clock.today()
        return readDailyTotals(today.minusDays(days.toLong()), today)
    }
}
