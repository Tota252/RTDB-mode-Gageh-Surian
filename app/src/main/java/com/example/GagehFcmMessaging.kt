package com.example

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.os.PowerManager
import android.util.Log
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailabilityLight
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
import com.google.firebase.messaging.FirebaseMessaging
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit

object FcmDiagnostics {
    @Volatile var lastTokenError: String = ""
    @Volatile var lastTokenSyncStatus: String = "Belum disinkronkan"
    @Volatile var lastWorkerHttpCode: Int = 0
    @Volatile var lastWorkerDetail: String = "Belum ada request"
    @Volatile var lastFcmReceivedAtMs: Long = 0L
    @Volatile var lastFcmReceivedType: String = ""

    fun checkGmsStatus(context: Context): Pair<Int, String> {
        val code = runCatching {
            GoogleApiAvailabilityLight.getInstance().isGooglePlayServicesAvailable(context.applicationContext)
        }.getOrDefault(-1)
        val label = when (code) {
            ConnectionResult.SUCCESS -> "OK"
            ConnectionResult.SERVICE_MISSING -> "Google Play Services tidak ada (SERVICE_MISSING)"
            ConnectionResult.SERVICE_VERSION_UPDATE_REQUIRED -> "Google Play Services perlu update"
            ConnectionResult.SERVICE_DISABLED -> "Google Play Services nonaktif"
            ConnectionResult.SERVICE_INVALID -> "Google Play Services tidak valid (SERVICE_INVALID)"
            ConnectionResult.SERVICE_UPDATING -> "Google Play Services sedang memperbarui"
            else -> "Google Play Services bermasalah (kode=$code)"
        }
        return code to label
    }

    fun isLikelyEmulator(): Boolean {
        val fp = Build.FINGERPRINT.lowercase()
        val model = Build.MODEL.lowercase()
        val brand = Build.BRAND.lowercase()
        val device = Build.DEVICE.lowercase()
        val hw = Build.HARDWARE.lowercase()
        return fp.contains("generic") ||
            fp.contains("emulator") ||
            model.contains("sdk") ||
            model.contains("emulator") ||
            hw.contains("goldfish") ||
            hw.contains("ranchu") ||
            (brand.startsWith("generic") && device.startsWith("generic"))
    }

