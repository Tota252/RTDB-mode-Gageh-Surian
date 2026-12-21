package com.example

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import org.json.JSONObject

data class BackgroundSession(
    val role: String = "",
    val userId: String = "",
    val userName: String = "",
    val isOnline: Boolean = false,
    val activeOrderId: String = "",
    val activeOrderStatus: String = "",
    val driverBalance: Long = -1L,
    val server: String = "27373"
) {
    val isLoggedIn: Boolean
        get() {
            val r = role.trim().lowercase()
            return (r == "driver" || r == "passenger" || r == "merchant") && userId.isNotBlank()
        }

    val hasActiveTransaction: Boolean
        get() {
            if (activeOrderId.isBlank()) return false
            val st = activeOrderStatus.trim().lowercase()
            return st != "completed" && st != "cancelled" && st != "no_driver" && st != "ended"
        }

    val needsOngoingForegroundNotification: Boolean
        get() = when {
            !isLoggedIn -> false
            role.trim().lowercase() == "driver" -> isOnline || hasActiveTransaction
            role.trim().lowercase() == "merchant" -> isOnline || hasActiveTransaction
            role.trim().lowercase() == "passenger" -> hasActiveTransaction
            else -> false
        }
}

data class PersistedDiagnostics(
    val lastBgWakeAtMs: Long = 0L,
    val lastBgWakeSource: String = "",
    val lastBgPollAtMs: Long = 0L,
    val lastBgPollResult: String = "",
    val lastFgsAtMs: Long = 0L,
    val lastFgsOk: Boolean = false,
    val lastFgsDetail: String = "",
    val lastFcmRecvAtMs: Long = 0L,
    val lastFcmRecvType: String = "",
    val lastFcmNotifyOk: Boolean = false,
    val lastWorkerAtMs: Long = 0L,
    val lastWorkerCode: Int = 0,
    val lastWorkerDetail: String = "",
    val lastTokenSyncStatus: String = "",
    val lastTokenError: String = ""
)

object SessionPrefs {
    private const val PREF_NAME = "gageh_bg_session"
    private const val LEDGER_PREF_NAME = "gageh_persistent_ledger"
    private const val DIAG_PREF_NAME = "gageh_bg_diagnostics"
    private const val KEY_ROLE = "role"
    private const val KEY_USER_ID = "user_id"
    private const val KEY_USER_NAME = "user_name"
    private const val KEY_IS_ONLINE = "is_online"
    private const val KEY_ACTIVE_ORDER_ID = "active_order_id"
    private const val KEY_ACTIVE_ORDER_STATUS = "active_order_status"
    private const val KEY_DRIVER_BALANCE = "driver_balance"
    private const val KEY_SERVER = "account_server"
    private const val KEY_FULL_APP_STATE_JSON = "full_app_state_snapshot_v2"
    private const val KEY_LAST_FG_EXIT_MS = "last_fg_exit_ms"
    private const val KEY_SEEN_KEYS = "seen_keys"
    private const val KEY_TOPUP_STATUSES = "topup_statuses"
    private const val KEY_DRIVER_BALANCE_PREFIX = "known_bal_"
    private const val KEY_ID_TOKEN = "cached_id_token"
    private const val KEY_ID_TOKEN_EXPIRES = "cached_id_token_expires"
    private const val KEY_ONGOING_ORDER_NOTIF_TAGS = "ongoing_order_notif_tags"
    private const val KEY_ONGOING_CALL_NOTIF_TAGS = "ongoing_call_notif_tags"
    private const val KEY_RTDB_BASE_URL = "rtdb_base_url"
    private const val KEY_SB_ACCESS_TOKEN = "sb_access_token"
    private const val KEY_SB_REFRESH_TOKEN = "sb_refresh_token"
    private const val KEY_SB_EXPIRES_AT = "sb_expires_at_ms"
    private const val KEY_SB_USER_ID = "sb_user_id"
    private const val KEY_SB_EMAIL = "sb_email"
    private const val KEY_SB_DISPLAY_NAME = "sb_display_name"
    private const val KEY_SB_PHOTO_URL = "sb_photo_url"
    private const val KEY_PENDING_ORDER_ID = "pending_order_open_id"
    private const val KEY_PENDING_ORDER_ACTION = "pending_order_open_action"
    private const val KEY_PENDING_ORDER_SAVED_AT = "pending_order_open_at_ms"
    private const val MAX_SEEN_KEYS = 400

