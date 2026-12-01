package app.stepwise.health

import app.stepwise.data.StepRepository

sealed interface HealthSyncOutcome {
    data class Synced(val days: Int) : HealthSyncOutcome

    /** The user revoked (or never granted) the permission: nothing is read and nothing is changed. */
    data object NeedsPermission : HealthSyncOutcome
    data object Unavailable : HealthSyncOutcome
    data object Retry : HealthSyncOutcome
}

object HealthSync {
    /** Reads recent daily totals and stores them. Revoked permission is a normal outcome, not an error. */
    suspend fun run(gateway: HealthConnectGateway, repository: StepRepository): HealthSyncOutcome =
        when (val r = gateway.readRecent()) {
            is HealthReadResult.Totals -> {
                repository.applyHealthConnectTotals(r.days)
                repository.updateSettings { it.copy(healthConnectOrigins = r.origins.joinToString(",")) }
                HealthSyncOutcome.Synced(r.days.size)
            }
            HealthReadResult.PermissionMissing -> {
                repository.updateSettings { it.copy(healthConnectEnabled = false) }
                HealthSyncOutcome.NeedsPermission
            }
            HealthReadResult.Unavailable -> HealthSyncOutcome.Unavailable
            is HealthReadResult.Error -> HealthSyncOutcome.Retry
        }
}