    fun toJson(context: Context): String {
        val appCtx = context.applicationContext
        val token = FcmTokenManager.getCachedToken(appCtx)
        val session = SessionPrefs.getSession(appCtx)
        val persisted = SessionPrefs.getPersistedDiagnostics(appCtx)
        val (gmsCode, gmsLabel) = checkGmsStatus(appCtx)
        val resolvedFcmAt = maxOf(lastFcmReceivedAtMs, persisted.lastFcmRecvAtMs)
        val resolvedFcmType = if (lastFcmReceivedAtMs >= persisted.lastFcmRecvAtMs) {
            lastFcmReceivedType.ifBlank { persisted.lastFcmRecvType }
        } else {
            persisted.lastFcmRecvType
        }
        val resolvedWorkerCode = if (lastWorkerHttpCode != 0) lastWorkerHttpCode else persisted.lastWorkerCode
        val resolvedWorkerDetail = if (lastWorkerDetail != "Belum ada request" && lastWorkerDetail.isNotBlank()) {
            lastWorkerDetail
        } else {
            persisted.lastWorkerDetail.ifBlank { lastWorkerDetail }
        }
        val resolvedTokenSync = if (lastTokenSyncStatus != "Belum disinkronkan" && lastTokenSyncStatus.isNotBlank()) {
            lastTokenSyncStatus
        } else {
            persisted.lastTokenSyncStatus.ifBlank { lastTokenSyncStatus }
        }
        val resolvedTokenErr = lastTokenError.ifBlank { persisted.lastTokenError }
        return JSONObject().apply {
            put("hasToken", token.isNotBlank())
            put("tokenPreview", if (token.length > 16) "${token.take(12)}...${token.takeLast(6)}" else token)
            put("secretConfigured", FcmWorkerClient.isSecretConfigured())
            put("gmsAvailable", gmsCode == ConnectionResult.SUCCESS)
            put("gmsCode", gmsCode)
            put("gmsStatusText", gmsLabel)
            put("isEmulator", isLikelyEmulator())
            put("lastTokenError", resolvedTokenErr)
            put("lastTokenSyncStatus", resolvedTokenSync)
            put("lastWorkerHttpCode", resolvedWorkerCode)
            put("lastWorkerDetail", resolvedWorkerDetail)
            put("lastFcmReceivedAtMs", resolvedFcmAt)
            put("lastFcmReceivedType", resolvedFcmType)
            put("lastFcmNotifyOk", persisted.lastFcmNotifyOk)
            put("loggedInRole", session.role)
            put("loggedInUserId", session.userId)
            put("isDriverOnline", session.isOnline)
            put("activeOrderId", session.activeOrderId)
            put("needsBgService", session.needsOngoingForegroundNotification)
            put("fgsRunning", GagehNotificationEngine.isForegroundServiceRunning())
            put("lastBgWakeAtMs", persisted.lastBgWakeAtMs)
            put("lastBgWakeSource", persisted.lastBgWakeSource)
            put("lastBgPollAtMs", persisted.lastBgPollAtMs)
            put("lastBgPollResult", persisted.lastBgPollResult)
            put("lastFgsAtMs", persisted.lastFgsAtMs)
            put("lastFgsOk", persisted.lastFgsOk)
            put("lastFgsDetail", persisted.lastFgsDetail)
            put("batteryIgnored", GagehNotificationEngine.isIgnoringBatteryOptimizations(appCtx))
            put("exactAlarmAllowed", GagehNotificationEngine.canScheduleExactAlarms(appCtx))
            put("fullScreenIntentAllowed", GagehNotificationEngine.canUseFullScreenIntent(appCtx))
            put("orderChannelBlocked", !GagehNotificationEngine.isChannelAudibleEnabled(appCtx, GagehNotificationEngine.CHANNEL_ORDER))
            put("deviceBrand", Build.MANUFACTURER.orEmpty())
        }.toString()
    }
}

/**
 * Klien HTTP ringan untuk memicu pengiriman Firebase Cloud Messaging (FCM)
 * melalui Cloudflare Worker gratis (Free Tier) tanpa Cloud Functions/Blaze.
 */