    private const val KEY_DIAG_BG_WAKE_AT = "diag_bg_wake_at"
    private const val KEY_DIAG_BG_WAKE_SRC = "diag_bg_wake_src"
    private const val KEY_DIAG_BG_POLL_AT = "diag_bg_poll_at"
    private const val KEY_DIAG_BG_POLL_RES = "diag_bg_poll_res"
    private const val KEY_DIAG_FGS_AT = "diag_fgs_at"
    private const val KEY_DIAG_FGS_OK = "diag_fgs_ok"
    private const val KEY_DIAG_FGS_DETAIL = "diag_fgs_detail"
    private const val KEY_DIAG_FCM_RECV_AT = "diag_fcm_recv_at"
    private const val KEY_DIAG_FCM_RECV_TYPE = "diag_fcm_recv_type"
    private const val KEY_DIAG_FCM_NOTIFY_OK = "diag_fcm_notify_ok"
    private const val KEY_DIAG_WORKER_AT = "diag_worker_at"
    private const val KEY_DIAG_WORKER_CODE = "diag_worker_code"
    private const val KEY_DIAG_WORKER_DETAIL = "diag_worker_detail"
    private const val KEY_DIAG_TOKEN_SYNC = "diag_token_sync"
    private const val KEY_DIAG_TOKEN_ERR = "diag_token_err"

    @Volatile
    var isAppForeground: Boolean = false

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    private fun ledgerPrefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(LEDGER_PREF_NAME, Context.MODE_PRIVATE)

    private fun diagPrefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(DIAG_PREF_NAME, Context.MODE_PRIVATE)

    @SuppressLint("ApplySharedPref")
    fun saveSession(context: Context, session: BackgroundSession) {
        val currentServer = prefs(context).getString(KEY_SERVER, "27373") ?: "27373"
        val resolvedServer = session.server.trim().ifBlank { currentServer }.ifBlank { "27373" }
        prefs(context).edit()
            .putString(KEY_ROLE, session.role.trim())
            .putString(KEY_USER_ID, session.userId.trim())
            .putString(KEY_USER_NAME, session.userName.trim())
            .putBoolean(KEY_IS_ONLINE, session.isOnline)
            .putString(KEY_ACTIVE_ORDER_ID, session.activeOrderId.trim())
            .putString(KEY_ACTIVE_ORDER_STATUS, session.activeOrderStatus.trim())
            .putLong(KEY_DRIVER_BALANCE, session.driverBalance)
            .putString(KEY_SERVER, resolvedServer)
            .commit()
        val roleLower = session.role.trim().lowercase()
        if ((roleLower == "driver" || roleLower == "merchant") && session.userId.isNotBlank() && session.driverBalance >= 0L) {
            if (getKnownDriverBalance(context, session.userId) < 0L) {
                setKnownDriverBalance(context, session.userId, session.driverBalance)
            }
        }
    }

