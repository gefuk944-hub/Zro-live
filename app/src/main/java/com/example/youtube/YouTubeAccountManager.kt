package com.example.youtube

import android.app.Activity
import android.content.Context
import android.content.Intent
import androidx.activity.result.IntentSenderRequest
import com.example.auth.ZroGoogleAuthManager.Companion.findActivity
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.AuthorizationResult
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.Scope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.tasks.await
import java.util.concurrent.ConcurrentHashMap

/**
 * Direct Google OAuth manager for connecting multiple YouTube channels without
 * copying RTMP stream keys manually.
 * Uses Play Services Identity AuthorizationClient (zero hardcoded OAuth secrets).
 * Privacy rule: NEVER extracts or persists YouTube channel Google email addresses.
 */
class YouTubeAccountManager(context: Context) {

    private val appContext = context.applicationContext
    private val channelTokens = ConcurrentHashMap<String, String>()

    sealed interface AuthOutcome {
        data class Authorized(val accessToken: String) : AuthOutcome
        data class NeedsConsent(val intentSenderRequest: IntentSenderRequest) : AuthOutcome
        data class Error(val message: String) : AuthOutcome
    }

    /**
     * Initiates OAuth authorization for YouTube Live scopes.
     * Note: Play Services AuthorizationClient allows adding another YouTube channel even if one
     * is already connected by prompting Google account selection when needed.
     */
    suspend fun requestYouTubeAuthorization(
        uiContext: Context,
        forceAccountChooser: Boolean = false
    ): AuthOutcome {
        val activity = uiContext.findActivity()
            ?: return AuthOutcome.Error("Activity context is required to connect YouTube.")
        return try {
            val builder = AuthorizationRequest.builder()
                .setRequestedScopes(
                    listOf(
                        Scope(SCOPE_YOUTUBE),
                        Scope(SCOPE_YOUTUBE_READONLY)
                    )
                )
            val result = Identity.getAuthorizationClient(activity)
                .authorize(builder.build())
                .await()

            if (result.hasResolution()) {
                val pendingIntent = result.pendingIntent
                    ?: return AuthOutcome.Error("Google authorization resolution unavailable.")
                AuthOutcome.NeedsConsent(IntentSenderRequest.Builder(pendingIntent).build())
            } else {
                val token = result.accessToken
                if (!token.isNullOrBlank()) {
                    AuthOutcome.Authorized(token)
                } else {
                    AuthOutcome.Error("Google did not return a YouTube access token.")
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AuthOutcome.Error(e.message ?: "Unable to authorize YouTube channel.")
        }
    }

    fun handleAuthorizationActivityResult(
        uiContext: Context,
        resultCode: Int,
        data: Intent?
    ): Result<String> {
        val activity = uiContext.findActivity()
            ?: return Result.failure(IllegalStateException("Activity context unavailable."))
        if (resultCode != Activity.RESULT_OK || data == null) {
            return Result.failure(IllegalStateException("YouTube channel connection cancelled."))
        }
        return runCatching {
            val authResult: AuthorizationResult = Identity.getAuthorizationClient(activity)
                .getAuthorizationResultFromIntent(data)
            authResult.accessToken?.takeIf { it.isNotBlank() }
                ?: throw IllegalStateException("No YouTube OAuth access token returned.")
        }
    }

    fun cacheChannelToken(channelId: String, accessToken: String) {
        if (channelId.isNotBlank() && accessToken.isNotBlank()) {
            channelTokens[channelId] = accessToken
        }
    }

    fun getCachedToken(channelId: String): String? =
        channelTokens[channelId]?.takeIf { it.isNotBlank() }

    fun evictChannelToken(channelId: String) {
        channelTokens.remove(channelId)
    }

    companion object {
        const val SCOPE_YOUTUBE = "https://www.googleapis.com/auth/youtube"
        const val SCOPE_YOUTUBE_READONLY = "https://www.googleapis.com/auth/youtube.readonly"
    }
}
