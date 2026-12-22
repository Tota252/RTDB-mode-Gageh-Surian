package com.example

import android.Manifest
import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Color as AndroidColor
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.Message
import android.provider.Settings
import android.util.Base64
import android.view.ViewGroup
import android.webkit.GeolocationPermissions
import android.webkit.JsResult
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.WifiOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.webkit.WebViewAssetLoader
import com.example.ui.theme.Amber400
import com.example.ui.theme.Emerald600
import com.example.ui.theme.Emerald950
import com.example.ui.theme.MyApplicationTheme
import com.example.ui.theme.Slate900
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.json.JSONObject

private data class PendingNotifClick(
    val tag: String,
    val title: String,
    val body: String,
    val trxId: String,
    val payloadJson: String = ""
)

class MainActivity : ComponentActivity() {

    private val viewModel: MainViewModel by viewModels()

    private var webView: WebView? = null
    private var activeWebViewState by mutableStateOf<WebView?>(null)
    private lateinit var webAppBridge: WebAppBridge

    private var pendingWebPermissionRequest: PermissionRequest? = null
    private var pendingGeoOrigin: String? = null
    private var pendingGeoCallback: GeolocationPermissions.Callback? = null
    private var pendingFilePathCallback: ValueCallback<Array<Uri>>? = null
    private var pendingJsResult: JsResult? = null

    private var pendingNotifClick: PendingNotifClick? = null
    private var pendingDeepLinkFoodMenuId: String? = null
    private var lastCapturedNotifTag: String = ""
    private var isWebAppReady: Boolean = false
    private var wasStoppedInBackground: Boolean = false
    private var lastRenderCrashMs: Long = 0L
    @Volatile
    private var isGoogleSignInInProgress: Boolean = false
    @Volatile
    private var googleSignInSeq: Long = 0L
    @Volatile
    private var completedGoogleSignInSeq: Long = 0L
    @Volatile
    private var pendingGoogleSignInResultJson: String? = null
    @Volatile
    private var latestGoogleSignInResultJson: String? = null

