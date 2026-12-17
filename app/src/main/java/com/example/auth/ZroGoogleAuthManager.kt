package com.example.auth

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.credentials.ClearCredentialStateRequest
import androidx.credentials.CredentialManager
import androidx.credentials.CustomCredential
import androidx.credentials.GetCredentialRequest
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.NoCredentialException
import com.example.R
import com.google.android.libraries.identity.googleid.GetGoogleIdOption
import com.google.android.libraries.identity.googleid.GetSignInWithGoogleOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import com.google.firebase.Firebase
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.FirebaseUser
import com.google.firebase.auth.GoogleAuthProvider
import com.google.firebase.auth.auth
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext

/**
 * Manages optional Google Sign-In for Backup & Voice Rooms via Jetpack Credential Manager.
 * Guests can use Zro live without ever signing in; signing in binds the user's cloud backup
 * and secret Profile ID inside the Profile screen.
 */
class ZroGoogleAuthManager(
    context: Context,
    private val authOverride: FirebaseAuth? = null
) {
    private val appContext = context.applicationContext
    private val credentialManager = CredentialManager.create(appContext)

    private fun resolveAuth(): FirebaseAuth? {
        authOverride?.let { return it }
        return runCatching {
            if (FirebaseApp.getApps(appContext).isEmpty()) {
                FirebaseApp.initializeApp(appContext)
            }
            if (FirebaseApp.getApps(appContext).isNotEmpty()) Firebase.auth else null
        }.getOrNull()
    }

    fun currentUser(): FirebaseUser? = resolveAuth()?.currentUser

    fun authStateFlow(): Flow<FirebaseUser?> = callbackFlow {
        val firebaseAuth = resolveAuth()
        if (firebaseAuth == null) {
            trySend(null)
            awaitClose { }
            return@callbackFlow
        }
        val listener = FirebaseAuth.AuthStateListener { fa ->
            trySend(fa.currentUser)
        }
        firebaseAuth.addAuthStateListener(listener)
        trySend(firebaseAuth.currentUser)
        awaitClose { firebaseAuth.removeAuthStateListener(listener) }
    }

    /**
     * Explicit interactive Google Sign-In button using GetSignInWithGoogleOption (1 option per request).
     */
    suspend fun signInWithGoogle(
        uiContext: Context,
        customWebClientId: String = ""
    ): Result<FirebaseUser> {
        return try {
            val firebaseAuth = resolveAuth()
                ?: return Result.failure(IllegalStateException("Firebase Auth is unavailable in this environment."))
            val activity = uiContext.findActivity()
                ?: return Result.failure(IllegalStateException("Activity context required for Google Sign-In."))
            val serverClientId = resolveWebClientId(appContext, customWebClientId)
                .getOrElse { return Result.failure(it) }

            val option = GetSignInWithGoogleOption.Builder(serverClientId)
                .build()
            val request = GetCredentialRequest.Builder()
                .addCredentialOption(option)
                .build()

            val response = credentialManager.getCredential(activity, request)
            val credential = response.credential
            if (credential is CustomCredential &&
                credential.type == GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL
            ) {
                val googleIdTokenCredential = GoogleIdTokenCredential.createFrom(credential.data)
                val firebaseCred = GoogleAuthProvider.getCredential(googleIdTokenCredential.idToken, null)
                val result = firebaseAuth.signInWithCredential(firebaseCred).await()
                val user = result.user
                    ?: return Result.failure(IllegalStateException("Firebase authentication returned null user."))
                Result.success(user)
            } else {
                Result.failure(IllegalStateException("Unexpected credential type received."))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: GetCredentialCancellationException) {
            android.util.Log.w(TAG, "Google Credential Manager sign-in dismissed: ${e.message}")
            Result.failure(IllegalStateException("Sign-in cancelled."))
        } catch (e: NoCredentialException) {
            android.util.Log.e(TAG, "No Google credential available: ${e.message}", e)
            Result.failure(IllegalStateException("No Google account available on this device."))
        } catch (e: Exception) {
            android.util.Log.e(TAG, "Google Sign-In failed (${e.javaClass.simpleName}): ${e.message}", e)
            Result.failure(e)
        }
    }

    /**
     * Optional one-tap / silent returning-user sign-in using GetGoogleIdOption (1 option per request).
     */
    suspend fun trySilentGoogleSignIn(
        uiContext: Context,
        customWebClientId: String = ""
    ): FirebaseUser? {
        val firebaseAuth = resolveAuth() ?: return null
        if (firebaseAuth.currentUser != null) return firebaseAuth.currentUser
        return try {
            val activity = uiContext.findActivity() ?: return null
            val serverClientId = resolveWebClientId(appContext, customWebClientId).getOrNull() ?: return null

            val option = GetGoogleIdOption.Builder()
                .setFilterByAuthorizedAccounts(true)
                .setServerClientId(serverClientId)
                .setAutoSelectEnabled(true)
                .build()
            val request = GetCredentialRequest.Builder()
                .addCredentialOption(option)
                .build()

            val response = credentialManager.getCredential(activity, request)
            val credential = response.credential
            if (credential is CustomCredential &&
                credential.type == GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL
            ) {
                val tokenCred = GoogleIdTokenCredential.createFrom(credential.data)
                val firebaseCred = GoogleAuthProvider.getCredential(tokenCred.idToken, null)
                firebaseAuth.signInWithCredential(firebaseCred).await().user
            } else null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            android.util.Log.w(TAG, "Silent Google Sign-In skipped: ${e.message}")
            null
        }
    }

    /**
     * Cleanly clears Credential Manager session & FirebaseAuth under NonCancellable context.
     */
    suspend fun signOut(beforeAuthSignOut: suspend () -> Unit = {}) {
        withContext(NonCancellable) {
            runCatching { beforeAuthSignOut() }
            runCatching { credentialManager.clearCredentialState(ClearCredentialStateRequest()) }
            runCatching { resolveAuth()?.signOut() }
        }
    }

    companion object {
        private const val TAG = "ZroGoogleAuth"
        const val DEFAULT_WEB_CLIENT_ID =
            "136937306025-kr0b9is6cb71ltft9ji94ohlemt0tbbb.apps.googleusercontent.com"
        private const val ANDROID_OAUTH_CLIENT_ID =
            "136937306025-anbm827f2m1amor58uqjkhkkodp819bk.apps.googleusercontent.com"
        private val STALE_OVERRIDE_CLIENT_IDS = setOf(
            ANDROID_OAUTH_CLIENT_ID,
            "74001634963-f0q8im43p5a5m111qk1b7i792850q1i0.apps.googleusercontent.com",
            "23794630152-n9vbma1pj3l85oeg9ggm8ic3ptgu6oi5.apps.googleusercontent.com",
            "767228593249-5u563iqqo5n5p14r384j666l4k4d5b6s.apps.googleusercontent.com"
        )

        fun sanitizeCustomWebClientId(raw: String): String {
            val trimmed = raw.trim()
            return if (trimmed in STALE_OVERRIDE_CLIENT_IDS) "" else trimmed
        }

        fun resolveWebClientId(context: Context, customWebClientId: String = ""): Result<String> {
            val custom = customWebClientId.trim()
            if (custom == ANDROID_OAUTH_CLIENT_ID) {
                val err = IllegalStateException(
                    "Android Client ID cannot be used as Web Client ID. Leave blank or enter your Web Application Client ID (client_type 3)."
                )
                android.util.Log.e(TAG, err.message, err)
                return Result.failure(err)
            }
            val effectiveCustom = sanitizeCustomWebClientId(custom)
            val resourceWebId = runCatching { context.getString(R.string.default_web_client_id).trim() }
                .getOrDefault("")
            val resolved = effectiveCustom.ifBlank { resourceWebId.ifBlank { DEFAULT_WEB_CLIENT_ID } }

            if (resolved.isBlank() || resolved.startsWith("YOUR_")) {
                val err = IllegalStateException(
                    "Google Web Application Client ID is missing. Configure default_web_client_id or enter Web Client ID in Settings -> Streaming."
                )
                android.util.Log.e(TAG, err.message, err)
                return Result.failure(err)
            }
            if (resolved == ANDROID_OAUTH_CLIENT_ID) {
                val err = IllegalStateException(
                    "Resolved Client ID matches Android OAuth Client ID; Web Client ID (client_type 3) is required."
                )
                android.util.Log.e(TAG, err.message, err)
                return Result.failure(err)
            }
            if (!resolved.endsWith(".apps.googleusercontent.com")) {
                val err = IllegalStateException(
                    "Invalid Google Web Client ID format. Expected '*.apps.googleusercontent.com'."
                )
                android.util.Log.e(TAG, err.message, err)
                return Result.failure(err)
            }
            return Result.success(resolved)
        }

        tailrec fun Context?.findActivity(): Activity? = when (this) {
            is Activity -> this
            is ContextWrapper -> baseContext.findActivity()
            else -> null
        }
    }
}
