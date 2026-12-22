package com.example

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.app.KeyguardManager
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.util.concurrent.Executors

/**
 * ============================================================================
 * MODUL KHUSUS TERISOLASI: SISTEM NOTIFIKASI LOKAL GAGEH SURIAN
 * ============================================================================
 * File ini berdiri sendiri dan menampung SELURUH logika notifikasi lokal,
 * NotificationChannel (IMPORTANCE_HIGH, suara, getar, bypass DND, layar kunci),
 * pemeriksaan & permintaan izin (POST_NOTIFICATIONS, Exact Alarm, Battery
 * Optimization), manajemen audio/ringtone/getar, Foreground Service, WakeLock,
 * WifiLock, AlarmManager (setExactAndAllowWhileIdle), JobScheduler, serta
 * BroadcastReceiver untuk reboot & revive saat aplikasi di-swipe tutup.
 *
 * ATURAN ARSITEKTUR:
 * - Modul/fitur lain hanya memanggil `GagehNotificationEngine.notify(...)`
 *   dan lifecycle hooks sederhana (`init`, `onAppForegrounded`, dll).
 * - JANGAN mengubah atau menimpa konfigurasi NotificationChannel di file lain.
 * - JANGAN memodifikasi file ini saat menambah/mengubah fitur UI/bisnis lain.
 * ============================================================================
 */
object GagehNotificationEngine {

    const val CHANNEL_CALL = "gageh_call_v6"
    const val CHANNEL_ORDER = "gageh_order_v4"
    const val CHANNEL_CHAT = "gageh_chat_v4"
    const val CHANNEL_BG_SERVICE = "gageh_bg_service_v3"
    const val BG_SERVICE_NOTIF_ID = 41001

    const val EXTRA_NOTIF_TAG = "extra_notif_tag"
    const val EXTRA_NOTIF_TITLE = "extra_notif_title"
    const val EXTRA_NOTIF_BODY = "extra_notif_body"
    const val EXTRA_NOTIF_TRX_ID = "extra_notif_trx_id"
    const val EXTRA_NOTIF_PAYLOAD = "extra_notif_payload"
    const val EXTRA_PENDING_ORDER_ID = "pending_order_id"
    const val EXTRA_PENDING_ACTION = "pending_action"

    const val ACTION_POLL_ALARM = "com.example.ACTION_BACKGROUND_POLL_ALARM"
    const val ACTION_REVIVE_MONITOR = "com.example.ACTION_REVIVE_MONITOR"
    const val ACTION_BG_START = "com.example.ACTION_BG_MONITOR_START"
    const val ACTION_BG_WAKE = "com.example.ACTION_BG_MONITOR_WAKE"
    const val ACTION_BG_STOP = "com.example.ACTION_BG_MONITOR_STOP"

    private const val JOB_ID_FAST = 41010
    private const val JOB_ID_PERIODIC = 41011
    private const val ALARM_REQ_CODE = 41012
    const val REQ_CODE_POST_NOTIFICATIONS = 41099

    private val LEGACY_CHANNELS = listOf(
        "gageh_urgent_channel",
        "gageh_info_channel",
        "gageh_call_v2",
        "gageh_call_v3",
        "gageh_call_v4",
        "gageh_call_v5",
        "gageh_order_v2",
        "gageh_order_v3",
        "gageh_chat_v2",
        "gageh_chat_v3",
        "gageh_sync_v2",
        "gageh_sync_v3",
        "gageh_bg_service_v1",
        "gageh_bg_service_v2"
    )

    private val engineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var inProcessJob: Job? = null

    @Volatile
    private var lastSystemNotifSoundMs: Long = 0L

    @Volatile
    private var lastSwipeOrKillMs: Long = 0L

    @Volatile
    private var ringPlayer: MediaPlayer? = null

    @Volatile
    private var oneShotPlayer: MediaPlayer? = null

    @Volatile
    private var ringingWakeLock: PowerManager.WakeLock? = null

    @Volatile
    private var activeRingKind: String = ""

    @Volatile
    private var activeRingTrxId: String = ""

    @Volatile
    private var lastStopRingingMs: Long = 0L

    private var ringAudioFocusRequest: AudioFocusRequest? = null
    private val stopRingGen = java.util.concurrent.atomic.AtomicInteger(0)
    @Volatile
    private var suppressRingFocusAbandonUntilElapsed: Long = 0L
    private val activeCallNotifTags = java.util.Collections.synchronizedSet(mutableSetOf<String>())

    private val audioExecutor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private var autoStopRunnable: Runnable? = null
    private var fallbackRingRunnable: Runnable? = null

    private val notifAudioAttributes: AudioAttributes by lazy {
        AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_NOTIFICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
    }

    private val ringAudioAttributes: AudioAttributes by lazy {
        AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
    }

    // ------------------------------------------------------------------------
    // 1. INISIALISASI & NOTIFICATION CHANNELS
    // ------------------------------------------------------------------------

    fun init(context: Context) {
        val appCtx = context.applicationContext
        ensureChannels(appCtx)
        val session = SessionPrefs.getSession(appCtx)
        if (session.isLoggedIn) {
            syncBackgroundState(appCtx)
        }
    }

    fun ensureChannels(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            ?: return

        LEGACY_CHANNELS.forEach { legacyId ->
            runCatching {
                if (manager.getNotificationChannel(legacyId) != null) {
                    manager.deleteNotificationChannel(legacyId)
                }
            }
        }

        runCatching {
            if (manager.getNotificationChannel(CHANNEL_CALL) == null) {
                val callSound = rawSoundUri(context, R.raw.ring_call)
                val callChannel = NotificationChannel(
                    CHANNEL_CALL,
                    context.getString(R.string.notif_channel_call_name),
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = context.getString(R.string.notif_channel_call_desc)
                    enableLights(true)
                    lightColor = 0xFF059669.toInt()
                    enableVibration(true)
                    vibrationPattern = longArrayOf(0, 800, 300, 800, 300, 800)
                    setSound(callSound, ringAudioAttributes)
                    setShowBadge(true)
                    setBypassDnd(true)
                    lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                }
                manager.createNotificationChannel(callChannel)
            }
        }

        runCatching {
            if (manager.getNotificationChannel(CHANNEL_ORDER) == null) {
                val orderSound = rawSoundUri(context, R.raw.notif_order)
                val orderChannel = NotificationChannel(
                    CHANNEL_ORDER,
                    context.getString(R.string.notif_channel_order_name),
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = context.getString(R.string.notif_channel_order_desc)
                    enableLights(true)
                    lightColor = 0xFF059669.toInt()
                    enableVibration(true)
                    vibrationPattern = longArrayOf(0, 400, 150, 400)
                    setSound(orderSound, notifAudioAttributes)
                    setShowBadge(true)
                    setBypassDnd(true)
                    lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                }
                manager.createNotificationChannel(orderChannel)
            }
        }

        runCatching {
            if (manager.getNotificationChannel(CHANNEL_CHAT) == null) {
                val chatSound = rawSoundUri(context, R.raw.notif_chat)
                val chatChannel = NotificationChannel(
                    CHANNEL_CHAT,
                    context.getString(R.string.notif_channel_chat_name),
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = context.getString(R.string.notif_channel_chat_desc)
                    enableLights(true)
                    lightColor = 0xFF059669.toInt()
                    enableVibration(true)
                    vibrationPattern = longArrayOf(0, 220, 100, 220)
                    setSound(chatSound, notifAudioAttributes)
                    setShowBadge(true)
                    lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                }
                manager.createNotificationChannel(chatChannel)
            }
        }

        runCatching {
            if (manager.getNotificationChannel(CHANNEL_BG_SERVICE) == null) {
                val syncChannel = NotificationChannel(
                    CHANNEL_BG_SERVICE,
                    context.getString(R.string.notif_channel_sync_name),
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = context.getString(R.string.notif_channel_sync_desc)
                    enableLights(false)
                    enableVibration(false)
                    setSound(null, null)
                    setShowBadge(false)
                    lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                }
                manager.createNotificationChannel(syncChannel)
            }
        }
    }

    // ------------------------------------------------------------------------
    // 2. SATU PINTU PEMICU NOTIFIKASI LOKAL (UNTUK SEMUA FITUR APLIKASI)
    // ------------------------------------------------------------------------