    private var connectivityManager: ConnectivityManager? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    private var isTaskWatcherBound: Boolean = false
    private val taskWatcherConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            isTaskWatcherBound = true
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            isTaskWatcherBound = false
        }
    }

    private lateinit var startupLocationAndNotifLauncher: ActivityResultLauncher<Array<String>>
    private lateinit var micPermissionLauncher: ActivityResultLauncher<String>
    private lateinit var notifPermissionLauncher: ActivityResultLauncher<String>
    private lateinit var locationPermissionLauncher: ActivityResultLauncher<Array<String>>
    private lateinit var photoPickerLauncher: ActivityResultLauncher<PickVisualMediaRequest>
    private lateinit var fileChooserFallbackLauncher: ActivityResultLauncher<Intent>

    companion object {
        private const val APP_ASSETS_HOST = "appassets.androidplatform.net"
        private const val START_URL = "https://$APP_ASSETS_HOST/assets/www/index.html"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                android.view.WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    android.view.WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
            )
        }
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(AndroidColor.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(AndroidColor.TRANSPARENT)
        )

        runCatching { GagehNotificationEngine.init(this) }
        runCatching { FcmTokenManager.fetchAndCacheToken(this, forceSync = false) }
        viewModel.refreshPermissions(this)
        registerActivityResultLaunchers()
        captureNotificationIntent(intent)
        captureDeepLinkIntent(intent)
        bindTaskWatcherService()
        val initialSession = SessionPrefs.getSession(this)
        if (initialSession.needsOngoingForegroundNotification) {
            runCatching { GagehNotificationEngine.startOrSyncForegroundService(this, wakeImmediately = false) }
        } else {
            GagehNotificationEngine.stopForegroundService(this)
        }
        runCatching { GagehNotificationEngine.syncBackgroundState(this) }
        if (OtaWebUpdateManager.hasPendingReload(this)) {
            OtaWebUpdateManager.clearPendingReload(this)
        }
        OtaWebUpdateManager.setOnUpdateInstalledListener { _, _ ->
            runOnUiThread {
                applyPendingOtaReloadIfSafe(fromNotificationTap = false)
            }
        }
        triggerBackgroundOtaCheck(force = false)

        webAppBridge = WebAppBridge(
            context = this,
            onRequestMicPermission = { requestMicFromWebOrBridge() },
            onRequestNotifPermission = { requestNotifPermissionInternal() },
            onRequestLocationPermission = {
                runCatching {
                    locationPermissionLauncher.launch(
                        arrayOf(
                            Manifest.permission.ACCESS_FINE_LOCATION,
                            Manifest.permission.ACCESS_COARSE_LOCATION
                        )
                    )
                }
            },
            onCallAudioStateChanged = { inCall ->
                viewModel.setInVoiceCall(inCall)
                runOnUiThread {
                    volumeControlStream = if (inCall) {
                        android.media.AudioManager.STREAM_VOICE_CALL
                    } else {
                        android.media.AudioManager.USE_DEFAULT_STREAM_TYPE
                    }
                }
            },
            onWebAppReady = {
                isWebAppReady = true
                dispatchPendingNotifClick()
                dispatchPendingOrderOpen()
                dispatchPendingDeepLink()
            },
            onStartGoogleSignIn = {
                val seq = ++googleSignInSeq
                isGoogleSignInInProgress = true
                pendingGoogleSignInResultJson = null
                latestGoogleSignInResultJson = null
                GoogleAuthHelper.signIn(this, lifecycleScope) { resultJson ->
                    if (seq != googleSignInSeq) return@signIn
                    isGoogleSignInInProgress = false
                    completedGoogleSignInSeq = seq
                    latestGoogleSignInResultJson = resultJson
                    pendingGoogleSignInResultJson = resultJson
                    runOnUiThread {
                        dispatchPendingGoogleSignInResult()
                    }
                }
            },
            onSignOutGoogle = {
                googleSignInSeq++
                isGoogleSignInInProgress = false
                pendingGoogleSignInResultJson = null
                latestGoogleSignInResultJson = null
                GoogleAuthHelper.signOut(this, lifecycleScope)
            },
            onPollGoogleSignInStatus = {
                JSONObject().apply {
                    put("inProgress", isGoogleSignInInProgress)
                    put("seq", googleSignInSeq)
                    put("completedSeq", completedGoogleSignInSeq)
                    latestGoogleSignInResultJson?.let { put("resultJson", it) }
                }.toString()
            },
            onOtaProgress = { evt ->
                val payload = JSONObject().apply {
                    put("percent", evt.percent)
                    put("stage", evt.stage)
                    put("detail", evt.detail)
                    put("done", evt.done)
                    put("updated", evt.updated)
                    put("error", evt.error)
                    put("newVersion", evt.newVersion)
                }.toString()
                evaluateJs(
                    "if (typeof window.__onOtaDownloadProgress === 'function') { " +
                        "window.__onOtaDownloadProgress($payload); }"
                )
            }
        )

        val configuredWebView = runCatching { createConfiguredWebView() }.getOrNull()
        webView = configuredWebView
        activeWebViewState = configuredWebView
        if (configuredWebView == null) {
            viewModel.setPageLoading(false)
            viewModel.showPopup(
                NativePopupState.LoadError(
                    "Komponen Android WebView sedang sibuk atau belum siap di perangkat ini. Tutup lalu buka kembali aplikasi."
                )
            )
        }
        registerNetworkMonitor()

        setContent {
            MyApplicationTheme {
                val uiState by viewModel.uiState.collectAsStateWithLifecycle()

                LaunchedEffect(Unit) {
                    kotlinx.coroutines.delay(150L)
                    runCatching { requestStartupLocationAndNotificationPermissionsIfNeeded() }
                    if (!isNetworkOnline()) {
                        viewModel.showPopup(NativePopupState.NoInternet)
                    }
                }

                BackHandler {
                    handleBackNavigation()
                }

                GagehSurianShell(
                    uiState = uiState,
                    webView = activeWebViewState,
                    onOpenSettings = { openNotificationSettings ->
                        viewModel.dismissPopup()
                        if (openNotificationSettings) {
                            openAppNotificationSettings()
                        } else {
                            openAppSettings()
                        }
                    },
                    onOpenNetworkSettings = {
                        openNetworkSettings()
                    },
                    onRetryInternet = {
                        if (isNetworkOnline()) {
                            viewModel.dismissPopup()
                            evaluateJs("if (typeof window.refreshLocation === 'function') window.refreshLocation(false);")
                        } else {
                            viewModel.showPopup(NativePopupState.NoInternet)
                        }
                    },
                    onRetryLoad = {
                        viewModel.dismissPopup()
                        viewModel.setPageLoading(true)
                        if (webView == null) {
                            val recreated = runCatching { createConfiguredWebView() }.getOrNull()
                            webView = recreated
                            activeWebViewState = recreated
                        } else {
                            webView?.reload()
                        }
                    },
                    onWebAlertConfirm = {
                        pendingJsResult?.confirm()
                        pendingJsResult = null
                        viewModel.dismissPopup()
                    },
                    onWebAlertCancel = {
                        pendingJsResult?.cancel()
                        pendingJsResult = null
                        viewModel.dismissPopup()
                    },
                    onDismissPopup = {
                        pendingJsResult?.cancel()
                        pendingJsResult = null
                        viewModel.dismissPopup()
                    }
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        captureNotificationIntent(intent)
        captureDeepLinkIntent(intent)
        if (isWebAppReady) {
            dispatchPendingNotifClick()
            dispatchPendingOrderOpen()
            dispatchPendingDeepLink()
        }
    }

    override fun onResume() {
        super.onResume()
        SessionPrefs.isAppForeground = true
        runCatching { webView?.onResume() }
        dispatchPendingGoogleSignInResult()
        viewModel.refreshPermissions(this)
        runCatching { GagehNotificationEngine.onAppForegrounded(this) }
        runCatching { FcmTokenManager.syncTokenToFirestoreIfNeeded(this) }

        val currentTag = lastCapturedNotifTag.ifBlank {
            intent?.getStringExtra(GagehNotificationEngine.EXTRA_NOTIF_TAG).orEmpty()
        }
        if (!viewModel.uiState.value.isInVoiceCall &&
            !webAppBridge.isCallAudioActiveNow() &&
            (currentTag.isNotBlank() || !GagehNotificationEngine.isCallRingingActive())
        ) {
            GagehNotificationEngine.stopRinging(this)
        }
        lastCapturedNotifTag = ""

        if (!isNetworkOnline()) {
            viewModel.showPopup(NativePopupState.NoInternet)
        } else if (viewModel.uiState.value.activePopup is NativePopupState.NoInternet) {
            viewModel.dismissPopup()
        }
        val tappedOtaNotif = currentTag.startsWith("ota-installed-")
        val reloadedOta = applyPendingOtaReloadIfSafe(fromNotificationTap = tappedOtaNotif)
        val dispatchedNotif = if (!reloadedOta && isWebAppReady) {
            dispatchPendingNotifClick()
        } else {
            false
        }
        if (!reloadedOta && isWebAppReady) {
            dispatchPendingOrderOpen()
            dispatchPendingDeepLink()
        }
        if (!reloadedOta && isWebAppReady && wasStoppedInBackground) {
            wasStoppedInBackground = false
            if (!dispatchedNotif && currentTag.isBlank() && !viewModel.uiState.value.isInVoiceCall) {
                evaluateJs("if (typeof window.onAndroidAppReopened === 'function') window.onAndroidAppReopened();")
            }
        }
        triggerBackgroundOtaCheck(force = false)
        notifyWebPermissionStateChanged()
    }

    override fun onStop() {
        wasStoppedInBackground = true
        super.onStop()
    }

    override fun onPause() {
        val wasForeground = SessionPrefs.isAppForeground
        SessionPrefs.isAppForeground = false
        if (wasForeground) {
            SessionPrefs.markForegroundExit(this)
        }
        runCatching {
            webView?.evaluateJavascript(
                "if (typeof window.persistFullAppState === 'function') window.persistFullAppState();",
                null
            )
        }
        if (!viewModel.uiState.value.isInVoiceCall && !webAppBridge.isCallAudioActiveNow() && !isGoogleSignInInProgress) {
            runCatching { webView?.onPause() }
        }
        runCatching {
            if (wasForeground) {
                GagehNotificationEngine.onAppBackgrounded(this)
            } else {
                GagehNotificationEngine.syncBackgroundState(this)
            }
        }
        super.onPause()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= TRIM_MEMORY_BACKGROUND || level == TRIM_MEMORY_RUNNING_CRITICAL) {
            runCatching { webView?.clearCache(false) }
        }
    }

    override fun onDestroy() {
        val wasForeground = SessionPrefs.isAppForeground
        SessionPrefs.isAppForeground = false
        if (wasForeground) {
            SessionPrefs.markForegroundExit(applicationContext)
        }
        OtaWebUpdateManager.setOnUpdateInstalledListener(null)
        unbindTaskWatcherService()
        runCatching {
            if (wasForeground) {
                GagehNotificationEngine.onAppBackgrounded(applicationContext)
            } else {
                GagehNotificationEngine.syncBackgroundState(applicationContext)
            }
        }
        unregisterNetworkMonitor()
        pendingJsResult?.cancel()
        pendingJsResult = null
        pendingFilePathCallback?.onReceiveValue(null)
        pendingFilePathCallback = null
        pendingWebPermissionRequest?.deny()
        pendingWebPermissionRequest = null
        webAppBridge.releaseAudioState()
        webView?.let { wv ->
            runCatching {
                (wv.parent as? ViewGroup)?.removeView(wv)
                wv.stopLoading()
                wv.destroy()
            }
        }
        webView = null
        activeWebViewState = null
        super.onDestroy()
    }

    private fun captureNotificationIntent(intent: Intent?) {
        val rawPendingOrderId = intent?.getStringExtra(GagehNotificationEngine.EXTRA_PENDING_ORDER_ID)?.trim().orEmpty()
        val rawPendingAction = intent?.getStringExtra(GagehNotificationEngine.EXTRA_PENDING_ACTION)?.trim().orEmpty()
        val tag = intent?.getStringExtra(GagehNotificationEngine.EXTRA_NOTIF_TAG)?.trim().orEmpty()
        if (tag.isBlank() || tag == "bg-monitor") {
            if (rawPendingOrderId.isNotBlank()) {
                SessionPrefs.savePendingOrderOpen(this, rawPendingOrderId, rawPendingAction.ifBlank { "open" })
                intent?.removeExtra(GagehNotificationEngine.EXTRA_PENDING_ORDER_ID)
                intent?.removeExtra(GagehNotificationEngine.EXTRA_PENDING_ACTION)
            }
            return
        }
        val title = intent?.getStringExtra(GagehNotificationEngine.EXTRA_NOTIF_TITLE).orEmpty()
        val body = intent?.getStringExtra(GagehNotificationEngine.EXTRA_NOTIF_BODY).orEmpty()
        val trxId = intent?.getStringExtra(GagehNotificationEngine.EXTRA_NOTIF_TRX_ID).orEmpty()
        val payloadJson = intent?.getStringExtra(GagehNotificationEngine.EXTRA_NOTIF_PAYLOAD).orEmpty()
        lastCapturedNotifTag = tag

        val lowerTag = tag.lowercase()
        val isOrderNotif = lowerTag.startsWith("inc-") ||
            lowerTag.startsWith("fcm-inc-") ||
            lowerTag.startsWith("fcm-order-") ||
            lowerTag.startsWith("pax-status-") ||
            lowerTag.startsWith("pax-reactivated-") ||
            lowerTag.startsWith("drv-reactivated-") ||
            lowerTag.startsWith("merch-order-") ||
            lowerTag.startsWith("fcm-merch-order-") ||
            lowerTag.startsWith("food-") ||
            lowerTag.startsWith("chat-") ||
            lowerTag.startsWith("fcm-chat-")
        val resolvedPendingOrderId = rawPendingOrderId.ifBlank {
            if (isOrderNotif) trxId.trim() else ""
        }
        if (resolvedPendingOrderId.isNotBlank()) {
            SessionPrefs.savePendingOrderOpen(this, resolvedPendingOrderId, rawPendingAction.ifBlank { "open" })
        }

        // Stop sound once the user taps/opens the notification ("sudah dilihat")
        GagehNotificationEngine.stopRinging(this)
        if (!rawPendingAction.equals("accept", ignoreCase = true)) {
            pendingNotifClick = PendingNotifClick(tag, title, body, trxId, payloadJson)
        } else {
            pendingNotifClick = null
        }
        intent?.removeExtra(GagehNotificationEngine.EXTRA_NOTIF_TAG)
        intent?.removeExtra(GagehNotificationEngine.EXTRA_NOTIF_PAYLOAD)
        intent?.removeExtra(GagehNotificationEngine.EXTRA_PENDING_ORDER_ID)
        intent?.removeExtra(GagehNotificationEngine.EXTRA_PENDING_ACTION)
    }

    private fun dispatchPendingOrderOpen(): Boolean {
        val (orderId, action) = SessionPrefs.getPendingOrderOpen(this)
        if (orderId.isBlank()) return false
        evaluateJs(
            "if (typeof window.handleNativeOrderOpen === 'function') { " +
                "window.handleNativeOrderOpen(${JSONObject.quote(orderId)}, ${JSONObject.quote(action)}); }"
        )
        return true
    }

    private fun dispatchPendingNotifClick(): Boolean {
        val click = pendingNotifClick ?: return false
        pendingNotifClick = null
        val script = "if (typeof window.handleAndroidNotificationClick === 'function') { " +
            "window.handleAndroidNotificationClick(" +
            "${JSONObject.quote(click.tag)}, " +
            "${JSONObject.quote(click.title)}, " +
            "${JSONObject.quote(click.body)}, " +
            "${JSONObject.quote(click.trxId)}, " +
            "${JSONObject.quote(click.payloadJson)}); }"
        evaluateJs(script)
        return true
    }

    private fun captureDeepLinkIntent(intent: Intent?) {
        if (intent?.action != Intent.ACTION_VIEW) return
        val uri = intent.data ?: return
        val scheme = uri.scheme?.lowercase().orEmpty()
        val host = uri.host?.lowercase().orEmpty()
        val isSupportedUri = scheme == "gagehsurian" ||
            ((scheme == "https" || scheme == "http") && (host == "www.gagehsurian.my.id" || host == "gagehsurian.my.id"))
        if (!isSupportedUri) return

        val queryMenu = uri.getQueryParameter("food_menu")
            ?: uri.getQueryParameter("menuId")
            ?: uri.getQueryParameter("menu")
        val pathSegments = uri.pathSegments.orEmpty()
        val pathMenu = when {
            pathSegments.size >= 2 && (pathSegments[0].equals("food", ignoreCase = true) || pathSegments[0].equals("menu", ignoreCase = true)) -> pathSegments[1]
            scheme == "gagehsurian" && host == "food" && pathSegments.isNotEmpty() -> pathSegments[0]
            else -> null
        }
        val cleanMenuId = (queryMenu ?: pathMenu)?.trim().orEmpty()
        if (cleanMenuId.isNotBlank()) {
            pendingDeepLinkFoodMenuId = cleanMenuId
            intent.data = null
        }
    }

    private fun dispatchPendingDeepLink(): Boolean {
        val menuId = pendingDeepLinkFoodMenuId?.trim().orEmpty()
        if (menuId.isBlank()) return false
        pendingDeepLinkFoodMenuId = null
        evaluateJs(
            "if (typeof window.handleAndroidDeepLinkMenu === 'function') { " +
                "window.handleAndroidDeepLinkMenu(${JSONObject.quote(menuId)}); }"
        )
        return true
    }

    private fun isNetworkOnline(): Boolean {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return true
        val active = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(active) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }

    private fun registerNetworkMonitor() {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        connectivityManager = cm
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                runOnUiThread {
                    if (isNetworkOnline() && viewModel.uiState.value.activePopup is NativePopupState.NoInternet) {
                        viewModel.dismissPopup()
                        evaluateJs("if (typeof window.refreshLocation === 'function') window.refreshLocation(false);")
                    }
                }
            }

            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                val valid = networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                    networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                runOnUiThread {
                    if (valid && viewModel.uiState.value.activePopup is NativePopupState.NoInternet) {
                        viewModel.dismissPopup()
                    } else if (!valid && SessionPrefs.isAppForeground && !isNetworkOnline()) {
                        viewModel.showPopup(NativePopupState.NoInternet)
                    }
                }
            }

            override fun onLost(network: Network) {
                runOnUiThread {
                    if (SessionPrefs.isAppForeground && !isNetworkOnline()) {
                        viewModel.showPopup(NativePopupState.NoInternet)
                    }
                }
            }
        }
        networkCallback = callback
        runCatching { cm.registerDefaultNetworkCallback(callback) }
    }

    private fun unregisterNetworkMonitor() {
        val cm = connectivityManager
        val cb = networkCallback
        if (cm != null && cb != null) {
            runCatching { cm.unregisterNetworkCallback(cb) }
        }
        networkCallback = null
    }

    private fun bindTaskWatcherService() {
        runCatching {
            val intent = Intent(this, GagehTaskWatcherService::class.java)
            bindService(intent, taskWatcherConnection, Context.BIND_AUTO_CREATE)
        }
    }

    private fun unbindTaskWatcherService() {
        if (isTaskWatcherBound) {
            runCatching { unbindService(taskWatcherConnection) }
            isTaskWatcherBound = false
        }
    }

    private fun requestStartupLocationAndNotificationPermissionsIfNeeded() {
        val toRequest = mutableListOf<String>()
        val hasFine = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        val hasCoarse = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.ACCESS_COARSE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasFine && !hasCoarse) {
            toRequest.add(Manifest.permission.ACCESS_FINE_LOCATION)
            toRequest.add(Manifest.permission.ACCESS_COARSE_LOCATION)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val hasNotif = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!hasNotif) {
                toRequest.add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        if (toRequest.isNotEmpty()) {
            startupLocationAndNotifLauncher.launch(toRequest.toTypedArray())
        }
    }

    private fun registerActivityResultLaunchers() {
        startupLocationAndNotifLauncher = registerForActivityResult(
            ActivityResultContracts.RequestMultiplePermissions()
        ) { result ->
            viewModel.refreshPermissions(this)
            val locGranted = result[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
                result[Manifest.permission.ACCESS_COARSE_LOCATION] == true ||
                ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
                ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
            if (locGranted) {
                evaluateJs("if (typeof window.onAndroidLocationPermissionGranted === 'function') window.onAndroidLocationPermissionGranted(); else if (typeof window.refreshLocation === 'function') window.refreshLocation(false);")
            }
            val notifGranted = GagehNotificationEngine.hasNotificationPermission(this)
            evaluateJs("if (typeof window.onAndroidNotifPermissionResult === 'function') window.onAndroidNotifPermissionResult(${notifGranted});")
            notifyWebPermissionStateChanged()
        }

        micPermissionLauncher = registerForActivityResult(
            ActivityResultContracts.RequestPermission()
        ) { granted ->
            viewModel.refreshPermissions(this)
            val webReq = pendingWebPermissionRequest
            pendingWebPermissionRequest = null
            if (webReq != null) {
                if (granted && webReq.resources.contains(PermissionRequest.RESOURCE_AUDIO_CAPTURE)) {
                    webReq.grant(arrayOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE))
                } else {
                    webReq.deny()
                }
            }
            evaluateJs("if (typeof window.onAndroidMicPermissionResult === 'function') window.onAndroidMicPermissionResult(${granted});")
            notifyWebPermissionStateChanged()
        }

        notifPermissionLauncher = registerForActivityResult(
            ActivityResultContracts.RequestPermission()
        ) { granted ->
            viewModel.refreshPermissions(this)
            val finalGranted = granted && GagehNotificationEngine.hasNotificationPermission(this)
            evaluateJs("if (typeof window.onAndroidNotifPermissionResult === 'function') window.onAndroidNotifPermissionResult(${finalGranted});")
            notifyWebPermissionStateChanged()
        }

        locationPermissionLauncher = registerForActivityResult(
            ActivityResultContracts.RequestMultiplePermissions()
        ) { result ->
            viewModel.refreshPermissions(this)
            val granted = result[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
                result[Manifest.permission.ACCESS_COARSE_LOCATION] == true
            val origin = pendingGeoOrigin
            val callback = pendingGeoCallback
            pendingGeoOrigin = null
            pendingGeoCallback = null
            if (origin != null && callback != null) {
                callback.invoke(origin, granted, false)
            }
            if (granted) {
                evaluateJs("if (typeof window.onAndroidLocationPermissionGranted === 'function') window.onAndroidLocationPermissionGranted(); else if (typeof window.refreshLocation === 'function') window.refreshLocation(false);")
            } else {
                viewModel.showPopup(
                    NativePopupState.PermissionDenied(
                        title = "Izin Lokasi Belum Aktif",
                        message = "Aktifkan izin Lokasi di Pengaturan aplikasi agar penjemputan, tarif, dan radar driver akurat.",
                        openNotificationSettings = false
                    )
                )
            }
            notifyWebPermissionStateChanged()
        }

        photoPickerLauncher = registerForActivityResult(
            ActivityResultContracts.PickVisualMedia()
        ) { uri ->
            val callback = pendingFilePathCallback
            pendingFilePathCallback = null
            if (uri != null) {
                callback?.onReceiveValue(arrayOf(uri))
            } else {
                callback?.onReceiveValue(null)
            }
        }

        fileChooserFallbackLauncher = registerForActivityResult(
            ActivityResultContracts.StartActivityForResult()
        ) { result ->
            val callback = pendingFilePathCallback
            pendingFilePathCallback = null
            val uris = WebChromeClient.FileChooserParams.parseResult(result.resultCode, result.data)
            callback?.onReceiveValue(uris)
        }
    }

    private fun requestMicFromWebOrBridge() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            evaluateJs("if (typeof window.onAndroidMicPermissionResult === 'function') window.onAndroidMicPermissionResult(true);")
            return
        }
        micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
    }

    private fun requestNotifPermissionInternal() {
        if (GagehNotificationEngine.hasNotificationPermission(this)) {
            evaluateJs("if (typeof window.onAndroidNotifPermissionResult === 'function') window.onAndroidNotifPermissionResult(true);")
            notifyWebPermissionStateChanged()
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            evaluateJs("if (typeof window.onAndroidNotifPermissionResult === 'function') window.onAndroidNotifPermissionResult(false);")
            notifyWebPermissionStateChanged()
        }
    }

    private fun openAppSettings() = GagehNotificationEngine.openAppSettings(this)

    private fun openAppNotificationSettings() = GagehNotificationEngine.openAppNotificationSettings(this)

    private fun openNetworkSettings() {
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            Intent(Settings.Panel.ACTION_INTERNET_CONNECTIVITY)
        } else {
            Intent(Settings.ACTION_WIRELESS_SETTINGS)
        }
        runCatching { startActivity(intent) }.onFailure {
            runCatching { startActivity(Intent(Settings.ACTION_SETTINGS)) }
        }
    }

    private fun notifyWebPermissionStateChanged() {
        evaluateJs("if (typeof window.onAndroidPermissionChanged === 'function') window.onAndroidPermissionChanged();")
    }

    private fun evaluateJs(script: String) {
        webView?.post {
            webView?.evaluateJavascript(script, null)
        }
    }

    private fun dispatchPendingGoogleSignInResult() {
        val wv = webView ?: return
        if (pendingGoogleSignInResultJson == null) return
        wv.post {
            val json = pendingGoogleSignInResultJson ?: return@post
            pendingGoogleSignInResultJson = null
            runCatching { wv.onResume() }
            wv.evaluateJavascript(
                "if (typeof window.__onNativeGoogleSignInResult === 'function') { " +
                    "window.__onNativeGoogleSignInResult(${JSONObject.quote(json)}); }",
                null
            )
        }
    }

    private fun triggerBackgroundOtaCheck(force: Boolean) {
        lifecycleScope.launch(Dispatchers.IO) {
            runCatching {
                OtaWebUpdateManager.checkAndApplyUpdateIfDue(applicationContext, force = force)
            }
        }
    }

    private fun applyPendingOtaReloadIfSafe(fromNotificationTap: Boolean): Boolean {
        if (!OtaWebUpdateManager.hasPendingReload(this)) return false
        val session = SessionPrefs.getSession(this)
        if (!fromNotificationTap && (
                viewModel.uiState.value.isInVoiceCall ||
                    session.hasActiveTransaction ||
                    isGoogleSignInInProgress ||
                    pendingGoogleSignInResultJson != null
                )
        ) {
            return false
        }
        val wv = webView ?: return false
        OtaWebUpdateManager.clearPendingReload(this)
        isWebAppReady = false
        viewModel.setPageLoading(true)
        wv.evaluateJavascript(
            "if (typeof window.persistFullAppState === 'function') window.persistFullAppState();"
        ) {
            wv.loadUrl(START_URL)
        }
        return true
    }

    private fun handleBackNavigation() {
        val wv = webView
        if (wv == null) {
            finish()
            return
        }
        wv.evaluateJavascript(
            "(function(){ return (typeof window.handleAndroidBackPress === 'function') ? window.handleAndroidBackPress() : false; })()"
        ) { result ->
            if (result == "true") return@evaluateJavascript
            if (wv.canGoBack()) {
                wv.goBack()
            } else {
                wv.evaluateJavascript(
                    "(function(){ var l = document.getElementById('view-landing'); return l ? !l.classList.contains('hidden') : true; })()"
                ) { onLanding ->
                    if (onLanding == "true") {
                        finish()
                    } else {
                        moveTaskToBack(true)
                    }
                }
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createConfiguredWebView(): WebView {
        val assetLoader = WebViewAssetLoader.Builder()
            .setDomain(APP_ASSETS_HOST)
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()

        return WebView(this).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(AndroidColor.parseColor("#022C22"))

            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = true
                setGeolocationEnabled(true)
                mediaPlaybackRequiresUserGesture = false
                allowFileAccess = false
                allowContentAccess = true
                setSupportMultipleWindows(true)
                javaScriptCanOpenWindowsAutomatically = true
                cacheMode = WebSettings.LOAD_DEFAULT
                mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                useWideViewPort = true
                loadWithOverviewMode = true
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                runCatching { setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_BOUND, true) }
            }

            addJavascriptInterface(webAppBridge, "AndroidBridge")

            webViewClient = object : WebViewClient() {
                override fun onRenderProcessGone(
                    view: WebView?,
                    detail: RenderProcessGoneDetail?
                ): Boolean {
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        isWebAppReady = false
                        val deadView = webView
                        if (deadView != null) {
                            runCatching {
                                (deadView.parent as? ViewGroup)?.removeView(deadView)
                                deadView.destroy()
                            }
                        }
                        val now = System.currentTimeMillis()
                        val rapidCrash = (now - lastRenderCrashMs) < 8_000L
                        lastRenderCrashMs = now
                        if (rapidCrash) {
                            webView = null
                            activeWebViewState = null
                            viewModel.setPageLoading(false)
                            viewModel.showPopup(
                                NativePopupState.LoadError(
                                    "Memori perangkat penuh saat memuat tampilan. Tutup aplikasi lain lalu tekan Muat Ulang."
                                )
                            )
                            return@runOnUiThread
                        }
                        val recovered = runCatching { createConfiguredWebView() }.getOrNull()
                        webView = recovered
                        activeWebViewState = recovered
                        if (recovered == null) {
                            viewModel.setPageLoading(false)
                            viewModel.showPopup(
                                NativePopupState.LoadError(
                                    "Memori perangkat penuh. Silakan muat ulang halaman aplikasi."
                                )
                            )
                        }
                    }
                    return true
                }

                override fun shouldInterceptRequest(
                    view: WebView?,
                    request: WebResourceRequest?
                ): WebResourceResponse? {
                    val uri = request?.url ?: return null
                    if (uri.host == APP_ASSETS_HOST) {
                        val otaResp = OtaWebUpdateManager.interceptWebAsset(this@MainActivity, uri.path)
                        if (otaResp != null) {
                            return otaResp
                        }
                        return assetLoader.shouldInterceptRequest(uri)
                    }
                    return null
                }

                override fun shouldOverrideUrlLoading(
                    view: WebView?,
                    request: WebResourceRequest?
                ): Boolean {
                    if (request?.isForMainFrame == false) {
                        return false
                    }
                    val uri = request?.url ?: return false
                    if (uri.host == APP_ASSETS_HOST) {
                        return false
                    }
                    openExternalUri(uri)
                    return true
                }

                override fun onReceivedError(
                    view: WebView?,
                    request: WebResourceRequest?,
                    error: WebResourceError?
                ) {
                    super.onReceivedError(view, request, error)
                    if (request?.isForMainFrame == true) {
                        viewModel.setPageLoading(false)
                        if (!isNetworkOnline()) {
                            viewModel.showPopup(NativePopupState.NoInternet)
                        } else {
                            viewModel.showPopup(
                                NativePopupState.LoadError(
                                    message = error?.description?.toString()?.takeIf { it.isNotBlank() }
                                        ?: "Gagal memuat halaman aplikasi. Periksa koneksi internet Anda lalu coba lagi."
                                )
                            )
                        }
                    }
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    viewModel.setPageLoading(false)
                    notifyWebPermissionStateChanged()
                    dispatchPendingOrderOpen()
                    dispatchPendingDeepLink()
                }
            }

            webChromeClient = object : WebChromeClient() {
                override fun onPermissionRequest(request: PermissionRequest?) {
                    if (request == null) return
                    runOnUiThread {
                        val audioRequested = request.resources.contains(PermissionRequest.RESOURCE_AUDIO_CAPTURE)
                        if (!audioRequested) {
                            request.deny()
                            return@runOnUiThread
                        }

                        val hasMic = ContextCompat.checkSelfPermission(
                            this@MainActivity,
                            Manifest.permission.RECORD_AUDIO
                        ) == PackageManager.PERMISSION_GRANTED

                        if (hasMic) {
                            request.grant(arrayOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE))
                        } else {
                            pendingWebPermissionRequest?.deny()
                            pendingWebPermissionRequest = request
                            micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                        }
                    }
                }

                override fun onPermissionRequestCanceled(request: PermissionRequest?) {
                    if (pendingWebPermissionRequest == request) {
                        pendingWebPermissionRequest = null
                    }
                }

                override fun onGeolocationPermissionsShowPrompt(
                    origin: String?,
                    callback: GeolocationPermissions.Callback?
                ) {
                    if (origin == null || callback == null) return
                    val hasLoc = ContextCompat.checkSelfPermission(
                        this@MainActivity,
                        Manifest.permission.ACCESS_FINE_LOCATION
                    ) == PackageManager.PERMISSION_GRANTED || ContextCompat.checkSelfPermission(
                        this@MainActivity,
                        Manifest.permission.ACCESS_COARSE_LOCATION
                    ) == PackageManager.PERMISSION_GRANTED

                    if (hasLoc) {
                        callback.invoke(origin, true, false)
                    } else {
                        pendingGeoOrigin = origin
                        pendingGeoCallback = callback
                        locationPermissionLauncher.launch(
                            arrayOf(
                                Manifest.permission.ACCESS_FINE_LOCATION,
                                Manifest.permission.ACCESS_COARSE_LOCATION
                            )
                        )
                    }
                }

                override fun onJsAlert(
                    view: WebView?,
                    url: String?,
                    message: String?,
                    result: JsResult?
                ): Boolean {
                    pendingJsResult?.cancel()
                    pendingJsResult = result
                    viewModel.showPopup(
                        NativePopupState.WebAlert(
                            title = "Informasi",
                            message = message.orEmpty(),
                            isConfirm = false
                        )
                    )
                    return true
                }

                override fun onJsConfirm(
                    view: WebView?,
                    url: String?,
                    message: String?,
                    result: JsResult?
                ): Boolean {
                    pendingJsResult?.cancel()
                    pendingJsResult = result
                    viewModel.showPopup(
                        NativePopupState.WebAlert(
                            title = "Konfirmasi",
                            message = message.orEmpty(),
                            isConfirm = true
                        )
                    )
                    return true
                }

                override fun onShowFileChooser(
                    webView: WebView?,
                    filePathCallback: ValueCallback<Array<Uri>>?,
                    fileChooserParams: FileChooserParams?
                ): Boolean {
                    pendingFilePathCallback?.onReceiveValue(null)
                    pendingFilePathCallback = filePathCallback

                    val wantsImageOnly = fileChooserParams?.acceptTypes?.any {
                        it.contains("image", ignoreCase = true)
                    } == true

                    return try {
                        if (wantsImageOnly) {
                            try {
                                photoPickerLauncher.launch(
                                    PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                                )
                            } catch (_: ActivityNotFoundException) {
                                val fallbackIntent = Intent(Intent.ACTION_GET_CONTENT).apply {
                                    addCategory(Intent.CATEGORY_OPENABLE)
                                    type = "image/*"
                                }
                                fileChooserFallbackLauncher.launch(fallbackIntent)
                            }
                        } else {
                            val intent = fileChooserParams?.createIntent()
                                ?: Intent(Intent.ACTION_GET_CONTENT).apply {
                                    addCategory(Intent.CATEGORY_OPENABLE)
                                    type = "*/*"
                                }
                            fileChooserFallbackLauncher.launch(intent)
                        }
                        true
                    } catch (_: ActivityNotFoundException) {
                        pendingFilePathCallback?.onReceiveValue(null)
                        pendingFilePathCallback = null
                        viewModel.showPopup(
                            NativePopupState.LoadError("Pemilih file/galeri tidak tersedia di perangkat ini.")
                        )
                        false
                    }
                }

                override fun onCreateWindow(
                    view: WebView?,
                    isDialog: Boolean,
                    isUserGesture: Boolean,
                    resultMsg: Message?
                ): Boolean {
                    val href = view?.hitTestResult?.extra
                    if (!href.isNullOrBlank()) {
                        runCatching { openExternalUri(Uri.parse(href)) }
                        return false
                    }
                    val transport = resultMsg?.obj as? WebView.WebViewTransport ?: return false
                    val tempWebView = runCatching { WebView(this@MainActivity) }.getOrNull() ?: return false
                    tempWebView.webViewClient = object : WebViewClient() {
                        override fun shouldOverrideUrlLoading(
                            v: WebView?,
                            req: WebResourceRequest?
                        ): Boolean {
                            req?.url?.let { openExternalUri(it) }
                            tempWebView.post { runCatching { tempWebView.destroy() } }
                            return true
                        }
                    }
                    transport.webView = tempWebView
                    resultMsg.sendToTarget()
                    return true
                }
            }

            setDownloadListener { url, _, contentDisposition, mimeType, _ ->
                val rawUrl = url?.trim().orEmpty()
                if (rawUrl.startsWith("data:image/", ignoreCase = true)) {
                    val fileName = URLUtil.guessFileName(rawUrl, contentDisposition, mimeType)
                        .ifBlank { "QRIS-Gageh-Surian-${System.currentTimeMillis()}.png" }
                    lifecycleScope.launch(Dispatchers.IO) {
                        val saved = webAppBridge.saveBase64ImageToGallery(rawUrl, fileName)
                        runOnUiThread {
                            Toast.makeText(
                                this@MainActivity,
                                if (saved) "QRIS tersimpan ke Galeri (Pictures/GagehSurian)."
                                else "Gagal menyimpan QRIS ke Galeri.",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                } else if (rawUrl.startsWith("https://", ignoreCase = true) &&
                    (mimeType?.startsWith("image/", ignoreCase = true) == true ||
                        rawUrl.contains("qris", ignoreCase = true) ||
                        rawUrl.endsWith(".png", ignoreCase = true) ||
                        rawUrl.endsWith(".jpg", ignoreCase = true))
                ) {
                    val fileName = URLUtil.guessFileName(rawUrl, contentDisposition, mimeType)
                        .ifBlank { "QRIS-Gageh-Surian-${System.currentTimeMillis()}.png" }
                    lifecycleScope.launch(Dispatchers.IO) {
                        val saved = runCatching {
                            val bytes = java.net.URL(rawUrl).openStream().use { it.readBytes() }
                            val b64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
                            val prefix = if (fileName.lowercase().endsWith(".jpg") || fileName.lowercase().endsWith(".jpeg")) {
                                "data:image/jpeg;base64,"
                            } else {
                                "data:image/png;base64,"
                            }
                            webAppBridge.saveBase64ImageToGallery(prefix + b64, fileName)
                        }.getOrDefault(false)
                        runOnUiThread {
                            if (saved) {
                                Toast.makeText(
                                    this@MainActivity,
                                    "Gambar tersimpan ke Galeri (Pictures/GagehSurian).",
                                    Toast.LENGTH_SHORT
                                ).show()
                            } else {
                                openExternalUri(Uri.parse(rawUrl))
                            }
                        }
                    }
                } else if (rawUrl.isNotBlank()) {
                    runCatching { openExternalUri(Uri.parse(rawUrl)) }
                }
            }

            loadUrl(START_URL)
        }
    }

    private fun openExternalUri(uri: Uri) {
        val intent = Intent(Intent.ACTION_VIEW, uri).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { startActivity(intent) }
    }
}

