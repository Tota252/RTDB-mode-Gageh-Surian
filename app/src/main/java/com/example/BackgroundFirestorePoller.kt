package com.example

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.text.NumberFormat
import java.util.Locale
import java.util.concurrent.TimeUnit

object BackgroundFirestorePoller {
    private const val PROJECT_ID = "gageh-surian"
    private val FIREBASE_API_KEYS = listOf(
        "AIzaSyDUj0vSZPUZJ7-4RVCsWk6m-770kBd6iHc",
        "AIzaSyAX6WZiQR3GRz8wE6LkmmpmUUWqQ-Dxny0"
    )
    private const val FIRESTORE_BASE =
        "https://firestore.googleapis.com/v1/projects/$PROJECT_ID/databases/(default)/documents"
    private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
    private val pollMutex = Mutex()

    private val RTDB_CANDIDATE_URLS = listOf(
        "https://gageh-surian-default-rtdb.asia-southeast1.firebasedatabase.app",
        "https://gageh-surian-default-rtdb.firebaseio.com",
        "https://gageh-surian.firebaseio.com"
    )

    private data class FetchDocResult(
        val doc: JSONObject? = null,
        val httpCode: Int = 0,
        val error: String = ""
    )

    private data class RtdbReadResult(
        val data: Any? = null,
        val dbAvailable: Boolean = false,
        val httpCode: Int = 0
    )

    @Volatile
    private var rtdbDiscoveryCooldownUntilMs: Long = 0L

    @Volatile
    private var lastWorkingRtdbUrl: String = ""

    @Volatile
    private var lastAuthError: String = ""

    @Volatile
    private var lastQueryError: String = ""