    fun getSession(context: Context): BackgroundSession {
        val p = prefs(context)
        val role = p.getString(KEY_ROLE, "") ?: ""
        val userId = p.getString(KEY_USER_ID, "") ?: ""
        if (role.isNotBlank() && userId.isNotBlank()) {
            return BackgroundSession(
                role = role,
                userId = userId,
                userName = p.getString(KEY_USER_NAME, "") ?: "",
                isOnline = p.getBoolean(KEY_IS_ONLINE, false),
                activeOrderId = p.getString(KEY_ACTIVE_ORDER_ID, "") ?: "",
                activeOrderStatus = p.getString(KEY_ACTIVE_ORDER_STATUS, "") ?: "",
                driverBalance = p.getLong(KEY_DRIVER_BALANCE, -1L),
                server = (p.getString(KEY_SERVER, "27373") ?: "27373").ifBlank { "27373" }
            )
        }
        val snapshot = getFullAppStateSnapshot(context)
        if (snapshot.isNotBlank()) {
            runCatching {
                val json = JSONObject(snapshot)
                val r = json.optString("role")
                val userData = json.optJSONObject("userData")
                val uid = userData?.optString("id") ?: ""
                val uname = userData?.optString("name") ?: ""
                val online = userData?.optBoolean("isOnline", false) ?: false
                val activeId = json.optString("activeOrderId")
                val activeData = json.optJSONObject("activeOrderData")
                val activeStatus = activeData?.optString("status") ?: ""
                val bal = json.optLong("driverBalance", if (r.lowercase() == "driver") (userData?.optLong("balance", 0L) ?: 0L) else -1L)
                val srv = userData?.optString("server") ?: "27373"
                if (r.isNotBlank() && uid.isNotBlank()) {
                    return BackgroundSession(
                        role = r,
                        userId = uid,
                        userName = uname,
                        isOnline = online,
                        activeOrderId = activeId,
                        activeOrderStatus = activeStatus,
                        driverBalance = bal,
                        server = srv.ifBlank { "27373" }
                    )
                }
            }
        }
        return BackgroundSession(
            role = role,
            userId = userId,
            userName = p.getString(KEY_USER_NAME, "") ?: "",
            isOnline = p.getBoolean(KEY_IS_ONLINE, false),
            activeOrderId = p.getString(KEY_ACTIVE_ORDER_ID, "") ?: "",
            activeOrderStatus = p.getString(KEY_ACTIVE_ORDER_STATUS, "") ?: "",
            driverBalance = p.getLong(KEY_DRIVER_BALANCE, -1L),
            server = (p.getString(KEY_SERVER, "27373") ?: "27373").ifBlank { "27373" }
        )
    }

    @SuppressLint("ApplySharedPref")
    fun updateAccountServer(context: Context, server: String) {
        val clean = server.trim().ifBlank { "27373" }
        prefs(context).edit().putString(KEY_SERVER, clean).commit()
    }

    @SuppressLint("ApplySharedPref")
    fun saveFullAppStateSnapshot(context: Context, json: String) {
        if (json.isBlank()) return
        ledgerPrefs(context).edit().putString(KEY_FULL_APP_STATE_JSON, json).commit()
    }

    fun getFullAppStateSnapshot(context: Context): String =
        ledgerPrefs(context).getString(KEY_FULL_APP_STATE_JSON, "") ?: ""

    fun getKnownDriverBalance(context: Context, driverId: String): Long {
        if (driverId.isBlank()) return -1L
        return ledgerPrefs(context).getLong("$KEY_DRIVER_BALANCE_PREFIX$driverId", -1L)
    }

    @SuppressLint("ApplySharedPref")
    fun setKnownDriverBalance(context: Context, driverId: String, balance: Long) {
        if (driverId.isBlank() || balance < 0L) return
        ledgerPrefs(context).edit().putLong("$KEY_DRIVER_BALANCE_PREFIX$driverId", balance).commit()
        prefs(context).edit().putLong(KEY_DRIVER_BALANCE, balance).commit()
    }

    fun updateTrackedBalance(context: Context, driverId: String, balance: Long) {
        setKnownDriverBalance(context, driverId, balance)
    }

    @SuppressLint("ApplySharedPref")
    fun updateTrackedOnline(context: Context, isOnline: Boolean) {
        prefs(context).edit().putBoolean(KEY_IS_ONLINE, isOnline).commit()
    }

    @SuppressLint("ApplySharedPref")
    fun updateTrackedOrder(context: Context, orderId: String, status: String) {
        prefs(context).edit()
            .putString(KEY_ACTIVE_ORDER_ID, orderId.trim())
            .putString(KEY_ACTIVE_ORDER_STATUS, status.trim())
            .commit()
    }

