package com.savindu.slate.sync

import android.accounts.Account
import android.app.Activity
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.credentials.ClearCredentialStateRequest
import androidx.credentials.CredentialManager
import androidx.credentials.CustomCredential
import androidx.credentials.GetCredentialRequest
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.GetCredentialException
import com.google.android.gms.auth.GoogleAuthUtil
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.Scope
import com.google.android.gms.tasks.Task
import com.google.android.libraries.identity.googleid.GetSignInWithGoogleOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import javax.net.ssl.HttpsURLConnection
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Manages Google Sign-In (Jetpack Credential Manager) and Google Drive OAuth2 scope authorization
 * (Google Identity Services `AuthorizationClient`) without pulling in heavy Google API client SDKs.
 */
class DriveAuthManager(context: Context) {

    private val appContext = context.applicationContext
    private val tokenMutex = Mutex()

    @Volatile
    private var cachedToken: String? = null

    @Volatile
    private var cachedTokenScopeDriveFile: Boolean? = null

    @Volatile
    private var cachedTokenExpiresAtMs: Long = 0L

    companion object {
        private const val TAG = "DriveAuthManager"
        const val SCOPE_DRIVE_APPDATA = "https://www.googleapis.com/auth/drive.appdata"
        const val SCOPE_DRIVE_FILE = "https://www.googleapis.com/auth/drive.file"
        private const val SCOPE_EMAIL = "https://www.googleapis.com/auth/userinfo.email"
        private const val SCOPE_PROFILE = "https://www.googleapis.com/auth/userinfo.profile"

        // Public Web OAuth 2.0 Client ID provisioned for this project (fallback if resource missing in CI)
        private const val FALLBACK_WEB_CLIENT_ID =
            "87091440161-bhe41g9jdgdlavl8eu71keg67gq6cuo7.apps.googleusercontent.com"

        private const val TOKEN_CACHE_TTL_MS = 50L * 60L * 1000L // 50 minutes
    }

    sealed interface AuthStepResult {
        data class Authorized(
            val email: String,
            val displayName: String?,
            val accessToken: String
        ) : AuthStepResult

        data class NeedsConsentResolution(
            val pendingIntent: PendingIntent,
            val pendingEmail: String?,
            val pendingDisplayName: String?
        ) : AuthStepResult

        data class Cancelled(val message: String) : AuthStepResult
        data class Failed(val message: String) : AuthStepResult
    }

    private fun resolveWebClientId(): String {
        val resId = appContext.resources.getIdentifier(
            "default_web_client_id",
            "string",
            appContext.packageName
        )
        if (resId != 0) {
            val fromRes = appContext.getString(resId).trim()
            if (fromRes.isNotEmpty()) return fromRes
        }
        return FALLBACK_WEB_CLIENT_ID
    }

    private fun buildScopes(useDriveFileScope: Boolean): List<Scope> {
        val driveScope = if (useDriveFileScope) SCOPE_DRIVE_FILE else SCOPE_DRIVE_APPDATA
        return listOf(
            Scope(driveScope),
            Scope(SCOPE_EMAIL),
            Scope(SCOPE_PROFILE)
        )
    }

