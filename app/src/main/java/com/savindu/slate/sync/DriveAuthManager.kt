package com.savindu.slate.sync

import android.accounts.Account
import android.app.Activity
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.util.Log
import com.google.android.gms.auth.GoogleAuthUtil
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.AuthorizationResult
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.api.Scope
import com.google.android.gms.tasks.Task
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
 * Manages Google Drive OAuth2 authorization (`drive.file` scope) via Google Identity Services
 * `AuthorizationClient` with zero heavy client SDK dependencies.
 *
 * Uses single-step GIS `AuthorizationClient` directly so account selection + Drive `drive.file`
 * consent happen in one unified Google sheet without two-popup races or CredentialManager
 * `[28444]` cancellations.
 */
class DriveAuthManager(
    context: Context,
    private val metaStore: SyncMetadataStore
) {

    private val appContext = context.applicationContext
    private val tokenMutex = Mutex()

    @Volatile
    private var cachedToken: String? = null

    @Volatile
    private var cachedTokenExpiresAtMs: Long = 0L

    @Volatile
    var pendingResolutionIntent: PendingIntent? = null
        private set

    companion object {
        private const val TAG = "DriveAuthManager"
        const val SCOPE_DRIVE_FILE = "https://www.googleapis.com/auth/drive.file"
        private const val SCOPE_EMAIL = "https://www.googleapis.com/auth/userinfo.email"
        private const val SCOPE_PROFILE = "https://www.googleapis.com/auth/userinfo.profile"

        private const val TOKEN_CACHE_TTL_MS = 50L * 60L * 1000L // 50 minutes
    }

    sealed interface AuthStepResult {
        data class Authorized(
            val email: String,
            val displayName: String?,
            val accessToken: String,
            val expiresAtMs: Long
        ) : AuthStepResult

        data class NeedsConsentResolution(
            val pendingIntent: PendingIntent,
            val pendingEmail: String?,
            val pendingDisplayName: String?
        ) : AuthStepResult

        data class Cancelled(val message: String) : AuthStepResult
        data class Failed(val message: String) : AuthStepResult
    }

    private fun requiredScopes(): List<Scope> = listOf(
        Scope(SCOPE_DRIVE_FILE),
        Scope(SCOPE_EMAIL),
        Scope(SCOPE_PROFILE)
    )

    /**
     * Initiates interactive Google account selection + `drive.file` authorization via GIS.
     */
    suspend fun beginInteractiveSignInAndAuthorize(
        activity: Activity,
        existingEmail: String? = null,
        existingDisplayName: String? = null
    ): AuthStepResult {
        val validExistingEmail = existingEmail?.takeIf { it.contains("@") }
        return try {
            val authResult = authorizeWithOptionalAccountFallback(
                context = activity,
                accountEmail = validExistingEmail
            )

            if (authResult.hasResolution()) {
                val pi = authResult.pendingIntent
                if (pi != null) {
                    pendingResolutionIntent = pi
                    return AuthStepResult.NeedsConsentResolution(
                        pendingIntent = pi,
                        pendingEmail = validExistingEmail,
                        pendingDisplayName = existingDisplayName
                    )
                }
            }

            val token = authResult.accessToken
            if (token.isNullOrBlank()) {
                return AuthStepResult.Failed("Unable to acquire Google Drive access token")
            }

            pendingResolutionIntent = null
            val expiresAt = cacheAccessToken(token)
            val (finalEmail, finalName) = ensureAccountProfile(
                accessToken = token,
                knownEmail = validExistingEmail,
                knownName = existingDisplayName
            )
            AuthStepResult.Authorized(
                email = finalEmail,
                displayName = finalName,
                accessToken = token,
                expiresAtMs = expiresAt
            )
        } catch (apiEx: ApiException) {
            if (apiEx.statusCode == CommonStatusCodes.CANCELED) {
                return AuthStepResult.Cancelled("Sign-in cancelled")
            }
            Log.w(TAG, "AuthorizationClient error: ${apiEx.statusCode}", apiEx)
            AuthStepResult.Failed("Google Drive sign-in failed (${apiEx.statusCode})")
        } catch (t: Throwable) {
            Log.w(TAG, "Authorization error", t)
            AuthStepResult.Failed(t.localizedMessage ?: "Google Drive authorization failed")
        }
    }

    /**
     * Completes authorization after the user approves the GIS consent PendingIntent sheet.
     */
    suspend fun handleConsentIntentResult(
        resultCode: Int,
        data: Intent?,
        pendingEmail: String?,
        pendingDisplayName: String?
    ): AuthStepResult {
        if (data == null) {
            if (resultCode == Activity.RESULT_CANCELED) {
                return AuthStepResult.Cancelled("Sign-in cancelled")
            }
            return AuthStepResult.Failed("Google Drive permission was not granted")
        }
        return try {
            val authResult = Identity.getAuthorizationClient(appContext)
                .getAuthorizationResultFromIntent(data)

            if (authResult.hasResolution()) {
                val nextPi = authResult.pendingIntent
                if (nextPi != null) {
                    pendingResolutionIntent = nextPi
                    return AuthStepResult.NeedsConsentResolution(
                        pendingIntent = nextPi,
                        pendingEmail = pendingEmail,
                        pendingDisplayName = pendingDisplayName
                    )
                }
            }

            val token = authResult.accessToken
            if (token.isNullOrBlank()) {
                return AuthStepResult.Cancelled("Google Drive permission cancelled")
            }

            pendingResolutionIntent = null
            val expiresAt = cacheAccessToken(token)
            val validKnownEmail = pendingEmail?.takeIf { it.contains("@") }
            val (finalEmail, finalName) = ensureAccountProfile(
                accessToken = token,
                knownEmail = validKnownEmail,
                knownName = pendingDisplayName
            )
            AuthStepResult.Authorized(
                email = finalEmail,
                displayName = finalName,
                accessToken = token,
                expiresAtMs = expiresAt
            )
        } catch (apiEx: ApiException) {
            if (apiEx.statusCode == CommonStatusCodes.CANCELED) {
                return AuthStepResult.Cancelled("Sign-in cancelled")
            }
            AuthStepResult.Failed("Drive permission failed (${apiEx.statusCode})")
        } catch (t: Throwable) {
            AuthStepResult.Failed(t.localizedMessage ?: "Drive permission failed")
        }
    }

    /**
     * Silently obtains or refreshes an OAuth2 Bearer access token for immediate uploads,
     * autosave, connectivity restoration, WorkManager, and HTTP 401 token refresh.
     */
    suspend fun getValidAccessToken(
        signedInEmail: String?,
        forceRefresh: Boolean = false,
        staleTokenToClear: String? = null
    ): String? = tokenMutex.withLock {
        if (signedInEmail.isNullOrBlank()) return@withLock null

        val persisted = metaStore.readState()

        if (forceRefresh || !staleTokenToClear.isNullOrBlank()) {
            val toInvalidate = staleTokenToClear ?: cachedToken ?: persisted.cachedAccessToken
            cachedToken = null
            cachedTokenExpiresAtMs = 0L
            metaStore.cacheToken(null, 0L)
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

        // 1. Check in-memory cached token
        val memToken = cachedToken
        if (!forceRefresh && !memToken.isNullOrBlank() && now < cachedTokenExpiresAtMs) {
            return@withLock memToken
        }

        // 2. Check persisted token in SyncMetadataStore (survives app restarts & WorkManager runs)
        val diskToken = persisted.cachedAccessToken
        if (!forceRefresh && !diskToken.isNullOrBlank() && now < persisted.cachedTokenExpiresAtMs) {
            cachedToken = diskToken
            cachedTokenExpiresAtMs = persisted.cachedTokenExpiresAtMs
            return@withLock diskToken
        }

        // 3. Silently request fresh token from Google Identity Services AuthorizationClient
        return@withLock try {
            val validEmail = signedInEmail.takeIf { it.contains("@") }
                ?: persisted.lastSyncedAccountEmail?.takeIf { it.contains("@") }

            val result = authorizeWithOptionalAccountFallback(
                context = appContext,
                accountEmail = validEmail
            )

            if (result.hasResolution()) {
                pendingResolutionIntent = result.pendingIntent
                null
            } else {
                val fresh = result.accessToken
                if (fresh.isNullOrBlank()) {
                    null
                } else {
                    pendingResolutionIntent = null
                    val expiresAt = cacheAccessToken(fresh)
                    metaStore.cacheToken(fresh, expiresAt)
                    fresh
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Silent token acquisition failed: ${t.message}")
            null
        }
    }

    suspend fun signOut() {
        tokenMutex.withLock {
            val persisted = metaStore.readState()
            val prev = cachedToken ?: persisted.cachedAccessToken
            cachedToken = null
            cachedTokenExpiresAtMs = 0L
            pendingResolutionIntent = null
            metaStore.cacheToken(null, 0L)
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
            @Suppress("DEPRECATION")
            Identity.getSignInClient(appContext).signOut()
        } catch (_: Throwable) {
        }
    }

    private suspend fun authorizeWithOptionalAccountFallback(
        context: Context,
        accountEmail: String?
    ): AuthorizationResult {
        val scopes = requiredScopes()
        if (!accountEmail.isNullOrBlank() && accountEmail.contains("@")) {
            try {
                val withAccount = AuthorizationRequest.builder()
                    .setRequestedScopes(scopes)
                    .setAccount(Account(accountEmail, "com.google"))
                    .build()
                return Identity.getAuthorizationClient(context)
                    .authorize(withAccount)
                    .awaitTask()
            } catch (t: Throwable) {
                Log.w(TAG, "Authorize with explicit account failed, retrying account-agnostic: ${t.message}")
            }
        }
        val withoutAccount = AuthorizationRequest.builder()
            .setRequestedScopes(scopes)
            .build()
        return Identity.getAuthorizationClient(context)
            .authorize(withoutAccount)
            .awaitTask()
    }

    private fun cacheAccessToken(token: String): Long {
        val expiresAt = System.currentTimeMillis() + TOKEN_CACHE_TTL_MS
        cachedToken = token
        cachedTokenExpiresAtMs = expiresAt
        return expiresAt
    }

    /**
     * Resolves the signed-in Google account email and display name:
     * 1. Queries Google Drive `about` endpoint (`drive.file` natively permits `about?fields=user`)
     * 2. Falls back to OAuth2 `/oauth2/v3/userinfo`
     */
    private suspend fun ensureAccountProfile(
        accessToken: String,
        knownEmail: String?,
        knownName: String?
    ): Pair<String, String?> = withContext(Dispatchers.IO) {
        if (!knownEmail.isNullOrBlank() && knownEmail.contains("@")) {
            return@withContext knownEmail to knownName
        }

        // Primary: Drive v3 about endpoint (directly uses drive.file scope)
        try {
            val driveAboutConn = (URL(
                "https://www.googleapis.com/drive/v3/about?fields=user(displayName,emailAddress)"
            ).openConnection() as HttpsURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 10_000
                readTimeout = 10_000
                setRequestProperty("Authorization", "Bearer $accessToken")
                setRequestProperty("Accept", "application/json")
            }
            try {
                if (driveAboutConn.responseCode == HttpURLConnection.HTTP_OK) {
                    val body = driveAboutConn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                    val userObj = JSONObject(body).optJSONObject("user")
                    if (userObj != null) {
                        val email = userObj.optString("emailAddress", "").trim()
                        val name = userObj.optString("displayName", "").trim().ifBlank { knownName }
                        if (email.contains("@")) {
                            return@withContext email to name
                        }
                    }
                }
            } finally {
                driveAboutConn.disconnect()
            }
        } catch (_: Throwable) {
        }

        // Fallback: OAuth2 v3 userinfo endpoint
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
                    val email = json.optString("email", "").trim()
                    val name = json.optString("name", "").trim().ifBlank { knownName }
                    if (email.contains("@")) {
                        return@withContext email to name
                    }
                }
            } finally {
                conn.disconnect()
            }
        } catch (_: Throwable) {
        }

        (knownEmail?.takeIf { it.isNotBlank() } ?: "Google Account") to knownName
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