    @SuppressLint("ApplySharedPref")
    fun clearSession(context: Context) {
        prefs(context).edit().clear().commit()
        ledgerPrefs(context).edit().remove(KEY_FULL_APP_STATE_JSON).commit()
    }

    @SuppressLint("ApplySharedPref")
    fun markForegroundExit(context: Context) {
        prefs(context).edit().putLong(KEY_LAST_FG_EXIT_MS, System.currentTimeMillis()).commit()
    }

    fun getLastForegroundExitMs(context: Context): Long =
        prefs(context).getLong(KEY_LAST_FG_EXIT_MS, 0L)

    fun getCachedAuthToken(context: Context): Pair<String, Long>? {
        val p = ledgerPrefs(context)
        val token = p.getString(KEY_ID_TOKEN, null) ?: return null
        val expires = p.getLong(KEY_ID_TOKEN_EXPIRES, 0L)
        if (token.isBlank() || expires <= 0L) return null
        return token to expires
    }

    fun setCachedAuthToken(context: Context, token: String, expiresAtMs: Long) {
        ledgerPrefs(context).edit()
            .putString(KEY_ID_TOKEN, token)
            .putLong(KEY_ID_TOKEN_EXPIRES, expiresAtMs)
            .apply()
    }

    fun clearCachedAuthToken(context: Context) {
        ledgerPrefs(context).edit()
            .remove(KEY_ID_TOKEN)
            .remove(KEY_ID_TOKEN_EXPIRES)
            .apply()
    }

    @SuppressLint("ApplySharedPref")
    fun saveSupabaseSession(context: Context, session: SupabaseSession) {
        ledgerPrefs(context).edit()
            .putString(KEY_SB_ACCESS_TOKEN, session.accessToken)
            .putString(KEY_SB_REFRESH_TOKEN, session.refreshToken)
            .putLong(KEY_SB_EXPIRES_AT, session.expiresAtMs)
            .putString(KEY_SB_USER_ID, session.userId)
            .putString(KEY_SB_EMAIL, session.email)
            .putString(KEY_SB_DISPLAY_NAME, session.displayName)
            .putString(KEY_SB_PHOTO_URL, session.photoUrl)
            .commit()
    }

    fun getSupabaseSession(context: Context): SupabaseSession {
        val p = ledgerPrefs(context)
        return SupabaseSession(
            accessToken = p.getString(KEY_SB_ACCESS_TOKEN, "").orEmpty(),
            refreshToken = p.getString(KEY_SB_REFRESH_TOKEN, "").orEmpty(),
            expiresAtMs = p.getLong(KEY_SB_EXPIRES_AT, 0L),
            userId = p.getString(KEY_SB_USER_ID, "").orEmpty(),
            email = p.getString(KEY_SB_EMAIL, "").orEmpty(),
            displayName = p.getString(KEY_SB_DISPLAY_NAME, "").orEmpty(),
            photoUrl = p.getString(KEY_SB_PHOTO_URL, "").orEmpty()
        )
    }

    @SuppressLint("ApplySharedPref")
    fun clearSupabaseSession(context: Context) {
        ledgerPrefs(context).edit()
            .remove(KEY_SB_ACCESS_TOKEN)
            .remove(KEY_SB_REFRESH_TOKEN)
            .remove(KEY_SB_EXPIRES_AT)
            .remove(KEY_SB_USER_ID)
            .remove(KEY_SB_EMAIL)
            .remove(KEY_SB_DISPLAY_NAME)
            .remove(KEY_SB_PHOTO_URL)
            .commit()
    }

    @Synchronized
    fun hasSeenEvent(context: Context, key: String): Boolean {
        if (key.isBlank()) return true
        val set = ledgerPrefs(context).getStringSet(KEY_SEEN_KEYS, emptySet()) ?: emptySet()
        return set.contains(key)
    }