object FcmWorkerClient {
    private const val TAG = "GagehFcmWorker"
    private const val WORKER_URL = "https://gageh-push.totarahman2204.workers.dev"
    private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
    private val workerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .callTimeout(18, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    fun isSecretConfigured(): Boolean {
        val secret = BuildConfig.FCM_WORKER_SECRET.trim()
        return secret.isNotBlank() && secret != "FCM_WORKER_SECRET_DEFAULT_VALUE"
    }

    fun sendPushNotificationAsync(
        targetToken: String,
        title: String,
        body: String,
        type: String,
        trxId: String = "",
        tag: String = "",
        context: Context? = null
    ) {
        val appCtx = context?.applicationContext
        val cleanToken = targetToken.trim()
        if (cleanToken.isBlank()) {
            FcmDiagnostics.lastWorkerDetail = "Token tujuan kosong"
            appCtx?.let { SessionPrefs.recordWorkerPush(it, 0, FcmDiagnostics.lastWorkerDetail) }
            return
        }
        if (!isSecretConfigured()) {
            FcmDiagnostics.lastWorkerDetail = "FCM_WORKER_SECRET belum diisi di Secrets AI Studio"
            appCtx?.let { SessionPrefs.recordWorkerPush(it, 0, FcmDiagnostics.lastWorkerDetail) }
            return
        }

        workerScope.launch {
            runCatching {
                val payload = JSONObject().apply {
                    put("token", cleanToken)
                    put("title", title.ifBlank { "Gageh Surian" })
                    put("body", body)
                    put("type", type.ifBlank { "info" })
                    if (trxId.isNotBlank()) put("trxId", trxId)
                    if (tag.isNotBlank()) put("tag", tag)
                }.toString()

                val req = Request.Builder()
                    .url(WORKER_URL)
                    .addHeader("Content-Type", "application/json")
                    .addHeader("X-FCM-Secret", BuildConfig.FCM_WORKER_SECRET.trim())
                    .post(payload.toRequestBody(JSON_MEDIA))
                    .build()

                httpClient.newCall(req).execute().use { resp ->
                    val respText = runCatching { resp.body?.string().orEmpty() }.getOrDefault("")
                    FcmDiagnostics.lastWorkerHttpCode = resp.code
                    FcmDiagnostics.lastWorkerDetail = if (resp.isSuccessful) {
                        "HTTP ${resp.code} OK"
                    } else {
                        "HTTP ${resp.code}: ${respText.take(180)}"
                    }
                    appCtx?.let {
                        SessionPrefs.recordWorkerPush(it, resp.code, FcmDiagnostics.lastWorkerDetail)
                    }
                    if (!resp.isSuccessful) {
                        Log.w(TAG, "Worker push HTTP ${resp.code}: $respText")
                    }
                }
            }.onFailure { err ->
                FcmDiagnostics.lastWorkerHttpCode = -1
                FcmDiagnostics.lastWorkerDetail = "Gagal koneksi Worker: ${err.message ?: "unknown"}"
                appCtx?.let {
                    SessionPrefs.recordWorkerPush(it, -1, FcmDiagnostics.lastWorkerDetail)
                }
                Log.w(TAG, "Worker push failed: ${err.message}")
            }
        }
    }

    fun sendTopicPushAsync(
        topic: String,
        title: String,
        body: String,
        type: String = "broadcast",
        context: Context? = null
    ) {
        val appCtx = context?.applicationContext
        val cleanTopic = topic.trim()
        if (cleanTopic.isBlank() || !isSecretConfigured()) return

        workerScope.launch {
            runCatching {
                val payload = JSONObject().apply {
                    put("topic", cleanTopic)
                    put("title", title.ifBlank { "Gageh Surian" })
                    put("body", body)
                    put("type", type.ifBlank { "broadcast" })
                }.toString()

                val req = Request.Builder()
                    .url(WORKER_URL)
                    .addHeader("Content-Type", "application/json")
                    .addHeader("X-FCM-Secret", BuildConfig.FCM_WORKER_SECRET.trim())
                    .post(payload.toRequestBody(JSON_MEDIA))
                    .build()

                httpClient.newCall(req).execute().use { resp ->
                    val respText = runCatching { resp.body?.string().orEmpty() }.getOrDefault("")
                    FcmDiagnostics.lastWorkerHttpCode = resp.code
                    FcmDiagnostics.lastWorkerDetail = if (resp.isSuccessful) {
                        "Topic HTTP ${resp.code} OK"
                    } else {
                        "Topic HTTP ${resp.code}: ${respText.take(180)}"
                    }
                    appCtx?.let {
                        SessionPrefs.recordWorkerPush(it, resp.code, FcmDiagnostics.lastWorkerDetail)
                    }
                }
            }.onFailure { err ->
                FcmDiagnostics.lastWorkerHttpCode = -1
                FcmDiagnostics.lastWorkerDetail = "Gagal koneksi Topic Worker: ${err.message ?: "unknown"}"
                appCtx?.let {
                    SessionPrefs.recordWorkerPush(it, -1, FcmDiagnostics.lastWorkerDetail)
                }
            }
        }
    }
}

/**
 * Pengelola token FCM lokal dengan cache SharedPreferences agar sinkronisasi
 * ke Firestore hanya berjalan saat token atau akun berubah (0 Firestore reads).
 */
object FcmTokenManager {
    private const val PREF_NAME = "gageh_fcm_cache"
    private const val KEY_CACHED_TOKEN = "fcm_token"
    private const val KEY_SYNCED_SIGNATURE = "synced_signature"
    private const val KEY_TOPIC_SIGNATURE = "topic_signature"
    private const val TOPIC_ALL = "gageh_all"
    private const val TOPIC_DRIVERS = "gageh_drivers"
    private const val TOPIC_PASSENGERS = "gageh_passengers"
    private const val TOPIC_MERCHANTS = "gageh_merchants"

