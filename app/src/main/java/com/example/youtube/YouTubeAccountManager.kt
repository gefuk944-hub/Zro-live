@file:Suppress("DEPRECATION")

package com.example.youtube

import android.accounts.Account
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.util.Log
import com.example.auth.ZroGoogleAuthManager
import com.example.auth.ZroGoogleAuthManager.Companion.findActivity
import com.google.android.gms.auth.GoogleAuthException
import com.google.android.gms.auth.GoogleAuthUtil
import com.google.android.gms.auth.UserRecoverableAuthException
import com.google.android.gms.auth.api.signin.GoogleSignIn
import com.google.android.gms.auth.api.signin.GoogleSignInOptions
import com.google.android.gms.auth.api.signin.GoogleSignInStatusCodes
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.Scope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/**
 * Direct Google OAuth manager for connecting multiple YouTube channels & Brand Accounts
 * without copying RTMP stream keys manually.
 *
 * Uses Web Application Client ID for requestIdToken + requestServerAuthCode, requests
 * youtube + youtube.force-ssl scopes, fetches tokens via GoogleAuthUtil.getToken() strictly
 * on Dispatchers.IO, and handles UserRecoverableAuthException consent flows cleanly.
 *
 * Privacy rule: NEVER persists or exposes any channel Google email address in UI or backups.
 */
class YouTubeAccountManager(context: Context) {

    private val appContext = context.applicationContext
    private val channelTokens = ConcurrentHashMap<String, String>()
    private val channelAccounts = ConcurrentHashMap<String, Account>()

    @Volatile
    private var pendingConsentAccount: Account? = null

    sealed interface TokenOutcome {
        data class Authorized(val accessToken: String) : TokenOutcome
        data class NeedsConsent(val intent: Intent) : TokenOutcome
        data object Cancelled : TokenOutcome
        data class Error(
            val message: String,
            val statusCode: Int? = null
        ) : TokenOutcome
    }

    /**
     * Builds a GoogleSignInOptions request using the Web Application Client ID (never Android Client ID)
     * and explicit YouTube Data API scopes, clearing any stale cached GoogleSignIn selection so users can
     * select any primary Google account or Brand Account.
     */
    suspend fun prepareSignInIntent(
        uiContext: Context,
        customWebClientId: String = "",
        forceAccountChooser: Boolean = true
    ): Result<Intent> {
        val activity = uiContext.findActivity()
            ?: return Result.failure(IllegalStateException("Activity context is required to connect YouTube."))
        val customTrimmed = customWebClientId.trim()
        if (customTrimmed.isNotBlank()) {
            // Still validate if the user explicitly entered an override in Settings so typos/Android Client IDs are caught early
            ZroGoogleAuthManager.resolveWebClientId(appContext, customTrimmed)
                .getOrElse { return Result.failure(it) }
        }

        return try {
            // GoogleAuthUtil.getToken() fetches the YouTube OAuth2 access token directly using the
            // Android OAuth Client ID (com.zrolive.app + SHA-1). Passing requestIdToken /
            // requestServerAuthCode is unnecessary for YouTube Data API v3 and can trigger
            // ApiException 10 (DEVELOPER_ERROR) when combined with YouTube scopes or cross-project IDs.
            val gso = GoogleSignInOptions.Builder(GoogleSignInOptions.DEFAULT_SIGN_IN)
                .requestEmail()
                .requestScopes(
                    Scope(SCOPE_YOUTUBE),
                    Scope(SCOPE_YOUTUBE_FORCE_SSL)
                )
                .build()

            val client = GoogleSignIn.getClient(activity, gso)
            if (forceAccountChooser) {
                // Always clear cached selection on this client so Brand Accounts & secondary channels are selectable
                withContext(Dispatchers.IO) {
                    runCatching { client.signOut().await() }
                }
            }
            Result.success(client.signInIntent)
        } catch (e: CancellationException) {
            throw e
        } catch (e: ApiException) {
            val msg = formatApiExceptionMessage("Preparing YouTube Sign-In failed", e)
            Log.e(TAG, msg, e)
            Result.failure(IllegalStateException(msg, e))
        } catch (e: Exception) {
            val msg = "Failed to prepare YouTube Sign-In (${e.javaClass.simpleName}): ${e.localizedMessage ?: e.message ?: "Unknown error"}"
            Log.e(TAG, msg, e)
            Result.failure(IllegalStateException(msg, e))
        }
    }

