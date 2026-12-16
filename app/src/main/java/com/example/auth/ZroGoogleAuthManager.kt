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
    suspend fun signInWithGoogle(uiContext: Context): Result<FirebaseUser> {
        return try {
            val firebaseAuth = resolveAuth()
                ?: return Result.failure(IllegalStateException("Firebase Auth is unavailable in this environment."))
            val activity = uiContext.findActivity()
                ?: return Result.failure(IllegalStateException("Activity context required for Google Sign-In."))
            val serverClientId = appContext.getString(R.string.default_web_client_id).trim()
            if (serverClientId.isBlank() || serverClientId.startsWith("YOUR_")) {
                return Result.failure(IllegalStateException("Google Web Client ID is not configured."))
            }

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
        } catch (_: GetCredentialCancellationException) {
            Result.failure(IllegalStateException("Sign-in cancelled."))
        } catch (_: NoCredentialException) {
            Result.failure(IllegalStateException("No Google account available on this device."))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Optional one-tap / silent returning-user sign-in using GetGoogleIdOption (1 option per request).
     */
    suspend fun trySilentGoogleSignIn(uiContext: Context): FirebaseUser? {
        val firebaseAuth = resolveAuth() ?: return null
        if (firebaseAuth.currentUser != null) return firebaseAuth.currentUser
        return try {
            val activity = uiContext.findActivity() ?: return null
            val serverClientId = appContext.getString(R.string.default_web_client_id).trim()
            if (serverClientId.isBlank()) return null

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
        } catch (_: Exception) {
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
        tailrec fun Context?.findActivity(): Activity? = when (this) {
            is Activity -> this
            is ContextWrapper -> baseContext.findActivity()
            else -> null
        }
    }
}