@Composable
private fun GagehSurianShell(
    uiState: AppUiState,
    webView: WebView?,
    onOpenSettings: (Boolean) -> Unit,
    onOpenNetworkSettings: () -> Unit,
    onRetryInternet: () -> Unit,
    onRetryLoad: () -> Unit,
    onWebAlertConfirm: () -> Unit,
    onWebAlertCancel: () -> Unit,
    onDismissPopup: () -> Unit
) {
    Scaffold(
        modifier = Modifier
            .fillMaxSize()
            .background(Emerald950),
        containerColor = Emerald950,
        contentWindowInsets = WindowInsets.systemBars.union(WindowInsets.displayCutout)
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .imePadding()
        ) {
            if (uiState.isPageLoading) {
                LinearProgressIndicator(
                    color = Amber400,
                    trackColor = Emerald600.copy(alpha = 0.25f),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(3.dp)
                )
            }

            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
            ) {
                if (webView != null) {
                    key(webView) {
                        AndroidView(
                            factory = {
                                (webView.parent as? ViewGroup)?.removeView(webView)
                                webView
                            },
                            update = { view ->
                                view.keepScreenOn = uiState.isInVoiceCall
                            },
                            modifier = Modifier
                                .fillMaxSize()
                                .testTag("gageh_surian_webview")
                        )
                    }
                }
            }
        }

        when (val popup = uiState.activePopup) {
            is NativePopupState.PermissionDenied -> {
                AlertDialog(
                    onDismissRequest = onDismissPopup,
                    modifier = Modifier.testTag("native_popup_dialog"),
                    containerColor = Color.White,
                    shape = RoundedCornerShape(24.dp),
                    icon = {
                        Icon(
                            imageVector = Icons.Filled.ErrorOutline,
                            contentDescription = popup.title,
                            tint = Color(0xFFE11D48),
                            modifier = Modifier.size(32.dp)
                        )
                    },
                    title = {
                        Text(
                            text = popup.title,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.ExtraBold,
                            color = Slate900
                        )
                    },
                    text = {
                        Text(
                            text = popup.message,
                            style = MaterialTheme.typography.bodyMedium,
                            color = Color(0xFF475569),
                            lineHeight = 20.sp
                        )
                    },
                    confirmButton = {
                        Button(
                            onClick = { onOpenSettings(popup.openNotificationSettings) },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = Emerald600,
                                contentColor = Color.White
                            ),
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .testTag("popup_confirm_button")
                        ) {
                            Text(
                                text = stringResource(R.string.permission_settings_button),
                                fontWeight = FontWeight.Bold
                            )
                        }
                    },
                    dismissButton = {
                        TextButton(
                            onClick = onDismissPopup,
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .testTag("popup_dismiss_button")
                        ) {
                            Text(
                                text = stringResource(R.string.popup_close_button),
                                color = Color(0xFF64748B),
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }
                )
            }

            is NativePopupState.NoInternet -> {
                AlertDialog(
                    onDismissRequest = onRetryInternet,
                    modifier = Modifier.testTag("native_popup_dialog"),
                    containerColor = Color.White,
                    shape = RoundedCornerShape(24.dp),
                    icon = {
                        Icon(
                            imageVector = Icons.Filled.WifiOff,
                            contentDescription = stringResource(R.string.no_internet_title),
                            tint = Color(0xFFE11D48),
                            modifier = Modifier.size(34.dp)
                        )
                    },
                    title = {
                        Text(
                            text = stringResource(R.string.no_internet_title),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.ExtraBold,
                            color = Slate900
                        )
                    },
                    text = {
                        Text(
                            text = stringResource(R.string.no_internet_desc),
                            style = MaterialTheme.typography.bodyMedium,
                            color = Color(0xFF475569),
                            lineHeight = 20.sp
                        )
                    },
                    confirmButton = {
                        Button(
                            onClick = onOpenNetworkSettings,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = Emerald600,
                                contentColor = Color.White
                            ),
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .testTag("popup_confirm_button")
                        ) {
                            Text(
                                text = stringResource(R.string.check_network_button),
                                fontWeight = FontWeight.Bold
                            )
                        }
                    },
                    dismissButton = {
                        TextButton(
                            onClick = onRetryInternet,
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .testTag("popup_dismiss_button")
                        ) {
                            Text(
                                text = stringResource(R.string.retry_check_button),
                                color = Emerald600,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                )
            }

            is NativePopupState.LoadError -> {
                AlertDialog(
                    onDismissRequest = onDismissPopup,
                    modifier = Modifier.testTag("native_popup_dialog"),
                    containerColor = Color.White,
                    shape = RoundedCornerShape(24.dp),
                    icon = {
                        Icon(
                            imageVector = Icons.Filled.ErrorOutline,
                            contentDescription = stringResource(R.string.load_error_title),
                            tint = Color(0xFFE11D48),
                            modifier = Modifier.size(32.dp)
                        )
                    },
                    title = {
                        Text(
                            text = stringResource(R.string.load_error_title),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.ExtraBold,
                            color = Slate900
                        )
                    },
                    text = {
                        Text(
                            text = popup.message,
                            style = MaterialTheme.typography.bodyMedium,
                            color = Color(0xFF475569),
                            lineHeight = 20.sp
                        )
                    },
                    confirmButton = {
                        Button(
                            onClick = onRetryLoad,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = Emerald600,
                                contentColor = Color.White
                            ),
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .testTag("popup_confirm_button")
                        ) {
                            Text(
                                text = stringResource(R.string.popup_retry_button),
                                fontWeight = FontWeight.Bold
                            )
                        }
                    },
                    dismissButton = {
                        TextButton(
                            onClick = onDismissPopup,
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .testTag("popup_dismiss_button")
                        ) {
                            Text(
                                text = stringResource(R.string.popup_close_button),
                                color = Color(0xFF64748B),
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }
                )
            }

            is NativePopupState.WebAlert -> {
                AlertDialog(
                    onDismissRequest = onWebAlertCancel,
                    modifier = Modifier.testTag("native_popup_dialog"),
                    containerColor = Color.White,
                    shape = RoundedCornerShape(24.dp),
                    icon = {
                        Icon(
                            imageVector = Icons.Filled.Info,
                            contentDescription = popup.title,
                            tint = Emerald600,
                            modifier = Modifier.size(30.dp)
                        )
                    },
                    title = {
                        Text(
                            text = popup.title,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.ExtraBold,
                            color = Slate900
                        )
                    },
                    text = {
                        Text(
                            text = popup.message,
                            style = MaterialTheme.typography.bodyMedium,
                            color = Color(0xFF475569),
                            lineHeight = 20.sp
                        )
                    },
                    confirmButton = {
                        Button(
                            onClick = onWebAlertConfirm,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = Emerald600,
                                contentColor = Color.White
                            ),
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .testTag("popup_confirm_button")
                        ) {
                            Text(
                                text = if (popup.isConfirm) "Ya, Lanjutkan" else "Mengerti",
                                fontWeight = FontWeight.Bold
                            )
                        }
                    },
                    dismissButton = {
                        if (popup.isConfirm) {
                            TextButton(
                                onClick = onWebAlertCancel,
                                modifier = Modifier
                                    .minimumInteractiveComponentSize()
                                    .testTag("popup_dismiss_button")
                            ) {
                                Text(
                                    text = "Batal",
                                    color = Color(0xFF64748B),
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                        }
                    }
                )
            }

            null -> Unit
        }
    }
}
