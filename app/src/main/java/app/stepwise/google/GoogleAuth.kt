package app.stepwise.google

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import app.stepwise.calendar.TokenProvider
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.AuthorizationResult
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.Scope
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.suspendCancellableCoroutine
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume

object GoogleScopes {
    const val CALENDAR_EVENTS = "https://www.googleapis.com/auth/calendar.events"
    const val CALENDAR_LIST = "https://www.googleapis.com/auth/calendar.calendarlist.readonly"
    const val DRIVE_APPDATA = "https://www.googleapis.com/auth/drive.appdata"

    val calendar = listOf(CALENDAR_EVENTS, CALENDAR_LIST)
    val drive = listOf(DRIVE_APPDATA)
}

sealed interface AuthStep {
    /** Access was already granted: here is a short-lived access token. */
    data class Token(val accessToken: String) : AuthStep

    /** The user has to approve the scopes: launch this pending intent from an Activity. */
    data class NeedsConsent(val pendingIntent: PendingIntent) : AuthStep
    data class Failed(val message: String) : AuthStep
}

/**
 * Google Identity Services authorization (the AuthorizationClient API; the old GoogleSignIn scopes flow is
 * deprecated). Only the minimum scopes are requested. No client secret exists in the app: the OAuth client is an
 * Android client matched by package name and signing certificate (see docs/GOOGLE_CALENDAR_SETUP.md).
 * Access tokens are held only in memory for the duration of a call; nothing is written to disk.
 */
@Singleton
class GoogleAuthorizer @Inject constructor(@ApplicationContext private val context: Context) : TokenProvider {

    private fun request(scopes: List<String>) =
        AuthorizationRequest.builder().setRequestedScopes(scopes.map { Scope(it) }).build()

    suspend fun authorize(scopes: List<String>): AuthStep = suspendCancellableCoroutine { cont ->
        Identity.getAuthorizationClient(context).authorize(request(scopes))
            .addOnSuccessListener { r: AuthorizationResult ->
                val step = when {
                    r.hasResolution() -> r.pendingIntent?.let { AuthStep.NeedsConsent(it) } ?: AuthStep.Failed("no consent intent")
                    r.accessToken != null -> AuthStep.Token(r.accessToken!!)
                    else -> AuthStep.Failed("no access token")
                }
                if (cont.isActive) cont.resume(step)
            }
            .addOnFailureListener { e -> if (cont.isActive) cont.resume(AuthStep.Failed(e.message ?: e.javaClass.simpleName)) }
    }

    /** Reads the token out of the intent returned by the consent screen. */
    fun tokenFromConsent(data: Intent?): String? =
        runCatching { Identity.getAuthorizationClient(context).getAuthorizationResultFromIntent(data).accessToken }.getOrNull()

    /** Silent token for background work. A stale token is refreshed by the Play services call itself. */
    override suspend fun accessToken(forceRefresh: Boolean): String? =
        (authorize(GoogleScopes.calendar) as? AuthStep.Token)?.accessToken

    suspend fun driveToken(): String? = (authorize(GoogleScopes.drive) as? AuthStep.Token)?.accessToken

    /** Revokes the grant so that the next use asks again. */
    suspend fun revokeCalendar(): Boolean = suspendCancellableCoroutine { cont ->
        Identity.getAuthorizationClient(context)
            .revokeAccess(com.google.android.gms.auth.api.identity.RevokeAccessRequest.builder().setScopes(GoogleScopes.calendar.map { Scope(it) }).build())
            .addOnSuccessListener { if (cont.isActive) cont.resume(true) }
            .addOnFailureListener { if (cont.isActive) cont.resume(false) }
    }
}