    @Synchronized
    @SuppressLint("ApplySharedPref")
    fun markEventSeen(context: Context, key: String): Boolean {
        if (key.isBlank()) return false
        val p = ledgerPrefs(context)
        val current = (p.getStringSet(KEY_SEEN_KEYS, emptySet()) ?: emptySet()).toMutableList()
        if (current.contains(key)) return false
        current.add(key)
        while (current.size > MAX_SEEN_KEYS) {
            current.removeAt(0)
        }
        p.edit().putStringSet(KEY_SEEN_KEYS, current.toSet()).commit()
        return true
    }

    @Synchronized
    @SuppressLint("ApplySharedPref")
    fun addOngoingOrderTag(context: Context, tag: String) {
        if (tag.isBlank()) return
        val p = ledgerPrefs(context)
        val current = (p.getStringSet(KEY_ONGOING_ORDER_NOTIF_TAGS, emptySet()) ?: emptySet()).toMutableSet()
        current.add(tag.trim())
        p.edit().putStringSet(KEY_ONGOING_ORDER_NOTIF_TAGS, current).commit()
    }

    @Synchronized
    @SuppressLint("ApplySharedPref")
    fun removeOngoingOrderTag(context: Context, tag: String) {
        if (tag.isBlank()) return
        val p = ledgerPrefs(context)
        val current = (p.getStringSet(KEY_ONGOING_ORDER_NOTIF_TAGS, emptySet()) ?: emptySet()).toMutableSet()
        if (current.remove(tag.trim())) {
            p.edit().putStringSet(KEY_ONGOING_ORDER_NOTIF_TAGS, current).commit()
        }
    }

    @Synchronized
    fun getOngoingOrderTags(context: Context): Set<String> =
        (ledgerPrefs(context).getStringSet(KEY_ONGOING_ORDER_NOTIF_TAGS, emptySet()) ?: emptySet()).toSet()

    @Synchronized
    @SuppressLint("ApplySharedPref")
    fun clearOngoingOrderTags(context: Context) {
        ledgerPrefs(context).edit().remove(KEY_ONGOING_ORDER_NOTIF_TAGS).commit()
    }

    @Synchronized
    @SuppressLint("ApplySharedPref")
    fun addOngoingCallTag(context: Context, tag: String) {
        if (tag.isBlank()) return
        val p = ledgerPrefs(context)
        val current = (p.getStringSet(KEY_ONGOING_CALL_NOTIF_TAGS, emptySet()) ?: emptySet()).toMutableSet()
        current.add(tag.trim())
        p.edit().putStringSet(KEY_ONGOING_CALL_NOTIF_TAGS, current).commit()
    }

    @Synchronized
    @SuppressLint("ApplySharedPref")
    fun removeOngoingCallTag(context: Context, tag: String) {
        if (tag.isBlank()) return
        val p = ledgerPrefs(context)
        val current = (p.getStringSet(KEY_ONGOING_CALL_NOTIF_TAGS, emptySet()) ?: emptySet()).toMutableSet()
        if (current.remove(tag.trim())) {
            p.edit().putStringSet(KEY_ONGOING_CALL_NOTIF_TAGS, current).commit()
        }
    }

    @Synchronized
    fun getOngoingCallTags(context: Context): Set<String> =
        (ledgerPrefs(context).getStringSet(KEY_ONGOING_CALL_NOTIF_TAGS, emptySet()) ?: emptySet()).toSet()

    @Synchronized
    @SuppressLint("ApplySharedPref")
    fun clearOngoingCallTags(context: Context) {
        ledgerPrefs(context).edit().remove(KEY_ONGOING_CALL_NOTIF_TAGS).commit()
    }

    fun getRtdbBaseUrl(context: Context): String =
        ledgerPrefs(context).getString(KEY_RTDB_BASE_URL, "")?.trim()?.trimEnd('/') ?: ""

    @SuppressLint("ApplySharedPref")
    fun setRtdbBaseUrl(context: Context, url: String) {
        val clean = url.trim().trimEnd('/')
        if (clean.startsWith("https://")) {
            ledgerPrefs(context).edit().putString(KEY_RTDB_BASE_URL, clean).commit()
        }
    }