    private val syncScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var lastSyncAttemptMs: Long = 0L

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    fun getCachedToken(context: Context): String =
        prefs(context).getString(KEY_CACHED_TOKEN, "")?.trim().orEmpty()

    fun cacheToken(context: Context, token: String) {
        val clean = token.trim()
        if (clean.isBlank()) return
        val existing = getCachedToken(context)
        if (existing != clean) {
            prefs(context).edit()
                .putString(KEY_CACHED_TOKEN, clean)
                .remove(KEY_SYNCED_SIGNATURE)
                .apply()
        }
    }

    fun ensureFirebaseInitialized(context: Context): Boolean {
        val appCtx = context.applicationContext
        val existingApps = runCatching { FirebaseApp.getApps(appCtx) }.getOrNull()
        if (!existingApps.isNullOrEmpty()) return true

        val defaultInit = runCatching { FirebaseApp.initializeApp(appCtx) }.getOrNull()
        if (defaultInit != null) return true

        return runCatching {
            val fallbackOptions = FirebaseOptions.Builder()
                .setProjectId("gageh-surian")
                .setApplicationId("1:156906661043:android:fc98fa878593fcc9487cc6")
                .setApiKey("AIzaSyAX6WZiQR3GRz8wE6LkmmpmUUWqQ-Dxny0")
                .setGcmSenderId("156906661043")
                .setDatabaseUrl("https://gageh-surian-default-rtdb.firebaseio.com")
                .setStorageBucket("gageh-surian.firebasestorage.app")
                .build()
            FirebaseApp.initializeApp(appCtx, fallbackOptions) != null
        }.getOrElse { err ->
            FcmDiagnostics.lastTokenError = err.message ?: "Gagal inisialisasi FirebaseApp"
            false
        }
    }

    fun clearSyncMarker(context: Context) {
        val appCtx = context.applicationContext
        prefs(appCtx).edit()
            .remove(KEY_SYNCED_SIGNATURE)
            .remove(KEY_TOPIC_SIGNATURE)
            .apply()
        FcmDiagnostics.lastTokenSyncStatus = "Sesi keluar"
        runCatching {
            if (!ensureFirebaseInitialized(appCtx)) return@runCatching
            val fm = FirebaseMessaging.getInstance()
            fm.unsubscribeFromTopic(TOPIC_DRIVERS)
            fm.unsubscribeFromTopic(TOPIC_PASSENGERS)
            fm.unsubscribeFromTopic(TOPIC_MERCHANTS)
        }
    }

    fun prefetchToken(context: Context) {
        fetchAndCacheToken(context.applicationContext, forceSync = false)
    }

    fun fetchAndCacheToken(context: Context, forceSync: Boolean = false, attempt: Int = 0) {
        val appCtx = context.applicationContext
        runCatching {
            if (!ensureFirebaseInitialized(appCtx)) {
                if (FcmDiagnostics.lastTokenError.isBlank()) {
                    FcmDiagnostics.lastTokenError = "FirebaseApp gagal diinisialisasi"
                }
                return@runCatching
            }
            val (gmsCode, gmsLabel) = FcmDiagnostics.checkGmsStatus(appCtx)
            if (gmsCode != ConnectionResult.SUCCESS) {
                FcmDiagnostics.lastTokenError = gmsLabel
                return@runCatching
            }
            FirebaseMessaging.getInstance().token
                .addOnSuccessListener { token ->
                    FcmDiagnostics.lastTokenError = ""
                    val clean = token?.trim().orEmpty()
                    if (clean.isNotBlank()) {
                        cacheToken(appCtx, clean)
                        syncTokenToFirestoreIfNeeded(appCtx, forceSync = forceSync, knownToken = clean)
                    } else {
                        FcmDiagnostics.lastTokenError = "Token FCM kosong dari Google Play Services"
                    }
                }
                .addOnFailureListener { err ->
                    FcmDiagnostics.lastTokenError = formatTokenError(appCtx, err)
                    if (attempt < 2) {
                        syncScope.launch {
                            delay(1_500L)
                            fetchAndCacheToken(appCtx, forceSync = forceSync, attempt = attempt + 1)
                        }
                    }
                }
        }.onFailure { err ->
            FcmDiagnostics.lastTokenError = formatTokenError(appCtx, err)
        }
        syncTopicSubscriptions(appCtx)
    }

