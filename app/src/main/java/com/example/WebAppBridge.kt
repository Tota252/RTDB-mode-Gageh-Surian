package com.example

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.provider.Settings
import android.util.Base64
import android.webkit.JavascriptInterface
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File

class WebAppBridge(
    private val context: Context,
    private val onRequestMicPermission: () -> Unit,
    private val onRequestNotifPermission: () -> Unit,
    private val onRequestLocationPermission: () -> Unit,
    private val onCallAudioStateChanged: (Boolean) -> Unit,
    private val onWebAppReady: () -> Unit = {},
    private val onStartGoogleSignIn: () -> Unit = {},
    private val onSignOutGoogle: () -> Unit = {},
    private val onPollGoogleSignInStatus: () -> String = { "{\"inProgress\":false,\"seq\":0}" },
    private val onOtaProgress: (OtaProgressEvent) -> Unit = {}
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val bridgeIoScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private var audioFocusRequest: AudioFocusRequest? = null
    @Volatile
    private var isCallAudioActive: Boolean = false
    @Volatile
    private var lastSpeakerOn: Boolean = true
    @Volatile
    private var hasCallAudioFocus: Boolean = false

    @JavascriptInterface
    fun isNativeAndroidApp(): Boolean = true

    @JavascriptInterface
    fun getAppVersionCode(): Int = BuildConfig.VERSION_CODE

    @JavascriptInterface
    fun getAppVersionName(): String = BuildConfig.VERSION_NAME

    @JavascriptInterface
    fun getActiveOtaVersionInfo(): String = OtaWebUpdateManager.getStatusJson(context)

    @JavascriptInterface
    fun syncRemoteOtaConfig(
        htmlUrl: String,
        manifestUrl: String,
        otaVersion: String,
        otaUpdatedAt: Long,
        otaTitle: String,
        otaMessage: String
    ): Boolean {
        val changed = OtaWebUpdateManager.onRemoteConfigHint(
            context = context,
            htmlUrl = htmlUrl,
            manifestUrl = manifestUrl,
            otaVersion = otaVersion,
            otaUpdatedAt = otaUpdatedAt,
            customTitle = otaTitle,
            customMessage = otaMessage
        )
        if (changed) {
            bridgeIoScope.launch {
                runCatching {
                    OtaWebUpdateManager.checkAndApplyUpdateIfDue(context.applicationContext, force = true)
                }
            }
        }
        return changed
    }

    @JavascriptInterface
    fun startManualSystemUpdate() {
        bridgeIoScope.launch {
            OtaWebUpdateManager.checkAndApplyUpdateIfDue(
                context = context.applicationContext,
                force = true,
                onProgress = { evt ->
                    mainHandler.post { onOtaProgress(evt) }
                }
            )
        }
    }

    @JavascriptInterface
    fun syncRtdbBaseUrl(url: String) {
        SessionPrefs.setRtdbBaseUrl(context, url)
    }

    @JavascriptInterface
    fun getRtdbBaseUrl(): String = SessionPrefs.getRtdbBaseUrl(context)

    @JavascriptInterface
    fun isSupabaseConfigured(): Boolean = SupabaseClient.isConfigured()

    @JavascriptInterface
    fun getSupabaseUrl(): String = SupabaseClient.getUrl()

    @JavascriptInterface
    fun getSupabasePublishableKey(): String = SupabaseClient.getPublishableKey()

    @JavascriptInterface
    fun getSupabaseSessionJson(): String = SessionPrefs.getSupabaseSession(context).toJson().toString()

    @JavascriptInterface
    fun saveSupabaseSessionJson(json: String) {
        runCatching {
            val o = JSONObject(json)
            val s = SupabaseSession(
                accessToken = o.optString("accessToken").trim(),
                refreshToken = o.optString("refreshToken").trim(),
                expiresAtMs = o.optLong("expiresAtMs", 0L),
                userId = o.optString("userId").trim(),
                email = o.optString("email").trim().lowercase(),
                displayName = o.optString("displayName").trim(),
                photoUrl = o.optString("photoUrl").trim()
            )
            if (s.isValid) {
                SessionPrefs.saveSupabaseSession(context, s)
            }
        }
    }

    @JavascriptInterface
    fun clearSupabaseSession() {
        SessionPrefs.clearSupabaseSession(context)
    }

    @JavascriptInterface
    fun isNotificationSupported(): Boolean = true

    @JavascriptInterface
    fun notifyWebAppReady() {
        mainHandler.post { onWebAppReady() }
    }

    @JavascriptInterface
    fun hasNotificationPermission(): Boolean =
        GagehNotificationEngine.hasNotificationPermission(context)

    @JavascriptInterface
    fun requestNotificationPermission() {
        mainHandler.post { onRequestNotifPermission() }
    }

    @JavascriptInterface
    fun showStatusNotification(title: String, body: String, tag: String, urgent: Boolean): Boolean {
        if (tag.isNotBlank()) {
            SessionPrefs.markEventSeen(context, tag)
        }
        return GagehNotificationEngine.notify(context, title, body, tag, urgent)
    }

    @JavascriptInterface
    fun showStatusNotificationWithPayload(
        title: String,
        body: String,
        tag: String,
        urgent: Boolean,
        payloadJson: String
    ): Boolean {
        if (tag.isNotBlank()) {
            SessionPrefs.markEventSeen(context, tag)
        }
        return GagehNotificationEngine.notify(context, title, body, tag, urgent, payloadJson)
    }

    @JavascriptInterface
    fun playNotificationSound(kind: String) {
        GagehNotificationEngine.playSound(context, kind)
    }

    @JavascriptInterface
    fun startRingtone(kind: String) {
        GagehNotificationEngine.startRinging(context, kind, maxDurationMs = 0L)
    }

    @JavascriptInterface
    fun stopRingtone() {
        GagehNotificationEngine.stopRinging(context)
    }

    @JavascriptInterface
    fun cancelCallNotifications(trxId: String) {
        GagehNotificationEngine.cancelCallNotifications(context, trxId)
    }

    @JavascriptInterface
    fun getFcmToken(): String {
        val cached = FcmTokenManager.getCachedToken(context)
        if (cached.isBlank()) {
            FcmTokenManager.prefetchToken(context)
        }
        return cached
    }

    @JavascriptInterface
    fun refreshAndSyncFcmToken(): String {
        FcmTokenManager.fetchAndCacheToken(context, forceSync = true)
        return FcmTokenManager.getCachedToken(context)
    }

    @JavascriptInterface
    fun isFcmWorkerConfigured(): Boolean = FcmWorkerClient.isSecretConfigured()

    @JavascriptInterface
    fun sendFcmPushNotification(
        targetToken: String,
        title: String,
        body: String,
        type: String
    ): Boolean {
        return sendFcmPushWithTrx(targetToken, title, body, type, "")
    }

    @JavascriptInterface
    fun sendFcmPushWithTrx(
        targetToken: String,
        title: String,
        body: String,
        type: String,
        trxId: String
    ): Boolean {
        val cleanToken = targetToken.trim()
        if (cleanToken.isBlank()) return false
        FcmWorkerClient.sendPushNotificationAsync(
            targetToken = cleanToken,
            title = title,
            body = body,
            type = type,
            trxId = trxId.trim(),
            context = context.applicationContext
        )
        return true
    }

    @JavascriptInterface
    fun getFcmDiagnosticsJson(): String = FcmDiagnostics.toJson(context)

    @JavascriptInterface
    fun sendSelfTestFcmPush(): Boolean = FcmTokenManager.sendSelfTestPush(context)

    @JavascriptInterface
    fun syncBackgroundSession(
        role: String,
        userId: String,
        userName: String,
        isOnline: Boolean,
        activeOrderId: String,
        activeOrderStatus: String,
        driverBalance: Long
    ) {
        val currentServer = SessionPrefs.getSession(context).server
        val session = BackgroundSession(
            role = role,
            userId = userId,
            userName = userName,
            isOnline = isOnline,
            activeOrderId = activeOrderId,
            activeOrderStatus = activeOrderStatus,
            driverBalance = driverBalance,
            server = currentServer
        )
        SessionPrefs.saveSession(context, session)
        FcmTokenManager.fetchAndCacheToken(context.applicationContext, forceSync = false)
        if (session.isLoggedIn) {
            FcmTokenManager.syncTokenToFirestoreIfNeeded(context.applicationContext, forceSync = false)
        }
        mainHandler.post {
            val appCtx = context.applicationContext
            if (session.isLoggedIn) {
                GagehNotificationEngine.syncBackgroundState(appCtx)
            } else {
                GagehNotificationEngine.cancelAllBackground(appCtx)
            }
        }
    }

    @JavascriptInterface
    fun syncAccountServer(server: String) {
        SessionPrefs.updateAccountServer(context, server)
    }

    @JavascriptInterface
    fun saveFullAppStateSnapshot(json: String) {
        SessionPrefs.saveFullAppStateSnapshot(context, json)
    }

    @JavascriptInterface
    fun getFullAppStateSnapshot(): String =
        SessionPrefs.getFullAppStateSnapshot(context)

    @JavascriptInterface
    fun getSyncedSessionJson(): String {
        val s = SessionPrefs.getSession(context)
        val knownBal = if (s.role == "driver" && s.userId.isNotBlank()) {
            SessionPrefs.getKnownDriverBalance(context, s.userId)
        } else {
            s.driverBalance
        }
        return JSONObject().apply {
            put("loggedIn", s.isLoggedIn)
            put("role", s.role)
            put("userId", s.userId)
            put("userName", s.userName)
            put("isOnline", s.isOnline)
            put("activeOrderId", s.activeOrderId)
            put("activeOrderStatus", s.activeOrderStatus)
            put("driverBalance", if (knownBal >= 0L) knownBal else s.driverBalance)
            put("server", s.server)
        }.toString()
    }

    @JavascriptInterface
    fun syncDriverBalanceBaseline(driverId: String, balance: Long) {
        if (driverId.isNotBlank() && balance >= 0L) {
            SessionPrefs.setKnownDriverBalance(context, driverId, balance)
        }
    }

    @JavascriptInterface
    fun getKnownDriverBalance(driverId: String): Long =
        SessionPrefs.getKnownDriverBalance(context, driverId)

    @JavascriptInterface
    fun hasSeenPersistentEvent(eventKey: String): Boolean =
        SessionPrefs.hasSeenEvent(context, eventKey)

    @JavascriptInterface
    fun startGoogleSignIn() {
        mainHandler.post { onStartGoogleSignIn() }
    }

    @JavascriptInterface
    fun pollGoogleSignInStatusJson(): String = onPollGoogleSignInStatus()

    @JavascriptInterface
    fun signOutGoogleAccount() {
        mainHandler.post { onSignOutGoogle() }
    }

    @JavascriptInterface
    fun clearBackgroundSession() {
        SessionPrefs.clearSession(context)
        SessionPrefs.clearSupabaseSession(context)
        FcmTokenManager.clearSyncMarker(context)
        GagehNotificationEngine.stopRinging(context)
        mainHandler.post {
            onSignOutGoogle()
            GagehNotificationEngine.cancelAllBackground(context.applicationContext)
        }
    }

    @JavascriptInterface
    fun openExternalUrl(url: String) {
        val safeUrl = url.trim()
        if (safeUrl.isBlank()) return
        mainHandler.post {
            runCatching {
                val intent = Intent(Intent.ACTION_VIEW, Uri.parse(safeUrl)).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
            }
        }
    }

    @JavascriptInterface
    fun saveBase64ImageToGallery(dataUrl: String, fileName: String): Boolean {
        val raw = dataUrl.trim()
        if (raw.isBlank()) return false
        val isJpegData = raw.startsWith("data:image/jpeg", ignoreCase = true) ||
            raw.startsWith("data:image/jpg", ignoreCase = true)
        val base64Part = raw.substringAfter("base64,", raw).replace(Regex("\\s+"), "")
        val bytes = runCatching { Base64.decode(base64Part, Base64.DEFAULT) }.getOrNull()
            ?.takeIf { it.isNotEmpty() } ?: return false

        val cleanInputName = fileName.trim()
            .replace(Regex("[^A-Za-z0-9._-]"), "_")
            .ifBlank { "QRIS-Gageh-Surian" }
        val ext = when {
            cleanInputName.lowercase().endsWith(".jpg") || cleanInputName.lowercase().endsWith(".jpeg") -> ".jpg"
            cleanInputName.lowercase().endsWith(".png") -> ".png"
            isJpegData -> ".jpg"
            else -> ".png"
        }
        val baseName = cleanInputName.replace(Regex("\\.(png|jpe?g)$", RegexOption.IGNORE_CASE), "")
            .ifBlank { "QRIS-Gageh-Surian" }
        val uniqueSuffix = if (Regex("_\\d{8,}$|-\\d{8,}$").containsMatchIn(baseName)) {
            ""
        } else {
            "_${System.currentTimeMillis()}"
        }
        val safeName = "$baseName$uniqueSuffix$ext"
        val mimeType = if (ext == ".jpg") "image/jpeg" else "image/png"
        val nowMs = System.currentTimeMillis()
        val nowSec = nowMs / 1000L

        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val resolver = context.contentResolver
                fun tryMediaStoreInsert(collection: Uri, relPath: String): Boolean {
                    return runCatching {
                        val values = ContentValues().apply {
                            put(MediaStore.MediaColumns.DISPLAY_NAME, safeName)
                            put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
                            put(MediaStore.MediaColumns.RELATIVE_PATH, relPath)
                            put(MediaStore.MediaColumns.DATE_ADDED, nowSec)
                            put(MediaStore.MediaColumns.DATE_MODIFIED, nowSec)
                            if (collection == MediaStore.Images.Media.EXTERNAL_CONTENT_URI) {
                                put(MediaStore.Images.Media.DATE_TAKEN, nowMs)
                            }
                            put(MediaStore.MediaColumns.SIZE, bytes.size.toLong())
                            put(MediaStore.MediaColumns.IS_PENDING, 1)
                        }
                        val uri = resolver.insert(collection, values) ?: return@runCatching false
                        val wrote = resolver.openOutputStream(uri)?.use { out ->
                            out.write(bytes)
                            out.flush()
                            true
                        } ?: false
                        if (!wrote) {
                            runCatching { resolver.delete(uri, null, null) }
                            return@runCatching false
                        }
                        val publishValues = ContentValues().apply {
                            put(MediaStore.MediaColumns.IS_PENDING, 0)
                            put(MediaStore.MediaColumns.DATE_MODIFIED, System.currentTimeMillis() / 1000L)
                        }
                        resolver.update(uri, publishValues, null, null)
                        runCatching {
                            @Suppress("DEPRECATION")
                            resolver.query(uri, arrayOf(MediaStore.MediaColumns.DATA), null, null, null)?.use { c ->
                                if (c.moveToFirst()) {
                                    val idx = c.getColumnIndex(MediaStore.MediaColumns.DATA)
                                    if (idx >= 0) {
                                        val p = c.getString(idx)
                                        if (!p.isNullOrBlank()) {
                                            MediaScannerConnection.scanFile(
                                                context.applicationContext,
                                                arrayOf(p),
                                                arrayOf(mimeType),
                                                null
                                            )
                                        }
                                    }
                                }
                            }
                        }
                        true
                    }.getOrDefault(false)
                }

                tryMediaStoreInsert(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    "${Environment.DIRECTORY_PICTURES}/GagehSurian"
                ) || tryMediaStoreInsert(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    Environment.DIRECTORY_PICTURES
                ) || tryMediaStoreInsert(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    Environment.DIRECTORY_DOWNLOADS
                )
            } else {
                @Suppress("DEPRECATION")
                val dir = File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES),
                    "GagehSurian"
                )
                if (!dir.exists()) dir.mkdirs()
                val outFile = File(dir, safeName)
                outFile.writeBytes(bytes)
                val legacyValues = ContentValues().apply {
                    @Suppress("DEPRECATION")
                    put(MediaStore.Images.Media.DATA, outFile.absolutePath)
                    put(MediaStore.Images.Media.DISPLAY_NAME, safeName)
                    put(MediaStore.Images.Media.MIME_TYPE, mimeType)
                    put(MediaStore.Images.Media.DATE_ADDED, nowSec)
                    put(MediaStore.Images.Media.DATE_TAKEN, nowMs)
                    put(MediaStore.Images.Media.SIZE, bytes.size.toLong())
                }
                runCatching {
                    context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, legacyValues)
                }
                MediaScannerConnection.scanFile(
                    context.applicationContext,
                    arrayOf(outFile.absolutePath),
                    arrayOf(mimeType),
                    null
                )
                true
            }
        }.getOrDefault(false)
    }

    @JavascriptInterface
    fun markEventNotified(eventKey: String) {
        SessionPrefs.markEventSeen(context, eventKey)
    }

    @JavascriptInterface
    fun markTopupStatus(trxId: String, status: String) {
        if (trxId.isNotBlank() && status.isNotBlank()) {
            SessionPrefs.setTopupStatus(context, trxId, status)
        }
    }

    @JavascriptInterface
    fun hasMicrophonePermission(): Boolean =
        ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED

    @JavascriptInterface
    fun requestMicrophonePermission() {
        mainHandler.post { onRequestMicPermission() }
    }

    @JavascriptInterface
    fun hasLocationPermission(): Boolean {
        val fine = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.ACCESS_COARSE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        return fine || coarse
    }

    @JavascriptInterface
    fun requestLocationPermission() {
        mainHandler.post { onRequestLocationPermission() }
    }

    @JavascriptInterface
    fun isLocationServiceEnabled(): Boolean {
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return false
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                lm.isLocationEnabled
            } else {
                lm.isProviderEnabled(LocationManager.GPS_PROVIDER) ||
                    lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
            }
        }.getOrDefault(false)
    }

    @JavascriptInterface
    @Suppress("MissingPermission")
    fun getFastNativeLocationJson(): String {
        val obj = JSONObject()
        if (!hasLocationPermission()) {
            obj.put("ok", false)
            obj.put("reason", "permission_denied")
            return obj.toString()
        }
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
        if (lm == null) {
            obj.put("ok", false)
            obj.put("reason", "unavailable")
            return obj.toString()
        }
        val providers = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                add(LocationManager.FUSED_PROVIDER)
            }
            add(LocationManager.GPS_PROVIDER)
            add(LocationManager.NETWORK_PROVIDER)
            add(LocationManager.PASSIVE_PROVIDER)
        }
        var best: Location? = null
        val now = System.currentTimeMillis()
        for (p in providers) {
            val loc = runCatching { lm.getLastKnownLocation(p) }.getOrNull() ?: continue
            if (loc.latitude == 0.0 && loc.longitude == 0.0) continue
            if (best == null) {
                best = loc
                continue
            }
            val locAge = now - loc.time
            val bestAge = now - best.time
            val locFresh = locAge in 0..180_000
            val bestFresh = bestAge in 0..180_000
            if (locFresh && !bestFresh) {
                best = loc
            } else if (locFresh == bestFresh && loc.accuracy < best.accuracy) {
                best = loc
            }
        }
        if (best == null) {
            obj.put("ok", false)
            obj.put("reason", if (isLocationServiceEnabled()) "no_fix" else "location_off")
            return obj.toString()
        }
        obj.put("ok", true)
        obj.put("lat", best.latitude)
        obj.put("lng", best.longitude)
        obj.put("accuracy", best.accuracy.toDouble())
        obj.put("ageMs", (now - best.time).coerceAtLeast(0L))
        obj.put("provider", best.provider ?: "native")
        return obj.toString()
    }

    @JavascriptInterface
    fun canScheduleExactBackgroundAlarms(): Boolean =
        GagehNotificationEngine.canScheduleExactAlarms(context)

    @JavascriptInterface
    fun isBatteryOptimizationIgnored(): Boolean =
        GagehNotificationEngine.isIgnoringBatteryOptimizations(context)

    @JavascriptInterface
    fun requestIgnoreBatteryOptimization() {
        mainHandler.post {
            GagehNotificationEngine.requestIgnoreBatteryOptimization(context)
        }
    }

    @JavascriptInterface
    fun openBatteryOptimizationSettings() {
        mainHandler.post {
            GagehNotificationEngine.openBatteryOptimizationSettings(context)
        }
    }

    @JavascriptInterface
    fun requestExactBackgroundAlarmPermission() {
        mainHandler.post {
            GagehNotificationEngine.requestExactAlarmPermission(context)
        }
    }

    fun isCallAudioActiveNow(): Boolean = isCallAudioActive

    @JavascriptInterface
    fun setCallAudioMode(inCall: Boolean, speakerOn: Boolean) {
        val wasInCall = isCallAudioActive
        isCallAudioActive = inCall
        lastSpeakerOn = speakerOn
        if (inCall) {
            GagehNotificationEngine.stopRinging(context, abandonFocus = false)
        }
        val applyTask = Runnable {
            onCallAudioStateChanged(inCall)
            val am = audioManager ?: return@Runnable
            try {
                if (inCall) {
                    GagehNotificationEngine.stopRinging(context, abandonFocus = false)
                    runCatching { am.isMicrophoneMute = false }
                    runCatching {
                        val curVoice = am.getStreamVolume(AudioManager.STREAM_VOICE_CALL)
                        val maxVoice = am.getStreamMaxVolume(AudioManager.STREAM_VOICE_CALL)
                        val targetVoice = (maxVoice * 0.75f).toInt().coerceAtLeast(1)
                        if (curVoice < targetVoice) {
                            am.setStreamVolume(AudioManager.STREAM_VOICE_CALL, targetVoice, 0)
                        }
                    }
                    runCatching {
                        val curMusic = am.getStreamVolume(AudioManager.STREAM_MUSIC)
                        val maxMusic = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                        val minMusic = (maxMusic * 0.55f).toInt().coerceAtLeast(1)
                        if (curMusic <= 0) {
                            am.setStreamVolume(AudioManager.STREAM_MUSIC, minMusic, 0)
                        }
                    }
                    if (am.mode != AudioManager.MODE_IN_COMMUNICATION) {
                        am.mode = AudioManager.MODE_IN_COMMUNICATION
                    }
                    if (!hasCallAudioFocus) {
                        requestCallAudioFocus(am)
                    }
                    applySpeakerRouting(am, lastSpeakerOn)
                    if (!wasInCall) {
                        listOf(280L, 900L).forEach { delayMs ->
                            mainHandler.postDelayed({
                                if (isCallAudioActive) {
                                    runCatching {
                                        am.isMicrophoneMute = false
                                        if (am.mode != AudioManager.MODE_IN_COMMUNICATION) {
                                            am.mode = AudioManager.MODE_IN_COMMUNICATION
                                        }
                                        if (!hasCallAudioFocus) {
                                            requestCallAudioFocus(am)
                                        }
                                        applySpeakerRouting(am, lastSpeakerOn)
                                    }
                                }
                            }, delayMs)
                        }
                    }
                } else {
                    clearSpeakerRouting(am)
                    am.mode = AudioManager.MODE_NORMAL
                    abandonCallAudioFocus(am)
                }
            } catch (_: Exception) {
            }
        }
        if (inCall) {
            mainHandler.postAtFrontOfQueue(applyTask)
        } else {
            mainHandler.post(applyTask)
        }
    }

    @JavascriptInterface
    fun setSpeakerphoneOn(speakerOn: Boolean) {
        lastSpeakerOn = speakerOn
        mainHandler.post {
            val am = audioManager ?: return@post
            try {
                if (isCallAudioActive && am.mode != AudioManager.MODE_IN_COMMUNICATION) {
                    am.mode = AudioManager.MODE_IN_COMMUNICATION
                }
                if (isCallAudioActive && !hasCallAudioFocus) {
                    requestCallAudioFocus(am)
                }
                applySpeakerRouting(am, speakerOn)
            } catch (_: Exception) {
            }
        }
    }

    @JavascriptInterface
    fun copyToClipboard(text: String): Boolean {
        return try {
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                ?: return false
            clipboard.setPrimaryClip(ClipData.newPlainText("Gageh Surian", text))
            true
        } catch (_: Exception) {
            false
        }
    }

    @JavascriptInterface
    fun shareText(title: String, text: String): Boolean {
        val body = text.trim()
        if (body.isBlank()) return false
        val safeTitle = title.trim().ifBlank { "Bagikan dari Gageh Surian" }
        return runCatching {
            val sendIntent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, safeTitle)
                putExtra(Intent.EXTRA_TEXT, body)
            }
            val chooser = Intent.createChooser(sendIntent, safeTitle).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            mainHandler.post {
                runCatching { context.startActivity(chooser) }
            }
            true
        }.getOrDefault(false)
    }

    @JavascriptInterface
    fun openAppSettings() {
        mainHandler.post {
            GagehNotificationEngine.openAppSettings(context)
        }
    }

    @JavascriptInterface
    fun openAppNotificationSettings() {
        mainHandler.post {
            GagehNotificationEngine.openAppNotificationSettings(context)
        }
    }

    @JavascriptInterface
    fun openOemAutostartSettings() {
        mainHandler.post {
            GagehNotificationEngine.openOemAutostartOrAppSettings(context)
        }
    }

    @JavascriptInterface
    fun canUseFullScreenIntent(): Boolean =
        GagehNotificationEngine.canUseFullScreenIntent(context)

    @JavascriptInterface
    fun requestFullScreenIntentPermission() {
        mainHandler.post {
            GagehNotificationEngine.requestFullScreenIntentPermission(context)
        }
    }

    @JavascriptInterface
    fun cancelOrderNotification(trxId: String) {
        GagehNotificationEngine.cancelOrderNotification(context, trxId)
    }

    @JavascriptInterface
    fun clearIncomingOrderNotifications() {
        GagehNotificationEngine.clearIncomingOrderNotifications(context)
    }

    @JavascriptInterface
    fun getPendingOrderOpenJson(): String {
        val (orderId, action) = SessionPrefs.getPendingOrderOpen(context)
        return JSONObject().apply {
            put("orderId", orderId)
            put("action", action)
        }.toString()
    }

    @JavascriptInterface
    fun clearPendingOrderOpen(orderId: String = "") {
        SessionPrefs.clearPendingOrderOpen(context, orderId)
    }

    fun releaseAudioState() {
        isCallAudioActive = false
        GagehNotificationEngine.stopRinging(context)
        val am = audioManager ?: return
        try {
            clearSpeakerRouting(am)
            am.mode = AudioManager.MODE_NORMAL
            abandonCallAudioFocus(am)
        } catch (_: Exception) {
        }
    }

    private fun requestCallAudioFocus(am: AudioManager) {
        val granted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val focusReq = audioFocusRequest ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAcceptsDelayedFocusGain(true)
                .setOnAudioFocusChangeListener { focusChange ->
                    if (focusChange == AudioManager.AUDIOFOCUS_GAIN && isCallAudioActive) {
                        runCatching {
                            am.isMicrophoneMute = false
                            if (am.mode != AudioManager.MODE_IN_COMMUNICATION) {
                                am.mode = AudioManager.MODE_IN_COMMUNICATION
                            }
                        }
                    }
                }
                .build()
                .also { audioFocusRequest = it }
            val res = am.requestAudioFocus(focusReq)
            res == AudioManager.AUDIOFOCUS_REQUEST_GRANTED || res == AudioManager.AUDIOFOCUS_REQUEST_DELAYED
        } else {
            @Suppress("DEPRECATION")
            val res = am.requestAudioFocus(null, AudioManager.STREAM_VOICE_CALL, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            res == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        }
        hasCallAudioFocus = granted
    }

    private fun abandonCallAudioFocus(am: AudioManager) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            audioFocusRequest?.let { am.abandonAudioFocusRequest(it) }
        } else {
            @Suppress("DEPRECATION")
            am.abandonAudioFocus(null)
        }
        hasCallAudioFocus = false
    }

    private fun applySpeakerRouting(am: AudioManager, speakerOn: Boolean) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val devices = am.availableCommunicationDevices
            val device = if (speakerOn) {
                devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
            } else {
                devices.firstOrNull {
                    it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                        it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                        it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                        it.type == AudioDeviceInfo.TYPE_BLE_HEADSET
                } ?: devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE }
            }
            if (device != null) {
                if (am.communicationDevice?.id == device.id) return
                val routed = runCatching { am.setCommunicationDevice(device) }.getOrDefault(false)
                if (!routed) {
                    @Suppress("DEPRECATION")
                    am.isSpeakerphoneOn = speakerOn
                }
            } else {
                @Suppress("DEPRECATION")
                am.isSpeakerphoneOn = speakerOn
            }
        } else {
            @Suppress("DEPRECATION")
            am.isSpeakerphoneOn = speakerOn
        }
    }

    private fun clearSpeakerRouting(am: AudioManager) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching { am.clearCommunicationDevice() }
        } else {
            @Suppress("DEPRECATION")
            am.isSpeakerphoneOn = false
        }
    }
}