    @Synchronized
    fun getTopupStatus(context: Context, trxId: String): String? {
        val raw = ledgerPrefs(context).getString(KEY_TOPUP_STATUSES, null) ?: return null
        return raw.split(";").firstOrNull { it.startsWith("$trxId=") }?.substringAfter('=')
    }

    @Synchronized
    fun setTopupStatus(context: Context, trxId: String, status: String) {
        val p = ledgerPrefs(context)
        val raw = p.getString(KEY_TOPUP_STATUSES, "") ?: ""
        val map = LinkedHashMap<String, String>()
        raw.split(";").filter { it.contains("=") }.forEach { entry ->
            val idx = entry.indexOf('=')
            map[entry.substring(0, idx)] = entry.substring(idx + 1)
        }
        map[trxId] = status
        while (map.size > 50) {
            val firstKey = map.keys.firstOrNull() ?: break
            map.remove(firstKey)
        }
        val serialized = map.entries.joinToString(";") { "${it.key}=${it.value}" }
        p.edit().putString(KEY_TOPUP_STATUSES, serialized).apply()
    }

    @Synchronized
    fun getPendingTopupIds(context: Context): List<String> {
        val raw = ledgerPrefs(context).getString(KEY_TOPUP_STATUSES, null) ?: return emptyList()
        return raw.split(";")
            .filter { it.contains("=") }
            .mapNotNull { entry ->
                val idx = entry.indexOf('=')
                val k = entry.substring(0, idx).trim()
                val v = entry.substring(idx + 1).trim()
                if (k.isNotBlank() && v == "pending") k else null
            }
    }

    @SuppressLint("ApplySharedPref")
    fun recordBgWake(context: Context, source: String) {
        runCatching {
            diagPrefs(context).edit()
                .putLong(KEY_DIAG_BG_WAKE_AT, System.currentTimeMillis())
                .putString(KEY_DIAG_BG_WAKE_SRC, source.take(80))
                .commit()
        }
    }

    @SuppressLint("ApplySharedPref")
    fun recordBgPoll(context: Context, result: String) {
        runCatching {
            diagPrefs(context).edit()
                .putLong(KEY_DIAG_BG_POLL_AT, System.currentTimeMillis())
                .putString(KEY_DIAG_BG_POLL_RES, result.take(180))
                .commit()
        }
    }

    @SuppressLint("ApplySharedPref")
    fun recordFgsStatus(context: Context, ok: Boolean, detail: String) {
        runCatching {
            diagPrefs(context).edit()
                .putLong(KEY_DIAG_FGS_AT, System.currentTimeMillis())
                .putBoolean(KEY_DIAG_FGS_OK, ok)
                .putString(KEY_DIAG_FGS_DETAIL, detail.take(160))
                .commit()
        }
    }

    @SuppressLint("ApplySharedPref")
    fun recordFcmReceived(context: Context, type: String, notifOk: Boolean) {
        runCatching {
            diagPrefs(context).edit()
                .putLong(KEY_DIAG_FCM_RECV_AT, System.currentTimeMillis())
                .putString(KEY_DIAG_FCM_RECV_TYPE, type.take(80))
                .putBoolean(KEY_DIAG_FCM_NOTIFY_OK, notifOk)
                .commit()
        }
    }

    @SuppressLint("ApplySharedPref")
    fun recordWorkerPush(context: Context, httpCode: Int, detail: String) {
        runCatching {
            diagPrefs(context).edit()
                .putLong(KEY_DIAG_WORKER_AT, System.currentTimeMillis())
                .putInt(KEY_DIAG_WORKER_CODE, httpCode)
                .putString(KEY_DIAG_WORKER_DETAIL, detail.take(200))
                .commit()
        }
    }

