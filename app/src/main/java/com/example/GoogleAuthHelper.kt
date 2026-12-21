package com.example

import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.security.MessageDigest
import androidx.credentials.ClearCredentialStateRequest
import androidx.credentials.CredentialManager
import androidx.credentials.CustomCredential
import androidx.credentials.GetCredentialRequest
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.GetCredentialException
import androidx.credentials.exceptions.NoCredentialException
import com.google.android.libraries.identity.googleid.GetSignInWithGoogleOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential.Companion.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL
import com.google.firebase.Firebase
import com.google.firebase.auth.FirebaseAuthException
import com.google.firebase.auth.GoogleAuthProvider
import com.google.firebase.auth.auth
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

object GoogleAuthHelper {
    private const val TAG = "GagehGoogleAuth"
    private const val FIREBASE_AUTH_TIMEOUT_MS = 12_000L
    private val mainHandler = Handler(Looper.getMainLooper())
    private val attemptSeqCounter = AtomicLong(0L)

    @Volatile
    private var activeSignInJob: Job? = null

    fun signIn(
        activity: Activity,
        scope: CoroutineScope,
        onResultJson: (String) -> Unit
    ) {
        val mySeq = attemptSeqCounter.incrementAndGet()
        val appCtx = activity.applicationContext
        if (!SupabaseClient.isConfigured()) {
            deliverResult(
                mySeq,
                onResultJson,
                errorJson(
                    cancelled = false,
                    message = "Konfigurasi SUPABASE_URL atau SUPABASE_PUBLISHABLE_KEY belum diisi di panel Secrets AI Studio.",
                    detail = "SUPABASE_NOT_CONFIGURED"
                )
            )
            return
        }

        val clientId = resolveWebClientId(activity)
        if (clientId.isBlank()) {
            deliverResult(
                mySeq,
                onResultJson,
                errorJson(
                    cancelled = false,
                    message = "Konfigurasi Google Sign-In (default_web_client_id) belum tersedia."
                )
            )
            return
        }

        activeSignInJob?.cancel()
        val (rawNonce, hashedNonce) = SupabaseClient.generateNoncePair()
        val credentialManager = CredentialManager.create(activity)
        val signInOption = GetSignInWithGoogleOption.Builder(serverClientId = clientId)
            .setNonce(hashedNonce)
            .build()
        val request = GetCredentialRequest.Builder()
            .addCredentialOption(signInOption)
            .build()

        activeSignInJob = scope.launch {
            try {
                val response = credentialManager.getCredential(activity, request)
                val credential = response.credential
                if (credential is CustomCredential && credential.type == TYPE_GOOGLE_ID_TOKEN_CREDENTIAL) {
                    val googleCred = GoogleIdTokenCredential.createFrom(credential.data)
                    val idToken = googleCred.idToken
                    if (idToken.isBlank()) {
                        deliverResult(
                            mySeq,
                            onResultJson,
                            errorJson(cancelled = false, message = "Token Akun Google kosong. Silakan coba lagi.")
                        )
                        return@launch
                    }
                    val sbResult = withTimeout(FIREBASE_AUTH_TIMEOUT_MS) {
                        withContext(Dispatchers.IO) {
                            SupabaseClient.exchangeGoogleIdToken(appCtx, idToken, rawNonce)
                        }
                    }
                    when (sbResult) {
                        is SupabaseAuthResult.Error -> {
                            deliverResult(
                                mySeq,
                                onResultJson,
                                errorJson(
                                    cancelled = false,
                                    message = sbResult.message,
                                    detail = sbResult.detail
                                )
                            )
                        }
                        is SupabaseAuthResult.Success -> {
                            val s = sbResult.session
                            val email = s.email.ifBlank { googleCred.id }.trim().lowercase()
                            val displayName = s.displayName.ifBlank { googleCred.displayName.orEmpty() }.trim()
                            val photoUrl = s.photoUrl.ifBlank { googleCred.profilePictureUri?.toString().orEmpty() }.trim()
                            val uid = s.userId
                            val valid = uid.isNotBlank() && email.isNotBlank()
                            val json = JSONObject().apply {
                                put("ok", valid)
                                put("cancelled", false)
                                put("uid", uid)
                                put("email", email)
                                put("displayName", displayName)
                                put("photoUrl", photoUrl)
                                put("idToken", idToken)
                                put("supabaseUserId", s.userId)
                                put("supabaseAccessToken", s.accessToken)
                                put("supabaseRefreshToken", s.refreshToken)
                                put("supabaseExpiresAtMs", s.expiresAtMs)
                                put("supabaseUrl", SupabaseClient.getUrl())
                                put("supabasePublishableKey", SupabaseClient.getPublishableKey())
                                if (!valid) {
                                    put("error", "Data akun Google (UID/Email) tidak lengkap setelah autentikasi Supabase.")
                                }
                            }.toString()
                            deliverResult(mySeq, onResultJson, json)
                        }
                    }
                } else {
                    deliverResult(
                        mySeq,
                        onResultJson,
                        errorJson(
                            cancelled = false,
                            message = "Tipe kredensial Google tidak dikenali (${credential.type}).",
                            detail = credential.type
                        )
                    )
                }
            } catch (e: TimeoutCancellationException) {
                Log.e(TAG, "Firebase Google credential sign-in timed out", e)
                deliverResult(
                    mySeq,
                    onResultJson,
                    errorJson(
                        cancelled = false,
                        message = "Verifikasi Akun Google ke server timeout. Periksa koneksi internet Anda lalu coba lagi.",
                        detail = "FIREBASE_AUTH_TIMEOUT"
                    )
                )
            } catch (e: GetCredentialCancellationException) {
                val msg = e.message.orEmpty()
                val looksLikeConfigOrPlayError =
                    msg.contains("developer", ignoreCase = true) ||
                        msg.contains("config", ignoreCase = true) ||
                        msg.contains("sha", ignoreCase = true) ||
                        msg.contains("10:", ignoreCase = true) ||
                        msg.contains("12500", ignoreCase = true) ||
                        msg.contains("16:", ignoreCase = true) ||
                        msg.contains("blocked", ignoreCase = true)
                val sha1Hint = getAppSigningSha1Short(activity)
                val fullDetail = listOfNotNull(
                    msg.takeIf { it.isNotBlank() },
                    sha1Hint.takeIf { it.isNotBlank() }?.let { "SHA1: $it" }
                ).joinToString(" | ")
                Log.w(TAG, "Google Sign-In cancelled/dismissed: $fullDetail", e)
                if (looksLikeConfigOrPlayError) {
                    deliverResult(
                        mySeq,
                        onResultJson,
                        errorJson(
                            cancelled = false,
                            message = "Login Google ditolak layanan Google Play: $msg",
                            detail = fullDetail
                        )
                    )
                } else {
                    deliverResult(
                        mySeq,
                        onResultJson,
                        errorJson(
                            cancelled = true,
                            message = "Pemilihan Akun Google dibatalkan.",
                            detail = fullDetail
                        )
                    )
                }
            } catch (e: NoCredentialException) {
                Log.w(TAG, "No Google credential available: ${e.message}", e)
                deliverResult(
                    mySeq,
                    onResultJson,
                    errorJson(
                        cancelled = false,
                        message = "Tidak ada Akun Google aktif di HP ini. Tambahkan akun Google di Pengaturan HP terlebih dahulu.",
                        detail = e.message.orEmpty()
                    )
                )
            } catch (e: GetCredentialException) {
                Log.e(TAG, "CredentialManager error: ${e.type} - ${e.message}", e)
                val detail = e.errorMessage?.toString()?.takeIf { it.isNotBlank() }
                    ?: e.localizedMessage?.takeIf { it.isNotBlank() }
                    ?: "Gagal memilih Akun Google (${e.type})."
                deliverResult(mySeq, onResultJson, errorJson(cancelled = false, message = detail, detail = e.type))
            } catch (e: FirebaseAuthException) {
                Log.e(TAG, "FirebaseAuthException during Google Sign-In: ${e.errorCode} - ${e.message}", e)
                val friendly = when (e.errorCode) {
                    "ERROR_OPERATION_NOT_ALLOWED" ->
                        "Metode Login Google belum diaktifkan di Firebase Console (Authentication > Sign-in method)."
                    "ERROR_USER_DISABLED" ->
                        "Akun Google ini dinonaktifkan di server autentikasi."
                    else ->
                        e.localizedMessage ?: "Gagal autentikasi Firebase (${e.errorCode})."
                }
                deliverResult(mySeq, onResultJson, errorJson(cancelled = false, message = friendly, detail = e.errorCode))
            } catch (e: CancellationException) {
                if (attemptSeqCounter.get() == mySeq) {
                    Log.w(TAG, "Google Sign-In coroutine cancelled unexpectedly: ${e.message}", e)
                    deliverResult(
                        mySeq,
                        onResultJson,
                        errorJson(
                            cancelled = false,
                            message = "Proses login Google terhenti saat berpindah layar. Silakan coba lagi.",
                            detail = e.message.orEmpty()
                        )
                    )
                }
            } catch (e: Exception) {
                Log.e(TAG, "Google Sign-In failed", e)
                deliverResult(
                    mySeq,
                    onResultJson,
                    errorJson(
                        cancelled = false,
                        message = e.localizedMessage ?: "Gagal login menggunakan Akun Google.",
                        detail = e.javaClass.simpleName
                    )
                )
            }
        }
    }