    @Volatile
    private var lastOrderPollNote: String = ""

    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectionPool(okhttp3.ConnectionPool(10, 5, TimeUnit.MINUTES))
            .pingInterval(15, TimeUnit.SECONDS)
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .callTimeout(20, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    @Volatile
    private var cachedIdToken: String? = null

    @Volatile
    private var tokenExpiresAtMs: Long = 0L

    @Volatile
    private var quotaCooldownUntilMs: Long = 0L

    @Volatile
    private var fallbackBaselineMs: Long = System.currentTimeMillis()

    @Volatile
    private var lastPollStartMs: Long = 0L

    @Volatile
    private var lastDriverHeartbeatMs: Long = 0L

    @Volatile
    private var lastPassengerHeartbeatMs: Long = 0L

    @Volatile
    private var lastProfilePollMs: Long = 0L

    @Volatile
    private var lastAdminNotifPollMs: Long = 0L

    @Volatile
    private var lastAppConfigPollMs: Long = 0L

    @Volatile
    private var lastDriverTopupPollMs: Long = 0L

    @Volatile
    private var activeRingingCallTrxId: String = ""

    @Volatile
    private var activeRingingCallTag: String = ""

    private val baselinedChatOrders = java.util.Collections.synchronizedSet(mutableSetOf<String>())

    fun resetBaselineNow(context: Context? = null) {
        fallbackBaselineMs = System.currentTimeMillis()
        context?.let { SessionPrefs.markForegroundExit(it) }
    }

    fun patchUserFcmToken(
        context: Context,
        collection: String,
        userId: String,
        fcmToken: String
    ): Boolean = patchUserFcmTokenWithResult(context, collection, userId, fcmToken).first

    fun patchUserFcmTokenWithResult(
        context: Context,
        collection: String,
        userId: String,
        fcmToken: String
    ): Pair<Boolean, String> {
        val cleanCol = collection.trim()
        val cleanId = userId.trim()
        val cleanToken = fcmToken.trim()
        if (cleanCol.isBlank() || cleanId.isBlank() || cleanToken.isBlank()) {
            return false to "empty_params"
        }

        val appCtx = context.applicationContext
        return SupabaseClient.patchFcmToken(appCtx, cleanCol, cleanId, cleanToken)
    }

    suspend fun pollOnce(context: Context) {
        val appCtx = context.applicationContext
        val initialSession = SessionPrefs.getSession(appCtx)
        if (!initialSession.isLoggedIn || SessionPrefs.isAppForeground) return

        pollMutex.withLock {
            val session = SessionPrefs.getSession(appCtx)
            if (!session.isLoggedIn || SessionPrefs.isAppForeground) return

            val nowMs = System.currentTimeMillis()
            val hasActiveOrder = session.activeOrderId.isNotBlank()
            val isHotDriverOrMerchant = (session.role.equals("driver", true) || session.role.equals("merchant", true)) && session.isOnline
            val minGapMs = when {
                hasActiveOrder -> 5_000L
                isHotDriverOrMerchant -> 5_000L
                else -> 15_000L
            }
            if ((nowMs - lastPollStartMs) < minGapMs) return
            lastPollStartMs = nowMs

            lastAuthError = ""
            lastQueryError = ""
            lastOrderPollNote = ""

            if (!SupabaseClient.isConfigured()) {
                SessionPrefs.recordBgPoll(appCtx, "[SB] Belum dikonfigurasi (isi Secrets panel)")
                return
            }

            // Supabase lightweight background check (zero Firestore/RTDB requests)
            var sbNote = "[SB] OK"
            runCatching {
                if ((nowMs - lastAppConfigPollMs) >= 120_000L) {
                    lastAppConfigPollMs = nowMs
                    val cfgArr = SupabaseClient.restGetArray(
                        appCtx,
                        "app_config?id=eq.web_ota&select=id,data",
                        requireAuth = false
                    )
                    val cfgData = cfgArr?.optJSONObject(0)?.optJSONObject("data")
                    if (cfgData != null) {
                        val htmlUrl = cfgData.optString("otaHtmlUrl").ifBlank { cfgData.optString("htmlUrl") }
                        val manifestUrl = cfgData.optString("otaManifestUrl").ifBlank { cfgData.optString("manifestUrl") }
                        val otaVer = cfgData.optString("otaVersion").ifBlank { cfgData.optString("version") }
                        val otaUpd = cfgData.optLong("otaUpdatedAt", cfgData.optLong("updatedAt", 0L))
                        val otaTitle = cfgData.optString("otaTitle")
                        val otaMsg = cfgData.optString("otaMessage")
                        if (htmlUrl.isNotBlank() || otaVer.isNotBlank()) {
                            val changed = OtaWebUpdateManager.onRemoteConfigHint(
                                context = appCtx,
                                htmlUrl = htmlUrl,
                                manifestUrl = manifestUrl,
                                otaVersion = otaVer,
                                otaUpdatedAt = otaUpd,
                                customTitle = otaTitle,
                                customMessage = otaMsg
                            )
                            if (changed) {
                                OtaWebUpdateManager.checkAndApplyUpdateIfDue(appCtx, force = true)
                            }
                        }
                    }
                }
                val tokenReady = SupabaseClient.getValidAccessToken(appCtx) != null
                if (tokenReady && (nowMs - lastAdminNotifPollMs) >= 60_000L) {
                    lastAdminNotifPollMs = nowMs
                    val uidEnc = java.net.URLEncoder.encode(session.userId, "UTF-8")
                    val notifs = SupabaseClient.restGetArray(
                        appCtx,
                        "status_notifications?target_id=eq.$uidEnc&order=created_at.desc&limit=5&select=id,data"
                    )
                    if (notifs != null) {
                        for (i in 0 until notifs.length()) {
                            val item = notifs.optJSONObject(i) ?: continue
                            val nid = item.optString("id")
                            val nd = item.optJSONObject("data") ?: continue
                            val key = "sb_notif_$nid"
                            if (nid.isNotBlank() && !SessionPrefs.hasSeenEvent(appCtx, key)) {
                                val title = nd.optString("title", "Info Gageh Surian")
                                val msg = nd.optString("message", nd.optString("body", ""))
                                if (msg.isBlank()) {
                                    SessionPrefs.markEventSeen(appCtx, key)
                                } else if (GagehNotificationEngine.notify(appCtx, title, msg, key, urgent = false)) {
                                    SessionPrefs.markEventSeen(appCtx, key)
                                }
                            }
                        }
                    }
                }
                if (tokenReady && (nowMs - lastDriverTopupPollMs) >= 90_000L) {
                    lastDriverTopupPollMs = nowMs
                    val uidEnc = java.net.URLEncoder.encode(session.userId, "UTF-8")
                    val topups = SupabaseClient.restGetArray(
                        appCtx,
                        "topups?account_id=eq.$uidEnc&order=updated_at.desc&limit=5&select=id,status,amount,reject_reason"
                    )
                    if (topups != null) {
                        for (i in 0 until topups.length()) {
                            val t = topups.optJSONObject(i) ?: continue
                            val tid = t.optString("id")
                            val st = t.optString("status").lowercase()
                            val prev = SessionPrefs.getTopupStatus(appCtx, tid)
                            if (tid.isNotBlank() && prev == "pending" && (st == "approved" || st == "rejected")) {
                                SessionPrefs.setTopupStatus(appCtx, tid, st)
                                val amt = t.optLong("amount", 0L)
                                val amtStr = NumberFormat.getNumberInstance(Locale("id", "ID")).format(amt)
                                val title = if (st == "approved") "Top Up Disetujui" else "Top Up Ditolak"
                                val body = if (st == "approved") {
                                    "Saldo Anda telah ditambahkan sebesar Rp $amtStr."
                                } else {
                                    t.optString("reject_reason").ifBlank { "Silakan cek kembali bukti transfer Anda." }
                                }
                                GagehNotificationEngine.notify(appCtx, title, body, "sb_topup_${tid}_$st", urgent = true)
                            }
                        }
                    }
                }
                if (tokenReady) {
                    val ordNote = pollSupabaseOrdersAndCalls(appCtx, session)
                    if (ordNote.isNotBlank()) sbNote = "$sbNote | $ordNote"
                } else {
                    sbNote = "[SB] Menunggu sesi login"
                }
            }.onFailure { err ->
                sbNote = "[SB] err: ${err.javaClass.simpleName}"
            }
            SessionPrefs.recordBgPoll(appCtx, sbNote)
            return

            @Suppress("UNREACHABLE_CODE")
            val token = getOrFetchAnonymousToken(appCtx)
            val rtdbBase = resolveRtdbBaseUrl(appCtx, token)
            val rtdbReady = rtdbBase != null
            val fsCooldownActive = nowMs < quotaCooldownUntilMs
            if (!rtdbReady && fsCooldownActive) return

            val roleLower = session.role.trim().lowercase()
            val profileInterval = when {
                roleLower == "passenger" && rtdbReady -> 45_000L
                !fsCooldownActive -> 90_000L
                else -> 180_000L
            }
            val shouldPollProfile = (nowMs - lastProfilePollMs) >= profileInterval
            val shouldPollAdminNotif = (nowMs - lastAdminNotifPollMs) >= if (rtdbReady) 60_000L else 300_000L
            val shouldPollAppConfig = (nowMs - lastAppConfigPollMs) >= if (rtdbReady) 120_000L else 900_000L
            val shouldPollTopups = !fsCooldownActive && (nowMs - lastDriverTopupPollMs) >= 90_000L

            val otaForceRequested = coroutineScope {
                val u1 = if (shouldPollAppConfig) {
                    lastAppConfigPollMs = nowMs
                    async(Dispatchers.IO) { pollAdminAppUpdateConfig(appCtx, session, token) }
                } else null
                val n1 = if (shouldPollAdminNotif) {
                    lastAdminNotifPollMs = nowMs
                    async(Dispatchers.IO) { pollAdminStatusNotifications(appCtx, session, token) }
                } else null

                if (roleLower == "driver") {
                    val p1 = if (shouldPollProfile) {
                        lastProfilePollMs = nowMs
                        async(Dispatchers.IO) { pollDriverProfile(appCtx, session, token) }
                    } else null
                    val p2 = if (shouldPollTopups) {
                        lastDriverTopupPollMs = nowMs
                        async(Dispatchers.IO) { pollDriverTopups(appCtx, session, token) }
                    } else null
                    val p3 = async(Dispatchers.IO) { pollDriverOrders(appCtx, session, token) }
                    p1?.await()
                    p2?.await()
                    p3.await()
                } else if (roleLower == "merchant") {
                    val p1 = if (shouldPollProfile) {
                        lastProfilePollMs = nowMs
                        async(Dispatchers.IO) { pollMerchantProfile(appCtx, session, token) }
                    } else null
                    val p2 = if (shouldPollTopups) {
                        lastDriverTopupPollMs = nowMs
                        async(Dispatchers.IO) { pollMerchantTopups(appCtx, session, token) }
                    } else null
                    val p3 = async(Dispatchers.IO) { pollMerchantOrders(appCtx, session, token) }
                    p1?.await()
                    p2?.await()
                    p3.await()
                } else if (roleLower == "passenger") {
                    val p1 = if (shouldPollProfile) {
                        lastProfilePollMs = nowMs
                        async(Dispatchers.IO) { pollPassengerProfile(appCtx, session, token) }
                    } else null
                    val p2 = async(Dispatchers.IO) { pollPassengerActiveOrder(appCtx, session, token) }
                    p1?.await()
                    p2.await()
                }
                val forceOta = u1?.await() == true
                n1?.await()

                val latestSession = SessionPrefs.getSession(appCtx)
                val activeOrderId = latestSession.activeOrderId
                val activeStatus = latestSession.activeOrderStatus.trim().lowercase()

                // Always poll incoming voice calls across ALL roles (including reactivated orders & merchants)
                val callUserJob = if (!SessionPrefs.isAppForeground) {
                    async(Dispatchers.IO) { pollUserIncomingCalls(appCtx, latestSession, token) }
                } else null

                if (activeOrderId.isNotBlank() && activeStatus != "searching" && !SessionPrefs.isAppForeground) {
                    val c1 = async(Dispatchers.IO) { pollIncomingCall(appCtx, latestSession, activeOrderId, token) }
                    val c2 = async(Dispatchers.IO) { pollIncomingChats(appCtx, latestSession, activeOrderId, token) }
                    c1.await()
                    c2.await()
                } else {
                    if (activeRingingCallTag.isNotBlank() && activeStatus == "searching") {
                        GagehNotificationEngine.cancelCallNotifications(appCtx, activeRingingCallTrxId)
                        activeRingingCallTag = ""
                        activeRingingCallTrxId = ""
                    }
                }
                callUserJob?.await()
                forceOta
            }

            val postPollSession = SessionPrefs.getSession(appCtx)
            val summary = buildString {
                append(roleLower.ifBlank { "?" })
                append(if (rtdbReady) "[FS+RTDB]" else "[FS]")
                if (roleLower == "driver" || roleLower == "merchant") {
                    append(if (postPollSession.isOnline) "(online)" else "(offline)")
                }
                if (lastOrderPollNote.isNotBlank()) append(" $lastOrderPollNote")
                if (token.isNullOrBlank()) append(" auth=${lastAuthError.ifBlank { "none" }}")
                if (lastQueryError.isNotBlank()) append(" err=$lastQueryError")
            }.trim()
            SessionPrefs.recordBgPoll(appCtx, summary)

            if (!SessionPrefs.isAppForeground) {
                if (postPollSession.needsOngoingForegroundNotification && !GagehNotificationEngine.isForegroundServiceRunning()) {
                    GagehNotificationEngine.startOrSyncForegroundService(appCtx, wakeImmediately = false)
                } else if (!postPollSession.needsOngoingForegroundNotification && GagehNotificationEngine.isForegroundServiceRunning()) {
                    GagehNotificationEngine.stopForegroundService(appCtx)
                }
            }

            if (shouldPollAppConfig || otaForceRequested) {
                runCatching {
                    OtaWebUpdateManager.checkAndApplyUpdateIfDue(appCtx, force = otaForceRequested)
                }
            }
        }
    }

    private fun pollDriverProfile(context: Context, session: BackgroundSession, token: String?) {
        val fsRes = fetchFirestoreDocWithStatus(context, "$FIRESTORE_BASE/drivers/${session.userId}", token)
        val fromFirestore = fsRes.doc != null
        val doc = fsRes.doc ?: fetchProfileDocRtdbFirst(context, "drivers", session.userId, token) ?: return
        val fields = doc.optJSONObject("fields") ?: return

        val statusLower = readString(fields, "status").trim().lowercase()
        val serverUpper = readString(fields, "server").trim().uppercase()
        val suspended = readBoolean(fields, "suspended") ||
            readBoolean(fields, "isSuspended") ||
            readBoolean(fields, "suspendedByAdmin") ||
            statusLower == "suspended" ||
            statusLower == "suspend" ||
            serverUpper == "SUSPEND"
        if (suspended) {
            if (session.isOnline) {
                SessionPrefs.updateTrackedOnline(context, false)
            }
            val reason = readString(fields, "suspendReason").ifBlank {
                readString(fields, "suspendedReason").ifBlank {
                    "Akun driver Anda ditangguhkan sementara oleh Admin Kontrol sampai diberhentikan oleh admin."
                }
            }
            val suspendedAt = readLong(fields, "suspendedAt", 0L)
            val suspendKey = "acct-suspend-${session.userId}-$suspendedAt"
            if (SessionPrefs.markEventSeen(context, suspendKey) && !SessionPrefs.isAppForeground) {
                GagehNotificationEngine.notify(
                    context,
                    "Akun Driver Disuspend",
                    "$reason Hubungi Customer Service di pojok kanan bawah.",
                    suspendKey,
                    true
                )
            }
            return
        }

        val deleted = readBoolean(fields, "deletedByAdmin") || statusLower == "deleted"
        if (deleted) {
            val eventKey = "acct-deleted-${session.userId}"
            if (SessionPrefs.markEventSeen(context, eventKey) && !SessionPrefs.isAppForeground) {
                GagehNotificationEngine.notify(
                    context,
                    "Akun Dinonaktifkan",
                    "Akun Gageh Surian ini telah dinonaktifkan oleh Admin Kontrol.",
                    eventKey,
                    true
                )
            }
            SessionPrefs.clearSession(context)
            GagehNotificationEngine.cancelAllBackground(context)
            return
        }

        checkAppUpdateFields(context, session, fields, "driver_doc")

        if (fromFirestore) {
            val remoteOnline = readBoolean(fields, "isOnline")
            if (remoteOnline != session.isOnline) {
                SessionPrefs.updateTrackedOnline(context, remoteOnline)
            }

            val nextBalance = readLong(fields, "balance", session.driverBalance)
            val prevKnown = SessionPrefs.getKnownDriverBalance(context, session.userId)
            if (prevKnown >= 0L && nextBalance > prevKnown) {
                val diff = nextBalance - prevKnown
                val eventKey = "drv-bal-${session.userId}-${prevKnown}-to-$nextBalance"
                if (SessionPrefs.markEventSeen(context, eventKey) && !SessionPrefs.isAppForeground) {
                    GagehNotificationEngine.notify(
                        context,
                        "Saldo Driver Bertambah!",
                        "Saldo akun Anda bertambah Rp ${formatRupiah(diff)}. Total saldo sekarang: Rp ${formatRupiah(nextBalance)}.",
                        eventKey,
                        false
                    )
                }
            }
            if (nextBalance >= 0L) {
                SessionPrefs.updateTrackedBalance(context, session.userId, nextBalance)
            }
        }

        if (session.isOnline || session.activeOrderId.isNotBlank()) {
            val nowMs = System.currentTimeMillis()
            if (nowMs - lastDriverHeartbeatMs >= 300_000L) {
                lastDriverHeartbeatMs = nowMs
                val patchBody = JSONObject().apply {
                    put("fields", JSONObject().apply {
                        put("lastSeen", JSONObject().put("integerValue", nowMs.toString()))
                    })
                }.toString()
                executePatch(
                    context,
                    "$FIRESTORE_BASE/drivers/${session.userId}?updateMask.fieldPaths=lastSeen",
                    patchBody,
                    token
                )
                executePatch(
                    context,
                    "$FIRESTORE_BASE/account_locations/driver_${session.userId}?updateMask.fieldPaths=lastSeen",
                    patchBody,
                    token
                )
            }
        }
    }

    private fun pollPassengerProfile(context: Context, session: BackgroundSession, token: String?) {
        val doc = fetchProfileDocRtdbFirst(context, "passengers", session.userId, token) ?: return
        val fields = doc.optJSONObject("fields") ?: return

        val statusLower = readString(fields, "status").trim().lowercase()
        val serverUpper = readString(fields, "server").trim().uppercase()
        val suspended = readBoolean(fields, "suspended") ||
            readBoolean(fields, "isSuspended") ||
            readBoolean(fields, "suspendedByAdmin") ||
            statusLower == "suspended" ||
            statusLower == "suspend" ||
            serverUpper == "SUSPEND"
        if (suspended) {
            val reason = readString(fields, "suspendReason").ifBlank {
                readString(fields, "suspendedReason").ifBlank {
                    "Akun penumpang Anda ditangguhkan sementara oleh Admin Kontrol sampai diberhentikan oleh admin."
                }
            }
            val suspendedAt = readLong(fields, "suspendedAt", 0L)
            val suspendKey = "acct-suspend-${session.userId}-$suspendedAt"
            if (SessionPrefs.markEventSeen(context, suspendKey) && !SessionPrefs.isAppForeground) {
                GagehNotificationEngine.notify(
                    context,
                    "Akun Penumpang Disuspend",
                    "$reason Hubungi Customer Service di pojok kanan bawah.",
                    suspendKey,
                    true
                )
            }
            return
        }

        val deleted = readBoolean(fields, "deletedByAdmin") || statusLower == "deleted"
        if (deleted) {
            val eventKey = "acct-deleted-${session.userId}"
            if (SessionPrefs.markEventSeen(context, eventKey) && !SessionPrefs.isAppForeground) {
                GagehNotificationEngine.notify(
                    context,
                    "Akun Dinonaktifkan",
                    "Akun Gageh Surian ini telah dinonaktifkan oleh Admin Kontrol.",
                    eventKey,
                    true
                )
            }
            SessionPrefs.clearSession(context)
            GagehNotificationEngine.cancelAllBackground(context)
            return
        }

        if (session.activeOrderId.isNotBlank()) {
            val nowMs = System.currentTimeMillis()
            if (nowMs - lastPassengerHeartbeatMs >= 300_000L) {
                lastPassengerHeartbeatMs = nowMs
                val patchBody = JSONObject().apply {
                    put("fields", JSONObject().apply {
                        put("lastSeen", JSONObject().put("integerValue", nowMs.toString()))
                    })
                }.toString()
                executePatch(
                    context,
                    "$FIRESTORE_BASE/passengers/${session.userId}?updateMask.fieldPaths=lastSeen",
                    patchBody,
                    token
                )
                executePatch(
                    context,
                    "$FIRESTORE_BASE/account_locations/passenger_${session.userId}?updateMask.fieldPaths=lastSeen",
                    patchBody,
                    token
                )
            }
        }
    }

    private fun pollAdminAppUpdateConfig(context: Context, session: BackgroundSession, token: String?): Boolean {
        var otaHintChanged = false
        val driverUpdateDoc = readRtdbAsFirestoreDoc(context, "rtdb_app_config/driver_update", "driver_update", token)
        driverUpdateDoc?.optJSONObject("fields")?.let { cfgFields ->
            checkAppUpdateFields(context, session, cfgFields, "app_config")
            if (extractOtaHint(context, cfgFields)) otaHintChanged = true
        }
        val otaDoc = readRtdbAsFirestoreDoc(context, "rtdb_app_config/web_ota", "web_ota", token)
        otaDoc?.optJSONObject("fields")?.let { otaFields ->
            if (extractOtaHint(context, otaFields)) otaHintChanged = true
        }
        return otaHintChanged
    }

    private fun extractOtaHint(context: Context, fields: JSONObject): Boolean {
        val htmlUrl = readString(fields, "otaHtmlUrl").ifBlank { readString(fields, "otaUrl") }
        val manifestUrl = readString(fields, "otaManifestUrl")
        val otaVersion = readString(fields, "otaVersion")
        val otaUpdatedAt = readLong(fields, "otaUpdatedAt", readLong(fields, "updatedAt", 0L))
        val otaTitle = readString(fields, "otaTitle")
        val otaMessage = readString(fields, "otaMessage")
        if (htmlUrl.isBlank() && manifestUrl.isBlank() && otaVersion.isBlank()) return false
        return OtaWebUpdateManager.onRemoteConfigHint(
            context = context,
            htmlUrl = htmlUrl,
            manifestUrl = manifestUrl,
            otaVersion = otaVersion,
            otaUpdatedAt = otaUpdatedAt,
            customTitle = otaTitle,
            customMessage = otaMessage
        )
    }

    private fun checkAppUpdateFields(
        context: Context,
        session: BackgroundSession,
        fields: JSONObject,
        sourceKey: String
    ) {
        if (hasExplicitFalse(fields, "active") || hasExplicitFalse(fields, "isActive")) return
        if (readString(fields, "status").trim().lowercase() == "inactive") return
        val roleLower = session.role.trim().lowercase()
        val userIdLower = session.userId.trim().lowercase()
        if ((roleLower == "driver" || roleLower == "passenger" || roleLower == "merchant") && userIdLower.isNotBlank()) {
            val exemptKeys = readStringArray(fields, "exemptAccountKeys").map { it.trim().lowercase() }
            val roleExemptIds = when (roleLower) {
                "driver" -> readStringArray(fields, "exemptDriverIds")
                "passenger" -> readStringArray(fields, "exemptPassengerIds")
                "merchant" -> readStringArray(fields, "exemptMerchantIds")
                else -> emptyList()
            }.map { it.trim().lowercase() }
            val genericExemptIds = readStringArray(fields, "exemptIds").map { it.trim().lowercase() }
            val fullKey = "$roleLower:$userIdLower"
            if (exemptKeys.any { it == fullKey || it == userIdLower } ||
                roleExemptIds.any { it == userIdLower } ||
                genericExemptIds.any { it == userIdLower }
            ) {
                return
            }
        }
        val targetRole = readString(fields, "targetRole").ifBlank { readString(fields, "role") }.trim().lowercase()
        if (targetRole == "passenger" && roleLower != "passenger") return
        if (targetRole == "driver" && roleLower != "driver") return
        if (targetRole == "merchant" && roleLower != "merchant") return

        val forceUpdateFlag = readBoolean(fields, "forceUpdate") ||
            readBoolean(fields, "requireUpdate") ||
            readBoolean(fields, "updateRequired") ||
            readBoolean(fields, "commandUpdate") ||
            readBoolean(fields, "wajibUpdate")
        val targetVerCode = readLong(
            fields,
            "latestVersionCode",
            readLong(fields, "driverVersionCode", readLong(fields, "versionCode", readLong(fields, "minVersionCode", 0L)))
        )
        val targetVerName = readString(fields, "latestVersion")
            .ifBlank { readString(fields, "driverVersion") }
            .ifBlank { readString(fields, "versionName") }
            .trim()

        val isOutdatedByCode = targetVerCode > 0L && BuildConfig.VERSION_CODE < targetVerCode
        val isOutdatedByName = targetVerCode <= 0L && targetVerName.isNotBlank() &&
            compareVersionStrings(targetVerName, BuildConfig.VERSION_NAME) > 0
        val shouldNotify = isOutdatedByCode ||
            isOutdatedByName ||
            (forceUpdateFlag && (targetVerCode <= 0L || BuildConfig.VERSION_CODE < targetVerCode))

        if (shouldNotify) {
            val updatedAt = readLong(fields, "updatedAt", 0L)
            val updKey = "drv-force-update-${session.userId}-${session.role}-$sourceKey-$targetRole-$targetVerCode-$targetVerName-$forceUpdateFlag-$updatedAt"
            if (SessionPrefs.markEventSeen(context, updKey) && !SessionPrefs.isAppForeground) {
                val defaultTitle = when (targetRole) {
                    "passenger" -> "Update Aplikasi Penumpang Wajib"
                    "merchant" -> "Update Aplikasi Mitra Merchant Wajib"
                    "all" -> "Update Aplikasi Gageh Surian Wajib"
                    else -> "Update Aplikasi Driver Wajib"
                }
                val title = readString(fields, "title").ifBlank { defaultTitle }
                val msg = readString(fields, "message").ifBlank {
                    "Versi terbaru Gageh Surian tersedia. Ketuk untuk update di www.gagehsurian.my.id."
                }
                GagehNotificationEngine.notify(context, title, msg, updKey, true)
            }
        }
    }

    private fun pollAdminStatusNotifications(context: Context, session: BackgroundSession, token: String?) {
        val docs = readRtdbMapAsFirestoreDocs(context, "rtdb_status_notifications", token, limit = 15) ?: return
        val nowMs = System.currentTimeMillis()
        for (doc in docs) {
            val docId = docNameId(doc)
            if (docId.isBlank()) continue
            val fields = doc.optJSONObject("fields") ?: continue
            if (hasExplicitFalse(fields, "active")) continue

            val targetType = readString(fields, "targetType").ifBlank { "all" }.trim().lowercase()
            val targetIds = readStringArray(fields, "targetIds")
            val targetServer = readString(fields, "targetServer").ifBlank { "all" }.trim()
            val myServer = session.server.trim().ifBlank { "27373" }
            if (targetServer.isNotBlank() && !targetServer.equals("all", ignoreCase = true) &&
                !myServer.equals("SUSPEND", ignoreCase = true) && targetServer != myServer
            ) {
                continue
            }
            val isExplicitTarget = targetIds.contains(session.userId)
            val matchesRole = when (targetType) {
                "all" -> session.role.trim().lowercase() in listOf("driver", "passenger", "merchant")
                "all_drivers", "driver" -> session.role.trim().lowercase() == "driver"
                "all_passengers", "passenger" -> session.role.trim().lowercase() == "passenger"
                "all_merchants", "merchant" -> session.role.trim().lowercase() == "merchant"
                "selected", "single_passenger", "checklist", "account" -> isExplicitTarget
                else -> false
            }
            if (!matchesRole) continue

            val createdAt = readLong(fields, "createdAt", 0L)
            if (!isExplicitTarget && createdAt > 0L && (nowMs - createdAt) > 7L * 24 * 3600_000L) {
                continue
            }

            val eventKey = "admin-push-$docId"
            val notifTitle = readString(fields, "title").ifBlank { "Info Gageh Surian" }
            val notifMsg = readString(fields, "message").ifBlank { "Ada pemberitahuan baru dari Admin Kontrol." }

            if (SessionPrefs.markEventSeen(context, eventKey) && !SessionPrefs.isAppForeground) {
                val payload = JSONObject().apply {
                    put("notifId", docId)
                    put("title", notifTitle)
                    put("message", notifMsg)
                }.toString()
                GagehNotificationEngine.notify(context, notifTitle, notifMsg, eventKey, true, payload)
            }

            val deliveredTo = readStringArray(fields, "deliveredTo")
            if (!deliveredTo.contains(session.userId)) {
                appendDeliveredReceipt(context, docId, session.userId, token)
            }
        }
    }

    private fun appendDeliveredReceipt(context: Context, docId: String, userId: String, token: String?) {
        if (System.currentTimeMillis() < quotaCooldownUntilMs) return
        val body = JSONObject().apply {
            put("writes", JSONArray().put(JSONObject().apply {
                put("transform", JSONObject().apply {
                    put("document", "projects/$PROJECT_ID/databases/(default)/documents/status_notifications/$docId")
                    put("fieldTransforms", JSONArray().put(JSONObject().apply {
                        put("fieldPath", "deliveredTo")
                        put("appendMissingElements", JSONObject().apply {
                            put("values", JSONArray().put(JSONObject().put("stringValue", userId)))
                        })
                    }))
                })
            }))
        }.toString()
        executePost(context, "$FIRESTORE_BASE:commit", body, token)
    }

    private fun hasExplicitFalse(fields: JSONObject, key: String): Boolean {
        val obj = fields.optJSONObject(key) ?: return false
        return obj.has("booleanValue") && !obj.optBoolean("booleanValue", true)
    }

    private fun compareVersionStrings(a: String, b: String): Int {
        val pa = a.removePrefix("v").removePrefix("V").split(".").map { seg ->
            seg.filter { it.isDigit() }.toIntOrNull() ?: 0
        }
        val pb = b.removePrefix("v").removePrefix("V").split(".").map { seg ->
            seg.filter { it.isDigit() }.toIntOrNull() ?: 0
        }
        val maxLen = maxOf(pa.size, pb.size)
        for (i in 0 until maxLen) {
            val va = pa.getOrElse(i) { 0 }
            val vb = pb.getOrElse(i) { 0 }
            if (va > vb) return 1
            if (va < vb) return -1
        }
        return 0
    }

    private fun pollDriverTopups(context: Context, session: BackgroundSession, token: String?) {
        val docsList = mutableListOf<JSONObject>()
        val seenIds = mutableSetOf<String>()
        runFirestoreQuery(
            context = context,
            collectionId = "topups",
            fieldPath = "driverId",
            stringValue = session.userId,
            limit = 10,
            initialToken = token
        )?.forEach { doc ->
            val id = docNameId(doc)
            if (id.isNotBlank() && seenIds.add(id)) docsList.add(doc)
        }
        for (pendingId in SessionPrefs.getPendingTopupIds(context)) {
            if (!seenIds.contains(pendingId)) {
                val res = fetchFirestoreDocWithStatus(context, "$FIRESTORE_BASE/topups/$pendingId", token)
                res.doc?.let { doc ->
                    val fields = doc.optJSONObject("fields")
                    val owner = fields?.let { readString(it, "driverId").ifBlank { readString(it, "accountId") } }.orEmpty()
                    if (owner.isBlank() || owner == session.userId) {
                        seenIds.add(pendingId)
                        docsList.add(doc)
                    }
                }
            }
        }
        if (docsList.isEmpty()) return
        val docs: List<JSONObject> = docsList
        for (doc in docs) {
            val fields = doc.optJSONObject("fields") ?: continue
            val trxId = readString(fields, "trxId").ifBlank { docNameId(doc) }
            val status = readString(fields, "status")
            val amount = readLong(fields, "amount", 0L)
            val bankTarget = readString(fields, "bankTarget")
            val createdAt = readLong(fields, "createdAt", 0L)
            if (trxId.isBlank() || status.isBlank()) continue

            val prev = SessionPrefs.getTopupStatus(context, trxId)
            SessionPrefs.setTopupStatus(context, trxId, status)
            val payload = JSONObject().apply {
                put("trxId", trxId)
                put("driverId", session.userId)
                put("driverName", session.userName)
                put("amount", amount)
                put("bankTarget", bankTarget)
                put("status", status)
                put("createdAt", createdAt)
            }.toString()
            val recentPendingTransition = prev == "pending" ||
                (prev == null && createdAt > 0L && (System.currentTimeMillis() - createdAt) < 12L * 3600_000L)
            if (recentPendingTransition && status == "approved") {
                val key = "topup-ok-$trxId"
                if (SessionPrefs.markEventSeen(context, key) && !SessionPrefs.isAppForeground) {
                    GagehNotificationEngine.notify(
                        context,
                        "Top Up Disetujui Admin!",
                        "Permintaan Top Up sebesar Rp ${formatRupiah(amount)} (TRX: $trxId) telah disetujui dan masuk ke saldo Anda.",
                        key,
                        false,
                        payload
                    )
                }
            } else if (recentPendingTransition && status == "rejected") {
                val key = "topup-rej-$trxId"
                if (SessionPrefs.markEventSeen(context, key) && !SessionPrefs.isAppForeground) {
                    GagehNotificationEngine.notify(
                        context,
                        "Top Up Ditolak",
                        "Permintaan Top Up sebesar Rp ${formatRupiah(amount)} (TRX: $trxId) ditolak oleh Admin Kontrol.",
                        key,
                        true,
                        payload
                    )
                }
            }
        }
    }

    private fun pollMerchantProfile(context: Context, session: BackgroundSession, token: String?) {
        val fsRes = fetchFirestoreDocWithStatus(context, "$FIRESTORE_BASE/merchants/${session.userId}", token)
        val fromFirestore = fsRes.doc != null
        val doc = fsRes.doc ?: fetchProfileDocRtdbFirst(context, "merchants", session.userId, token) ?: return
        val fields = doc.optJSONObject("fields") ?: return

        val statusLower = readString(fields, "status").trim().lowercase()
        val serverUpper = readString(fields, "server").trim().uppercase()
        val suspended = readBoolean(fields, "suspended") ||
            readBoolean(fields, "isSuspended") ||
            readBoolean(fields, "suspendedByAdmin") ||
            statusLower == "suspended" ||
            statusLower == "suspend" ||
            serverUpper == "SUSPEND"
        if (suspended) {
            if (session.isOnline) {
                SessionPrefs.updateTrackedOnline(context, false)
            }
            val reason = readString(fields, "suspendReason").ifBlank {
                readString(fields, "suspendedReason").ifBlank {
                    "Akun merchant Anda ditangguhkan sementara oleh Admin Kontrol sampai diberhentikan oleh admin."
                }
            }
            val suspendedAt = readLong(fields, "suspendedAt", 0L)
            val suspendKey = "acct-suspend-${session.userId}-$suspendedAt"
            if (SessionPrefs.markEventSeen(context, suspendKey) && !SessionPrefs.isAppForeground) {
                GagehNotificationEngine.notify(
                    context,
                    "Akun Merchant Disuspend",
                    "$reason Hubungi Customer Service di pojok kanan bawah.",
                    suspendKey,
                    true
                )
            }
            return
        }

        val deleted = readBoolean(fields, "deletedByAdmin") || statusLower == "deleted"
        if (deleted) {
            val eventKey = "acct-deleted-${session.userId}"
            if (SessionPrefs.markEventSeen(context, eventKey) && !SessionPrefs.isAppForeground) {
                GagehNotificationEngine.notify(
                    context,
                    "Akun Dinonaktifkan",
                    "Akun Mitra Merchant ini telah dinonaktifkan oleh Admin Kontrol.",
                    eventKey,
                    true
                )
            }
            SessionPrefs.clearSession(context)
            GagehNotificationEngine.cancelAllBackground(context)
            return
        }

        if (fromFirestore) {
            val remoteOnline = readBoolean(fields, "isOnline")
            if (remoteOnline != session.isOnline) {
                SessionPrefs.updateTrackedOnline(context, remoteOnline)
            }

            val nextBalance = readLong(fields, "balance", session.driverBalance)
            val prevKnown = SessionPrefs.getKnownDriverBalance(context, session.userId)
            if (prevKnown >= 0L && nextBalance > prevKnown) {
                val diff = nextBalance - prevKnown
                val eventKey = "merch-bal-${session.userId}-${prevKnown}-to-$nextBalance"
                if (SessionPrefs.markEventSeen(context, eventKey) && !SessionPrefs.isAppForeground) {
                    GagehNotificationEngine.notify(
                        context,
                        "Saldo Merchant Bertambah!",
                        "Saldo Merchant Anda bertambah Rp ${formatRupiah(diff)}. Total saldo sekarang: Rp ${formatRupiah(nextBalance)}.",
                        eventKey,
                        false
                    )
                }
            }
            if (nextBalance >= 0L) {
                SessionPrefs.updateTrackedBalance(context, session.userId, nextBalance)
            }
        }

        if (session.isOnline || session.activeOrderId.isNotBlank()) {
            val nowMs = System.currentTimeMillis()
            if (nowMs - lastDriverHeartbeatMs >= 300_000L) {
                lastDriverHeartbeatMs = nowMs
                val patchBody = JSONObject().apply {
                    put("fields", JSONObject().apply {
                        put("lastSeen", JSONObject().put("integerValue", nowMs.toString()))
                    })
                }.toString()
                executePatch(
                    context,
                    "$FIRESTORE_BASE/merchants/${session.userId}?updateMask.fieldPaths=lastSeen",
                    patchBody,
                    token
                )
            }
        }
    }

    private fun pollMerchantTopups(context: Context, session: BackgroundSession, token: String?) {
        val docsList = mutableListOf<JSONObject>()
        val seenIds = mutableSetOf<String>()
        runFirestoreQuery(
            context = context,
            collectionId = "topups",
            fieldPath = "merchantId",
            stringValue = session.userId,
            limit = 10,
            initialToken = token
        )?.forEach { doc ->
            val id = docNameId(doc)
            if (id.isNotBlank() && seenIds.add(id)) docsList.add(doc)
        }
        for (pendingId in SessionPrefs.getPendingTopupIds(context)) {
            if (!seenIds.contains(pendingId)) {
                val res = fetchFirestoreDocWithStatus(context, "$FIRESTORE_BASE/topups/$pendingId", token)
                res.doc?.let { doc ->
                    val fields = doc.optJSONObject("fields")
                    val owner = fields?.let { readString(it, "merchantId").ifBlank { readString(it, "accountId") } }.orEmpty()
                    if (owner.isBlank() || owner == session.userId) {
                        seenIds.add(pendingId)
                        docsList.add(doc)
                    }
                }
            }
        }
        if (docsList.isEmpty()) return
        val docs: List<JSONObject> = docsList
        for (doc in docs) {
            val fields = doc.optJSONObject("fields") ?: continue
            val trxId = readString(fields, "trxId").ifBlank { docNameId(doc) }
            val status = readString(fields, "status")
            val amount = readLong(fields, "amount", 0L)
            val bankTarget = readString(fields, "bankTarget")
            val createdAt = readLong(fields, "createdAt", 0L)
            if (trxId.isBlank() || status.isBlank()) continue

            val prev = SessionPrefs.getTopupStatus(context, trxId)
            SessionPrefs.setTopupStatus(context, trxId, status)
            val payload = JSONObject().apply {
                put("trxId", trxId)
                put("merchantId", session.userId)
                put("accountRole", "merchant")
                put("amount", amount)
                put("bankTarget", bankTarget)
                put("status", status)
                put("createdAt", createdAt)
            }.toString()
            val recentPendingTransition = prev == "pending" ||
                (prev == null && createdAt > 0L && (System.currentTimeMillis() - createdAt) < 12L * 3600_000L)
            if (recentPendingTransition && status == "approved") {
                val key = "topup-ok-$trxId"
                if (SessionPrefs.markEventSeen(context, key) && !SessionPrefs.isAppForeground) {
                    GagehNotificationEngine.notify(
                        context,
                        "Top Up Merchant Disetujui!",
                        "Permintaan Top Up sebesar Rp ${formatRupiah(amount)} (TRX: $trxId) telah masuk ke saldo Merchant Anda.",
                        key,
                        false,
                        payload
                    )
                }
            } else if (recentPendingTransition && status == "rejected") {
                val key = "topup-rej-$trxId"
                if (SessionPrefs.markEventSeen(context, key) && !SessionPrefs.isAppForeground) {
                    GagehNotificationEngine.notify(
                        context,
                        "Top Up Merchant Ditolak",
                        "Permintaan Top Up sebesar Rp ${formatRupiah(amount)} (TRX: $trxId) ditolak oleh Admin Kontrol.",
                        key,
                        true,
                        payload
                    )
                }
            }
        }
    }

    private fun pollMerchantOrders(context: Context, session: BackgroundSession, token: String?) {
        var activeMerchOrderId = ""
        var activeMerchOrderStatus = ""
        var newVerifiedCount = 0

        val currentTrackedId = session.activeOrderId
        if (currentTrackedId.isNotBlank()) {
            val activeRes = fetchFirestoreOrderDocWithStatus(context, currentTrackedId, token)
            if (activeRes.httpCode == 404) {
                GagehNotificationEngine.cancelOrderNotification(context, "merch-order-$currentTrackedId")
            } else {
                val f = activeRes.doc?.optJSONObject("fields")
                if (f != null) {
                    val st = readString(f, "status")
                    val fs = readString(f, "foodStatus")
                    if (st == "cancelled" || st == "completed" ||
                        fs == "handed_to_courier" || fs == "courier_delivering" || fs == "arrived" || fs == "completed"
                    ) {
                        GagehNotificationEngine.cancelOrderNotification(context, "merch-order-$currentTrackedId")
                    } else if (fs == "admin_approved_preparing" || fs == "merchant_preparing") {
                        activeMerchOrderId = currentTrackedId
                        activeMerchOrderStatus = "accepted"
                    }
                }
            }
        }

        val merchOrders = runFirestoreQuery(
            context = context,
            collectionId = "orders",
            fieldPath = "merchantId",
            stringValue = session.userId,
            limit = 25,
            initialToken = token
        )
        if (merchOrders != null) {
            for (doc in merchOrders) {
                val fields = doc.optJSONObject("fields") ?: continue
                val trxId = readString(fields, "trxId").ifBlank { docNameId(doc) }
                if (trxId.isBlank()) continue
                val status = readString(fields, "status")
                val foodStatus = readString(fields, "foodStatus")
                if (status == "cancelled" || status == "completed" ||
                    foodStatus == "handed_to_courier" || foodStatus == "courier_delivering" || fsFinished(foodStatus)
                ) {
                    GagehNotificationEngine.cancelOrderNotification(context, "merch-order-$trxId")
                    continue
                }
                if (foodStatus == "admin_approved_preparing") {
                    newVerifiedCount++
                    activeMerchOrderId = trxId
                    activeMerchOrderStatus = "accepted"
                    val reactivatedAt = readLong(fields, "reactivatedByAdminAt", 0L)
                    val offerRound = readLong(fields, "offerRound", 0L)
                    val foodSubtotal = readLong(fields, "foodSubtotal", 0L)
                    val paxName = readString(fields, "paxName").ifBlank { "Pembeli" }
                    val notifTag = if (reactivatedAt > 0L || offerRound > 0L) {
                        "merch-order-$trxId-${maxOf(reactivatedAt, offerRound)}"
                    } else {
                        "merch-order-$trxId"
                    }
                    if (SessionPrefs.markEventSeen(context, notifTag) && !SessionPrefs.isAppForeground) {
                        val merchPayload = JSONObject().apply {
                            put("trxId", trxId)
                            put("serviceType", "Food")
                            put("merchantId", session.userId)
                            put("foodSubtotal", foodSubtotal)
                            put("foodStatus", foodStatus)
                            put("paxName", paxName)
                            put("reactivatedByAdminAt", reactivatedAt)
                        }.toString()
                        GagehNotificationEngine.notify(
                            context,
                            if (reactivatedAt > 0L) "Pesanan Food Diaktifkan Admin! Rp ${formatRupiah(foodSubtotal)}"
                            else "Pesanan Food Masuk! Rp ${formatRupiah(foodSubtotal)}",
                            "Pembayaran $paxName (TRX: $trxId) siap diproses. Ketuk untuk segera siapkan pesanan!",
                            notifTag,
                            true,
                            merchPayload,
                            type = "food_merchant_order"
                        )
                    }
                } else if (foodStatus == "merchant_preparing") {
                    GagehNotificationEngine.cancelOrderNotification(context, "merch-order-$trxId")
                    if (activeMerchOrderId.isBlank()) {
                        activeMerchOrderId = trxId
                        activeMerchOrderStatus = "accepted"
                    }
                }
            }
            SessionPrefs.updateTrackedOrder(context, activeMerchOrderId, activeMerchOrderStatus)
            lastOrderPollNote = "merch_fs_ready=$newVerifiedCount active=$activeMerchOrderId"
        } else {
            lastOrderPollNote = if (!session.isOnline && currentTrackedId.isBlank()) "merch_offline" else "merch_fs_unavailable"
        }
    }

    private fun fsFinished(foodStatus: String): Boolean =
        foodStatus == "arrived" || foodStatus == "completed"

    private fun pollDriverOrders(context: Context, session: BackgroundSession, token: String?) {
        val fgExitMs = SessionPrefs.getLastForegroundExitMs(context).let {
            if (it > 0L) it else fallbackBaselineMs
        }
        var currentActiveId = session.activeOrderId
        if (currentActiveId.isNotBlank()) {
            val activeRes = fetchFirestoreOrderDocWithStatus(context, currentActiveId, token)
            if (activeRes.httpCode == 404) {
                SessionPrefs.updateTrackedOrder(context, "", "")
                currentActiveId = ""
            } else {
                val fields = activeRes.doc?.optJSONObject("fields")
                if (fields != null) {
                    val st = readString(fields, "status")
                    if (st == "accepted" || st == "arrived") {
                        SessionPrefs.updateTrackedOrder(context, currentActiveId, st)
                    } else if (st == "cancelled") {
                        val eventKey = "drv-cancel-$currentActiveId"
                        if (SessionPrefs.markEventSeen(context, eventKey) && !SessionPrefs.isAppForeground) {
                            GagehNotificationEngine.notify(
                                context,
                                "Orderan Dibatalkan",
                                "Pesanan aktif Anda telah dibatalkan.",
                                eventKey,
                                true,
                                buildOrderJson(fields, currentActiveId)
                            )
                        }
                        SessionPrefs.updateTrackedOrder(context, "", "")
                        currentActiveId = ""
                    } else if (st == "completed" || st == "no_driver") {
                        SessionPrefs.updateTrackedOrder(context, "", "")
                        currentActiveId = ""
                    }
                }
            }
        } else {
            val myDocs = runFirestoreQuery(
                context = context,
                collectionId = "orders",
                fieldPath = "driverId",
                stringValue = session.userId,
                limit = 15,
                initialToken = token
            )
            if (myDocs != null) {
                for (doc in myDocs) {
                    val fields = doc.optJSONObject("fields") ?: continue
                    val trxId = readString(fields, "trxId").ifBlank { docNameId(doc) }
                    val status = readString(fields, "status")
                    if (status == "accepted" || status == "arrived") {
                        SessionPrefs.updateTrackedOrder(context, trxId, status)
                        currentActiveId = trxId
                        val reactivatedAt = maxOf(
                            readLong(fields, "reactivatedAt", 0L),
                            readLong(fields, "reactivatedByAdminAt", 0L)
                        )
                        val dispatchSeq = readLong(fields, "dispatchSeq", 0L)
                        if (reactivatedAt > 0L) {
                            val reactKey = "drv-reactivated-${trxId}_${reactivatedAt}${if (dispatchSeq > 0L) "_$dispatchSeq" else ""}"
                            GagehNotificationEngine.cancelOrderNotification(context, "drv-cancel-$trxId")
                            if (SessionPrefs.markEventSeen(context, reactKey) && !SessionPrefs.isAppForeground) {
                                GagehNotificationEngine.notify(
                                    context,
                                    "Orderan Diaktifkan Kembali Admin",
                                    "Pesanan $trxId aktif kembali. Ketuk untuk membuka orderan & berkomunikasi.",
                                    reactKey,
                                    true,
                                    buildOrderJson(fields, trxId),
                                    type = "order_reactivated"
                                )
                            }
                        }
                        break
                    } else if (status == "cancelled") {
                        val cancelledAt = readLong(fields, "cancelledAt", 0L)
                        if (cancelledAt > 0L && cancelledAt >= fgExitMs - 10_000L) {
                            val eventKey = "drv-cancel-$trxId"
                            if (SessionPrefs.markEventSeen(context, eventKey) && !SessionPrefs.isAppForeground) {
                                GagehNotificationEngine.notify(
                                    context,
                                    "Orderan Dibatalkan",
                                    "Pesanan aktif Anda ($trxId) telah dibatalkan.",
                                    eventKey,
                                    true,
                                    buildOrderJson(fields, trxId)
                                )
                            }
                        }
                    }
                }
            }
        }

        val refreshedSession = SessionPrefs.getSession(context)
        if (currentActiveId.isNotBlank()) {
            GagehNotificationEngine.cancelOrderNotification(context, currentActiveId)
        }
        if (currentActiveId.isBlank() && refreshedSession.activeOrderId.isBlank()) {
            if (!refreshedSession.isOnline) {
                lastOrderPollNote = "offline_skip"
                return
            }
            val searchingDocs = runFirestoreQuery(
                context = context,
                collectionId = "orders",
                fieldPath = "targetDriverId",
                stringValue = session.userId,
                limit = 10,
                initialToken = token
            )
            if (searchingDocs == null) {
                lastOrderPollNote = "fs_query_failed"
                return
            }
            val activeSearchingTrxIds = mutableSetOf<String>()
            var searchingMatches = 0
            val nowPollMs = System.currentTimeMillis()
            val maxOfferAgeMs = 60_000L
            for (doc in searchingDocs) {
                val fields = doc.optJSONObject("fields") ?: continue
                val status = readString(fields, "status")
                if (status != "searching") continue
                val targetDriverId = readString(fields, "targetDriverId")
                if (targetDriverId != session.userId) continue
                val offerSentAt = readLong(fields, "offerSentAt", readLong(fields, "createdAt", 0L))
                if (offerSentAt > 0L && (nowPollMs - offerSentAt) > maxOfferAgeMs) continue
                val rejectedDrivers = readStringArray(fields, "rejectedDrivers")
                if (rejectedDrivers.contains(session.userId)) continue
                searchingMatches++

                val trxId = readString(fields, "trxId").ifBlank { docNameId(doc) }
                activeSearchingTrxIds.add(trxId)
                val serviceType = readString(fields, "serviceType").uppercase().ifBlank { "BIKE" }
                val fare = readLong(fields, "fare", 0L)
                val pickup = readString(fields, "pickup")
                val destination = readString(fields, "destination")
                val reactivatedAt = maxOf(
                    readLong(fields, "reactivatedAt", 0L),
                    readLong(fields, "reactivatedByAdminAt", 0L)
                )
                val dispatchSeq = readLong(fields, "dispatchSeq", 0L)
                val eventTs = if (reactivatedAt > 0L) reactivatedAt else offerSentAt
                val eventKey = "inc-${trxId}_${eventTs}${if (dispatchSeq > 0L) "_$dispatchSeq" else ""}"

                if (SessionPrefs.markEventSeen(context, eventKey) && !SessionPrefs.isAppForeground) {
                    GagehNotificationEngine.cancelOrderNotification(context, "drv-cancel-$trxId")
                    val orderPayload = buildOrderJson(fields, trxId)
                    val title = if (reactivatedAt > 0L) {
                        "Order Diaktifkan! $serviceType • Rp ${formatRupiah(fare)}"
                    } else {
                        "Orderan Baru $serviceType • Rp ${formatRupiah(fare)}"
                    }
                    GagehNotificationEngine.notify(
                        context,
                        title,
                        "Jemput: $pickup -> Tujuan: $destination. Ketuk untuk lihat & terima order!",
                        eventKey,
                        true,
                        orderPayload,
                        type = if (reactivatedAt > 0L) "order_reactivated" else if (serviceType == "FOOD") "food_incoming" else "order_incoming"
                    )
                }
            }
            for (trackedTag in SessionPrefs.getOngoingOrderTags(context)) {
                val isForSearching = activeSearchingTrxIds.any { id -> trackedTag.contains(id, ignoreCase = true) }
                if (!isForSearching) {
                    GagehNotificationEngine.cancel(context, trackedTag)
                }
            }
            lastOrderPollNote = "searching=$searchingMatches"
        } else {
            lastOrderPollNote = "active=${currentActiveId.ifBlank { refreshedSession.activeOrderId }}"
        }
    }

    private fun pollPassengerActiveOrder(context: Context, session: BackgroundSession, token: String?) {
        var trxId = session.activeOrderId
        if (trxId.isBlank()) {
            val paxOrders = runFirestoreQuery(
                context = context,
                collectionId = "orders",
                fieldPath = "paxId",
                stringValue = session.userId,
                limit = 15,
                initialToken = token
            ) ?: return

            var bestActiveTrx = ""
            var bestActiveStatus = ""
            var bestActiveTs = -1L
            var bestFields: JSONObject? = null
            for (d in paxOrders) {
                val f = d.optJSONObject("fields") ?: continue
                val st = readString(f, "status")
                if (st == "searching" || st == "accepted" || st == "arrived") {
                    val candidateId = readString(f, "trxId").ifBlank { docNameId(d) }
                    val ts = maxOf(
                        readLong(f, "reactivatedByAdminAt", 0L),
                        readLong(f, "offerSentAt", 0L),
                        readLong(f, "createdAt", 0L)
                    )
                    if (candidateId.isNotBlank() && (bestActiveTrx.isBlank() || ts >= bestActiveTs)) {
                        bestActiveTrx = candidateId
                        bestActiveStatus = st
                        bestActiveTs = ts
                        bestFields = f
                    }
                }
            }
            if (bestActiveTrx.isNotBlank()) {
                trxId = bestActiveTrx
                SessionPrefs.updateTrackedOrder(context, bestActiveTrx, bestActiveStatus)
                val reactivatedAt = bestFields?.let {
                    maxOf(readLong(it, "reactivatedAt", 0L), readLong(it, "reactivatedByAdminAt", 0L))
                } ?: 0L
                val dispatchSeq = bestFields?.let { readLong(it, "dispatchSeq", 0L) } ?: 0L
                if (reactivatedAt > 0L && bestFields != null) {
                    val key = "pax-reactivated-${bestActiveTrx}_${reactivatedAt}${if (dispatchSeq > 0L) "_$dispatchSeq" else ""}"
                    GagehNotificationEngine.cancelOrderNotification(context, "pax-cancel-$bestActiveTrx")
                    if (SessionPrefs.markEventSeen(context, key) && !SessionPrefs.isAppForeground) {
                        GagehNotificationEngine.notify(
                            context,
                            "Pesanan Diaktifkan Kembali Admin",
                            "Orderan $bestActiveTrx kembali aktif. Ketuk untuk melihat status & panggilan.",
                            key,
                            true,
                            buildOrderJson(bestFields, bestActiveTrx),
                            type = "order_reactivated"
                        )
                    }
                }
            }
            if (trxId.isBlank()) {
                lastOrderPollNote = "no_active_order"
                return
            }
        }
        val res = fetchFirestoreOrderDocWithStatus(context, trxId, token)
        if (res.httpCode == 404) {
            SessionPrefs.updateTrackedOrder(context, "", "")
            lastOrderPollNote = "active_404_cleared"
            return
        }
        val doc = res.doc ?: return
        val fields = doc.optJSONObject("fields") ?: return

        val status = readString(fields, "status")
        lastOrderPollNote = "pax_$trxId=$status"
        if (status.isBlank()) return

        if (status == "searching") {
            val offerSentAt = readLong(fields, "offerSentAt", readLong(fields, "createdAt", 0L))
            val nowMs = System.currentTimeMillis()
            if (offerSentAt > 0L && nowMs - offerSentAt >= 20_000L) {
                val candidates = readStringArray(fields, "candidateDrivers")
                val currentIdx = readLong(fields, "currentDriverIndex", 0L).toInt()
                val nextIdx = currentIdx + 1
                if (nextIdx < candidates.size) {
                    val nextTarget = candidates[nextIdx]
                    val patchBody = JSONObject().apply {
                        put("fields", JSONObject().apply {
                            put("currentDriverIndex", JSONObject().put("integerValue", nextIdx.toString()))
                            put("targetDriverId", JSONObject().put("stringValue", nextTarget))
                            put("offerSentAt", JSONObject().put("integerValue", nowMs.toString()))
                        })
                    }.toString()
                    executePatch(
                        context,
                        "$FIRESTORE_BASE/orders/$trxId?updateMask.fieldPaths=currentDriverIndex&updateMask.fieldPaths=targetDriverId&updateMask.fieldPaths=offerSentAt",
                        patchBody,
                        token
                    )
                } else {
                    val patchBody = JSONObject().apply {
                        put("fields", JSONObject().apply {
                            put("status", JSONObject().put("stringValue", "no_driver"))
                            put("targetDriverId", JSONObject().put("nullValue", JSONObject.NULL))
                        })
                    }.toString()
                    val patched = executePatch(
                        context,
                        "$FIRESTORE_BASE/orders/$trxId?updateMask.fieldPaths=status&updateMask.fieldPaths=targetDriverId",
                        patchBody,
                        token
                    )
                    if (patched != null) {
                        SessionPrefs.updateTrackedOrder(context, "", "")
                        val key = "pax-nodrv-$trxId"
                        if (SessionPrefs.markEventSeen(context, key) && !SessionPrefs.isAppForeground) {
                            GagehNotificationEngine.notify(
                                context,
                                "Belum Ada Driver",
                                "Semua driver terdekat sedang sibuk. Silakan coba pesan ulang.",
                                key,
                                false,
                                buildOrderJson(fields, trxId)
                            )
                        }
                    }
                }
            }
            return
        }

        val offerRound = readLong(fields, "offerRound", 0L)
        val roundTag = if (offerRound > 0L) "-r$offerRound" else ""
        val statusEventKey = "pax-status-$trxId-$status$roundTag"
        val alreadyKnownStatus = status == session.activeOrderStatus &&
            ((status != "accepted" && status != "arrived") || SessionPrefs.hasSeenEvent(context, statusEventKey))
        if (alreadyKnownStatus) return

        val driverName = readString(fields, "driverName")
        val driverPlat = readString(fields, "driverPlat")
        val fare = readLong(fields, "fare", 0L)
        val cancelledBy = readString(fields, "cancelledBy")
        val orderPayload = buildOrderJson(fields, trxId)

        when (status) {
            "accepted", "arrived" -> {
                SessionPrefs.updateTrackedOrder(context, trxId, status)
                if (SessionPrefs.markEventSeen(context, statusEventKey) && !SessionPrefs.isAppForeground) {
                    val title = if (status == "accepted") "Driver Ditemukan!" else "Driver Sudah Sampai!"
                    val msg = if (status == "accepted") {
                        "Driver $driverName ($driverPlat) sedang menuju titik jemput Anda."
                    } else {
                        "Driver $driverName ($driverPlat) sudah tiba di titik penjemputan!"
                    }
                    GagehNotificationEngine.notify(context, title, msg, statusEventKey, true, orderPayload)
                }
            }
            "cancelled" -> {
                SessionPrefs.updateTrackedOrder(context, "", "")
                val key = "pax-cancel-$trxId$roundTag"
                if (SessionPrefs.markEventSeen(context, key) && !SessionPrefs.isAppForeground) {
                    val msg = if (cancelledBy == "admin") {
                        "Pesanan ini telah dibatalkan oleh Admin Kontrol."
                    } else {
                        "Driver membatalkan pesanan ini. Silakan lakukan pemesanan ulang."
                    }
                    GagehNotificationEngine.notify(context, "Orderan Dibatalkan", msg, key, true, orderPayload)
                }
            }
            "no_driver" -> {
                SessionPrefs.updateTrackedOrder(context, "", "")
                val key = "pax-nodrv-$trxId$roundTag"
                if (SessionPrefs.markEventSeen(context, key) && !SessionPrefs.isAppForeground) {
                    GagehNotificationEngine.notify(
                        context,
                        "Belum Ada Driver",
                        "Semua driver terdekat sedang sibuk. Silakan coba pesan ulang.",
                        key,
                        false,
                        orderPayload
                    )
                }
            }
            "completed" -> {
                SessionPrefs.updateTrackedOrder(context, "", "")
                val key = "pax-done-$trxId$roundTag"
                if (SessionPrefs.markEventSeen(context, key) && !SessionPrefs.isAppForeground) {
                    GagehNotificationEngine.notify(
                        context,
                        "Perjalanan Selesai",
                        "Terima kasih telah menggunakan Gageh Surian! Total ongkos: Rp ${formatRupiah(fare)}.",
                        key,
                        true,
                        orderPayload
                    )
                }
            }
        }
    }

    private fun pollUserIncomingCalls(context: Context, session: BackgroundSession, token: String?) {
        val rtdbUserCalls = readRtdbMapAsFirestoreDocs(context, "rtdb_calls_by_user/${session.userId}", token, limit = 10)
        if (rtdbUserCalls != null) {
            var foundRinging = false
            for (doc in rtdbUserCalls) {
                val fields = doc.optJSONObject("fields") ?: continue
                val status = readString(fields, "status")
                if (status == "ringing") {
                    val callTrxId = readString(fields, "trxId").ifBlank { docNameId(doc) }
                    if (callTrxId.isNotBlank()) {
                        foundRinging = true
                        if (session.activeOrderId != callTrxId) {
                            SessionPrefs.updateTrackedOrder(context, callTrxId, "accepted")
                        }
                        handleRingingCallFields(context, session, callTrxId, fields)
                        break
                    }
                }
            }
            if (!foundRinging && activeRingingCallTrxId.isNotBlank() && session.activeOrderId.isBlank()) {
                GagehNotificationEngine.cancelCallNotifications(context, activeRingingCallTrxId)
                activeRingingCallTag = ""
                activeRingingCallTrxId = ""
            }
        }
    }

    private fun pollIncomingCall(context: Context, session: BackgroundSession, trxId: String, token: String?) {
        val rtdbRes = fetchRtdbNode(context, "rtdb_calls/$trxId", token)
        val doc = if (rtdbRes.dbAvailable) {
            (rtdbRes.data as? JSONObject)?.let { rtdbObjectToFirestoreDoc(trxId, it) }
        } else null
        val fields = doc?.optJSONObject("fields")
        if (fields == null) {
            if (activeRingingCallTrxId == trxId) {
                GagehNotificationEngine.cancelCallNotifications(context, trxId)
                activeRingingCallTag = ""
                activeRingingCallTrxId = ""
            }
            return
        }
        val status = readString(fields, "status")
        val receiverId = readString(fields, "receiverId")
        if (status == "ringing" && receiverId == session.userId) {
            handleRingingCallFields(context, session, trxId, fields)
        } else if (activeRingingCallTrxId == trxId && (status == "ended" || status == "connected")) {
            GagehNotificationEngine.cancelCallNotifications(context, trxId)
            activeRingingCallTag = ""
            activeRingingCallTrxId = ""
        }
    }

    private fun handleRingingCallFields(
        context: Context,
        session: BackgroundSession,
        trxId: String,
        fields: JSONObject
    ) {
        val callerName = readString(fields, "callerName").ifBlank { "Partner" }
        val callerId = readString(fields, "callerId")
        val receiverId = readString(fields, "receiverId").ifBlank { session.userId }
        val status = readString(fields, "status")
        val createdAt = readLong(fields, "createdAt", 0L)
        val key = "call-${trxId}_$createdAt"
        activeRingingCallTrxId = trxId
        activeRingingCallTag = key
        if (SessionPrefs.markEventSeen(context, key) &&
            (!SessionPrefs.isAppForeground || GagehNotificationEngine.isDeviceLockedOrScreenOff(context))
        ) {
            val payload = JSONObject().apply {
                put("trxId", trxId)
                put("callerId", callerId)
                put("callerName", callerName)
                put("receiverId", receiverId)
                put("status", status)
                put("createdAt", createdAt)
            }.toString()
            GagehNotificationEngine.notify(
                context,
                "Panggilan Suara Masuk",
                "$callerName menelepon Anda. Ketuk untuk mengangkat panggilan.",
                key,
                true,
                payload,
                type = "call"
            )
        }
    }

    private fun pollIncomingChats(context: Context, session: BackgroundSession, trxId: String, token: String?) {
        val docs = runFirestoreQuery(
            context = context,
            parentPath = "orders/$trxId",
            collectionId = "messages",
            orderByField = "timestamp",
            descending = true,
            limit = 15,
            initialToken = token
        ) ?: return
        val isFirstBaseline = !baselinedChatOrders.contains(trxId)
        val fgExitMs = SessionPrefs.getLastForegroundExitMs(context).let {
            if (it > 0L) it else fallbackBaselineMs
        }
        for (doc in docs.asReversed()) {
            val msgId = docNameId(doc)
            val fields = doc.optJSONObject("fields") ?: continue
            val senderId = readString(fields, "senderId")
            if (senderId.isBlank() || senderId == session.userId) continue

            val msgTimestamp = readLong(fields, "timestamp", readLong(fields, "createdAt", 0L))
            val key = "chat-$trxId-$msgId"
            if (isFirstBaseline && msgTimestamp > 0L && msgTimestamp < fgExitMs - 10_000L) {
                SessionPrefs.markEventSeen(context, key)
                continue
            }

            if (SessionPrefs.markEventSeen(context, key) && !SessionPrefs.isAppForeground) {
                val senderName = readString(fields, "senderName").ifBlank { "Partner" }
                val hasImage = readString(fields, "imageData").isNotBlank()
                val body = if (hasImage) {
                    "Mengirim foto baru"
                } else {
                    readString(fields, "text").ifBlank { "Pesan baru masuk" }
                }
                val chatPayload = JSONObject().apply {
                    put("trxId", trxId)
                    put("senderId", senderId)
                    put("senderName", senderName)
                }.toString()
                GagehNotificationEngine.notify(
                    context,
                    "Pesan dari $senderName",
                    body,
                    key,
                    true,
                    chatPayload,
                    type = "chat"
                )
            }
        }
        baselinedChatOrders.add(trxId)
    }

    // ------------------------------------------------------------------------
    // RTDB FIRST READ / WRITE / ADAPTATION LAYER
    // ------------------------------------------------------------------------

    private fun resolveRtdbBaseUrl(context: Context, token: String?): String? {
        val cached = SessionPrefs.getRtdbBaseUrl(context).ifBlank { lastWorkingRtdbUrl }
        if (cached.startsWith("https://")) {
            lastWorkingRtdbUrl = cached
            return cached
        }
        val now = System.currentTimeMillis()
        if (now < rtdbDiscoveryCooldownUntilMs) return null

        for (candidate in RTDB_CANDIDATE_URLS) {
            val res = executeRtdbRawGet(context, "$candidate/rtdb_app_config.json?shallow=true", token)
            if (res.dbAvailable) {
                lastWorkingRtdbUrl = candidate
                SessionPrefs.setRtdbBaseUrl(context, candidate)
                return candidate
            }
        }
        rtdbDiscoveryCooldownUntilMs = now + 120_000L
        return null
    }

    private fun fetchRtdbNode(context: Context, path: String, token: String?): RtdbReadResult {
        val base = resolveRtdbBaseUrl(context, token) ?: return RtdbReadResult(null, false, 0)
        val cleanPath = path.trim().trimStart('/')
        val res = executeRtdbRawGet(context, "$base/$cleanPath.json", token)
        if (!res.dbAvailable && res.httpCode == 404) {
            lastWorkingRtdbUrl = ""
            rtdbDiscoveryCooldownUntilMs = System.currentTimeMillis() + 120_000L
        }
        return res
    }

    private fun executeRtdbRawGet(context: Context, rawUrl: String, initialToken: String?): RtdbReadResult {
        var token = initialToken
        for (attempt in 0..1) {
            val sep = if (rawUrl.contains("?")) "&" else "?"
            val finalUrl = if (!token.isNullOrBlank()) "$rawUrl${sep}auth=$token" else rawUrl
            val req = Request.Builder().url(finalUrl).get().build()
            val outcome = try {
                httpClient.newCall(req).execute().use { resp ->
                    if ((resp.code == 401 || resp.code == 403) && attempt == 0) {
                        token = null
                        return@use RtdbReadResult("__RETRY_NO_AUTH__", true, resp.code)
                    }
                    if (resp.code == 404) {
                        return@use RtdbReadResult(null, false, 404)
                    }
                    if (!resp.isSuccessful) {
                        return@use RtdbReadResult(null, resp.code < 500, resp.code)
                    }
                    val txt = resp.body?.string()?.trim().orEmpty()
                    if (txt.isBlank() || txt == "null") {
                        return@use RtdbReadResult(null, true, resp.code)
                    }
                    val parsed: Any? = when {
                        txt.startsWith("{") -> runCatching { JSONObject(txt) }.getOrNull()
                        txt.startsWith("[") -> runCatching { JSONArray(txt) }.getOrNull()
                        else -> txt
                    }
                    RtdbReadResult(parsed, true, resp.code)
                }
            } catch (_: Exception) {
                RtdbReadResult(null, false, -1)
            }
            if (outcome.data != "__RETRY_NO_AUTH__") return outcome
        }
        return RtdbReadResult(null, false, 401)
    }

    private fun patchRtdbNode(context: Context, path: String, data: JSONObject, initialToken: String?): Boolean {
        val base = resolveRtdbBaseUrl(context, initialToken) ?: return false
        val cleanPath = path.trim().trimStart('/')
        var token = initialToken
        for (attempt in 0..1) {
            val url = if (!token.isNullOrBlank()) "$base/$cleanPath.json?auth=$token" else "$base/$cleanPath.json"
            val req = Request.Builder().url(url).patch(data.toString().toRequestBody(JSON_MEDIA)).build()
            val ok = try {
                httpClient.newCall(req).execute().use { resp ->
                    if ((resp.code == 401 || resp.code == 403) && attempt == 0) {
                        token = null
                        null
                    } else {
                        resp.isSuccessful
                    }
                }
            } catch (_: Exception) {
                false
            }
            if (ok != null) return ok
        }
        return false
    }

    private fun readRtdbAsFirestoreDoc(
        context: Context,
        rtdbPath: String,
        docId: String,
        token: String?
    ): JSONObject? {
        val res = fetchRtdbNode(context, rtdbPath, token)
        if (!res.dbAvailable) return null
        val obj = res.data as? JSONObject ?: return null
        return rtdbObjectToFirestoreDoc(docId, obj)
    }

    private fun readRtdbMapAsFirestoreDocs(
        context: Context,
        rtdbPath: String,
        token: String?,
        limit: Int = 25
    ): List<JSONObject>? {
        val res = fetchRtdbNode(context, rtdbPath, token)
        if (!res.dbAvailable) return null
        val mapObj = res.data as? JSONObject ?: return emptyList()
        val list = mutableListOf<JSONObject>()
        val keys = mapObj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val itemObj = mapObj.optJSONObject(k) ?: continue
            list.add(rtdbObjectToFirestoreDoc(k, itemObj))
            if (limit > 0 && list.size >= limit) break
        }
        return list
    }