    @SuppressLint("ApplySharedPref")
    fun recordTokenSync(context: Context, status: String, error: String? = null) {
        runCatching {
            val ed = diagPrefs(context).edit()
                .putString(KEY_DIAG_TOKEN_SYNC, status.take(140))
            if (error != null) {
                ed.putString(KEY_DIAG_TOKEN_ERR, error.take(160))
            }
            ed.commit()
        }
    }

    fun getPersistedDiagnostics(context: Context): PersistedDiagnostics {
        val d = diagPrefs(context)
        return PersistedDiagnostics(
            lastBgWakeAtMs = d.getLong(KEY_DIAG_BG_WAKE_AT, 0L),
            lastBgWakeSource = d.getString(KEY_DIAG_BG_WAKE_SRC, "") ?: "",
            lastBgPollAtMs = d.getLong(KEY_DIAG_BG_POLL_AT, 0L),
            lastBgPollResult = d.getString(KEY_DIAG_BG_POLL_RES, "") ?: "",
            lastFgsAtMs = d.getLong(KEY_DIAG_FGS_AT, 0L),
            lastFgsOk = d.getBoolean(KEY_DIAG_FGS_OK, false),
            lastFgsDetail = d.getString(KEY_DIAG_FGS_DETAIL, "") ?: "",
            lastFcmRecvAtMs = d.getLong(KEY_DIAG_FCM_RECV_AT, 0L),
            lastFcmRecvType = d.getString(KEY_DIAG_FCM_RECV_TYPE, "") ?: "",
            lastFcmNotifyOk = d.getBoolean(KEY_DIAG_FCM_NOTIFY_OK, false),
            lastWorkerAtMs = d.getLong(KEY_DIAG_WORKER_AT, 0L),
            lastWorkerCode = d.getInt(KEY_DIAG_WORKER_CODE, 0),
            lastWorkerDetail = d.getString(KEY_DIAG_WORKER_DETAIL, "") ?: "",
            lastTokenSyncStatus = d.getString(KEY_DIAG_TOKEN_SYNC, "") ?: "",
            lastTokenError = d.getString(KEY_DIAG_TOKEN_ERR, "") ?: ""
        )
    }

    @SuppressLint("ApplySharedPref")
    fun savePendingOrderOpen(context: Context, orderId: String, action: String = "open") {
        val cleanId = orderId.trim()
        if (cleanId.isBlank()) return
        val cleanAction = action.trim().ifBlank { "open" }
        prefs(context).edit()
            .putString(KEY_PENDING_ORDER_ID, cleanId)
            .putString(KEY_PENDING_ORDER_ACTION, cleanAction)
            .putLong(KEY_PENDING_ORDER_SAVED_AT, System.currentTimeMillis())
            .commit()
    }

    fun getPendingOrderOpen(context: Context): Pair<String, String> {
        val p = prefs(context)
        val id = p.getString(KEY_PENDING_ORDER_ID, "")?.trim().orEmpty()
        if (id.isBlank()) return "" to ""
        val savedAt = p.getLong(KEY_PENDING_ORDER_SAVED_AT, 0L)
        if (savedAt > 0L && (System.currentTimeMillis() - savedAt) > 6 * 60 * 60 * 1000L) {
            clearPendingOrderOpen(context, "")
            return "" to ""
        }
        val action = p.getString(KEY_PENDING_ORDER_ACTION, "open")?.trim().orEmpty().ifBlank { "open" }
        return id to action
    }

    @SuppressLint("ApplySharedPref")
    fun clearPendingOrderOpen(context: Context, orderId: String = "") {
        val cleanTarget = orderId.trim()
        val p = prefs(context)
        if (cleanTarget.isNotBlank()) {
            val current = p.getString(KEY_PENDING_ORDER_ID, "")?.trim().orEmpty()
            if (current.isNotBlank() && current != cleanTarget) return
        }
        p.edit()
            .remove(KEY_PENDING_ORDER_ID)
            .remove(KEY_PENDING_ORDER_ACTION)
            .remove(KEY_PENDING_ORDER_SAVED_AT)
            .commit()
    }
}