    /**
     * Satu-satunya fungsi pemicu notifikasi lokal untuk seluruh modul aplikasi
     * (beranda, order, chat, panggilan, topup, siaran admin, OTA update).
     */
    fun notify(
        context: Context,
        title: String,
        body: String,
        tag: String = "gageh-notif-${System.currentTimeMillis()}",
        urgent: Boolean = false,
        payloadJson: String = "",
        type: String = ""
    ): Boolean {
        val appCtx = context.applicationContext
        ensureChannels(appCtx)
        if (!hasNotificationPermission(appCtx)) return false

        val cleanTag = tag.ifBlank { "gageh-notif-${System.currentTimeMillis()}" }
        val notifId = resolveNotificationId(cleanTag)
        val trxId = extractTrxIdFromTag(cleanTag, payloadJson)
        val pendingIntent = createLaunchPendingIntent(
            context = appCtx,
            requestCode = notifId,
            tag = cleanTag,
            title = title,
            body = body,
            trxId = trxId,
            payloadJson = payloadJson
        )

        val nonDismissibleOrder = isNonDismissibleOrderNotification(cleanTag, type)
        val isDriverIncomingOrder = isDriverIncomingOrderNotification(cleanTag, type)
        val isCallNotif = isIncomingCallTag(cleanTag, payloadJson, type)
        val stickyAlert = nonDismissibleOrder || isCallNotif
        val longRing = isLongRingNotification(cleanTag, type)
        val appInBgOrLocked = !SessionPrefs.isAppForeground || isDeviceLockedOrScreenOff(appCtx)
        val channelId = resolveChannelId(cleanTag, urgent, type)
        val category = when (channelId) {
            CHANNEL_CALL -> NotificationCompat.CATEGORY_CALL
            CHANNEL_CHAT -> NotificationCompat.CATEGORY_MESSAGE
            else -> NotificationCompat.CATEGORY_STATUS
        }

        val builder = NotificationCompat.Builder(appCtx, channelId)
            .setSmallIcon(R.drawable.ic_notif_gageh)
            .setColor(0xFF059669.toInt())
            .setContentTitle(title.ifBlank { appCtx.getString(R.string.app_name) })
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setOngoing(stickyAlert)
            .setAutoCancel(!stickyAlert)
            .setOnlyAlertOnce(false)
            .setWhen(System.currentTimeMillis())
            .setShowWhen(true)
            .setDefaults(NotificationCompat.DEFAULT_LIGHTS)
            .setContentIntent(pendingIntent)
            .setPriority(if (longRing || urgent || stickyAlert) NotificationCompat.PRIORITY_MAX else NotificationCompat.PRIORITY_HIGH)
            .setCategory(category)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC).apply {
                if (longRing || urgent || stickyAlert) {
                    setFullScreenIntent(pendingIntent, true)
                }
            }

        if (isDriverIncomingOrder && trxId.isNotBlank()) {
            val acceptPendingIntent = createLaunchPendingIntent(
                context = appCtx,
                requestCode = notifId xor 0x4A2B,
                tag = cleanTag,
                title = title,
                body = body,
                trxId = trxId,
                payloadJson = payloadJson,
                pendingAction = "accept"
            )
            builder.addAction(
                NotificationCompat.Action.Builder(
                    R.drawable.ic_notif_gageh,
                    "Terima",
                    acceptPendingIntent
                ).build()
            )
        }

        if (longRing && !stickyAlert) {
            val stopIntent = Intent(appCtx, GagehStopRingingReceiver::class.java)
            val stopPendingIntent = PendingIntent.getBroadcast(
                appCtx,
                notifId,
                stopIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            builder.setDeleteIntent(stopPendingIntent)
        }

        val notification = builder.build().apply {
            if (stickyAlert) {
                flags = flags or Notification.FLAG_ONGOING_EVENT or Notification.FLAG_NO_CLEAR or Notification.FLAG_INSISTENT
            } else if (longRing && appInBgOrLocked) {
                flags = flags or Notification.FLAG_INSISTENT
            }
        }

        return try {
            if ((longRing || urgent || stickyAlert) && (appInBgOrLocked || isCallNotif)) {
                wakeScreenBriefly(appCtx)
            }
            if (nonDismissibleOrder) {
                SessionPrefs.addOngoingOrderTag(appCtx, cleanTag)
            }
            if (isCallNotif) {
                activeCallNotifTags.add(cleanTag)
                SessionPrefs.addOngoingCallTag(appCtx, cleanTag)
            }
            NotificationManagerCompat.from(appCtx).notify(notifId, notification)
            noteSystemNotificationPlayed()
            if (longRing && (appInBgOrLocked || isCallNotif)) {
                val lowerTag = cleanTag.lowercase()
                val ringKind = when {
                    isCallNotif -> "call"
                    lowerTag.startsWith("chat-") ||
                        lowerTag.startsWith("fcm-chat-") ||
                        type.equals("chat", ignoreCase = true) -> "chat"
                    else -> "order"
                }
                if (ringKind == "call") {
                    activeRingKind = "call"
                    if (trxId.isNotBlank()) activeRingTrxId = trxId
                }
                scheduleRingFallback(
                    context = appCtx,
                    kind = ringKind,
                    delayMs = if (ringKind == "call") 600L else 1_500L,
                    maxDurationMs = 0L,
                    allowWhenForeground = isCallNotif,
                    trxId = trxId
                )
            }
            true
        } catch (_: SecurityException) {
            false
        } catch (_: Exception) {
            false
        }
    }

    fun cancel(context: Context, tag: String) {
        if (tag.isBlank()) return
        val appCtx = context.applicationContext
        SessionPrefs.removeOngoingOrderTag(appCtx, tag)
        SessionPrefs.removeOngoingCallTag(appCtx, tag)
        activeCallNotifTags.remove(tag)
        runCatching {
            NotificationManagerCompat.from(appCtx).cancel(resolveNotificationId(tag))
        }
    }

    fun cancelCallNotifications(context: Context, trxId: String = "") {
        val appCtx = context.applicationContext
        val cleanTrx = trxId.trim()
        stopRinging(appCtx)
        val tracked = (synchronized(activeCallNotifTags) { activeCallNotifTags.toSet() } +
            SessionPrefs.getOngoingCallTags(appCtx)).toList()
        for (tag in tracked) {
            if (cleanTrx.isBlank() || tag.contains(cleanTrx, ignoreCase = true)) {
                cancel(appCtx, tag)
            }
        }
        if (cleanTrx.isNotBlank()) {
            cancel(appCtx, "fcm-call-$cleanTrx")
            cancel(appCtx, "call-$cleanTrx")
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            runCatching {
                val nm = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                nm?.activeNotifications?.forEach { sbn ->
                    if (sbn.id == BG_SERVICE_NOTIF_ID) return@forEach
                    val isCallChannel = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                        sbn.notification?.channelId == CHANNEL_CALL
                    if (isCallChannel) {
                        nm.cancel(sbn.id)
                    }
                }
            }
        }
    }

    fun cancelOrderNotification(context: Context, trxIdOrTag: String) {
        val clean = trxIdOrTag.trim()
        if (clean.isBlank()) return
        val appCtx = context.applicationContext
        val tracked = SessionPrefs.getOngoingOrderTags(appCtx)
        var removedAny = false
        for (tag in tracked) {
            if (tag == clean ||
                tag.contains(clean, ignoreCase = true)
            ) {
                cancel(appCtx, tag)
                removedAny = true
            }
        }
        cancel(appCtx, clean)
        cancel(appCtx, "inc-$clean")
        cancel(appCtx, "fcm-inc-$clean")
        cancel(appCtx, "merch-order-$clean")
        cancel(appCtx, "fcm-merch-order-$clean")
        if (removedAny || SessionPrefs.getOngoingOrderTags(appCtx).isEmpty()) {
            stopRinging(appCtx)
        }
    }

    fun clearIncomingOrderNotifications(context: Context) {
        val appCtx = context.applicationContext
        val tracked = SessionPrefs.getOngoingOrderTags(appCtx)
        for (tag in tracked) {
            runCatching {
                NotificationManagerCompat.from(appCtx).cancel(resolveNotificationId(tag))
            }
        }
        SessionPrefs.clearOngoingOrderTags(appCtx)
        stopRinging(appCtx)
    }

    // ------------------------------------------------------------------------
    // 3. PENGECEKAN & PERMINTAAN IZIN (NOTIFIKASI, ALARM, OPTIMASI BATERAI)
    // ------------------------------------------------------------------------