    fun signOut(context: Context, scope: CoroutineScope) {
        val appCtx = context.applicationContext
        val credentialManager = CredentialManager.create(appCtx)
        val prevToken = SessionPrefs.getSupabaseSession(appCtx).accessToken
        SessionPrefs.clearSupabaseSession(appCtx)
        scope.launch {
            withContext(NonCancellable) {
                runCatching {
                    credentialManager.clearCredentialState(ClearCredentialStateRequest())
                }.onFailure { err ->
                    Log.w(TAG, "Failed to clear credential state: ${err.message}")
                }
                withContext(Dispatchers.IO) {
                    SupabaseClient.signOutRemote(prevToken)
                }
            }
        }
    }

    private fun deliverResult(seq: Long, onResultJson: (String) -> Unit, json: String) {
        if (attemptSeqCounter.get() != seq) return
        mainHandler.post {
            if (attemptSeqCounter.get() == seq) {
                onResultJson(json)
            }
        }
    }

    private suspend fun signInFirebaseCredential(
        credential: com.google.firebase.auth.AuthCredential
    ) = suspendCancellableCoroutine { cont ->
        Firebase.auth.signInWithCredential(credential)
            .addOnSuccessListener { result ->
                if (cont.isActive) cont.resume(result.user)
            }
            .addOnFailureListener { err ->
                if (cont.isActive) cont.resumeWithException(err)
            }
    }

    private fun resolveWebClientId(activity: Activity): String {
        return runCatching {
            activity.getString(R.string.default_web_client_id).trim()
        }.getOrDefault("")
    }

    private fun getAppSigningSha1Short(context: Context): String {
        return runCatching {
            val pm = context.packageManager
            val signatures = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val pkgInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    pm.getPackageInfo(
                        context.packageName,
                        PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong())
                    )
                } else {
                    @Suppress("DEPRECATION")
                    pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
                }
                pkgInfo.signingInfo?.apkContentsSigners
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNATURES).signatures
            }
            val certBytes = signatures?.firstOrNull()?.toByteArray() ?: return ""
            val digest = MessageDigest.getInstance("SHA-1").digest(certBytes)
            digest.joinToString(":") { "%02X".format(it) }
        }.getOrDefault("")
    }

    private fun errorJson(cancelled: Boolean, message: String, detail: String = ""): String =
        JSONObject().apply {
            put("ok", false)
            put("cancelled", cancelled)
            put("error", message)
            if (detail.isNotBlank()) put("detail", detail)
        }.toString()
}
