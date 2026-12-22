package com.example

import android.content.Context
import android.util.Log
import okhttp3.ConnectionPool
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.TimeUnit

data class SupabaseSession(
    val accessToken: String = "",
    val refreshToken: String = "",
    val expiresAtMs: Long = 0L,
    val userId: String = "",
    val email: String = "",
    val displayName: String = "",
    val photoUrl: String = ""
) {
    val isValid: Boolean
        get() = accessToken.isNotBlank() && userId.isNotBlank()

    val isExpiredOrNearExpiry: Boolean
        get() = expiresAtMs <= System.currentTimeMillis() + 60_000L

    fun toJson(): JSONObject = JSONObject().apply {
        put("accessToken", accessToken)
        put("refreshToken", refreshToken)
        put("expiresAtMs", expiresAtMs)
        put("userId", userId)
        put("email", email)
        put("displayName", displayName)
        put("photoUrl", photoUrl)
    }
}

sealed class SupabaseAuthResult {
    data class Success(val session: SupabaseSession) : SupabaseAuthResult()
    data class Error(val message: String, val detail: String = "") : SupabaseAuthResult()
}

object SupabaseClient {
    private const val TAG = "GagehSupabase"
    private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
    private val secureRandom = SecureRandom()

    val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectionPool(ConnectionPool(8, 5, TimeUnit.MINUTES))
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(20, TimeUnit.SECONDS)
            .callTimeout(25, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    fun getUrl(): String = BuildConfig.SUPABASE_URL.trim().trimEnd('/')

    fun getPublishableKey(): String = BuildConfig.SUPABASE_PUBLISHABLE_KEY.trim()

    fun isConfigured(): Boolean =
        getUrl().startsWith("https://") && getPublishableKey().isNotBlank()

    fun generateNoncePair(): Pair<String, String> {
        val bytes = ByteArray(32)
        secureRandom.nextBytes(bytes)
        val raw = bytes.joinToString("") { "%02x".format(it) }
        val hashed = MessageDigest.getInstance("SHA-256")
            .digest(raw.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        return raw to hashed
    }

    fun exchangeGoogleIdToken(
        context: Context,
        idToken: String,
        rawNonce: String
    ): SupabaseAuthResult {
        val baseUrl = getUrl()
        val apiKey = getPublishableKey()
        if (!isConfigured()) {
            return SupabaseAuthResult.Error(
                "Konfigurasi SUPABASE_URL atau SUPABASE_PUBLISHABLE_KEY belum diisi di panel Secrets AI Studio.",
                "SUPABASE_NOT_CONFIGURED"
            )
        }
        val payload = JSONObject().apply {
            put("provider", "google")
            put("id_token", idToken)
            if (rawNonce.isNotBlank()) put("nonce", rawNonce)
        }.toString()

        val req = Request.Builder()
            .url("$baseUrl/auth/v1/token?grant_type=id_token")
            .header("apikey", apiKey)
            .header("Content-Type", "application/json")
            .post(payload.toRequestBody(JSON_MEDIA))
            .build()

        return try {
            httpClient.newCall(req).execute().use { resp ->
                val rawBody = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    val errObj = runCatching { JSONObject(rawBody) }.getOrNull()
                    val msg = errObj?.optString("msg").orEmpty()
                        .ifBlank { errObj?.optString("error_description").orEmpty() }
                        .ifBlank { errObj?.optString("message").orEmpty() }
                        .ifBlank { "Gagal login ke Supabase (HTTP ${resp.code})." }
                    Log.e(TAG, "Supabase Google token exchange failed: HTTP ${resp.code} - $msg")
                    return SupabaseAuthResult.Error(msg, "HTTP_${resp.code}")
                }
                val json = JSONObject(rawBody)
                val session = parseSessionResponse(json)
                if (!session.isValid) {
                    return SupabaseAuthResult.Error(
                        "Respon sesi Supabase tidak lengkap.",
                        "INVALID_SESSION"
                    )
                }
                SessionPrefs.saveSupabaseSession(context, session)
                runCatching { linkAuthUidBestEffort(session) }
                SupabaseAuthResult.Success(session)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Supabase Google token exchange error", e)
            SupabaseAuthResult.Error(
                "Tidak dapat terhubung ke server Supabase. Periksa koneksi internet Anda.",
                e.javaClass.simpleName
            )
        }
    }

    private val refreshLock = Any()

    data class RestArrayResult(
        val array: JSONArray?,
        val code: Int,
        val error: String = ""
    )

    fun refreshSession(context: Context, refreshToken: String): SupabaseAuthResult {
        val baseUrl = getUrl()
        val apiKey = getPublishableKey()
        if (!isConfigured() || refreshToken.isBlank()) {
            return SupabaseAuthResult.Error("Sesi Supabase tidak tersedia.", "NO_REFRESH_TOKEN")
        }
        synchronized(refreshLock) {
            val latest = SessionPrefs.getSupabaseSession(context)
            // If another thread already rotated the token while we waited, reuse it.
            if (latest.isValid && !latest.isExpiredOrNearExpiry && latest.refreshToken != refreshToken) {
                return SupabaseAuthResult.Success(latest)
            }
            val tokenToUse = latest.refreshToken.ifBlank { refreshToken }
            val body = JSONObject().put("refresh_token", tokenToUse).toString()
            val req = Request.Builder()
                .url("$baseUrl/auth/v1/token?grant_type=refresh_token")
                .header("apikey", apiKey)
                .header("Content-Type", "application/json")
                .post(body.toRequestBody(JSON_MEDIA))
                .build()

            return try {
                httpClient.newCall(req).execute().use { resp ->
                    val rawBody = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        if (resp.code == 400 || resp.code == 401) {
                            val currentNow = SessionPrefs.getSupabaseSession(context)
                            if (currentNow.refreshToken == tokenToUse) {
                                SessionPrefs.clearSupabaseSession(context)
                            }
                        }
                        return SupabaseAuthResult.Error("Gagal memperbarui sesi (HTTP ${resp.code}).", "HTTP_${resp.code}")
                    }
                    val session = parseSessionResponse(JSONObject(rawBody))
                    if (!session.isValid) {
                        return SupabaseAuthResult.Error("Sesi pembaruan tidak valid.", "INVALID_REFRESH")
                    }
                    SessionPrefs.saveSupabaseSession(context, session)
                    SupabaseAuthResult.Success(session)
                }
            } catch (e: Exception) {
                SupabaseAuthResult.Error("Gagal terhubung ke Supabase saat refresh sesi.", e.javaClass.simpleName)
            }
        }
    }

    fun getValidAccessToken(context: Context): String? {
        synchronized(refreshLock) {
            val session = SessionPrefs.getSupabaseSession(context)
            if (!session.isValid) return null
            if (!session.isExpiredOrNearExpiry) return session.accessToken
            if (session.refreshToken.isBlank()) return session.accessToken
            return when (val refreshed = refreshSession(context, session.refreshToken)) {
                is SupabaseAuthResult.Success -> refreshed.session.accessToken
                is SupabaseAuthResult.Error -> null
            }
        }
    }

    private fun forceRefreshAccessToken(context: Context, failedAccessToken: String): String? {
        synchronized(refreshLock) {
            val session = SessionPrefs.getSupabaseSession(context)
            if (!session.isValid) return null
            if (session.accessToken.isNotBlank() && session.accessToken != failedAccessToken && !session.isExpiredOrNearExpiry) {
                return session.accessToken
            }
            if (session.refreshToken.isBlank()) return null
            return when (val refreshed = refreshSession(context, session.refreshToken)) {
                is SupabaseAuthResult.Success -> refreshed.session.accessToken
                is SupabaseAuthResult.Error -> null
            }
        }
    }

    fun signOutRemote(accessToken: String) {
        if (!isConfigured() || accessToken.isBlank()) return
        runCatching {
            val req = Request.Builder()
                .url("${getUrl()}/auth/v1/logout")
                .header("apikey", getPublishableKey())
                .header("Authorization", "Bearer $accessToken")
                .post("".toRequestBody(JSON_MEDIA))
                .build()
            httpClient.newCall(req).execute().use { }
        }
    }

    fun patchFcmToken(
        context: Context,
        tableName: String,
        recordId: String,
        fcmToken: String
    ): Pair<Boolean, String> {
        if (!isConfigured()) return false to "supabase_not_configured"
        val cleanTable = tableName.trim().lowercase()
        if (cleanTable !in setOf("drivers", "passengers", "merchants")) {
            return false to "invalid_table"
        }
        val cleanId = recordId.trim()
        val cleanToken = fcmToken.trim()
        if (cleanId.isBlank() || cleanToken.isBlank()) return false to "empty_params"

        val token = getValidAccessToken(context) ?: return false to "no_supabase_session"
        val body = JSONObject().put("fcm_token", cleanToken).toString()
        val encodedId = java.net.URLEncoder.encode(cleanId, "UTF-8")
        val req = Request.Builder()
            .url("${getUrl()}/rest/v1/$cleanTable?id=eq.$encodedId")
            .header("apikey", getPublishableKey())
            .header("Authorization", "Bearer $token")
            .header("Content-Type", "application/json")
            .header("Prefer", "return=minimal")
            .patch(body.toRequestBody(JSON_MEDIA))
            .build()

        return try {
            httpClient.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) {
                    true to "Supabase HTTP ${resp.code} OK"
                } else {
                    false to "Supabase HTTP ${resp.code}"
                }
            }
        } catch (e: Exception) {
            false to "Network error: ${e.message ?: "unknown"}"
        }
    }

    fun restGetArrayDetailed(
        context: Context,
        pathWithQuery: String,
        requireAuth: Boolean = true,
        retryOn401: Boolean = true
    ): RestArrayResult {
        if (!isConfigured()) return RestArrayResult(null, 0, "not_configured")
        val token = getValidAccessToken(context)
        if (requireAuth && token.isNullOrBlank()) return RestArrayResult(null, 401, "no_session")

        fun executeOnce(activeToken: String?): RestArrayResult {
            val builder = Request.Builder()
                .url("${getUrl()}/rest/v1/$pathWithQuery")
                .header("apikey", getPublishableKey())
                .header("Accept", "application/json")
                .get()
            if (!activeToken.isNullOrBlank()) {
                builder.header("Authorization", "Bearer $activeToken")
            }
            return try {
                httpClient.newCall(builder.build()).execute().use { resp ->
                    val code = resp.code
                    val text = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        RestArrayResult(null, code, "HTTP_$code")
                    } else {
                        val arr = if (text.isBlank()) JSONArray() else JSONArray(text)
                        RestArrayResult(arr, code, "")
                    }
                }
            } catch (e: Exception) {
                RestArrayResult(null, -1, e.javaClass.simpleName)
            }
        }

        val first = executeOnce(token)
        if (first.code == 401 && retryOn401 && requireAuth && !token.isNullOrBlank()) {
            val refreshed = forceRefreshAccessToken(context, token)
            if (!refreshed.isNullOrBlank()) {
                return executeOnce(refreshed)
            }
        }
        return first
    }

    fun restGetArray(
        context: Context,
        pathWithQuery: String,
        requireAuth: Boolean = true
    ): JSONArray? = restGetArrayDetailed(context, pathWithQuery, requireAuth).array

    private fun linkAuthUidBestEffort(session: SupabaseSession) {
        if (!session.isValid || session.email.isBlank()) return
        val emailEncoded = java.net.URLEncoder.encode(session.email.trim().lowercase(), "UTF-8")
        val body = JSONObject().put("auth_uid", session.userId).toString()
        listOf("drivers", "passengers", "merchants").forEach { table ->
            runCatching {
                val req = Request.Builder()
                    .url("${getUrl()}/rest/v1/$table?email=ilike.$emailEncoded&auth_uid=is.null")
                    .header("apikey", getPublishableKey())
                    .header("Authorization", "Bearer ${session.accessToken}")
                    .header("Content-Type", "application/json")
                    .header("Prefer", "return=minimal")
                    .patch(body.toRequestBody(JSON_MEDIA))
                    .build()
                httpClient.newCall(req).execute().use { }
            }
        }
    }

    private fun parseSessionResponse(json: JSONObject): SupabaseSession {
        val accessToken = json.optString("access_token").trim()
        val refreshToken = json.optString("refresh_token").trim()
        val expiresInSec = json.optLong("expires_in", 3600L)
        val expiresAtSec = json.optLong("expires_at", 0L)
        val expiresAtMs = if (expiresAtSec > 0L) {
            expiresAtSec * 1000L
        } else {
            System.currentTimeMillis() + (expiresInSec * 1000L)
        }
        val user = json.optJSONObject("user")
        val meta = user?.optJSONObject("user_metadata")
        return SupabaseSession(
            accessToken = accessToken,
            refreshToken = refreshToken,
            expiresAtMs = expiresAtMs,
            userId = user?.optString("id").orEmpty().trim(),
            email = user?.optString("email").orEmpty().trim().lowercase(),
            displayName = meta?.optString("full_name").orEmpty()
                .ifBlank { meta?.optString("name").orEmpty() }.trim(),
            photoUrl = meta?.optString("avatar_url").orEmpty()
                .ifBlank { meta?.optString("picture").orEmpty() }.trim()
        )
    }
}