    fun hasNotificationPermission(context: Context): Boolean {
        val notificationsEnabled = runCatching {
            NotificationManagerCompat.from(context.applicationContext).areNotificationsEnabled()
        }.getOrDefault(true)
        if (!notificationsEnabled) return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                context.applicationContext,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    fun requestNotificationPermission(activity: Activity, requestCode: Int = REQ_CODE_POST_NOTIFICATIONS) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !hasNotificationPermission(activity)) {
            ActivityCompat.requestPermissions(
                activity,
                arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                requestCode
            )
        }
    }

    fun canScheduleExactAlarms(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        val am = context.applicationContext.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
            ?: return false
        return runCatching { am.canScheduleExactAlarms() }.getOrDefault(false)
    }

    fun requestExactAlarmPermission(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        val appCtx = context.applicationContext
        runCatching {
            val intent = Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM).apply {
                data = Uri.fromParts("package", appCtx.packageName, null)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            appCtx.startActivity(intent)
        }.onFailure {
            openAppSettings(appCtx)
        }
    }

    fun canUseFullScreenIntent(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return true
        val nm = context.applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            ?: return true
        return runCatching { nm.canUseFullScreenIntent() }.getOrDefault(true)
    }

    fun requestFullScreenIntentPermission(context: Context) {
        val appCtx = context.applicationContext
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            runCatching {
                val intent = Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT).apply {
                    data = Uri.fromParts("package", appCtx.packageName, null)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                appCtx.startActivity(intent)
            }.onFailure {
                openAppNotificationSettings(appCtx)
            }
        } else {
            openAppNotificationSettings(appCtx)
        }
    }

    fun isIgnoringBatteryOptimizations(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
        val appCtx = context.applicationContext
        val pm = appCtx.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return false
        return runCatching { pm.isIgnoringBatteryOptimizations(appCtx.packageName) }.getOrDefault(false)
    }

    @SuppressLint("BatteryLife")
    fun requestIgnoreBatteryOptimization(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        val appCtx = context.applicationContext
        if (isIgnoringBatteryOptimizations(appCtx)) return
        runCatching {
            val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = Uri.fromParts("package", appCtx.packageName, null)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            appCtx.startActivity(intent)
        }.onFailure {
            openBatteryOptimizationSettings(appCtx)
        }
    }

    fun openBatteryOptimizationSettings(context: Context) {
        val appCtx = context.applicationContext
        runCatching {
            val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
            } else {
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                    data = Uri.fromParts("package", appCtx.packageName, null)
                }
            }.apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            appCtx.startActivity(intent)
        }.onFailure {
            openAppSettings(appCtx)
        }
    }

    fun openAppNotificationSettings(context: Context) {
        val appCtx = context.applicationContext
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                putExtra(Settings.EXTRA_APP_PACKAGE, appCtx.packageName)
            }
        } else {
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.fromParts("package", appCtx.packageName, null)
            }
        }.apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { appCtx.startActivity(intent) }
    }

    fun openAppSettings(context: Context) {
        val appCtx = context.applicationContext
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.fromParts("package", appCtx.packageName, null)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { appCtx.startActivity(intent) }
    }

    fun isChannelAudibleEnabled(context: Context, channelId: String): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return true
        val manager = context.applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            ?: return true
        val channel = runCatching { manager.getNotificationChannel(channelId) }.getOrNull() ?: return true
        return channel.importance != NotificationManager.IMPORTANCE_NONE
    }

    fun openOemAutostartOrAppSettings(context: Context) {
        val appCtx = context.applicationContext
        val pm = appCtx.packageManager
        val candidates = listOf(
            Intent().setComponent(ComponentName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity")),
            Intent().setComponent(ComponentName("com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity")),
            Intent().setComponent(ComponentName("com.oplus.safecenter", "com.oplus.safecenter.permission.startup.StartupAppListActivity")),
            Intent().setComponent(ComponentName("com.oppo.safe", "com.oppo.safe.permission.startup.StartupAppListActivity")),
            Intent().setComponent(ComponentName("com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity")),
            Intent().setComponent(ComponentName("com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.BgStartUpManagerActivity")),
            Intent().setComponent(ComponentName("com.transsion.phonemaster", "com.cyin.himgr.autostart.AutoStartActivity")),
            Intent().setComponent(ComponentName("com.letv.android.letvsafe", "com.letv.android.letvsafe.AutobootManageActivity")),
            Intent().setComponent(ComponentName("com.asus.mobilemanager", "com.asus.mobilemanager.entry.FunctionActivity")),
            Intent().setComponent(ComponentName("com.huawei.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"))
        )
        for (candidate in candidates) {
            candidate.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val resolvable = runCatching { pm.resolveActivity(candidate, PackageManager.MATCH_DEFAULT_ONLY) != null }.getOrDefault(false)
            if (resolvable) {
                val launched = runCatching { appCtx.startActivity(candidate) }.isSuccess
                if (launched) return
            }
        }
        openAppSettings(appCtx)
    }

    // ------------------------------------------------------------------------
    // 4. LIFECYCLE & KETAHANAN BACKGROUND (FOREGROUND SERVICE + ALARM + JOB)
    // ------------------------------------------------------------------------

    fun isForegroundServiceRunning(): Boolean = GagehNotificationService.isServiceRunning

    fun isForegroundServiceHealthy(maxStaleMs: Long = 12_000L): Boolean =
        GagehNotificationService.isHealthy(maxStaleMs)

    fun startOrSyncForegroundService(context: Context, wakeImmediately: Boolean = false): Boolean =
        GagehNotificationService.startOrSync(context, wakeImmediately)

    fun stopForegroundService(context: Context) =
        GagehNotificationService.stop(context)

    fun onAppForegrounded(context: Context) {
        val appCtx = context.applicationContext
        lastSwipeOrKillMs = 0L
        stopInProcessMonitor()
        cancelAlarmOnly(appCtx)
        val session = SessionPrefs.getSession(appCtx)
        if (session.isLoggedIn) {
            if (session.needsOngoingForegroundNotification) {
                runCatching { GagehNotificationService.startOrSync(appCtx, wakeImmediately = false) }
            } else {
                GagehNotificationService.stop(appCtx)
            }
            ensurePeriodicBackupOnly(appCtx)
        } else {
            cancelAllBackground(appCtx)
        }
    }

    fun onAppBackgrounded(context: Context) {
        val appCtx = context.applicationContext
        val session = SessionPrefs.getSession(appCtx)
        if (!session.isLoggedIn) {
            cancelAllBackground(appCtx)
            return
        }
        BackgroundFirestorePoller.resetBaselineNow(appCtx)
        if (session.needsOngoingForegroundNotification) {
            val fgsStarted = runCatching {
                GagehNotificationService.startOrSync(appCtx, wakeImmediately = true)
            }.getOrDefault(false)
            if (!fgsStarted) {
                startInProcessMonitor(appCtx)
            } else {
                stopInProcessMonitor()
            }
        } else {
            GagehNotificationService.stop(appCtx)
            startInProcessMonitor(appCtx)
        }
        val recentSwipe = (System.currentTimeMillis() - lastSwipeOrKillMs) < 12_000L
        scheduleNextAlarm(appCtx, session, delayOverrideMs = if (recentSwipe) 2_000L else null)
        scheduleFastJobCheck(appCtx, session, forceImmediate = recentSwipe)
        ensurePeriodicBackupOnly(appCtx)
    }

    fun onAppSwipedFromRecents(context: Context) {
        val appCtx = context.applicationContext
        lastSwipeOrKillMs = System.currentTimeMillis()
        val session = SessionPrefs.getSession(appCtx)
        if (!session.isLoggedIn) {
            cancelAllBackground(appCtx)
            return
        }
        SessionPrefs.recordBgWake(
            appCtx,
            "SwipedFromRecents(role=${session.role},online=${session.isOnline},order=${session.activeOrderId.take(6)})"
        )
        stopInProcessMonitor()
        if (session.needsOngoingForegroundNotification) {
            runCatching { GagehNotificationService.startOrSync(appCtx, wakeImmediately = true) }
        } else {
            GagehNotificationService.stop(appCtx)
        }
        scheduleNextAlarm(appCtx, session, delayOverrideMs = 2_000L)
        scheduleFastJobCheck(appCtx, session, forceImmediate = true)
        ensurePeriodicBackupOnly(appCtx)
    }

    fun onServiceKilledUnexpectedly(
        context: Context,
        session: BackgroundSession = SessionPrefs.getSession(context)
    ) {
        if (!session.needsOngoingForegroundNotification) return
        val appCtx = context.applicationContext
        lastSwipeOrKillMs = System.currentTimeMillis()
        SessionPrefs.recordBgWake(appCtx, "ServiceKilledUnexpectedly")
        runCatching {
            val reviveIntent = Intent(appCtx, GagehBackgroundPollReceiver::class.java).apply {
                action = ACTION_REVIVE_MONITOR
            }
            appCtx.sendBroadcast(reviveIntent)
        }
        scheduleNextAlarm(appCtx, session, delayOverrideMs = 2_000L)
        scheduleFastJobCheck(appCtx, session, forceImmediate = true)
        ensurePeriodicBackupOnly(appCtx)
    }

    fun syncBackgroundState(context: Context) {
        val appCtx = context.applicationContext
        val session = SessionPrefs.getSession(appCtx)
        if (!session.isLoggedIn) {
            cancelAllBackground(appCtx)
            return
        }
        val fgsStarted = if (session.needsOngoingForegroundNotification) {
            runCatching {
                GagehNotificationService.startOrSync(appCtx, wakeImmediately = false)
            }.getOrDefault(false)
        } else {
            GagehNotificationService.stop(appCtx)
            false
        }
        ensurePeriodicBackupOnly(appCtx)
        if (!SessionPrefs.isAppForeground) {
            val recentSwipe = (System.currentTimeMillis() - lastSwipeOrKillMs) < 12_000L
            scheduleNextAlarm(appCtx, session, delayOverrideMs = if (recentSwipe) 2_000L else null)
            scheduleFastJobCheck(appCtx, session, forceImmediate = recentSwipe)
            if (!session.needsOngoingForegroundNotification || !fgsStarted) {
                startInProcessMonitor(appCtx)
            } else {
                stopInProcessMonitor()
            }
        }
    }

    fun cancelAllBackground(context: Context) {
        val appCtx = context.applicationContext
        stopInProcessMonitor()
        cancelAlarmOnly(appCtx)
        GagehNotificationService.stop(appCtx)
        val scheduler = appCtx.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler
        runCatching {
            scheduler?.cancel(JOB_ID_FAST)
            scheduler?.cancel(JOB_ID_PERIODIC)
        }
    }

    fun scheduleNextAlarm(
        context: Context,
        session: BackgroundSession = SessionPrefs.getSession(context),
        delayOverrideMs: Long? = null
    ) {
        if (!session.isLoggedIn) return
        val appCtx = context.applicationContext
        val am = appCtx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val pi = createAlarmPendingIntent(appCtx)
        val hasFcm = FcmTokenManager.getCachedToken(appCtx).isNotBlank()
        val isHot = session.needsOngoingForegroundNotification
        val serviceHealthy = isHot && GagehNotificationService.isHealthy()
        val hasActiveOrder = session.activeOrderId.isNotBlank()
        val delayMs = delayOverrideMs ?: when {
            serviceHealthy -> 25_000L
            isHot && hasActiveOrder -> if (hasFcm) 10_000L else 8_000L
            isHot -> if (hasFcm) 10_000L else 8_000L
            else -> 30_000L
        }
        val triggerAtMs = System.currentTimeMillis() + delayMs

        runCatching { am.cancel(pi) }
        val exact = canScheduleExactAlarms(appCtx)
        val scheduledExact = if (exact) {
            runCatching {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMs, pi)
            }.isSuccess
        } else {
            false
        }
        if (!scheduledExact) {
            runCatching {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMs, pi)
            }
        }
    }

    fun scheduleFastJobCheck(
        context: Context,
        session: BackgroundSession = SessionPrefs.getSession(context),
        forceImmediate: Boolean = false
    ) {
        if (!session.isLoggedIn) return
        val appCtx = context.applicationContext
        val scheduler = appCtx.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return
        val component = ComponentName(appCtx, GagehBackgroundPollJobService::class.java)
        val hasFcm = FcmTokenManager.getCachedToken(appCtx).isNotBlank()
        val isHot = session.needsOngoingForegroundNotification
        val serviceHealthy = !forceImmediate && isHot && GagehNotificationService.isHealthy()
        val hasActiveOrder = session.activeOrderId.isNotBlank()
        val minLatency = when {
            forceImmediate -> 800L
            serviceHealthy -> 25_000L
            isHot && hasActiveOrder -> if (hasFcm) 10_000L else 8_000L
            isHot -> if (hasFcm) 10_000L else 8_000L
            else -> 30_000L
        }
        val maxDeadline = when {
            forceImmediate -> 3_000L
            serviceHealthy -> 40_000L
            isHot && hasActiveOrder -> if (hasFcm) 15_000L else 12_000L
            isHot -> if (hasFcm) 15_000L else 12_000L
            else -> 45_000L
        }

        val scheduled = runCatching {
            val info = JobInfo.Builder(JOB_ID_FAST, component)
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setMinimumLatency(minLatency)
                .setOverrideDeadline(maxDeadline)
                .setPersisted(true)
                .build()
            scheduler.schedule(info)
        }
        if (scheduled.isFailure) {
            runCatching {
                val info = JobInfo.Builder(JOB_ID_FAST, component)
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setMinimumLatency(minLatency)
                    .setOverrideDeadline(maxDeadline)
                    .build()
                scheduler.schedule(info)
            }
        }
    }

    fun ensurePeriodicBackupOnly(context: Context) {
        val appCtx = context.applicationContext
        val scheduler = appCtx.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return
        if (scheduler.getPendingJob(JOB_ID_PERIODIC) != null) return
        val component = ComponentName(appCtx, GagehBackgroundPollJobService::class.java)
        val scheduled = runCatching {
            val info = JobInfo.Builder(JOB_ID_PERIODIC, component)
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setPeriodic(15 * 60 * 1000L)
                .setPersisted(true)
                .build()
            scheduler.schedule(info)
        }
        if (scheduled.isFailure) {
            runCatching {
                val info = JobInfo.Builder(JOB_ID_PERIODIC, component)
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setPeriodic(15 * 60 * 1000L)
                    .build()
                scheduler.schedule(info)
            }
        }
    }

    internal fun buildBackgroundServiceNotification(context: Context, session: BackgroundSession): Notification {
        ensureChannels(context)
        val statusLower = session.activeOrderStatus.trim().lowercase()
        val roleLower = session.role.trim().lowercase()
        val (title, desc) = when {
            roleLower == "driver" && session.hasActiveTransaction -> {
                context.getString(R.string.bg_service_title_driver_active) to
                    context.getString(R.string.bg_service_desc_driver_active)
            }
            roleLower == "driver" -> {
                context.getString(R.string.bg_service_title_driver_online) to
                    context.getString(R.string.bg_service_desc_driver)
            }
            roleLower == "merchant" && session.hasActiveTransaction -> {
                context.getString(R.string.bg_service_title_merchant_active) to
                    context.getString(R.string.bg_service_desc_merchant_active)
            }
            roleLower == "merchant" -> {
                context.getString(R.string.bg_service_title_merchant_online) to
                    context.getString(R.string.bg_service_desc_merchant)
            }
            roleLower == "passenger" && (statusLower == "searching" || statusLower.isBlank()) -> {
                context.getString(R.string.bg_service_title_passenger_search) to
                    context.getString(R.string.bg_service_desc_passenger_search)
            }
            else -> {
                context.getString(R.string.bg_service_title_passenger_active) to
                    context.getString(R.string.bg_service_desc_passenger_active)
            }
        }
        val launchIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            context,
            BG_SERVICE_NOTIF_ID,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(context, CHANNEL_BG_SERVICE)
            .setSmallIcon(R.drawable.ic_notif_gageh)
            .setColor(0xFF059669.toInt())
            .setContentTitle(title)
            .setContentText(desc)
            .setOngoing(true)
            .setAutoCancel(false)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setContentIntent(pendingIntent)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    internal fun updateBackgroundServiceNotification(context: Context, session: BackgroundSession) {
        if (!session.needsOngoingForegroundNotification) {
            cancelBackgroundServiceNotification(context)
            return
        }
        if (!hasNotificationPermission(context)) return
        runCatching {
            val notif = buildBackgroundServiceNotification(context, session)
            NotificationManagerCompat.from(context).notify(BG_SERVICE_NOTIF_ID, notif)
        }
    }

    internal fun cancelBackgroundServiceNotification(context: Context) {
        runCatching {
            NotificationManagerCompat.from(context.applicationContext).cancel(BG_SERVICE_NOTIF_ID)
        }
    }

    // ------------------------------------------------------------------------
    // 5. KONTROL AUDIO, RINGTONE, GETAR, & WAKE LAYAR
    // ------------------------------------------------------------------------

    fun noteSystemNotificationPlayed() {
        lastSystemNotifSoundMs = System.currentTimeMillis()
    }

    fun playSound(context: Context, kind: String) {
        val now = System.currentTimeMillis()
        if (now - lastSystemNotifSoundMs < 700L) return

        val appCtx = context.applicationContext
        audioExecutor.execute {
            runCatching {
                val am = appCtx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                val ringerMode = am?.ringerMode ?: AudioManager.RINGER_MODE_NORMAL
                if (ringerMode == AudioManager.RINGER_MODE_SILENT) return@execute

                vibrateNotification(appCtx, urgent = (kind == "order" || kind == "call"))

                val notifVol = am?.getStreamVolume(AudioManager.STREAM_NOTIFICATION) ?: 1
                val ringVol = am?.getStreamVolume(AudioManager.STREAM_RING) ?: 1
                if (ringerMode != AudioManager.RINGER_MODE_NORMAL || (notifVol <= 0 && ringVol <= 0)) return@execute

                val rawRes = when (kind) {
                    "chat" -> R.raw.notif_chat
                    "call" -> R.raw.ring_call
                    else -> R.raw.notif_order
                }
                playRawResourceOnStream(
                    appCtx = appCtx,
                    rawRes = rawRes,
                    looping = false,
                    attrs = if (kind == "call" || kind == "order") ringAudioAttributes else notifAudioAttributes
                )
            }
        }
    }

    fun isIncomingCallTag(tag: String, payloadJson: String = "", type: String = ""): Boolean {
        val lowerTag = tag.trim().lowercase()
        val lowerType = type.trim().lowercase()
        if (lowerTag.startsWith("call-") ||
            lowerTag.startsWith("fcm-call-") ||
            lowerTag.contains("incoming-call") ||
            lowerType == "call" ||
            lowerType == "incoming_call"
        ) {
            return true
        }
        if (payloadJson.isNotBlank()) {
            val pType = runCatching {
                JSONObject(payloadJson).optString("type").trim().lowercase()
            }.getOrDefault("")
            if (pType == "call" || pType == "incoming_call") return true
        }
        return false
    }

    fun isCallRingingActive(): Boolean = activeRingKind == "call"

    fun isDeviceLockedOrScreenOff(context: Context): Boolean {
        val appCtx = context.applicationContext
        val pm = appCtx.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val screenOff = pm?.let { !it.isInteractive } ?: false
        val km = appCtx.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        val locked = km?.isKeyguardLocked ?: false
        return screenOff || locked
    }

    fun scheduleRingFallback(
        context: Context,
        kind: String = "order",
        delayMs: Long = 1_800L,
        maxDurationMs: Long = 30_000L,
        allowWhenForeground: Boolean = false,
        trxId: String = ""
    ) {
        val appCtx = context.applicationContext
        val safeDelayMs = delayMs.coerceAtLeast(300L)
        val scheduledAtMs = System.currentTimeMillis()
        val pm = appCtx.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val wakeLock = runCatching {
            pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "gageh:ring_fallback_wake")?.apply {
                setReferenceCounted(false)
                acquire(safeDelayMs + 5_000L)
            }
        }.getOrNull()
        fallbackRingRunnable?.let { mainHandler.removeCallbacks(it) }
        val starter = Runnable {
            fallbackRingRunnable = null
            try {
                if (lastStopRingingMs > scheduledAtMs) return@Runnable
                val shouldRing = allowWhenForeground || !SessionPrefs.isAppForeground || isDeviceLockedOrScreenOff(appCtx)
                if (ringPlayer == null && shouldRing) {
                    startRinging(appCtx, kind, maxDurationMs, trxId)
                }
            } finally {
                runCatching {
                    if (wakeLock?.isHeld == true) wakeLock.release()
                }
            }
        }
        fallbackRingRunnable = starter
        mainHandler.postDelayed(starter, safeDelayMs)
    }

    fun startRinging(
        context: Context,
        kind: String = "call",
        maxDurationMs: Long = 45_000L,
        trxId: String = ""
    ) {
        val appCtx = context.applicationContext
        fallbackRingRunnable?.let { mainHandler.removeCallbacks(it) }
        fallbackRingRunnable = null
        autoStopRunnable?.let { mainHandler.removeCallbacks(it) }
        autoStopRunnable = null
        activeRingKind = kind
        if (trxId.isNotBlank()) activeRingTrxId = trxId

        val lockDuration = if (maxDurationMs > 0L) maxDurationMs + 4_000L else 30 * 60 * 1000L
        runCatching {
            val pm = appCtx.getSystemService(Context.POWER_SERVICE) as? PowerManager
            if (ringingWakeLock == null) {
                ringingWakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "gageh:ring_active_wake")?.apply {
                    setReferenceCounted(false)
                }
            }
            ringingWakeLock?.acquire(lockDuration)
        }

        audioExecutor.execute {
            runCatching {
                releaseRingPlayerInternal()
                stopVibration(appCtx)

                val am = appCtx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                val ringerMode = am?.ringerMode ?: AudioManager.RINGER_MODE_NORMAL
                if (ringerMode == AudioManager.RINGER_MODE_SILENT) return@execute

                vibrateRingLoop(appCtx)

                val ringVol = am?.getStreamVolume(AudioManager.STREAM_RING) ?: 1
                val notifVol = am?.getStreamVolume(AudioManager.STREAM_NOTIFICATION) ?: 1
                val musicVol = am?.getStreamVolume(AudioManager.STREAM_MUSIC) ?: 1
                if (ringerMode == AudioManager.RINGER_MODE_NORMAL &&
                    (ringVol > 0 || notifVol > 0 || (kind == "call" && musicVol > 0))
                ) {
                    val rawRes = when (kind) {
                        "order" -> R.raw.notif_order
                        "chat" -> R.raw.notif_chat
                        else -> R.raw.ring_call
                    }
                    val attrsToUse = when {
                        ringVol > 0 -> ringAudioAttributes
                        notifVol > 0 -> notifAudioAttributes
                        else -> AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build()
                    }
                    requestRingAudioFocus(am, attrsToUse)
                    playRawResourceOnStream(appCtx, rawRes, looping = true, attrs = attrsToUse)
                }
            }
        }

        if (maxDurationMs > 0L) {
            val stopper = Runnable { stopRinging(appCtx) }
            autoStopRunnable = stopper
            mainHandler.postDelayed(stopper, maxDurationMs)
        }
    }

    fun stopRinging(context: Context? = null, abandonFocus: Boolean = true) {
        val gen = stopRingGen.incrementAndGet()
        lastStopRingingMs = System.currentTimeMillis()
        if (!abandonFocus) {
            suppressRingFocusAbandonUntilElapsed = android.os.SystemClock.elapsedRealtime() + 4000L
            ringAudioFocusRequest = null
        }
        activeRingKind = ""
        activeRingTrxId = ""
        fallbackRingRunnable?.let { mainHandler.removeCallbacks(it) }
        fallbackRingRunnable = null
        autoStopRunnable?.let { mainHandler.removeCallbacks(it) }
        autoStopRunnable = null
        runCatching {
            if (ringingWakeLock?.isHeld == true) ringingWakeLock?.release()
        }
        val appCtx = context?.applicationContext
        audioExecutor.execute {
            releaseRingPlayerInternal()
            appCtx?.let {
                stopVibration(it)
                val canAbandon = abandonFocus &&
                    gen == stopRingGen.get() &&
                    android.os.SystemClock.elapsedRealtime() >= suppressRingFocusAbandonUntilElapsed
                if (canAbandon) {
                    val am = it.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                    abandonRingAudioFocus(am)
                } else if (!abandonFocus) {
                    ringAudioFocusRequest = null
                }
            }
        }
    }

    private fun requestRingAudioFocus(am: AudioManager?, attrs: AudioAttributes) {
        if (am == null) return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                abandonRingAudioFocus(am)
                val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                    .setAudioAttributes(attrs)
                    .setAcceptsDelayedFocusGain(false)
                    .build()
                    .also { ringAudioFocusRequest = it }
                am.requestAudioFocus(req)
            } else {
                @Suppress("DEPRECATION")
                am.requestAudioFocus(null, AudioManager.STREAM_RING, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            }
        }
    }

    private fun abandonRingAudioFocus(am: AudioManager?) {
        if (am == null) return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ringAudioFocusRequest?.let { am.abandonAudioFocusRequest(it) }
                ringAudioFocusRequest = null
            } else {
                @Suppress("DEPRECATION")
                am.abandonAudioFocus(null)
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun wakeScreenBriefly(context: Context) {
        runCatching {
            val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
            if (!pm.isInteractive) {
                val flags = PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP
                val wl = pm.newWakeLock(flags, "gageh:notif_screen_wake")
                wl.setReferenceCounted(false)
                wl.acquire(3_500L)
            }
        }
    }

    private fun createAlarmPendingIntent(appCtx: Context): PendingIntent {
        val intent = Intent(appCtx, GagehBackgroundPollReceiver::class.java).apply {
            action = ACTION_POLL_ALARM
        }
        return PendingIntent.getBroadcast(
            appCtx,
            ALARM_REQ_CODE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun cancelAlarmOnly(appCtx: Context) {
        val am = appCtx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        runCatching { am.cancel(createAlarmPendingIntent(appCtx)) }
    }

    @Synchronized
    private fun startInProcessMonitor(appCtx: Context) {
        if (inProcessJob?.isActive == true) return
        inProcessJob = engineScope.launch {
            while (isActive) {
                val currentSession = SessionPrefs.getSession(appCtx)
                if (!currentSession.isLoggedIn || SessionPrefs.isAppForeground || GagehNotificationService.isHealthy()) {
                    break
                }
                runCatching { BackgroundFirestorePoller.pollOnce(appCtx) }
                val hasFcm = FcmTokenManager.getCachedToken(appCtx).isNotBlank()
                val delayMs = when {
                    currentSession.activeOrderId.isNotBlank() -> 8_000L
                    currentSession.needsOngoingForegroundNotification -> 8_000L
                    else -> 25_000L
                }
                delay(delayMs)
            }
        }
    }

    @Synchronized
    private fun stopInProcessMonitor() {
        inProcessJob?.cancel()
        inProcessJob = null
    }

    private fun resolveNotificationId(tag: String): Int {
        val raw = tag.ifBlank { System.currentTimeMillis().toString() }.hashCode()
        return if (raw == 0 || raw == BG_SERVICE_NOTIF_ID) 1001 else raw
    }

    private fun rawSoundUri(context: Context, resId: Int): Uri =
        Uri.parse("android.resource://${context.packageName}/$resId")

    private fun isDriverIncomingOrderNotification(tag: String, notifType: String = ""): Boolean {
        val lower = tag.trim().lowercase()
        val typeLower = notifType.trim().lowercase()
        if (lower.startsWith("pax-") || lower.startsWith("merch-")) return false
        return typeLower == "order_new" ||
            typeLower == "order_incoming" ||
            typeLower == "incoming_order" ||
            typeLower == "food_incoming" ||
            typeLower == "order_reactivated" ||
            lower.startsWith("inc-") ||
            lower.startsWith("fcm-inc-")
    }

    private fun isNonDismissibleOrderNotification(tag: String, notifType: String = ""): Boolean {
        val lower = tag.trim().lowercase()
        val typeLower = notifType.trim().lowercase()
        return isDriverIncomingOrderNotification(tag, notifType) ||
            typeLower == "food_merchant_order" ||
            typeLower == "merchant_order" ||
            lower.startsWith("merch-order-") ||
            lower.startsWith("fcm-merch-order-")
    }

    private fun isLongRingNotification(tag: String, notifType: String = ""): Boolean {
        val lower = tag.lowercase()
        val typeLower = notifType.lowercase()
        return isNonDismissibleOrderNotification(tag, notifType) ||
            lower.startsWith("call-") ||
            lower.startsWith("fcm-call-") ||
            lower.contains("incoming-call") ||
            typeLower.contains("call") ||
            lower.startsWith("chat-") ||
            lower.startsWith("fcm-chat-") ||
            typeLower == "chat" ||
            lower.startsWith("pax-found-") ||
            lower.startsWith("pax-order-found-") ||
            lower.startsWith("pax-reactivated-") ||
            lower.startsWith("drv-reactivated-") ||
            typeLower == "order_reactivated" ||
            typeLower == "order_found" ||
            typeLower == "order_arrived" ||
            (lower.startsWith("pax-status-") && lower.endsWith("-arrived"))
    }

    private fun resolveChannelId(tag: String, urgent: Boolean, notifType: String = ""): String {
        val lower = tag.lowercase()
        val typeLower = notifType.lowercase()
        return when {
            lower.startsWith("call-") || lower.startsWith("fcm-call-") || lower.contains("incoming-call") || typeLower.contains("call") -> CHANNEL_CALL
            lower.startsWith("chat-") || lower.startsWith("fcm-chat-") || typeLower == "chat" -> CHANNEL_CHAT
            urgent || typeLower.contains("order") || typeLower.contains("food") || typeLower == "broadcast" || typeLower == "admin" ||
                lower.startsWith("inc-") || lower.startsWith("fcm-inc-") ||
                lower.startsWith("merch-order-") || lower.startsWith("fcm-merch-order-") ||
                lower.startsWith("pax-") ||
                lower.startsWith("drv-") || lower.startsWith("merch-") || lower.startsWith("topup-") || lower.startsWith("admin-") ||
                lower.startsWith("acct-") || lower.startsWith("ota-") ||
                lower.startsWith("gageh-surian-test") -> CHANNEL_ORDER
            else -> CHANNEL_CHAT
        }
    }

    private fun extractTrxIdFromTag(tag: String, payloadJson: String = ""): String {
        if (payloadJson.isNotBlank()) {
            val fromPayload = runCatching {
                JSONObject(payloadJson).optString("trxId").trim()
            }.getOrDefault("")
            if (fromPayload.isNotBlank()) return fromPayload
        }
        val cleanBase = { prefix: String ->
            tag.removePrefix(prefix).substringBefore('_').substringBeforeLast('-', tag.removePrefix(prefix).substringBefore('_'))
        }
        return when {
            tag.startsWith("inc-") -> cleanBase("inc-")
            tag.startsWith("fcm-inc-") -> cleanBase("fcm-inc-")
            tag.startsWith("merch-order-") -> cleanBase("merch-order-")
            tag.startsWith("fcm-merch-order-") -> cleanBase("fcm-merch-order-")
            tag.startsWith("pax-reactivated-") -> tag.removePrefix("pax-reactivated-").substringBefore('_').substringBefore('-', "")
            tag.startsWith("drv-reactivated-") -> tag.removePrefix("drv-reactivated-").substringBefore('_').substringBefore('-', "")
            tag.startsWith("call-") -> tag.removePrefix("call-").substringBefore('_', "")
            tag.startsWith("fcm-call-") -> tag.removePrefix("fcm-call-").substringBefore('_', "")
            tag.startsWith("chat-") -> tag.removePrefix("chat-").substringBefore('-', "")
            tag.startsWith("fcm-chat-") -> tag.removePrefix("fcm-chat-").substringBefore('-', "")
            tag.startsWith("pax-status-") -> tag.removePrefix("pax-status-").substringBefore('_').substringBefore('-', "")
            tag.startsWith("pax-cancel-") -> tag.removePrefix("pax-cancel-").substringBefore('_')
            tag.startsWith("pax-nodrv-") -> tag.removePrefix("pax-nodrv-").substringBefore('_')
            tag.startsWith("pax-done-") -> tag.removePrefix("pax-done-").substringBefore('_')
            tag.startsWith("drv-cancel-") -> tag.removePrefix("drv-cancel-").substringBefore('_')
            tag.startsWith("topup-ok-") -> tag.removePrefix("topup-ok-").substringBefore('_')
            tag.startsWith("topup-rej-") -> tag.removePrefix("topup-rej-").substringBefore('_')
            else -> ""
        }
    }

    private fun createLaunchPendingIntent(
        context: Context,
        requestCode: Int,
        tag: String,
        title: String,
        body: String,
        trxId: String,
        payloadJson: String,
        pendingAction: String = "open"
    ): PendingIntent {
        val launchIntent = Intent(context, MainActivity::class.java).apply {
            action = "com.example.ACTION_OPEN_NOTIF_${pendingAction}_${tag.ifBlank { requestCode.toString() }}"
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_NOTIF_TAG, tag)
            putExtra(EXTRA_NOTIF_TITLE, title)
            putExtra(EXTRA_NOTIF_BODY, body)
            putExtra(EXTRA_NOTIF_TRX_ID, trxId)
            if (trxId.isNotBlank()) {
                putExtra(EXTRA_PENDING_ORDER_ID, trxId)
                putExtra(EXTRA_PENDING_ACTION, pendingAction)
            }
            if (payloadJson.isNotBlank()) {
                putExtra(EXTRA_NOTIF_PAYLOAD, payloadJson)
            }
        }
        return PendingIntent.getActivity(
            context,
            requestCode,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun releaseRingPlayerInternal() {
        runCatching {
            ringPlayer?.let { mp ->
                runCatching { if (mp.isPlaying) mp.stop() }
                runCatching { mp.reset() }
                runCatching { mp.release() }
            }
        }
        ringPlayer = null
    }

    private fun releaseOneShotPlayerInternal() {
        runCatching {
            oneShotPlayer?.let { mp ->
                runCatching { if (mp.isPlaying) mp.stop() }
                runCatching { mp.reset() }
                runCatching { mp.release() }
            }
        }
        oneShotPlayer = null
    }

    private fun playRawResourceOnStream(
        appCtx: Context,
        rawRes: Int,
        looping: Boolean,
        attrs: AudioAttributes = notifAudioAttributes
    ) {
        try {
            val uri = Uri.parse("android.resource://${appCtx.packageName}/$rawRes")
            val player = MediaPlayer().apply {
                setWakeMode(appCtx, PowerManager.PARTIAL_WAKE_LOCK)
                setAudioAttributes(attrs)
                setDataSource(appCtx, uri)
                isLooping = looping
                prepare()
            }
            if (looping) {
                releaseRingPlayerInternal()
                ringPlayer = player
                player.setOnErrorListener { mp, _, _ ->
                    runCatching { mp.release() }
                    if (ringPlayer === mp) ringPlayer = null
                    true
                }
                player.start()
            } else {
                releaseOneShotPlayerInternal()
                oneShotPlayer = player
                player.setOnCompletionListener { mp ->
                    runCatching { mp.release() }
                    if (oneShotPlayer === mp) oneShotPlayer = null
                }
                player.setOnErrorListener { mp, _, _ ->
                    runCatching { mp.release() }
                    if (oneShotPlayer === mp) oneShotPlayer = null
                    true
                }
                player.start()
            }
        } catch (_: Exception) {
        }
    }

    private fun getVibrator(context: Context): Vibrator? {
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                vm?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            }
        }.getOrNull()
    }

    private fun vibrateNotification(context: Context, urgent: Boolean) {
        val vib = getVibrator(context) ?: return
        if (!vib.hasVibrator()) return
        val pattern = if (urgent) longArrayOf(0, 350, 120, 350) else longArrayOf(0, 180, 90, 180)
        vibratePattern(vib, pattern, repeat = -1)
    }

    private fun vibrateRingLoop(context: Context) {
        val vib = getVibrator(context) ?: return
        if (!vib.hasVibrator()) return
        vibratePattern(vib, longArrayOf(0, 800, 300, 800, 400), repeat = 0)
    }

    private fun stopVibration(context: Context) {
        runCatching { getVibrator(context)?.cancel() }
    }

    private fun vibratePattern(vib: Vibrator, pattern: LongArray, repeat: Int) {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val effect = VibrationEffect.createWaveform(pattern, repeat)
                val attrs = VibrationAttributes.Builder()
                    .setUsage(VibrationAttributes.USAGE_NOTIFICATION)
                    .build()
                vib.vibrate(effect, attrs)
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val effect = VibrationEffect.createWaveform(pattern, repeat)
                @Suppress("DEPRECATION")
                vib.vibrate(effect, notifAudioAttributes)
            } else {
                @Suppress("DEPRECATION")
                vib.vibrate(pattern, repeat)
            }
        }
    }
}