    /**
     * Step 1: Runs interactive Google Sign-In via Credential Manager (if not yet signed in) to select
     * the account & capture email, then requests the Drive scope via GIS `AuthorizationClient`.
     */
    suspend fun beginInteractiveSignInAndAuthorize(
        activity: Activity,
        useDriveFileScope: Boolean,
        existingEmail: String? = null,
        existingDisplayName: String? = null
    ): AuthStepResult {
        var resolvedEmail = existingEmail
        var resolvedName = existingDisplayName

        if (resolvedEmail.isNullOrBlank()) {
            val credentialManager = CredentialManager.create(activity)
            val signInOption = GetSignInWithGoogleOption.Builder(resolveWebClientId()).build()
            val request = GetCredentialRequest.Builder()
                .addCredentialOption(signInOption)
                .build()

            try {
                val result = credentialManager.getCredential(activity, request)
                val cred = result.credential
                if (cred is CustomCredential &&
                    cred.type == GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL
                ) {
                    val googleId = GoogleIdTokenCredential.createFrom(cred.data)
                    resolvedEmail = googleId.id
                    resolvedName = googleId.displayName
                }
            } catch (cancelEx: GetCredentialCancellationException) {
                Log.w(TAG, "Google Sign-In cancelled or certificate check failed", cancelEx)
                return AuthStepResult.Cancelled("Sign-in cancelled")
            } catch (credEx: GetCredentialException) {
                // Fall back cleanly to GIS AuthorizationClient's built-in account selector + consent
                Log.w(TAG, "CredentialManager fallback to GIS AuthorizationClient: ${credEx.message}")
            } catch (t: Throwable) {
                Log.w(TAG, "CredentialManager unexpected error, falling back to GIS", t)
            }
        }

        return requestDriveScopeInternal(
            context = activity,
            useDriveFileScope = useDriveFileScope,
            accountEmail = resolvedEmail,
            displayName = resolvedName
        )
    }

    /**
     * Requests Drive scope (`drive.appdata` or `drive.file`) for a known or newly selected account.
     */
    suspend fun requestDriveScopeInternal(
        context: Context,
        useDriveFileScope: Boolean,
        accountEmail: String?,
        displayName: String?
    ): AuthStepResult {
        return try {
            val reqBuilder = AuthorizationRequest.builder()
                .setRequestedScopes(buildScopes(useDriveFileScope))
            if (!accountEmail.isNullOrBlank()) {
                reqBuilder.setAccount(Account(accountEmail, "com.google"))
            }

            val authResult = Identity.getAuthorizationClient(context)
                .authorize(reqBuilder.build())
                .awaitTask()

            if (authResult.hasResolution()) {
                val pi = authResult.pendingIntent
                if (pi != null) {
                    return AuthStepResult.NeedsConsentResolution(
                        pendingIntent = pi,
                        pendingEmail = accountEmail,
                        pendingDisplayName = displayName
                    )
                }
            }

            val token = authResult.accessToken
            if (token.isNullOrBlank()) {
                return AuthStepResult.Failed("Unable to acquire Google Drive access token")
            }

            cacheAccessToken(token, useDriveFileScope)
            val (finalEmail, finalName) = ensureAccountProfile(token, accountEmail, displayName)
            AuthStepResult.Authorized(
                email = finalEmail,
                displayName = finalName,
                accessToken = token
            )
        } catch (apiEx: ApiException) {
            Log.w(TAG, "AuthorizationClient error: ${apiEx.statusCode}", apiEx)
            AuthStepResult.Failed("Google Drive authorization failed (${apiEx.statusCode})")
        } catch (t: Throwable) {
            Log.w(TAG, "Authorization error", t)
            AuthStepResult.Failed(t.localizedMessage ?: "Google Drive authorization failed")
        }
    }

    /**
     * Step 2: Completes authorization after the user approves the GIS consent PendingIntent sheet.
     */
    suspend fun handleConsentIntentResult(
        data: Intent?,
        useDriveFileScope: Boolean,
        pendingEmail: String?,
        pendingDisplayName: String?
    ): AuthStepResult {
        if (data == null) {
            return AuthStepResult.Cancelled("Google Drive permission was not granted")
        }
        return try {
            val authResult = Identity.getAuthorizationClient(appContext)
                .getAuthorizationResultFromIntent(data)
            val token = authResult.accessToken
            if (token.isNullOrBlank()) {
                return AuthStepResult.Cancelled("Google Drive permission cancelled")
            }
            cacheAccessToken(token, useDriveFileScope)
            val (finalEmail, finalName) = ensureAccountProfile(token, pendingEmail, pendingDisplayName)
            AuthStepResult.Authorized(
                email = finalEmail,
                displayName = finalName,
                accessToken = token
            )
        } catch (apiEx: ApiException) {
            AuthStepResult.Failed("Drive permission failed (${apiEx.statusCode})")
        } catch (t: Throwable) {
            AuthStepResult.Failed(t.localizedMessage ?: "Drive permission failed")
        }
    }