    private fun fetchProfileDocRtdbFirst(
        context: Context,
        collection: String,
        userId: String,
        token: String?
    ): JSONObject? {
        val rtdbRes = fetchRtdbNode(context, "rtdb_users/$collection/$userId", token)
        val obj = rtdbRes.data as? JSONObject ?: return null
        return rtdbObjectToFirestoreDoc(userId, obj)
    }

    private fun fetchFirestoreOrderDocWithStatus(
        context: Context,
        trxId: String,
        token: String?
    ): FetchDocResult {
        return fetchFirestoreDocWithStatus(context, "$FIRESTORE_BASE/orders/$trxId", token)
    }

    private fun fetchFirestoreDocWithStatus(
        context: Context,
        docUrl: String,
        initialToken: String?
    ): FetchDocResult {
        if (System.currentTimeMillis() < quotaCooldownUntilMs) {
            return FetchDocResult(doc = null, httpCode = 429, error = "FS_COOLDOWN")
        }
        var token = initialToken
        for (attempt in 0..1) {
            val reqBuilder = Request.Builder().url(docUrl).get()
            if (!token.isNullOrBlank()) reqBuilder.header("Authorization", "Bearer $token")
            val outcome = try {
                httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                    if ((resp.code == 401 || resp.code == 403) && attempt == 0) {
                        cachedIdToken = null
                        SessionPrefs.clearCachedAuthToken(context)
                        token = getOrFetchAnonymousToken(context, forceRefresh = true)
                        if (token.isNullOrBlank() && !initialToken.isNullOrBlank()) {
                            return@use FetchDocResult(null, -101, "RETRY_NO_TOKEN")
                        }
                        return@use FetchDocResult(null, -100, "RETRY")
                    }
                    if (resp.code == 404) {
                        return@use FetchDocResult(null, 404, "")
                    }
                    if (resp.code == 429) {
                        quotaCooldownUntilMs = System.currentTimeMillis() + 5 * 60_000L
                        lastQueryError = "GET_HTTP_429_QUOTA"
                        return@use FetchDocResult(null, 429, "HTTP_429")
                    }
                    if (!resp.isSuccessful) {
                        lastQueryError = "GET_HTTP_${resp.code}"
                        return@use FetchDocResult(null, resp.code, "HTTP_${resp.code}")
                    }
                    val parsed = runCatching { JSONObject(resp.body?.string().orEmpty()) }.getOrNull()
                    if (parsed != null) {
                        FetchDocResult(doc = parsed, httpCode = resp.code, error = "")
                    } else {
                        FetchDocResult(null, resp.code, "INVALID_JSON")
                    }
                }
            } catch (e: Exception) {
                lastQueryError = "GET_${e.javaClass.simpleName}"
                FetchDocResult(null, -1, e.javaClass.simpleName)
            }
            if (outcome.httpCode == -101) {
                token = null
                continue
            }
            if (outcome.httpCode != -100) return outcome
        }
        return FetchDocResult(null, 401, "AUTH_FAILED")
    }

    private fun runFirestoreQuery(
        context: Context,
        parentPath: String = "",
        collectionId: String,
        fieldPath: String? = null,
        stringValue: String? = null,
        orderByField: String? = null,
        descending: Boolean = false,
        limit: Int = 20,
        initialToken: String?
    ): List<JSONObject>? {
        if (System.currentTimeMillis() < quotaCooldownUntilMs) return null
        val structured = JSONObject().apply {
            put("from", JSONArray().put(JSONObject().put("collectionId", collectionId)))
            if (!fieldPath.isNullOrBlank() && stringValue != null) {
                put("where", JSONObject().put("fieldFilter", JSONObject().apply {
                    put("field", JSONObject().put("fieldPath", fieldPath))
                    put("op", "EQUAL")
                    put("value", JSONObject().put("stringValue", stringValue))
                }))
            }
            if (!orderByField.isNullOrBlank()) {
                put("orderBy", JSONArray().put(JSONObject().apply {
                    put("field", JSONObject().put("fieldPath", orderByField))
                    put("direction", if (descending) "DESCENDING" else "ASCENDING")
                }))
            }
            put("limit", limit)
        }
        val body = JSONObject().put("structuredQuery", structured).toString()
        val cleanParent = parentPath.trim().trim('/')
        val url = if (cleanParent.isBlank()) "$FIRESTORE_BASE:runQuery" else "$FIRESTORE_BASE/$cleanParent:runQuery"

        var token = initialToken
        for (attempt in 0..1) {
            val reqBuilder = Request.Builder().url(url).post(body.toRequestBody(JSON_MEDIA))
            if (!token.isNullOrBlank()) reqBuilder.header("Authorization", "Bearer $token")
            val outcome = try {
                httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                    if ((resp.code == 401 || resp.code == 403) && attempt == 0) {
                        cachedIdToken = null
                        SessionPrefs.clearCachedAuthToken(context)
                        token = getOrFetchAnonymousToken(context, forceRefresh = true)
                        if (token.isNullOrBlank() && !initialToken.isNullOrBlank()) {
                            return@use "__RETRY__NO_TOKEN__"
                        }
                        return@use "__RETRY__"
                    }
                    if (resp.code == 429) {
                        quotaCooldownUntilMs = System.currentTimeMillis() + 5 * 60_000L
                        lastQueryError = "QUERY_HTTP_429_QUOTA"
                        return null
                    }
                    if (!resp.isSuccessful) {
                        lastQueryError = "QUERY_HTTP_${resp.code}"
                        return null
                    }
                    resp.body?.string().orEmpty()
                }
            } catch (e: Exception) {
                lastQueryError = "QUERY_${e.javaClass.simpleName}"
                return null
            }
            if (outcome == "__RETRY__NO_TOKEN__") {
                token = null
                continue
            }
            if (outcome != "__RETRY__") {
                val arr = runCatching { JSONArray(outcome) }.getOrNull() ?: return emptyList()
                val docs = mutableListOf<JSONObject>()
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    val doc = item.optJSONObject("document") ?: continue
                    docs.add(doc)
                }
                return docs
            }
        }
        return null
    }

    private fun rtdbObjectToFirestoreDoc(docId: String, obj: JSONObject): JSONObject {
        val fields = JSONObject()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val v = obj.opt(k)
            fields.put(k, rtdbValueToFirestoreField(v))
        }
        return JSONObject().apply {
            put("name", "projects/$PROJECT_ID/databases/(default)/documents/rtdb/$docId")
            put("fields", fields)
        }
    }

    private fun rtdbValueToFirestoreField(v: Any?): JSONObject {
        return when (v) {
            null, JSONObject.NULL -> JSONObject().put("nullValue", JSONObject.NULL)
            is Boolean -> JSONObject().put("booleanValue", v)
            is Int -> JSONObject().put("integerValue", v.toString())
            is Long -> JSONObject().put("integerValue", v.toString())
            is Double -> {
                if (v % 1.0 == 0.0 && v >= Long.MIN_VALUE.toDouble() && v <= Long.MAX_VALUE.toDouble()) {
                    JSONObject().put("integerValue", v.toLong().toString())
                } else {
                    JSONObject().put("doubleValue", v)
                }
            }
            is Float -> JSONObject().put("doubleValue", v.toDouble())
            is JSONArray -> {
                val values = JSONArray()
                for (i in 0 until v.length()) {
                    values.put(rtdbValueToFirestoreField(v.opt(i)))
                }
                JSONObject().put("arrayValue", JSONObject().put("values", values))
            }
            is JSONObject -> {
                val subFields = JSONObject()
                val keys = v.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    subFields.put(k, rtdbValueToFirestoreField(v.opt(k)))
                }
                JSONObject().put("mapValue", JSONObject().put("fields", subFields))
            }
            else -> JSONObject().put("stringValue", v.toString())
        }
    }

    private fun firestoreFieldsToPlainJson(fields: JSONObject): JSONObject {
        val out = JSONObject()
        val keys = fields.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val fObj = fields.optJSONObject(k) ?: continue
            out.put(k, firestoreFieldToPlainValue(fObj))
        }
        return out
    }

    private fun firestoreFieldToPlainValue(fObj: JSONObject): Any {
        return when {
            fObj.has("stringValue") -> fObj.optString("stringValue")
            fObj.has("booleanValue") -> fObj.optBoolean("booleanValue", false)
            fObj.has("integerValue") -> fObj.optString("integerValue").toLongOrNull() ?: 0L
            fObj.has("doubleValue") -> fObj.optDouble("doubleValue", 0.0)
            fObj.has("nullValue") -> JSONObject.NULL
            fObj.has("arrayValue") -> {
                val vals = fObj.optJSONObject("arrayValue")?.optJSONArray("values")
                val arr = JSONArray()
                if (vals != null) {
                    for (i in 0 until vals.length()) {
                        vals.optJSONObject(i)?.let { arr.put(firestoreFieldToPlainValue(it)) }
                    }
                }
                arr
            }
            fObj.has("mapValue") -> {
                val sub = fObj.optJSONObject("mapValue")?.optJSONObject("fields")
                if (sub != null) firestoreFieldsToPlainJson(sub) else JSONObject()
            }
            else -> JSONObject.NULL
        }
    }

    private fun getOrFetchAnonymousToken(context: Context, forceRefresh: Boolean = false): String? {
        val now = System.currentTimeMillis()
        if (!forceRefresh) {
            cachedIdToken?.let { token ->
                if (now < tokenExpiresAtMs - 60_000L) return token
            }
            SessionPrefs.getCachedAuthToken(context)?.let { (persistedToken, persistedExp) ->
                if (now < persistedExp - 60_000L) {
                    cachedIdToken = persistedToken
                    tokenExpiresAtMs = persistedExp
                    return persistedToken
                }
            }
        }
        for (apiKey in FIREBASE_API_KEYS) {
            try {
                val url = "https://identitytoolkit.googleapis.com/v1/accounts:signUp?key=$apiKey"
                val body = """{"returnSecureToken":true}""".toRequestBody(JSON_MEDIA)
                val req = Request.Builder().url(url).post(body).build()
                httpClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        lastAuthError = "HTTP_${resp.code}"
                    } else {
                        val json = JSONObject(resp.body?.string().orEmpty())
                        val idToken = json.optString("idToken")
                        val expiresIn = json.optString("expiresIn").toLongOrNull() ?: 3600L
                        if (idToken.isNotBlank()) {
                            val exp = now + expiresIn * 1000L
                            cachedIdToken = idToken
                            tokenExpiresAtMs = exp
                            SessionPrefs.setCachedAuthToken(context, idToken, exp)
                            lastAuthError = ""
                            return idToken
                        }
                    }
                }
            } catch (e: Exception) {
                lastAuthError = e.javaClass.simpleName
            }
        }
        return null
    }

    private fun executePatch(context: Context, url: String, jsonBody: String, initialToken: String?): String? {
        var token = initialToken
        for (attempt in 0..1) {
            val reqBuilder = Request.Builder().url(url).patch(jsonBody.toRequestBody(JSON_MEDIA))
            if (!token.isNullOrBlank()) reqBuilder.header("Authorization", "Bearer $token")
            val result = try {
                httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                    if ((resp.code == 401 || resp.code == 403) && attempt == 0) {
                        cachedIdToken = null
                        SessionPrefs.clearCachedAuthToken(context)
                        token = getOrFetchAnonymousToken(context, forceRefresh = true)
                        if (token.isNullOrBlank() && !initialToken.isNullOrBlank()) {
                            return@use "__RETRY__NO_TOKEN__"
                        }
                        return@use "__RETRY__"
                    }
                    if (resp.code == 429) {
                        quotaCooldownUntilMs = System.currentTimeMillis() + 5 * 60_000L
                        lastQueryError = "PATCH_HTTP_429_QUOTA"
                        return null
                    }
                    if (!resp.isSuccessful) {
                        lastQueryError = "PATCH_HTTP_${resp.code}"
                        return null
                    }
                    resp.body?.string().orEmpty()
                }
            } catch (e: Exception) {
                lastQueryError = "PATCH_${e.javaClass.simpleName}"
                return null
            }
            if (result == "__RETRY__NO_TOKEN__") {
                token = null
                continue
            }
            if (result != "__RETRY__") return result
        }
        return null
    }

    private fun executePost(context: Context, url: String, jsonBody: String, initialToken: String?): String? {
        var token = initialToken
        for (attempt in 0..1) {
            val reqBuilder = Request.Builder().url(url).post(jsonBody.toRequestBody(JSON_MEDIA))
            if (!token.isNullOrBlank()) reqBuilder.header("Authorization", "Bearer $token")
            val result = try {
                httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                    if ((resp.code == 401 || resp.code == 403) && attempt == 0) {
                        cachedIdToken = null
                        SessionPrefs.clearCachedAuthToken(context)
                        token = getOrFetchAnonymousToken(context, forceRefresh = true)
                        if (token.isNullOrBlank() && !initialToken.isNullOrBlank()) {
                            return@use "__RETRY__NO_TOKEN__"
                        }
                        return@use "__RETRY__"
                    }
                    if (resp.code == 429) {
                        quotaCooldownUntilMs = System.currentTimeMillis() + 5 * 60_000L
                        lastQueryError = "POST_HTTP_429_QUOTA"
                        return null
                    }
                    if (!resp.isSuccessful) {
                        lastQueryError = "POST_HTTP_${resp.code}"
                        return null
                    }
                    resp.body?.string().orEmpty()
                }
            } catch (e: Exception) {
                lastQueryError = "POST_${e.javaClass.simpleName}"
                return null
            }
            if (result == "__RETRY__NO_TOKEN__") {
                token = null
                continue
            }
            if (result != "__RETRY__") return result
        }
        return null
    }

    private fun docNameId(doc: JSONObject): String =
        doc.optString("name").substringAfterLast('/', "")

    private fun readString(fields: JSONObject, key: String): String =
        fields.optJSONObject(key)?.optString("stringValue") ?: ""

    private fun readBoolean(fields: JSONObject, key: String): Boolean =
        fields.optJSONObject(key)?.optBoolean("booleanValue", false) ?: false

    private fun readLong(fields: JSONObject, key: String, defaultVal: Long): Long {
        val obj = fields.optJSONObject(key) ?: return defaultVal
        if (obj.has("integerValue")) {
            return obj.optString("integerValue").toLongOrNull() ?: defaultVal
        }
        if (obj.has("doubleValue")) {
            return obj.optDouble("doubleValue", defaultVal.toDouble()).toLong()
        }
        return defaultVal
    }

    private fun readStringArray(fields: JSONObject, key: String): List<String> {
        val values = fields.optJSONObject(key)
            ?.optJSONObject("arrayValue")
            ?.optJSONArray("values") ?: return emptyList()
        return buildList {
            for (i in 0 until values.length()) {
                val item = values.optJSONObject(i)?.optString("stringValue").orEmpty()
                if (item.isNotBlank()) add(item)
            }
        }
    }

    private fun pollSupabaseOrdersAndCalls(context: Context, session: BackgroundSession): String {
        val roleLower = session.role.trim().lowercase()
        val uidEnc = runCatching { java.net.URLEncoder.encode(session.userId, "UTF-8") }.getOrDefault(session.userId)
        val nowMs = System.currentTimeMillis()
        val selectCols = "id,service_type,status,passenger_id,driver_id,merchant_id,target_driver_id,total_price,data,updated_at"
        var note = ""

        runCatching {
            when (roleLower) {
                "driver" -> {
                    var currentActiveId = session.activeOrderId
                    val assignedRes = SupabaseClient.restGetArrayDetailed(
                        context,
                        "orders?driver_id=eq.$uidEnc&order=updated_at.desc&limit=10&select=$selectCols"
                    )
                    val assignedArr = assignedRes.array
                    var foundActive = false
                    if (assignedArr != null) {
                        for (i in 0 until assignedArr.length()) {
                            val o = mergeSupabaseOrderRow(assignedArr.optJSONObject(i) ?: continue)
                            val trxId = o.optString("trxId")
                            val st = o.optString("status").lowercase()
                            val fs = o.optString("foodStatus").lowercase()
                            if (trxId.isBlank()) continue
                            val isTerminalFs = fs in listOf("cancelled", "canceled", "completed", "rejected", "cancelled_payment_timeout")
                            if ((st == "accepted" || st == "arrived") && !isTerminalFs) {
                                foundActive = true
                                currentActiveId = trxId
                                SessionPrefs.updateTrackedOrder(context, trxId, st)
                                val reactAt = maxOf(o.optLong("reactivatedAt", 0L), o.optLong("reactivatedByAdminAt", 0L))
                                val dSeq = o.optLong("dispatchSeq", 0L)
                                if (reactAt > 0L) {
                                    val reactKey = "drv-reactivated-${trxId}_${reactAt}${if (dSeq > 0L) "_$dSeq" else ""}"
                                    GagehNotificationEngine.cancelOrderNotification(context, "drv-cancel-$trxId")
                                    val shouldNotifyReact = !SessionPrefs.isAppForeground || GagehNotificationEngine.isDeviceLockedOrScreenOff(context)
                                    if (shouldNotifyReact && !SessionPrefs.hasSeenEvent(context, reactKey)) {
                                        val ok = GagehNotificationEngine.notify(
                                            context = context,
                                            title = "Orderan Diaktifkan Kembali Admin",
                                            body = "Pesanan $trxId aktif kembali. Ketuk untuk membuka orderan & berkomunikasi.",
                                            tag = reactKey,
                                            urgent = true,
                                            payloadJson = o.toString(),
                                            type = "order_reactivated"
                                        )
                                        if (ok) SessionPrefs.markEventSeen(context, reactKey)
                                    }
                                }
                                break
                            } else if (trxId == currentActiveId && st in listOf("cancelled", "canceled", "completed", "no_driver")) {
                                SessionPrefs.updateTrackedOrder(context, "", "")
                                currentActiveId = ""
                                if (st == "cancelled" || st == "canceled") {
                                    val cancelledAt = o.optLong("cancelledAt", 0L)
                                    val cancelKey = "drv-cancel-${trxId}_$cancelledAt"
                                    val shouldNotifyCancel = !SessionPrefs.isAppForeground || GagehNotificationEngine.isDeviceLockedOrScreenOff(context)
                                    if (shouldNotifyCancel && !SessionPrefs.hasSeenEvent(context, cancelKey)) {
                                        val ok = GagehNotificationEngine.notify(
                                            context,
                                            "Orderan Dibatalkan",
                                            "Pesanan aktif Anda ($trxId) telah dibatalkan.",
                                            cancelKey,
                                            true,
                                            o.toString()
                                        )
                                        if (ok) SessionPrefs.markEventSeen(context, cancelKey)
                                    }
                                }
                            }
                        }
                    }
                    if (!foundActive && currentActiveId.isNotBlank()) {
                        val singleRes = SupabaseClient.restGetArrayDetailed(
                            context,
                            "orders?id=eq.${java.net.URLEncoder.encode(currentActiveId, "UTF-8")}&select=$selectCols&limit=1"
                        )
                        val singleArr = singleRes.array
                        if (singleArr != null) {
                            if (singleArr.length() == 0) {
                                SessionPrefs.updateTrackedOrder(context, "", "")
                                currentActiveId = ""
                            } else {
                                val singleRow = singleArr.optJSONObject(0)
                                if (singleRow != null) {
                                    val so = mergeSupabaseOrderRow(singleRow)
                                    val st = so.optString("status").lowercase()
                                    if (st in listOf("cancelled", "canceled", "completed", "no_driver", "searching")) {
                                        SessionPrefs.updateTrackedOrder(context, "", "")
                                        currentActiveId = ""
                                    }
                                }
                            }
                        }
                    }
                    if (currentActiveId.isNotBlank()) {
                        GagehNotificationEngine.cancelOrderNotification(context, currentActiveId)
                        note = if (assignedArr == null && assignedRes.error.isNotBlank()) {
                            "drv_active=$currentActiveId(err=${assignedRes.error})"
                        } else {
                            "drv_active=$currentActiveId"
                        }
                    } else if (session.isOnline) {
                        val targetRes = SupabaseClient.restGetArrayDetailed(
                            context,
                            "orders?target_driver_id=eq.$uidEnc&status=eq.searching&order=updated_at.desc&limit=8&select=$selectCols"
                        )
                        val targetArr = targetRes.array
                        var matches = 0
                        val activeSearchingIds = mutableSetOf<String>()
                        if (targetArr != null) {
                            for (i in 0 until targetArr.length()) {
                                val o = mergeSupabaseOrderRow(targetArr.optJSONObject(i) ?: continue)
                                val trxId = o.optString("trxId")
                                if (trxId.isBlank()) continue
                                val targetId = o.optString("targetDriverId")
                                if (targetId.isNotBlank() && targetId != session.userId) continue
                                if (o.optString("driverId").isNotBlank()) continue
                                val rejArr = o.optJSONArray("rejectedDrivers")
                                var alreadyRejected = false
                                if (rejArr != null) {
                                    for (j in 0 until rejArr.length()) {
                                        if (rejArr.optString(j) == session.userId) {
                                            alreadyRejected = true
                                            break
                                        }
                                    }
                                }
                                if (alreadyRejected) continue
                                val reactAt = maxOf(o.optLong("reactivatedAt", 0L), o.optLong("reactivatedByAdminAt", 0L))
                                val offerSentAt = o.optLong("offerSentAt", o.optLong("createdAt", 0L))
                                val isContinuous = o.optBoolean("continuousRandomLoop", false) || reactAt > 0L
                                val ageRef = maxOf(reactAt, offerSentAt)
                                val maxAge = if (isContinuous) 300_000L else 120_000L
                                if (ageRef > 0L && (nowMs - ageRef) > maxAge) continue

                                matches++
                                activeSearchingIds.add(trxId)
                                val dSeq = o.optLong("dispatchSeq", 0L)
                                val eventTs = maxOf(reactAt, offerSentAt)
                                val eventKey = "inc-${trxId}_${eventTs}${if (dSeq > 0L) "_$dSeq" else ""}"
                                val shouldNotifyOffer = !SessionPrefs.isAppForeground || GagehNotificationEngine.isDeviceLockedOrScreenOff(context)
                                if (shouldNotifyOffer && !SessionPrefs.hasSeenEvent(context, eventKey)) {
                                    GagehNotificationEngine.cancelOrderNotification(context, "drv-cancel-$trxId")
                                    val serviceType = o.optString("serviceType", "Bike").uppercase().ifBlank { "BIKE" }
                                    val fare = o.optLong("shippingFee", o.optLong("fare", 0L))
                                    val pickup = o.optString("pickup")
                                    val destination = o.optString("destination")
                                    val title = if (reactAt > 0L) {
                                        "Order Diaktifkan! $serviceType • Rp ${formatRupiah(fare)}"
                                    } else {
                                        "Orderan Baru $serviceType • Rp ${formatRupiah(fare)}"
                                    }
                                    val notified = GagehNotificationEngine.notify(
                                        context = context,
                                        title = title,
                                        body = "Jemput: $pickup -> Tujuan: $destination. Ketuk untuk lihat & terima order!",
                                        tag = eventKey,
                                        urgent = true,
                                        payloadJson = o.toString(),
                                        type = if (reactAt > 0L) "order_reactivated" else if (serviceType == "FOOD") "food_incoming" else "order_incoming"
                                    )
                                    if (notified) {
                                        SessionPrefs.markEventSeen(context, eventKey)
                                    }
                                }
                            }
                            for (trackedTag in SessionPrefs.getOngoingOrderTags(context)) {
                                if (activeSearchingIds.none { id -> trackedTag.contains(id, ignoreCase = true) }) {
                                    GagehNotificationEngine.cancel(context, trackedTag)
                                }
                            }
                            note = "drv_search=$matches"
                        } else {
                            note = "drv_search_err=${targetRes.error.ifBlank { "null" }}"
                        }
                    } else {
                        note = "drv_offline"
                    }
                }
                "passenger" -> {
                    val paxArr = SupabaseClient.restGetArray(
                        context,
                        "orders?passenger_id=eq.$uidEnc&order=updated_at.desc&limit=10&select=$selectCols"
                    )
                    var bestOrder: JSONObject? = null
                    var bestTs = -1L
                    var trackedTerminalOrder: JSONObject? = null
                    if (paxArr != null) {
                        for (i in 0 until paxArr.length()) {
                            val o = mergeSupabaseOrderRow(paxArr.optJSONObject(i) ?: continue)
                            val trxId = o.optString("trxId")
                            val st = o.optString("status").lowercase()
                            val fs = o.optString("foodStatus").lowercase()
                            if (trxId.isBlank()) continue
                            val isFood = o.optBoolean("isFoodOrder", false) || o.optString("serviceType").equals("Food", true)
                            val isFoodFinished = isFood && (o.optLong("foodBuyerConfirmedAt", 0L) > 0L || fs in listOf("cancelled", "canceled", "completed", "cancelled_payment_timeout"))
                            if (st in listOf("searching", "accepted", "arrived") && !isFoodFinished) {
                                val ts = maxOf(
                                    o.optLong("reactivatedAt", 0L),
                                    o.optLong("reactivatedByAdminAt", 0L),
                                    o.optLong("offerSentAt", 0L),
                                    o.optLong("createdAt", 0L)
                                )
                                if (bestOrder == null || ts >= bestTs) {
                                    bestOrder = o
                                    bestTs = ts
                                }
                            } else if (session.activeOrderId == trxId && st in listOf("cancelled", "canceled", "completed", "no_driver")) {
                                trackedTerminalOrder = o
                            }
                        }
                    }
                    if (bestOrder != null) {
                        val trxId = bestOrder.optString("trxId")
                        val st = bestOrder.optString("status").lowercase()
                        val reactAt = maxOf(bestOrder.optLong("reactivatedAt", 0L), bestOrder.optLong("reactivatedByAdminAt", 0L))
                        val dSeq = bestOrder.optLong("dispatchSeq", 0L)
                        val offerRound = bestOrder.optLong("offerRound", 0L)
                        val prevActiveId = session.activeOrderId
                        val prevStatus = session.activeOrderStatus.lowercase()
                        SessionPrefs.updateTrackedOrder(context, trxId, st)
                        if (reactAt > 0L) {
                            val reactKey = "pax-reactivated-${trxId}_${reactAt}${if (dSeq > 0L) "_$dSeq" else ""}"
                            GagehNotificationEngine.cancelOrderNotification(context, "pax-cancel-$trxId")
                            val shouldNotifyReact = !SessionPrefs.isAppForeground || GagehNotificationEngine.isDeviceLockedOrScreenOff(context)
                            if (shouldNotifyReact && !SessionPrefs.hasSeenEvent(context, reactKey)) {
                                val ok = GagehNotificationEngine.notify(
                                    context = context,
                                    title = "Orderan Diaktifkan Kembali!",
                                    body = "Pesanan $trxId diaktifkan kembali Admin Kontrol dan sedang diproses.",
                                    tag = reactKey,
                                    urgent = true,
                                    payloadJson = bestOrder.toString(),
                                    type = "order_reactivated"
                                )
                                if (ok) SessionPrefs.markEventSeen(context, reactKey)
                            }
                        }
                        if ((st == "accepted" || st == "arrived") && (prevActiveId != trxId || prevStatus != st)) {
                            val statusKey = "pax-status-${trxId}-${st}_r${offerRound}_${reactAt}"
                            if (!SessionPrefs.isAppForeground && !SessionPrefs.hasSeenEvent(context, statusKey)) {
                                val driverName = bestOrder.optString("driverName")
                                val driverPlat = bestOrder.optString("driverPlat")
                                val title = if (st == "accepted") "Driver Ditemukan!" else "Driver Sudah Sampai!"
                                val msg = if (st == "accepted") {
                                    "Driver $driverName ($driverPlat) sedang menuju titik jemput Anda."
                                } else {
                                    "Driver $driverName ($driverPlat) sudah tiba di titik penjemputan!"
                                }
                                val ok = GagehNotificationEngine.notify(
                                    context,
                                    title,
                                    msg,
                                    statusKey,
                                    true,
                                    bestOrder.toString(),
                                    type = if (st == "accepted") "order_accepted" else "order_arrived"
                                )
                                if (ok) SessionPrefs.markEventSeen(context, statusKey)
                            }
                        }
                        note = "pax_${trxId}=$st"
                    } else if (trackedTerminalOrder != null) {
                        val trxId = trackedTerminalOrder.optString("trxId")
                        val st = trackedTerminalOrder.optString("status").lowercase()
                        SessionPrefs.updateTrackedOrder(context, "", "")
                        val endKey = if (st == "completed") "pax-done-${trxId}_${trackedTerminalOrder.optLong("completedAt", 0L)}" else "pax-cancel-${trxId}_${trackedTerminalOrder.optLong("cancelledAt", 0L)}"
                        if (!SessionPrefs.isAppForeground && !SessionPrefs.hasSeenEvent(context, endKey)) {
                            val title = if (st == "completed") "Perjalanan Selesai" else "Orderan Dibatalkan"
                            val body = if (st == "completed") "Terima kasih telah menggunakan Gageh Surian!" else "Pesanan $trxId telah dibatalkan."
                            val ok = GagehNotificationEngine.notify(context, title, body, endKey, true, trackedTerminalOrder.toString())
                            if (ok) SessionPrefs.markEventSeen(context, endKey)
                        }
                        note = "pax_end=$trxId"
                    }
                }
                "merchant" -> {
                    val merchArr = SupabaseClient.restGetArray(
                        context,
                        "orders?merchant_id=eq.$uidEnc&order=updated_at.desc&limit=15&select=$selectCols"
                    )
                    var readyCount = 0
                    var activeMerchId = ""
                    if (merchArr != null) {
                        for (i in 0 until merchArr.length()) {
                            val o = mergeSupabaseOrderRow(merchArr.optJSONObject(i) ?: continue)
                            val trxId = o.optString("trxId")
                            val st = o.optString("status").lowercase()
                            val fs = o.optString("foodStatus").lowercase()
                            if (trxId.isBlank()) continue
                            if (st in listOf("cancelled", "canceled", "completed") || fs in listOf("handed_to_courier", "courier_delivering", "arrived", "completed")) {
                                GagehNotificationEngine.cancelOrderNotification(context, "merch-order-$trxId")
                                continue
                            }
                            if (fs == "admin_approved_preparing") {
                                readyCount++
                                if (activeMerchId.isBlank()) activeMerchId = trxId
                                val reactAt = maxOf(o.optLong("reactivatedAt", 0L), o.optLong("reactivatedByAdminAt", 0L))
                                val dSeq = o.optLong("dispatchSeq", 0L)
                                val verAt = o.optLong("adminVerifiedAt", 0L)
                                val round = o.optLong("offerRound", 0L)
                                val key = "merch-order-${trxId}_${maxOf(reactAt, verAt, round)}${if (dSeq > 0L) "_$dSeq" else ""}"
                                val shouldNotifyMerch = !SessionPrefs.isAppForeground || GagehNotificationEngine.isDeviceLockedOrScreenOff(context)
                                if (shouldNotifyMerch && !SessionPrefs.hasSeenEvent(context, key)) {
                                    val sub = o.optLong("foodSubtotal", 0L)
                                    val paxName = o.optString("paxName", "Pembeli").ifBlank { "Pembeli" }
                                    val ok = GagehNotificationEngine.notify(
                                        context = context,
                                        title = if (reactAt > 0L) "Pesanan Food Diaktifkan Admin! Rp ${formatRupiah(sub)}" else "Pesanan Food Masuk! Rp ${formatRupiah(sub)}",
                                        body = "Pembayaran $paxName (TRX: $trxId) siap diproses. Ketuk untuk segera siapkan!",
                                        tag = key,
                                        urgent = true,
                                        payloadJson = o.toString(),
                                        type = "food_merchant_order"
                                    )
                                    if (ok) SessionPrefs.markEventSeen(context, key)
                                }
                            } else if (fs == "merchant_preparing" && activeMerchId.isBlank()) {
                                activeMerchId = trxId
                            }
                        }
                    }
                    SessionPrefs.updateTrackedOrder(context, activeMerchId, if (activeMerchId.isNotBlank()) "accepted" else "")
                    note = "merch_ready=$readyCount"
                }
            }

            // Poll incoming ringing calls from Supabase calls table
            val callArr = SupabaseClient.restGetArray(
                context,
                "calls?callee_id=eq.$uidEnc&status=eq.ringing&order=updated_at.desc&limit=5&select=id,caller_id,callee_id,status,data,created_at"
            )
            var foundRinging = false
            if (callArr != null) {
                for (i in 0 until callArr.length()) {
                    val row = callArr.optJSONObject(i) ?: continue
                    val callId = row.optString("id")
                    val cd = row.optJSONObject("data")?.let { JSONObject(it.toString()) } ?: JSONObject()
                    if (callId.isBlank()) continue
                    if (cd.optString("trxId").isBlank()) cd.put("trxId", callId)
                    if (cd.optString("callerId").isBlank()) cd.put("callerId", row.optString("caller_id"))
                    if (cd.optString("receiverId").isBlank()) cd.put("receiverId", row.optString("callee_id"))
                    cd.put("status", "ringing")
                    val createdAt = cd.optLong("createdAt", cd.optLong("offerUpdatedAt", 0L))
                    if (createdAt > 0L && (nowMs - createdAt) > 90_000L) continue

                    foundRinging = true
                    activeRingingCallTrxId = callId
                    val callKey = "call-${callId}_$createdAt"
                    activeRingingCallTag = callKey
                    val callerName = cd.optString("callerName", "Partner").ifBlank { "Partner" }
                    val shouldNotifyCall = !SessionPrefs.isAppForeground || GagehNotificationEngine.isDeviceLockedOrScreenOff(context)
                    if (shouldNotifyCall && !SessionPrefs.hasSeenEvent(context, callKey)) {
                        val ok = GagehNotificationEngine.notify(
                            context = context,
                            title = "Panggilan Suara Masuk",
                            body = "$callerName menelepon Anda. Ketuk untuk mengangkat panggilan.",
                            tag = callKey,
                            urgent = true,
                            payloadJson = cd.toString(),
                            type = "call"
                        )
                        if (ok) SessionPrefs.markEventSeen(context, callKey)
                    }
                    break
                }
            }
            if (!foundRinging && activeRingingCallTrxId.isNotBlank()) {
                GagehNotificationEngine.cancelCallNotifications(context, activeRingingCallTrxId)
                activeRingingCallTrxId = ""
                activeRingingCallTag = ""
            }
        }
        return note
    }

    private fun mergeSupabaseOrderRow(row: JSONObject): JSONObject {
        val dataObj = row.optJSONObject("data")
        val merged = if (dataObj != null) JSONObject(dataObj.toString()) else JSONObject()
        val id = row.optString("id")
        if (id.isNotBlank()) merged.put("trxId", id)
        val svc = row.optString("service_type")
        if (svc.isNotBlank() && merged.optString("serviceType").isBlank()) merged.put("serviceType", svc)
        if (row.has("status") && !row.isNull("status")) merged.put("status", row.optString("status"))
        val paxId = row.optString("passenger_id")
        if (paxId.isNotBlank()) {
            merged.put("paxId", paxId)
            merged.put("passengerId", paxId)
        }
        if (row.has("driver_id")) {
            if (row.isNull("driver_id")) merged.remove("driverId") else merged.put("driverId", row.optString("driver_id"))
        }
        if (row.has("merchant_id") && !row.isNull("merchant_id")) merged.put("merchantId", row.optString("merchant_id"))
        if (row.has("target_driver_id")) {
            if (row.isNull("target_driver_id")) merged.remove("targetDriverId") else merged.put("targetDriverId", row.optString("target_driver_id"))
        }
        if (row.has("total_price") && !row.isNull("total_price") && !merged.has("fare")) {
            merged.put("fare", row.optLong("total_price", 0L))
        }
        return merged
    }

    private fun buildOrderJson(fields: JSONObject, trxId: String): String {
        return JSONObject().apply {
            put("trxId", trxId)
            put("paxId", readString(fields, "paxId"))
            put("paxName", readString(fields, "paxName"))
            put("paxLat", readDouble(fields, "paxLat", -1.1167))
            put("paxLng", readDouble(fields, "paxLng", 100.7833))
            put("server", readString(fields, "server"))
            put("serviceType", readString(fields, "serviceType").ifBlank { "Bike" })
            put("vehicleNeeded", readString(fields, "vehicleNeeded"))
            put("pickup", readString(fields, "pickup"))
            put("destination", readString(fields, "destination"))
            put("fare", readLong(fields, "fare", 0L))
            put("status", readString(fields, "status"))
            put("targetDriverId", readString(fields, "targetDriverId").ifBlank { JSONObject.NULL })
            put("offerSentAt", readLong(fields, "offerSentAt", 0L))
            put("reactivatedAt", maxOf(readLong(fields, "reactivatedAt", 0L), readLong(fields, "reactivatedByAdminAt", 0L)))
            put("reactivatedByAdminAt", maxOf(readLong(fields, "reactivatedAt", 0L), readLong(fields, "reactivatedByAdminAt", 0L)))
            put("dispatchSeq", readLong(fields, "dispatchSeq", 0L))
            put("driverId", readString(fields, "driverId").ifBlank { JSONObject.NULL })
            put("driverName", readString(fields, "driverName").ifBlank { JSONObject.NULL })
            put("driverPlat", readString(fields, "driverPlat").ifBlank { JSONObject.NULL })
            put("merchantId", readString(fields, "merchantId").ifBlank { JSONObject.NULL })
            put("merchantName", readString(fields, "merchantName").ifBlank { JSONObject.NULL })
            put("foodSubtotal", readLong(fields, "foodSubtotal", 0L))
            put("foodStatus", readString(fields, "foodStatus").ifBlank { JSONObject.NULL })
            put("cancelledBy", readString(fields, "cancelledBy").ifBlank { JSONObject.NULL })
            put("createdAt", readLong(fields, "createdAt", 0L))
        }.toString()
    }

    private fun readDouble(fields: JSONObject, key: String, defaultVal: Double): Double {
        val obj = fields.optJSONObject(key) ?: return defaultVal
        if (obj.has("doubleValue")) return obj.optDouble("doubleValue", defaultVal)
        if (obj.has("integerValue")) return obj.optString("integerValue").toDoubleOrNull() ?: defaultVal
        return defaultVal
    }

    private fun formatRupiah(amount: Long): String {
        val nf = NumberFormat.getInstance(Locale("in", "ID"))
        return nf.format(amount)
    }
}