    private fun formatTokenError(context: Context, err: Throwable): String {
        val (gmsCode, gmsLabel) = FcmDiagnostics.checkGmsStatus(context)
        if (gmsCode != ConnectionResult.SUCCESS) {
            return gmsLabel
        }
        val msg = err.message.orEmpty().ifBlank { err.javaClass.simpleName }
        val causeMsg = err.cause?.message?.takeIf { it.isNotBlank() && it != msg }
        return if (causeMsg != null) "$msg ($causeMsg)" else msg
    }

    fun sendSelfTestPush(context: Context): Boolean {
        val appCtx = context.applicationContext
        val cached = getCachedToken(appCtx)
        if (cached.isNotBlank()) {
            FcmDiagnostics.lastWorkerHttpCode = 0
            FcmDiagnostics.lastWorkerDetail = "Mengirim ke Cloudflare Worker..."
            FcmWorkerClient.sendPushNotificationAsync(
                targetToken = cached,
                title = "Tes Push FCM Berhasil!",
                body = "Jalur Cloudflare Worker -> Google FCM -> HP ini aktif 100%.",
                type = "test_fcm",
                context = appCtx
            )
            return true
        }
        runCatching {
            if (!ensureFirebaseInitialized(appCtx)) {
                if (FcmDiagnostics.lastTokenError.isBlank()) {
                    FcmDiagnostics.lastTokenError = "FirebaseApp gagal diinisialisasi"
                }
                return@runCatching
            }
            val (gmsCode, gmsLabel) = FcmDiagnostics.checkGmsStatus(appCtx)
            if (gmsCode != ConnectionResult.SUCCESS) {
                FcmDiagnostics.lastTokenError = gmsLabel
                return@runCatching
            }
            FirebaseMessaging.getInstance().token
                .addOnSuccessListener { token ->
                    FcmDiagnostics.lastTokenError = ""
                    val clean = token?.trim().orEmpty()
                    if (clean.isNotBlank()) {
                        cacheToken(appCtx, clean)
                        syncTokenToFirestoreIfNeeded(appCtx, forceSync = true, knownToken = clean)
                        FcmDiagnostics.lastWorkerHttpCode = 0
                        FcmDiagnostics.lastWorkerDetail = "Mengirim ke Cloudflare Worker..."
                        FcmWorkerClient.sendPushNotificationAsync(
                            targetToken = clean,
                            title = "Tes Push FCM Berhasil!",
                            body = "Jalur Cloudflare Worker -> Google FCM -> HP ini aktif 100%.",
                            type = "test_fcm",
                            context = appCtx
                        )
                    } else {
                        FcmDiagnostics.lastTokenError = "Token FCM kosong"
                    }
                }
                .addOnFailureListener { err ->
                    FcmDiagnostics.lastTokenError = formatTokenError(appCtx, err)
                }
        }.onFailure { err ->
            FcmDiagnostics.lastTokenError = formatTokenError(appCtx, err)
        }
        return false
    }