    /**
     * Silently obtains or refreshes an OAuth2 Bearer access token for background sync, autosave,
     * 30s collaboration polling, WorkManager, and HTTP 401 token refresh.
     */
    suspend fun getValidAccessToken(
        useDriveFileScope: Boolean,
        signedInEmail: String?,
        forceRefresh: Boolean = false,
        staleTokenToClear: String? = null
    ): String? = tokenMutex.withLock {
        if (signedInEmail.isNullOrBlank()) return@withLock null

        if (forceRefresh || !staleTokenToClear.isNullOrBlank()) {
            val toInvalidate = staleTokenToClear ?: cachedToken
            cachedToken = null
            cachedTokenExpiresAtMs = 0L
            if (!toInvalidate.isNullOrBlank()) {
                withContext(Dispatchers.IO) {
                    try {
                        GoogleAuthUtil.clearToken(appContext, toInvalidate)
                    } catch (_: Throwable) {
                    }
                }
            }
        }

        val now = System.currentTimeMillis()
        val existing = cachedToken
        if (!forceRefresh &&
            !existing.isNullOrBlank() &&
            cachedTokenScopeDriveFile == useDriveFileScope &&
            now < cachedTokenExpiresAtMs
        ) {
            return@withLock existing
        }

        return@withLock try {
            val req = AuthorizationRequest.builder()
                .setRequestedScopes(buildScopes(useDriveFileScope))
                .setAccount(Account(signedInEmail, "com.google"))
                .build()

            val result = Identity.getAuthorizationClient(appContext)
                .authorize(req)
                .awaitTask()

            if (result.hasResolution() || result.accessToken.isNullOrBlank()) {
                null
            } else {
                val fresh = result.accessToken!!
                cacheAccessToken(fresh, useDriveFileScope)
                fresh
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Silent token acquisition failed: ${t.message}")
            null
        }
    }

    suspend fun signOut() {
        tokenMutex.withLock {
            val prev = cachedToken
            cachedToken = null
            cachedTokenScopeDriveFile = null
            cachedTokenExpiresAtMs = 0L
            if (!prev.isNullOrBlank()) {
                withContext(Dispatchers.IO) {
                    try {
                        GoogleAuthUtil.clearToken(appContext, prev)
                    } catch (_: Throwable) {
                    }
                }
            }
        }
        try {
            CredentialManager.create(appContext).clearCredentialState(ClearCredentialStateRequest())
        } catch (_: Throwable) {
        }
    }

    private fun cacheAccessToken(token: String, useDriveFileScope: Boolean) {
        cachedToken = token
        cachedTokenScopeDriveFile = useDriveFileScope
        cachedTokenExpiresAtMs = System.currentTimeMillis() + TOKEN_CACHE_TTL_MS
    }

    private suspend fun ensureAccountProfile(
        accessToken: String,
        knownEmail: String?,
        knownName: String?
    ): Pair<String, String?> = withContext(Dispatchers.IO) {
        if (!knownEmail.isNullOrBlank()) {
            return@withContext knownEmail to knownName
        }
        try {
            val conn = (URL("https://www.googleapis.com/oauth2/v3/userinfo").openConnection()
                as HttpsURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 10_000
                readTimeout = 10_000
                setRequestProperty("Authorization", "Bearer $accessToken")
            }
            try {
                if (conn.responseCode == HttpURLConnection.HTTP_OK) {
                    val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                    val json = JSONObject(body)
                    val email = json.optString("email", "").ifBlank { "Google Account" }
                    val name = json.optString("name", "").ifBlank { null }
                    return@withContext email to name
                }
            } finally {
                conn.disconnect()
            }
        } catch (_: Throwable) {
        }
        "Google Account" to knownName
    }
}

private suspend fun <T> Task<T>.awaitTask(): T = suspendCancellableCoroutine { cont ->
    addOnCompleteListener { task ->
        if (task.isCanceled) {
            cont.cancel()
        } else {
            val err = task.exception
            if (err != null) {
                cont.resumeWithException(err)
            } else {
                cont.resume(task.result)
            }
        }
    }
}