/**
 * Foreground Service khusus di dalam modul GagehNotificationEngine untuk menjaga
 * penerimaan notifikasi lokal saat driver online atau saat transaksi berlangsung,
 * termasuk ketika aplikasi ditutup dari recent apps.
 */
class GagehNotificationService : Service() {

    companion object {
        @Volatile
        private var wakeSignal: CompletableDeferred<Unit>? = null

        @Volatile
        var isServiceRunning: Boolean = false
            private set

        @Volatile
        var lastLoopHeartbeatMs: Long = 0L
            private set

        fun isHealthy(maxStaleMs: Long = 12_000L): Boolean {
            if (!isServiceRunning) return false
            val hb = lastLoopHeartbeatMs
            return hb > 0L && (System.currentTimeMillis() - hb) <= maxStaleMs
        }

        fun createStartIntent(
            context: Context,
            action: String = GagehNotificationEngine.ACTION_BG_START
        ): Intent {
            return Intent(context.applicationContext, GagehNotificationService::class.java).apply {
                this.action = action
            }
        }

        fun startOrSync(context: Context, wakeImmediately: Boolean = false): Boolean {
            val appCtx = context.applicationContext
            val session = SessionPrefs.getSession(appCtx)
            if (!session.needsOngoingForegroundNotification) {
                stop(appCtx)
                SessionPrefs.recordFgsStatus(
                    appCtx,
                    false,
                    "Tidak perlu FGS (role=${session.role}, online=${session.isOnline})"
                )
                return false
            }
            val action = if (wakeImmediately) {
                GagehNotificationEngine.ACTION_BG_WAKE
            } else {
                GagehNotificationEngine.ACTION_BG_START
            }
            if (wakeImmediately) {
                wakeSignal?.complete(Unit)
            }
            return try {
                ContextCompat.startForegroundService(appCtx, createStartIntent(appCtx, action))
                SessionPrefs.recordFgsStatus(appCtx, true, "FGS Aktif ($action)")
                true
            } catch (err: Throwable) {
                SessionPrefs.recordFgsStatus(
                    appCtx,
                    false,
                    "Gagal FGS: ${err.javaClass.simpleName}: ${err.message ?: "blocked"}"
                )
                false
            }
        }

        fun stop(context: Context) {
            val appCtx = context.applicationContext
            isServiceRunning = false
            wakeSignal?.complete(Unit)
            GagehNotificationEngine.cancelBackgroundServiceNotification(appCtx)
            runCatching {
                appCtx.stopService(Intent(appCtx, GagehNotificationService::class.java))
            }
        }
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var monitorLoopJob: Job? = null
    private var lastNotifSignature: String = ""
    private var isExplicitStop: Boolean = false
    private var persistentWakeLock: PowerManager.WakeLock? = null
    private var persistentWifiLock: WifiManager.WifiLock? = null
    private var lastWakeRenewMs: Long = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        isServiceRunning = true
        lastLoopHeartbeatMs = System.currentTimeMillis()
        GagehNotificationEngine.ensureChannels(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        val session = SessionPrefs.getSession(applicationContext)
        if (action == GagehNotificationEngine.ACTION_BG_STOP || !session.needsOngoingForegroundNotification) {
            isExplicitStop = true
            isServiceRunning = false
            releaseKeepAliveLocks()
            runCatching { ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE) }
            GagehNotificationEngine.cancelBackgroundServiceNotification(applicationContext)
            stopSelf()
            return START_NOT_STICKY
        }

        isExplicitStop = false
        isServiceRunning = true
        promoteToForeground(session)

        if (action == GagehNotificationEngine.ACTION_BG_WAKE) {
            wakeSignal?.complete(Unit)
        }
        ensureMonitorLoopRunning()
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        val appCtx = applicationContext
        if (SessionPrefs.isAppForeground) {
            SessionPrefs.isAppForeground = false
            BackgroundFirestorePoller.resetBaselineNow(appCtx)
        }
        val session = SessionPrefs.getSession(appCtx)
        if (!session.isLoggedIn) {
            isExplicitStop = true
            GagehNotificationEngine.cancelAllBackground(appCtx)
            stopSelf()
            return
        }
        if (!session.needsOngoingForegroundNotification) {
            isExplicitStop = true
            runCatching { GagehNotificationEngine.onAppSwipedFromRecents(appCtx) }
            runCatching { ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE) }
            GagehNotificationEngine.cancelBackgroundServiceNotification(appCtx)
            stopSelf()
            return
        }
        runCatching {
            GagehNotificationEngine.onAppSwipedFromRecents(appCtx)
            startOrSync(appCtx, wakeImmediately = true)
        }
        wakeSignal?.complete(Unit)
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        val appCtx = applicationContext
        val session = SessionPrefs.getSession(appCtx)
        if (session.needsOngoingForegroundNotification && !SessionPrefs.isAppForeground) {
            runCatching {
                GagehNotificationEngine.onServiceKilledUnexpectedly(appCtx, session)
            }
        }
        releaseKeepAliveLocks()
        runCatching { ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE) }
        GagehNotificationEngine.cancelBackgroundServiceNotification(appCtx)
        stopSelf()
    }

    override fun onDestroy() {
        isServiceRunning = false
        monitorLoopJob?.cancel()
        monitorLoopJob = null
        wakeSignal?.complete(Unit)
        wakeSignal = null
        releaseKeepAliveLocks()
        val appCtx = applicationContext
        val session = SessionPrefs.getSession(appCtx)
        if (!isExplicitStop && session.needsOngoingForegroundNotification) {
            runCatching {
                GagehNotificationEngine.onServiceKilledUnexpectedly(appCtx, session)
                startOrSync(appCtx, wakeImmediately = true)
            }
        } else if (!session.needsOngoingForegroundNotification) {
            GagehNotificationEngine.cancelBackgroundServiceNotification(appCtx)
        }
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun promoteToForeground(session: BackgroundSession) {
        val signature = "${session.role}|${session.isOnline}|${session.activeOrderId}|${session.activeOrderStatus}"
        val notification = GagehNotificationEngine.buildBackgroundServiceNotification(this, session)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceCompat.startForeground(
                this,
                GagehNotificationEngine.BG_SERVICE_NOTIF_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING
            )
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceCompat.startForeground(
                this,
                GagehNotificationEngine.BG_SERVICE_NOTIF_ID,
                notification,
                0
            )
        } else {
            startForeground(GagehNotificationEngine.BG_SERVICE_NOTIF_ID, notification)
        }
        lastNotifSignature = signature
    }

    private fun refreshNotificationIfChanged(session: BackgroundSession) {
        val signature = "${session.role}|${session.isOnline}|${session.activeOrderId}|${session.activeOrderStatus}"
        if (signature != lastNotifSignature) {
            lastNotifSignature = signature
            GagehNotificationEngine.updateBackgroundServiceNotification(this, session)
        }
    }

    @Synchronized
    private fun syncKeepAliveLocks(session: BackgroundSession) {
        if (SessionPrefs.isAppForeground || !session.isLoggedIn) {
            releaseKeepAliveLocks()
            return
        }
        val appCtx = applicationContext
        val now = System.currentTimeMillis()
        if (persistentWakeLock == null) {
            val pm = appCtx.getSystemService(Context.POWER_SERVICE) as? PowerManager
            persistentWakeLock = runCatching {
                pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "gageh:bg_monitor_keepalive")?.apply {
                    setReferenceCounted(false)
                }
            }.getOrNull()
        }
        if (persistentWakeLock?.isHeld != true || (now - lastWakeRenewMs) >= 4 * 60_000L) {
            lastWakeRenewMs = now
            runCatching { persistentWakeLock?.acquire(10 * 60_000L) }
        }

        val needsHighFreqNet = session.isOnline || session.activeOrderId.isNotBlank()
        if (needsHighFreqNet) {
            if (persistentWifiLock == null) {
                val wm = appCtx.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                val lockMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    @Suppress("DEPRECATION")
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                persistentWifiLock = runCatching {
                    wm?.createWifiLock(lockMode, "gageh:bg_wifi_keepalive")?.apply {
                        setReferenceCounted(false)
                    }
                }.getOrNull()
            }
            if (persistentWifiLock?.isHeld != true) {
                runCatching { persistentWifiLock?.acquire() }
            }
        } else {
            runCatching {
                if (persistentWifiLock?.isHeld == true) persistentWifiLock?.release()
            }
        }
    }

    @Synchronized
    private fun releaseKeepAliveLocks() {
        runCatching {
            if (persistentWakeLock?.isHeld == true) persistentWakeLock?.release()
        }
        runCatching {
            if (persistentWifiLock?.isHeld == true) persistentWifiLock?.release()
        }
    }

    @Synchronized
    private fun ensureMonitorLoopRunning() {
        if (monitorLoopJob?.isActive == true) return
        monitorLoopJob = serviceScope.launch {
            val appCtx = applicationContext
            while (isActive) {
                val current = SessionPrefs.getSession(appCtx)
                if (!current.needsOngoingForegroundNotification) {
                    isExplicitStop = true
                    releaseKeepAliveLocks()
                    runCatching {
                        ServiceCompat.stopForeground(
                            this@GagehNotificationService,
                            ServiceCompat.STOP_FOREGROUND_REMOVE
                        )
                        GagehNotificationEngine.cancelBackgroundServiceNotification(appCtx)
                        stopSelf()
                    }
                    break
                }

                lastLoopHeartbeatMs = System.currentTimeMillis()
                refreshNotificationIfChanged(current)
                syncKeepAliveLocks(current)

                if (!SessionPrefs.isAppForeground) {
                    try {
                        withTimeoutOrNull(14_000L) {
                            BackgroundFirestorePoller.pollOnce(appCtx)
                        }
                    } catch (_: Throwable) {
                    }
                }

                lastLoopHeartbeatMs = System.currentTimeMillis()
                val latest = SessionPrefs.getSession(appCtx)
                if (!latest.needsOngoingForegroundNotification) continue

                val hasFcm = FcmTokenManager.getCachedToken(appCtx).isNotBlank()
                val waitMs = when {
                    SessionPrefs.isAppForeground -> 10_000L
                    latest.activeOrderId.isNotBlank() -> if (hasFcm) 7_000L else 6_000L
                    (latest.role == "driver" || latest.role == "merchant") && latest.isOnline -> if (hasFcm) 7_000L else 6_000L
                    else -> 45_000L
                }
                val signal = CompletableDeferred<Unit>().also { wakeSignal = it }
                withTimeoutOrNull(waitMs) {
                    signal.await()
                }
            }
        }
    }
}