    fun syncTokenToFirestoreIfNeeded(
        context: Context,
        forceSync: Boolean = false,
        knownToken: String? = null
    ) {
        val appCtx = context.applicationContext
        val token = knownToken?.trim().orEmpty().ifBlank { getCachedToken(appCtx) }
        if (token.isBlank()) {
            fetchAndCacheToken(appCtx, forceSync = forceSync)
            return
        }
        syncTopicSubscriptions(appCtx)

        val session = SessionPrefs.getSession(appCtx)
        if (!session.isLoggedIn) {
            FcmDiagnostics.lastTokenSyncStatus = "Menunggu login"
            SessionPrefs.recordTokenSync(appCtx, FcmDiagnostics.lastTokenSyncStatus)
            return
        }

        val col = when (session.role.trim().lowercase()) {
            "driver" -> "drivers"
            "merchant" -> "merchants"
            else -> "passengers"
        }
        val signature = "${session.role}|${session.userId}|$token"
        val alreadySynced = prefs(appCtx).getString(KEY_SYNCED_SIGNATURE, "").orEmpty() == signature
        if (!forceSync && alreadySynced) {
            FcmDiagnostics.lastTokenSyncStatus = "Tersinkron (cache)"
            SessionPrefs.recordTokenSync(appCtx, FcmDiagnostics.lastTokenSyncStatus, "")
            return
        }

        val now = System.currentTimeMillis()
        if (!forceSync && (now - lastSyncAttemptMs) < 15_000L) return
        lastSyncAttemptMs = now

        syncScope.launch {
            val (ok, detail) = runCatching {
                BackgroundFirestorePoller.patchUserFcmTokenWithResult(
                    context = appCtx,
                    collection = col,
                    userId = session.userId,
                    fcmToken = token
                )
            }.getOrElse { false to (it.message ?: "error") }
            FcmDiagnostics.lastTokenSyncStatus = if (ok) "Tersinkron ($detail)" else "Gagal ($detail)"
            SessionPrefs.recordTokenSync(appCtx, FcmDiagnostics.lastTokenSyncStatus, if (ok) "" else detail)
            if (ok) {
                prefs(appCtx).edit().putString(KEY_SYNCED_SIGNATURE, signature).apply()
            }
        }
    }

    private fun syncTopicSubscriptions(context: Context) {
        val appCtx = context.applicationContext
        val session = SessionPrefs.getSession(appCtx)
        val desiredSig = if (session.isLoggedIn) "${session.role}:${session.userId}" else "guest"
        val prevSig = prefs(appCtx).getString(KEY_TOPIC_SIGNATURE, "").orEmpty()
        if (desiredSig == prevSig) return

        runCatching {
            if (!ensureFirebaseInitialized(appCtx)) return@runCatching
            val fm = FirebaseMessaging.getInstance()
            fm.subscribeToTopic(TOPIC_ALL)
            when (session.role.trim().lowercase()) {
                "driver" -> {
                    fm.subscribeToTopic(TOPIC_DRIVERS)
                    fm.unsubscribeFromTopic(TOPIC_PASSENGERS)
                    fm.unsubscribeFromTopic(TOPIC_MERCHANTS)
                }
                "merchant" -> {
                    fm.subscribeToTopic(TOPIC_MERCHANTS)
                    fm.unsubscribeFromTopic(TOPIC_DRIVERS)
                    fm.unsubscribeFromTopic(TOPIC_PASSENGERS)
                }
                "passenger" -> {
                    fm.subscribeToTopic(TOPIC_PASSENGERS)
                    fm.unsubscribeFromTopic(TOPIC_DRIVERS)
                    fm.unsubscribeFromTopic(TOPIC_MERCHANTS)
                }
                else -> {
                    fm.unsubscribeFromTopic(TOPIC_DRIVERS)
                    fm.unsubscribeFromTopic(TOPIC_PASSENGERS)
                    fm.unsubscribeFromTopic(TOPIC_MERCHANTS)
                }
            }
            prefs(appCtx).edit().putString(KEY_TOPIC_SIGNATURE, desiredSig).apply()
        }
    }
}

/**
 * Service penerima Firebase Cloud Messaging (FCM) berprioritas tinggi.
 * Saat pesan/data masuk dari server ketika aplikasi ditutup total dari recent apps
 * maupun saat layar mati, Android membangunkan service ini lalu meneruskan tampilan
 * notifikasi sepenuhnya ke modul terisolasi `GagehNotificationEngine.notify(...)`.
 */
class GagehFirebaseMessagingService : FirebaseMessagingService() {