    /**
     * Processes the GoogleSignIn activity result. Always inspects the returned Intent with
     * GoogleSignIn.getSignedInAccountFromIntent(data) even when resultCode != RESULT_OK so any
     * ApiException status code (such as 10 DEVELOPER_ERROR or 12500 SIGN_IN_FAILED) is surfaced verbatim.
     */
    suspend fun handleSignInActivityResult(
        resultCode: Int,
        data: Intent?
    ): TokenOutcome {
        if (data == null) {
            if (resultCode == Activity.RESULT_CANCELED) {
                Log.i(TAG, "YouTube Sign-In cancelled by user (resultCode=RESULT_CANCELED, no intent data).")
                return TokenOutcome.Cancelled
            }
            val msg = "YouTube Sign-In returned resultCode=$resultCode with no intent data."
            Log.e(TAG, msg)
            return TokenOutcome.Error(msg)
        }

        val signInAccount = try {
            GoogleSignIn.getSignedInAccountFromIntent(data).getResult(ApiException::class.java)
        } catch (e: ApiException) {
            if (e.statusCode == GoogleSignInStatusCodes.SIGN_IN_CANCELLED) {
                Log.i(TAG, "YouTube Sign-In cancelled in Google picker (12501 SIGN_IN_CANCELLED).")
                return TokenOutcome.Cancelled
            }
            val msg = formatApiExceptionMessage("YouTube Sign-In failed", e)
            Log.e(TAG, msg, e)
            return TokenOutcome.Error(msg, e.statusCode)
        } catch (e: Exception) {
            val msg = "YouTube Sign-In failed (${e.javaClass.simpleName}): ${e.localizedMessage ?: e.message ?: "Unknown error"}"
            Log.e(TAG, msg, e)
            return TokenOutcome.Error(msg)
        }

        val androidAccount = signInAccount.account
            ?: signInAccount.email?.takeIf { it.isNotBlank() }?.let { Account(it, GOOGLE_ACCOUNT_TYPE) }

        if (androidAccount == null) {
            val msg = "Google Sign-In succeeded but no Google Account handle was returned (resultCode=$resultCode)."
            Log.e(TAG, msg)
            return TokenOutcome.Error(msg)
        }

        pendingConsentAccount = androidAccount
        return fetchAccessTokenForAccount(androidAccount)
    }

    /**
     * Retries GoogleAuthUtil.getToken() on Dispatchers.IO after the user completes the
     * UserRecoverableAuthException consent screen ("Google hasn't verified this app" -> Continue).
     */
    suspend fun retryTokenAfterConsent(
        resultCode: Int,
        data: Intent?
    ): TokenOutcome {
        if (resultCode != Activity.RESULT_OK) {
            // Check if Play Services attached an ApiException/Status in the result Intent
            if (data != null) {
                val apiErr = runCatching {
                    GoogleSignIn.getSignedInAccountFromIntent(data).getResult(ApiException::class.java)
                    null
                }.exceptionOrNull()
                if (apiErr is ApiException) {
                    if (apiErr.statusCode == GoogleSignInStatusCodes.SIGN_IN_CANCELLED) {
                        Log.i(TAG, "YouTube consent screen cancelled by user (12501 SIGN_IN_CANCELLED).")
                        return TokenOutcome.Cancelled
                    }
                    val msg = formatApiExceptionMessage("YouTube consent screen failed", apiErr)
                    Log.e(TAG, msg, apiErr)
                    return TokenOutcome.Error(msg, apiErr.statusCode)
                }
            }
            if (resultCode == Activity.RESULT_CANCELED) {
                Log.i(TAG, "YouTube consent screen dismissed by user (resultCode=RESULT_CANCELED).")
                return TokenOutcome.Cancelled
            }
            val msg = "Google consent screen did not complete (resultCode=$resultCode). Tap 'Continue' and allow YouTube permissions."
            Log.w(TAG, msg)
            return TokenOutcome.Error(msg)
        }

        val account = pendingConsentAccount
            ?: return TokenOutcome.Error("Lost pending Google account after consent screen. Please tap Connect YouTube again.")
        return fetchAccessTokenForAccount(account)
    }