/**
 * JobService cadangan di dalam modul GagehNotificationEngine untuk memastikan
 * penjadwalan ulang otomatis oleh sistem Android saat proses dibersihkan.
 */
class GagehBackgroundPollJobService : JobService() {

    private val jobScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var activeTask: Job? = null

    override fun onStartJob(params: JobParameters?): Boolean {
        val appCtx = applicationContext
        val session = SessionPrefs.getSession(appCtx)
        if (!session.isLoggedIn) {
            GagehNotificationEngine.cancelAllBackground(appCtx)
            return false
        }

        if (!SessionPrefs.isAppForeground) {
            SessionPrefs.recordBgWake(appCtx, "JobService(id=${params?.jobId ?: 0})")
        }

        activeTask?.cancel()
        activeTask = jobScope.launch {
            try {
                if (!SessionPrefs.isAppForeground) {
                    if (session.needsOngoingForegroundNotification) {
                        runCatching {
                            GagehNotificationService.startOrSync(appCtx, wakeImmediately = true)
                        }
                    } else {
                        GagehNotificationService.stop(appCtx)
                    }
                    runCatching {
                        withTimeoutOrNull(12_000L) {
                            BackgroundFirestorePoller.pollOnce(appCtx)
                        }
                    }
                }
            } finally {
                if (params != null) {
                    runCatching { jobFinished(params, false) }
                }
                val latest = SessionPrefs.getSession(appCtx)
                if (latest.isLoggedIn && !SessionPrefs.isAppForeground) {
                    if (latest.needsOngoingForegroundNotification && !GagehNotificationService.isServiceRunning) {
                        runCatching { GagehNotificationService.startOrSync(appCtx, wakeImmediately = false) }
                    } else if (!latest.needsOngoingForegroundNotification) {
                        GagehNotificationService.stop(appCtx)
                    }
                    GagehNotificationEngine.scheduleNextAlarm(appCtx, latest)
                    GagehNotificationEngine.scheduleFastJobCheck(appCtx, latest)
                }
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters?): Boolean {
        activeTask?.cancel()
        return SessionPrefs.getSession(applicationContext).isLoggedIn
    }

    override fun onDestroy() {
        activeTask?.cancel()
        jobScope.cancel()
        super.onDestroy()
    }
}

/**
 * BroadcastReceiver AlarmManager (setExactAndAllowWhileIdle) & revive service
 * ketika aplikasi di-kill dari recent apps atau perangkat berada di mode Doze.
 */
class GagehBackgroundPollReceiver : BroadcastReceiver() {

    companion object {
        private val receiverScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }

    override fun onReceive(context: Context, intent: Intent?) {
        val appCtx = context.applicationContext
        val session = SessionPrefs.getSession(appCtx)
        if (!session.isLoggedIn) {
            GagehNotificationEngine.cancelAllBackground(appCtx)
            return
        }

        if (SessionPrefs.isAppForeground) {
            if (session.needsOngoingForegroundNotification) {
                runCatching { GagehNotificationService.startOrSync(appCtx, wakeImmediately = false) }
            } else {
                GagehNotificationService.stop(appCtx)
            }
            GagehNotificationEngine.ensurePeriodicBackupOnly(appCtx)
            return
        }

        SessionPrefs.recordBgWake(appCtx, intent?.action?.substringAfterLast('.') ?: "AlarmReceiver")

        val pendingResult = goAsync()
        val pm = appCtx.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val wakeLock = runCatching {
            pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "gageh:bg_poll_wake")?.apply {
                setReferenceCounted(false)
                acquire(16_000L)
            }
        }.getOrNull()

        receiverScope.launch {
            try {
                if (session.needsOngoingForegroundNotification) {
                    runCatching {
                        GagehNotificationService.startOrSync(appCtx, wakeImmediately = true)
                    }
                } else {
                    GagehNotificationService.stop(appCtx)
                }
                withTimeoutOrNull(12_000L) {
                    BackgroundFirestorePoller.pollOnce(appCtx)
                }
            } catch (_: Throwable) {
            } finally {
                val latest = SessionPrefs.getSession(appCtx)
                if (latest.isLoggedIn && !SessionPrefs.isAppForeground) {
                    if (latest.needsOngoingForegroundNotification && !GagehNotificationService.isServiceRunning) {
                        runCatching { GagehNotificationService.startOrSync(appCtx, wakeImmediately = false) }
                    } else if (!latest.needsOngoingForegroundNotification) {
                        GagehNotificationService.stop(appCtx)
                    }
                    GagehNotificationEngine.scheduleNextAlarm(appCtx, latest)
                    GagehNotificationEngine.scheduleFastJobCheck(appCtx, latest)
                    GagehNotificationEngine.ensurePeriodicBackupOnly(appCtx)
                } else if (!latest.isLoggedIn) {
                    GagehNotificationEngine.cancelAllBackground(appCtx)
                }
                runCatching {
                    if (wakeLock?.isHeld == true) wakeLock.release()
                }
                runCatching { pendingResult.finish() }
            }
        }
    }
}

/**
 * Receiver untuk memulihkan channel & layanan pemantau notifikasi saat HP selesai boot
 * atau setelah pembaruan APK.
 */
class GagehBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val appCtx = context.applicationContext
        runCatching { GagehNotificationEngine.ensureChannels(appCtx) }
        val session = SessionPrefs.getSession(appCtx)
        if (!session.isLoggedIn) return
        runCatching {
            if (session.needsOngoingForegroundNotification) {
                GagehNotificationService.startOrSync(appCtx, wakeImmediately = true)
            }
            GagehNotificationEngine.syncBackgroundState(appCtx)
            GagehNotificationEngine.scheduleNextAlarm(appCtx, session, delayOverrideMs = 2_000L)
        }
    }
}

/**
 * Receiver untuk menghentikan dering panggilan/orderan saat notifikasi dihapus pengguna.
 */
class GagehStopRingingReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        runCatching {
            GagehNotificationEngine.stopRinging(context.applicationContext)
        }
    }
}

/**
 * Bound service ringan untuk mendeteksi langsung momen ketika aplikasi di-swipe tutup
 * dari recent apps, lalu segera mempersenjatai ulang alarm & job latar belakang.
 */
class GagehTaskWatcherService : Service() {
    private val binder = LocalBinder()

    inner class LocalBinder : Binder() {
        fun getService(): GagehTaskWatcherService = this@GagehTaskWatcherService
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        val appCtx = applicationContext
        if (SessionPrefs.isAppForeground) {
            SessionPrefs.isAppForeground = false
            BackgroundFirestorePoller.resetBaselineNow(appCtx)
        }
        val session = SessionPrefs.getSession(appCtx)
        if (!session.isLoggedIn) {
            GagehNotificationEngine.cancelAllBackground(appCtx)
            stopSelf()
            return
        }
        runCatching {
            GagehNotificationEngine.onAppSwipedFromRecents(appCtx)
        }
    }
}