    override fun onCreate() {
        super.onCreate()
        runCatching { FcmTokenManager.ensureFirebaseInitialized(applicationContext) }
        runCatching { GagehNotificationEngine.init(applicationContext) }
    }

    override fun onNewToken(token: String) {
        super.onNewToken(token)
        val appCtx = applicationContext
        FcmTokenManager.cacheToken(appCtx, token)
        FcmTokenManager.syncTokenToFirestoreIfNeeded(appCtx, forceSync = true, knownToken = token)
    }

    override fun onMessageReceived(remoteMessage: RemoteMessage) {
        super.onMessageReceived(remoteMessage)
        val appCtx = applicationContext
        val pm = appCtx.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val deviceLocked = GagehNotificationEngine.isDeviceLockedOrScreenOff(appCtx)
        val wakeLock = if (!SessionPrefs.isAppForeground || deviceLocked) {
            runCatching {
                pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "gageh:fcm_receive_wake")?.apply {
                    setReferenceCounted(false)
                    acquire(14_000L)
                }
            }.getOrNull()
        } else null
        try {
            val data = remoteMessage.data

            val type = data["type"].orEmpty().trim()
            val typeLower = type.lowercase()
            val trxId = data["trxId"].orEmpty().trim()
            FcmDiagnostics.lastFcmReceivedAtMs = System.currentTimeMillis()
            FcmDiagnostics.lastFcmReceivedType = type.ifBlank { "info" }

            if (typeLower == "call_ended" || typeLower == "call_cancel") {
                GagehNotificationEngine.cancelCallNotifications(appCtx, trxId)
                SessionPrefs.recordFcmReceived(appCtx, FcmDiagnostics.lastFcmReceivedType, true)
                return
            }

            val title = data["title"]?.takeIf { it.isNotBlank() }
                ?: remoteMessage.notification?.title?.takeIf { it.isNotBlank() }
                ?: getString(R.string.app_name)
            val body = data["body"]?.takeIf { it.isNotBlank() }
                ?: data["message"]?.takeIf { it.isNotBlank() }
                ?: remoteMessage.notification?.body?.takeIf { it.isNotBlank() }
                ?: "Ada pembaruan baru di Gageh Surian."

            val currentSession = SessionPrefs.getSession(appCtx)
            val isIncomingCall = typeLower == "call" || typeLower == "incoming_call" || typeLower.contains("call")
            val sessionOrderMismatch = isIncomingCall && trxId.isNotBlank() && currentSession.activeOrderId != trxId

            if (SessionPrefs.isAppForeground &&
                !deviceLocked &&
                !sessionOrderMismatch &&
                !type.equals("admin", true) &&
                !type.equals("broadcast", true) &&
                !type.equals("test_fcm", true)
            ) {
                SessionPrefs.recordFcmReceived(appCtx, FcmDiagnostics.lastFcmReceivedType, true)
                return
            }

            val reactivatedAt = data["reactivatedAt"].orEmpty().ifBlank { data["reactivatedByAdminAt"].orEmpty() }.trim()
            val dispatchSeq = data["dispatchSeq"].orEmpty().trim()
            val isReactivated = typeLower == "order_reactivated" || reactivatedAt.isNotBlank()

            if (trxId.isNotBlank() && currentSession.isLoggedIn) {
                when {
                    isIncomingCall && (!currentSession.hasActiveTransaction || currentSession.activeOrderId != trxId) -> {
                        SessionPrefs.updateTrackedOrder(appCtx, trxId, "accepted")
                    }
                    typeLower == "order_accepted" -> {
                        SessionPrefs.updateTrackedOrder(appCtx, trxId, "accepted")
                    }
                    typeLower == "order_arrived" -> {
                        SessionPrefs.updateTrackedOrder(appCtx, trxId, "arrived")
                    }
                    isReactivated -> {
                        GagehNotificationEngine.cancelOrderNotification(appCtx, "drv-cancel-$trxId")
                        GagehNotificationEngine.cancelOrderNotification(appCtx, "pax-cancel-$trxId")
                        if (currentSession.role.equals("passenger", true)) {
                            SessionPrefs.updateTrackedOrder(appCtx, trxId, data["status"].orEmpty().ifBlank { "searching" })
                        }
                    }
                }
            }

            val updatedSession = SessionPrefs.getSession(appCtx)
            if (isIncomingCall &&
                updatedSession.needsOngoingForegroundNotification &&
                (!SessionPrefs.isAppForeground || deviceLocked)
            ) {
                runCatching { GagehNotificationEngine.startOrSyncForegroundService(appCtx, wakeImmediately = true) }
            }

            val nowMs = System.currentTimeMillis()
            val rawTag = data["tag"].orEmpty().trim()
            val reactSuffix = buildString {
                if (reactivatedAt.isNotBlank()) append("_").append(reactivatedAt)
                if (dispatchSeq.isNotBlank()) append("_").append(dispatchSeq)
            }
            val resolvedTag = when {
                rawTag.isNotBlank() -> if (reactSuffix.isNotBlank() && !rawTag.contains(reactivatedAt)) "$rawTag$reactSuffix" else rawTag
                isIncomingCall -> "fcm-call-${trxId.ifBlank { nowMs.toString() }}"
                typeLower == "chat" -> "fcm-chat-${trxId.ifBlank { nowMs.toString() }}-$nowMs"
                typeLower == "broadcast" || typeLower == "admin" -> "fcm-broadcast-$nowMs"
                typeLower == "food_merchant_order" || typeLower == "merchant_order" ->
                    "merch-order-${trxId.ifBlank { nowMs.toString() }}${reactSuffix.ifBlank { "_$nowMs" }}"
                typeLower == "order_new" || typeLower == "order_incoming" || typeLower == "incoming_order" || typeLower == "food_incoming" ->
                    "inc-${trxId.ifBlank { nowMs.toString() }}${reactSuffix.ifBlank { "_$nowMs" }}"
                typeLower == "order_reactivated" -> {
                    val basePrefix = if (currentSession.role.equals("driver", true)) "inc-" else "pax-reactivated-"
                    "$basePrefix${trxId.ifBlank { nowMs.toString() }}${reactSuffix.ifBlank { "_$nowMs" }}"
                }
                typeLower.contains("order") -> "fcm-order-${trxId.ifBlank { nowMs.toString() }}-$typeLower${reactSuffix.ifBlank { "-$nowMs" }}"
                else -> "fcm-info-$nowMs"
            }

            val dedupKey = if (isIncomingCall) {
                val callInstance = remoteMessage.messageId?.takeIf { it.isNotBlank() } ?: (nowMs / 3_000L).toString()
                "fcm-call-${trxId.ifBlank { nowMs.toString() }}-$callInstance"
            } else {
                resolvedTag
            }
            if (!SessionPrefs.markEventSeen(appCtx, dedupKey)) {
                return
            }

            val payloadJson = runCatching {
                JSONObject().apply {
                    data.forEach { (k, v) -> put(k, v) }
                    if (!has("title")) put("title", title)
                    if (!has("body")) put("body", body)
                    if (!has("message")) put("message", body)
                    if (trxId.isNotBlank() && !has("trxId")) put("trxId", trxId)
                    if (type.isNotBlank() && !has("type")) put("type", type)
                }.toString()
            }.getOrDefault("")

            val notifyOk = GagehNotificationEngine.notify(
                context = appCtx,
                title = title,
                body = body,
                tag = resolvedTag,
                urgent = true,
                payloadJson = payloadJson,
                type = type
            )
            SessionPrefs.recordFcmReceived(appCtx, FcmDiagnostics.lastFcmReceivedType, notifyOk)
            if ((!SessionPrefs.isAppForeground || deviceLocked) &&
                updatedSession.needsOngoingForegroundNotification &&
                !GagehNotificationEngine.isForegroundServiceRunning()
            ) {
                runCatching { GagehNotificationEngine.startOrSyncForegroundService(appCtx, wakeImmediately = true) }
            }
        } finally {
            runCatching {
                if (wakeLock?.isHeld == true) wakeLock.release()
            }
        }
    }
}