    /**
     * Strictly fetches OAuth access token on Dispatchers.IO using GoogleAuthUtil.getToken().
     * Catches UserRecoverableAuthException to return exception.intent for consent handling.
     */
    suspend fun fetchAccessTokenForAccount(account: Account): TokenOutcome =
        withContext(Dispatchers.IO) {
            try {
                val token = GoogleAuthUtil.getToken(
                    appContext,
                    account,
                    OAUTH2_YOUTUBE_SCOPES
                )
                if (token.isBlank()) {
                    val msg = "GoogleAuthUtil.getToken() returned a blank YouTube OAuth token."
                    Log.e(TAG, msg)
                    TokenOutcome.Error(msg)
                } else {
                    Log.i(TAG, "Successfully obtained YouTube OAuth token on Dispatchers.IO")
                    TokenOutcome.Authorized(token)
                }
            } catch (e: UserRecoverableAuthException) {
                val consentIntent = e.intent
                Log.w(TAG, "UserRecoverableAuthException caught during YouTube token fetch: ${e.message}", e)
                if (consentIntent != null) {
                    pendingConsentAccount = account
                    TokenOutcome.NeedsConsent(consentIntent)
                } else {
                    val msg = "Google requires consent (UserRecoverableAuthException), but no consent Intent was supplied: ${e.localizedMessage ?: e.message}"
                    Log.e(TAG, msg, e)
                    TokenOutcome.Error(msg)
                }
            } catch (e: GoogleAuthException) {
                val msg = "GoogleAuthException: ${e.localizedMessage ?: e.message ?: "Failed to fetch YouTube OAuth token."}"
                Log.e(TAG, msg, e)
                TokenOutcome.Error(msg)
            } catch (e: IOException) {
                val msg = "Network error (IOException) fetching YouTube token: ${e.localizedMessage ?: e.message ?: "Check internet connection"}"
                Log.e(TAG, msg, e)
                TokenOutcome.Error(msg)
            } catch (e: ApiException) {
                val msg = formatApiExceptionMessage("YouTube token fetch failed", e)
                Log.e(TAG, msg, e)
                TokenOutcome.Error(msg, e.statusCode)
            } catch (e: Exception) {
                val msg = "YouTube token error (${e.javaClass.simpleName}): ${e.localizedMessage ?: e.message ?: "Unknown error"}"
                Log.e(TAG, msg, e)
                TokenOutcome.Error(msg)
            }
        }

    /**
     * Attempts silent token refresh on Dispatchers.IO if the in-memory Account is still held for this channel.
     */
    suspend fun tryRefreshChannelToken(channelId: String): TokenOutcome? {
        val account = channelAccounts[channelId] ?: return null
        val oldToken = channelTokens.remove(channelId)
        if (!oldToken.isNullOrBlank()) {
            withContext(Dispatchers.IO) {
                runCatching { GoogleAuthUtil.clearToken(appContext, oldToken) }
            }
        }
        return fetchAccessTokenForAccount(account)
    }

    fun bindPendingAccountToChannel(channelId: String) {
        val account = pendingConsentAccount ?: return
        if (channelId.isNotBlank()) {
            channelAccounts[channelId] = account
        }
    }

    fun hydratePersistedTokens(tokens: Map<String, String>) {
        tokens.forEach { (cid, tok) ->
            if (cid.isNotBlank() && tok.isNotBlank() && !channelTokens.containsKey(cid)) {
                channelTokens[cid] = tok
            }
        }
    }

    fun cacheChannelToken(channelId: String, accessToken: String) {
        if (channelId.isNotBlank() && accessToken.isNotBlank()) {
            channelTokens[channelId] = accessToken
        }
    }

    fun getCachedToken(channelId: String): String? =
        channelTokens[channelId]?.takeIf { it.isNotBlank() }

    suspend fun clearAndEvictChannelToken(channelId: String) {
        channelAccounts.remove(channelId)
        val old = channelTokens.remove(channelId)
        if (!old.isNullOrBlank()) {
            withContext(Dispatchers.IO) {
                runCatching { GoogleAuthUtil.clearToken(appContext, old) }
            }
        }
    }

    fun evictChannelToken(channelId: String) {
        channelTokens.remove(channelId)
        channelAccounts.remove(channelId)
    }

    companion object {
        private const val TAG = "ZroYouTubeAuth"
        private const val GOOGLE_ACCOUNT_TYPE = "com.google"

        const val SCOPE_YOUTUBE = "https://www.googleapis.com/auth/youtube"
        const val SCOPE_YOUTUBE_FORCE_SSL = "https://www.googleapis.com/auth/youtube.force-ssl"
        const val SCOPE_YOUTUBE_READONLY = "https://www.googleapis.com/auth/youtube.readonly"
        const val OAUTH2_YOUTUBE_SCOPES = "oauth2:$SCOPE_YOUTUBE $SCOPE_YOUTUBE_FORCE_SSL"

        fun formatApiExceptionMessage(prefix: String, e: ApiException): String {
            val code = e.statusCode
            val codeName = when (code) {
                12500 -> "SIGN_IN_FAILED"
                12501 -> "SIGN_IN_CANCELLED"
                12502 -> "SIGN_IN_CURRENTLY_IN_PROGRESS"
                else -> GoogleSignInStatusCodes.getStatusCodeString(code)
            }
            val detailHint = when (code) {
                10 -> "Developer error — verify installed APK SHA-1 (36:72:5F:61:...) & package com.zrolive.app in Google Cloud Console"
                12500 -> "Sign-in failed — verify OAuth consent Test Users, Google Cloud project & Play Services"
                12501 -> "Sign-in cancelled in Google picker"
                12502 -> "Sign-in already in progress"
                7 -> "Network connection error"
                else -> e.localizedMessage ?: e.message ?: "No extra detail"
            }
            return "$prefix (ApiException $code $codeName): $detailHint"
        }
    }
}
