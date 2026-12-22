package com.example

import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import android.webkit.WebResourceResponse
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

data class OtaProgressEvent(
    val percent: Int,
    val stage: String,
    val detail: String,
    val done: Boolean = false,
    val updated: Boolean = false,
    val error: String = "",
    val newVersion: String = ""
)

object OtaWebUpdateManager {
    private const val PREF_NAME = "gageh_web_ota_prefs"
    private const val KEY_BASE_VERSION_CODE = "base_version_code"
    private const val KEY_BASE_UPDATE_TIME = "base_update_time"
    private const val KEY_BUNDLED_SHA = "bundled_index_sha"
    private const val KEY_INSTALLED_SHA = "installed_index_sha"
    private const val KEY_INSTALLED_VERSION = "installed_version_label"
    private const val KEY_INSTALLED_AT_MS = "installed_at_ms"
    private const val KEY_PENDING_RELOAD = "pending_reload"
    private const val KEY_LAST_CHECK_MS = "last_check_ms"
    private const val KEY_ETAG = "remote_etag"
    private const val KEY_LAST_MODIFIED = "remote_last_modified"
    private const val KEY_REMOTE_HTML_URL = "remote_html_url"
    private const val KEY_REMOTE_MANIFEST_URL = "remote_manifest_url"
    private const val KEY_REMOTE_CONFIG_VERSION = "remote_config_version"
    private const val KEY_REMOTE_CONFIG_UPDATED_AT = "remote_config_updated_at"
    private const val KEY_CUSTOM_TITLE = "remote_custom_title"
    private const val KEY_CUSTOM_MESSAGE = "remote_custom_message"

    private const val DEFAULT_GITHUB_HTML_URL =
        "https://raw.githubusercontent.com/Tota252/RTDB-mode-Gageh-Surian/main/app/src/main/assets/www/index.html"
    private const val DEFAULT_GITHUB_MANIFEST_URL =
        "https://raw.githubusercontent.com/Tota252/RTDB-mode-Gageh-Surian/main/app/src/main/assets/www/ota-manifest.json"
    private val LEGACY_OTA_REPO_REGEX = Regex("(?:Gageh-Surian-Beta|Update-aplikasi-gageh)", RegexOption.IGNORE_CASE)
    private const val DEFAULT_CHECK_INTERVAL_MS = 3 * 60_000L
    private const val MIN_VALID_HTML_BYTES = 40_000

    private val otaMutex = Mutex()
    private val fileSwapLock = Any()

    @Volatile
    private var baselineVerifiedThisProcess = false

    @Volatile
    private var onUpdateInstalledListener: ((String, String) -> Unit)? = null

    @Volatile
    private var onProgressListener: ((OtaProgressEvent) -> Unit)? = null

    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(7, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .callTimeout(22, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    private fun liveDir(context: Context): File =
        File(context.applicationContext.filesDir, "web_ota/live")

    private fun stagingDir(context: Context): File =
        File(context.applicationContext.filesDir, "web_ota/staging")

    private fun liveIndexFile(context: Context): File =
        File(liveDir(context), "index.html")

    fun setOnUpdateInstalledListener(listener: ((versionLabel: String, sha256: String) -> Unit)?) {
        onUpdateInstalledListener = listener
    }

    fun setOnProgressListener(listener: ((OtaProgressEvent) -> Unit)?) {
        onProgressListener = listener
    }

    private fun emitProgress(
        callback: ((OtaProgressEvent) -> Unit)?,
        percent: Int,
        stage: String,
        detail: String,
        done: Boolean = false,
        updated: Boolean = false,
        error: String = "",
        newVersion: String = ""
    ) {
        val evt = OtaProgressEvent(percent.coerceIn(0, 100), stage, detail, done, updated, error, newVersion)
        runCatching { callback?.invoke(evt) }
        runCatching { onProgressListener?.invoke(evt) }
    }

    fun hasPendingReload(context: Context): Boolean {
        ensureBaselineInitialized(context)
        return prefs(context).getBoolean(KEY_PENDING_RELOAD, false) && isLiveBundleReady(context)
    }

    fun clearPendingReload(context: Context) {
        prefs(context).edit().putBoolean(KEY_PENDING_RELOAD, false).apply()
    }

    fun isLiveBundleReady(context: Context): Boolean {
        val f = liveIndexFile(context)
        return f.exists() && f.isFile && f.length() >= MIN_VALID_HTML_BYTES
    }

    fun getStatusJson(context: Context): String {
        val appCtx = context.applicationContext
        ensureBaselineInitialized(appCtx)
        val p = prefs(appCtx)
        val liveReady = isLiveBundleReady(appCtx)
        return JSONObject().apply {
            put("activeSource", if (liveReady) "ota" else "bundled")
            put("versionLabel", p.getString(KEY_INSTALLED_VERSION, BuildConfig.VERSION_NAME).orEmpty())
            put("installedSha", p.getString(KEY_INSTALLED_SHA, "").orEmpty())
            put("bundledSha", p.getString(KEY_BUNDLED_SHA, "").orEmpty())
            put("installedAtMs", p.getLong(KEY_INSTALLED_AT_MS, 0L))
            put("pendingReload", p.getBoolean(KEY_PENDING_RELOAD, false))
            put("lastCheckedMs", p.getLong(KEY_LAST_CHECK_MS, 0L))
            put("remoteHtmlUrl", p.getString(KEY_REMOTE_HTML_URL, DEFAULT_GITHUB_HTML_URL).orEmpty())
            put("remoteManifestUrl", p.getString(KEY_REMOTE_MANIFEST_URL, DEFAULT_GITHUB_MANIFEST_URL).orEmpty())
        }.toString()
    }

    fun interceptWebAsset(context: Context, rawPath: String?): WebResourceResponse? {
        val path = rawPath?.trim().orEmpty()
        if (!path.startsWith("/assets/www/")) return null
        val appCtx = context.applicationContext
        ensureBaselineInitialized(appCtx)
        if (!isLiveBundleReady(appCtx)) return null

        val relPath = path.removePrefix("/assets/www/").trimStart('/')
        if (relPath.isBlank() || relPath.contains("..") || relPath.contains('\\')) return null

        synchronized(fileSwapLock) {
            val targetFile = File(liveDir(appCtx), relPath)
            val liveCanonical = runCatching { liveDir(appCtx).canonicalPath }.getOrNull() ?: return null
            val targetCanonical = runCatching { targetFile.canonicalPath }.getOrNull() ?: return null
            if (!targetCanonical.startsWith(liveCanonical)) return null
            if (!targetFile.exists() || !targetFile.isFile || targetFile.length() <= 0L) return null
            if (relPath == "index.html" && targetFile.length() < MIN_VALID_HTML_BYTES) return null

            val mimeType = guessMimeType(relPath)
            val encoding = if (mimeType.startsWith("text/") || mimeType.contains("javascript") || mimeType.contains("json")) {
                "UTF-8"
            } else {
                null
            }
            val headers = mapOf(
                "Cache-Control" to "no-store, no-cache, must-revalidate",
                "Pragma" to "no-cache"
            )
            return runCatching {
                WebResourceResponse(
                    mimeType,
                    encoding,
                    200,
                    "OK",
                    headers,
                    FileInputStream(targetFile)
                )
            }.getOrNull()
        }
    }

    fun onRemoteConfigHint(
        context: Context,
        htmlUrl: String = "",
        manifestUrl: String = "",
        otaVersion: String = "",
        otaUpdatedAt: Long = 0L,
        customTitle: String = "",
        customMessage: String = ""
    ): Boolean {
        val appCtx = context.applicationContext
        ensureBaselineInitialized(appCtx)
        val p = prefs(appCtx)
        val prevVer = p.getString(KEY_REMOTE_CONFIG_VERSION, "").orEmpty()
        val prevUpd = p.getLong(KEY_REMOTE_CONFIG_UPDATED_AT, 0L)
        val rawHtmlUrl = htmlUrl.trim()
        val rawManifestUrl = manifestUrl.trim()
        val cleanHtmlUrl = if (rawHtmlUrl.isNotBlank() && LEGACY_OTA_REPO_REGEX.containsMatchIn(rawHtmlUrl)) {
            DEFAULT_GITHUB_HTML_URL
        } else {
            rawHtmlUrl
        }
        val cleanManifestUrl = if (rawManifestUrl.isNotBlank() && LEGACY_OTA_REPO_REGEX.containsMatchIn(rawManifestUrl)) {
            DEFAULT_GITHUB_MANIFEST_URL
        } else {
            rawManifestUrl
        }
        val cleanVer = otaVersion.trim()

        val storedHtmlUrl = p.getString(KEY_REMOTE_HTML_URL, "").orEmpty()
        val storedManifestUrl = p.getString(KEY_REMOTE_MANIFEST_URL, "").orEmpty()
        val storedIsLegacy = LEGACY_OTA_REPO_REGEX.containsMatchIn(storedHtmlUrl) ||
            LEGACY_OTA_REPO_REGEX.containsMatchIn(storedManifestUrl)

        val changed = storedIsLegacy ||
            (cleanHtmlUrl.isNotBlank() && cleanHtmlUrl != storedHtmlUrl) ||
            (cleanManifestUrl.isNotBlank() && cleanManifestUrl != storedManifestUrl) ||
            (cleanVer.isNotBlank() && cleanVer != prevVer) ||
            (otaUpdatedAt > 0L && otaUpdatedAt != prevUpd)

        p.edit().apply {
            if (cleanHtmlUrl.isNotBlank()) putString(KEY_REMOTE_HTML_URL, cleanHtmlUrl)
            else if (storedIsLegacy) putString(KEY_REMOTE_HTML_URL, DEFAULT_GITHUB_HTML_URL)
            if (cleanManifestUrl.isNotBlank()) putString(KEY_REMOTE_MANIFEST_URL, cleanManifestUrl)
            else if (storedIsLegacy) putString(KEY_REMOTE_MANIFEST_URL, DEFAULT_GITHUB_MANIFEST_URL)
            if (cleanVer.isNotBlank()) putString(KEY_REMOTE_CONFIG_VERSION, cleanVer)
            if (otaUpdatedAt > 0L) putLong(KEY_REMOTE_CONFIG_UPDATED_AT, otaUpdatedAt)
            if (customTitle.isNotBlank()) putString(KEY_CUSTOM_TITLE, customTitle.trim())
            if (customMessage.isNotBlank()) putString(KEY_CUSTOM_MESSAGE, customMessage.trim())
            if (changed) {
                remove(KEY_ETAG)
                remove(KEY_LAST_MODIFIED)
                putLong(KEY_LAST_CHECK_MS, 0L)
            }
        }.apply()

        return changed
    }

    suspend fun checkAndApplyUpdateIfDue(
        context: Context,
        force: Boolean = false,
        checkIntervalMs: Long = DEFAULT_CHECK_INTERVAL_MS,
        onProgress: ((OtaProgressEvent) -> Unit)? = null
    ): Boolean {
        val appCtx = context.applicationContext
        return otaMutex.withLock {
            ensureBaselineInitialized(appCtx)
            val p = prefs(appCtx)
            val nowMs = System.currentTimeMillis()
            val lastCheckMs = p.getLong(KEY_LAST_CHECK_MS, 0L)
            if (!force && lastCheckMs > 0L && (nowMs - lastCheckMs) < checkIntervalMs) {
                return@withLock false
            }
            p.edit().putLong(KEY_LAST_CHECK_MS, nowMs).apply()

            if (force) {
                emitProgress(onProgress, 8, "checking", "Memeriksa pembaruan sistem dari server resmi...")
            }

            var htmlUrl = p.getString(KEY_REMOTE_HTML_URL, DEFAULT_GITHUB_HTML_URL)
                ?.trim().orEmpty().ifBlank { DEFAULT_GITHUB_HTML_URL }
            var manifestUrl = p.getString(KEY_REMOTE_MANIFEST_URL, DEFAULT_GITHUB_MANIFEST_URL)
                ?.trim().orEmpty().ifBlank { DEFAULT_GITHUB_MANIFEST_URL }
            if (LEGACY_OTA_REPO_REGEX.containsMatchIn(htmlUrl) || LEGACY_OTA_REPO_REGEX.containsMatchIn(manifestUrl)) {
                htmlUrl = DEFAULT_GITHUB_HTML_URL
                manifestUrl = DEFAULT_GITHUB_MANIFEST_URL
                p.edit()
                    .putString(KEY_REMOTE_HTML_URL, DEFAULT_GITHUB_HTML_URL)
                    .putString(KEY_REMOTE_MANIFEST_URL, DEFAULT_GITHUB_MANIFEST_URL)
                    .remove(KEY_ETAG)
                    .remove(KEY_LAST_MODIFIED)
                    .apply()
            }
            var versionLabel = p.getString(KEY_REMOTE_CONFIG_VERSION, "").orEmpty().trim()
            var customTitle = p.getString(KEY_CUSTOM_TITLE, "").orEmpty().trim()
            var customMessage = p.getString(KEY_CUSTOM_MESSAGE, "").orEmpty().trim()
            val companionAssets = linkedMapOf<String, String>()

            val manifestJson = fetchOptionalManifest(
                if (force) appendCacheBust(manifestUrl, nowMs) else manifestUrl
            )
            val hasExplicitRemoteConfig = p.getString(KEY_REMOTE_CONFIG_VERSION, "").orEmpty().isNotBlank() ||
                p.getLong(KEY_REMOTE_CONFIG_UPDATED_AT, 0L) > 0L
            if (manifestJson == null && !hasExplicitRemoteConfig) {
                if (force) {
                    emitProgress(
                        onProgress, 100, "error",
                        "Gagal memeriksa pembaruan. Gunakan tombol www.gagehsurian.my.id di bawah.",
                        done = true, updated = false, error = "manifest_unreachable"
                    )
                }
                return@withLock false
            }
            if (manifestJson != null) {
                val minNativeCode = manifestJson.optInt("minNativeVersionCode", 0)
                if (minNativeCode > BuildConfig.VERSION_CODE) {
                    if (force) {
                        emitProgress(
                            onProgress, 100, "native_required",
                            "Pembaruan membutuhkan APK terbaru dari www.gagehsurian.my.id.",
                            done = true, updated = false, error = "native_update_required"
                        )
                    }
                    return@withLock false
                }
                val manifestHtml = manifestJson.optString("htmlUrl").trim()
                if (manifestHtml.startsWith("https://") && !LEGACY_OTA_REPO_REGEX.containsMatchIn(manifestHtml)) {
                    htmlUrl = manifestHtml
                }
                val manifestVer = manifestJson.optString("version").trim()
                val installedVer = if (isLiveBundleReady(appCtx)) {
                    p.getString(KEY_INSTALLED_VERSION, "").orEmpty().trim()
                } else {
                    ""
                }
                val bundledManifestVer = runCatching {
                    val raw = appCtx.assets.open("www/ota-manifest.json").bufferedReader().use { it.readText() }
                    JSONObject(raw).optString("version").trim()
                }.getOrDefault("")
                val activeBaseVer = installedVer.ifBlank { bundledManifestVer.ifBlank { BuildConfig.VERSION_NAME } }
                if (manifestVer.isNotBlank() && activeBaseVer.isNotBlank() && compareOtaVersion(manifestVer, activeBaseVer) <= 0) {
                    if (force) {
                        emitProgress(
                            onProgress, 100, "up_to_date",
                            "Sistem sudah berada di versi terbaru ($activeBaseVer).",
                            done = true, updated = false, newVersion = activeBaseVer
                        )
                    }
                    return@withLock false
                }
                if (manifestVer.isNotBlank()) {
                    versionLabel = manifestVer
                }
                val manifestTitle = manifestJson.optString("title").trim()
                if (manifestTitle.isNotBlank()) {
                    customTitle = manifestTitle
                }
                val manifestMsg = manifestJson.optString("message").trim()
                if (manifestMsg.isNotBlank()) {
                    customMessage = manifestMsg
                }
                val assetsObj = manifestJson.optJSONObject("assets")
                if (assetsObj != null) {
                    val keys = assetsObj.keys()
                    while (keys.hasNext()) {
                        val rel = keys.next().trim().trimStart('/')
                        val assetUrl = assetsObj.optString(rel).trim()
                        if (rel.isNotBlank() && !rel.contains("..") && assetUrl.startsWith("https://")) {
                            companionAssets[rel] = assetUrl
                        }
                    }
                }
            }

            if (force) {
                emitProgress(
                    onProgress, 18, "downloading",
                    "Mengunduh paket pembaruan ${versionLabel.ifBlank { "terbaru" }}..."
                )
            }

            val bundledSha = p.getString(KEY_BUNDLED_SHA, "").orEmpty()
            val installedSha = if (isLiveBundleReady(appCtx)) {
                p.getString(KEY_INSTALLED_SHA, "").orEmpty()
            } else {
                ""
            }
            val currentActiveSha = installedSha.ifBlank { bundledSha }

            val fetchHtmlUrl = if (force) appendCacheBust(htmlUrl, nowMs) else htmlUrl
            val reqBuilder = Request.Builder()
                .url(fetchHtmlUrl)
                .header("Accept", "text/html,application/xhtml+xml,*/*")
                .header("Cache-Control", "no-cache")
            if (!force) {
                p.getString(KEY_ETAG, "")?.takeIf { it.isNotBlank() }?.let { etag ->
                    reqBuilder.header("If-None-Match", etag)
                }
                p.getString(KEY_LAST_MODIFIED, "")?.takeIf { it.isNotBlank() }?.let { lm ->
                    reqBuilder.header("If-Modified-Since", lm)
                }
            }

            val htmlBytes: ByteArray
            val respEtag: String
            val respLastMod: String
            try {
                httpClient.newCall(reqBuilder.get().build()).execute().use { resp ->
                    if (resp.code == 304) {
                        if (force) {
                            emitProgress(
                                onProgress, 100, "up_to_date",
                                "Sistem aplikasi sudah versi terbaru (${versionLabel.ifBlank { BuildConfig.VERSION_NAME }}).",
                                done = true, updated = false, newVersion = versionLabel
                            )
                        }
                        return@withLock false
                    }
                    if (!resp.isSuccessful) {
                        if (force) {
                            emitProgress(
                                onProgress, 100, "error",
                                "Server mengembalikan HTTP ${resp.code}. Buka www.gagehsurian.my.id untuk update manual.",
                                done = true, updated = false, error = "http_${resp.code}"
                            )
                        }
                        return@withLock false
                    }
                    respEtag = resp.header("ETag").orEmpty().trim()
                    respLastMod = resp.header("Last-Modified").orEmpty().trim()
                    val body = resp.body ?: run {
                        if (force) {
                            emitProgress(onProgress, 100, "error", "Data unduhan kosong.", done = true, error = "empty_body")
                        }
                        return@withLock false
                    }
                    val totalBytes = body.contentLength()
                    val out = ByteArrayOutputStream(if (totalBytes > 0) totalBytes.toInt().coerceAtMost(2 * 1024 * 1024) else 524_288)
                    val buffer = ByteArray(16_384)
                    var downloaded = 0L
                    var lastEmitPct = 18
                    body.byteStream().use { input ->
                        while (true) {
                            val read = input.read(buffer)
                            if (read <= 0) break
                            out.write(buffer, 0, read)
                            downloaded += read
                            if (force) {
                                val pct = if (totalBytes > 0L) {
                                    20 + ((downloaded * 65L) / totalBytes).toInt().coerceIn(0, 65)
                                } else {
                                    (20 + (downloaded / 24_000L).toInt()).coerceAtMost(84)
                                }
                                if (pct >= lastEmitPct + 5) {
                                    lastEmitPct = pct
                                    val kb = downloaded / 1024L
                                    emitProgress(
                                        onProgress, pct, "downloading",
                                        "Mengunduh sistem aplikasi... ${kb} KB"
                                    )
                                }
                            }
                        }
                    }
                    htmlBytes = out.toByteArray()
                }
            } catch (e: Exception) {
                if (force) {
                    emitProgress(
                        onProgress, 100, "error",
                        "Koneksi gagal saat mengunduh (${e.message ?: "timeout"}). Coba lagi atau buka www.gagehsurian.my.id.",
                        done = true, updated = false, error = "network_error"
                    )
                }
                return@withLock false
            }

            if (force) {
                emitProgress(onProgress, 88, "verifying", "Memverifikasi integritas file pembaruan...")
            }

            if (!isValidAppHtml(htmlBytes)) {
                if (force) {
                    emitProgress(
                        onProgress, 100, "error",
                        "File pembaruan tidak valid. Coba buka www.gagehsurian.my.id.",
                        done = true, updated = false, error = "invalid_html"
                    )
                }
                return@withLock false
            }

            val newSha = sha256Hex(htmlBytes)
            val resolvedVerDisplay = versionLabel.ifBlank { p.getString(KEY_INSTALLED_VERSION, BuildConfig.VERSION_NAME).orEmpty() }
            if (newSha == currentActiveSha) {
                p.edit().apply {
                    if (respEtag.isNotBlank()) putString(KEY_ETAG, respEtag)
                    if (respLastMod.isNotBlank()) putString(KEY_LAST_MODIFIED, respLastMod)
                }.apply()
                if (force) {
                    emitProgress(
                        onProgress, 100, "up_to_date",
                        "Sistem sudah berada di versi terbaru ($resolvedVerDisplay).",
                        done = true, updated = false, newVersion = resolvedVerDisplay
                    )
                }
                return@withLock false
            }

            if (newSha == bundledSha) {
                synchronized(fileSwapLock) {
                    runCatching { liveDir(appCtx).deleteRecursively() }
                }
                p.edit()
                    .remove(KEY_INSTALLED_SHA)
                    .remove(KEY_INSTALLED_VERSION)
                    .putBoolean(KEY_PENDING_RELOAD, false)
                    .apply {
                        if (respEtag.isNotBlank()) putString(KEY_ETAG, respEtag)
                        if (respLastMod.isNotBlank()) putString(KEY_LAST_MODIFIED, respLastMod)
                    }
                    .apply()
                if (force) {
                    emitProgress(
                        onProgress, 100, "up_to_date",
                        "Aplikasi sudah menggunakan versi bawaan terbaru (v${BuildConfig.VERSION_NAME}).",
                        done = true, updated = false, newVersion = BuildConfig.VERSION_NAME
                    )
                }
                return@withLock false
            }

            if (force) {
                emitProgress(onProgress, 92, "installing", "Memasang sistem & aset aplikasi terbaru...")
            }

            val stgDir = stagingDir(appCtx)
            runCatching { stgDir.deleteRecursively() }
            stgDir.mkdirs()

            val stagedIndex = File(stgDir, "index.html")
            stagedIndex.writeBytes(htmlBytes)

            for ((rel, assetUrl) in companionAssets) {
                if (rel == "index.html") continue
                val assetBytes = downloadBytes(assetUrl) ?: continue
                if (assetBytes.isEmpty()) continue
                val dest = File(stgDir, rel)
                dest.parentFile?.mkdirs()
                dest.writeBytes(assetBytes)
            }

            synchronized(fileSwapLock) {
                val targetLive = liveDir(appCtx)
                targetLive.mkdirs()
                val liveIdx = File(targetLive, "index.html")
                val tmpTarget = File(targetLive, "index.html.new")
                stagedIndex.copyTo(tmpTarget, overwrite = true)
                if (liveIdx.exists()) liveIdx.delete()
                if (!tmpTarget.renameTo(liveIdx)) {
                    tmpTarget.copyTo(liveIdx, overwrite = true)
                    tmpTarget.delete()
                }
                for (rel in companionAssets.keys) {
                    if (rel == "index.html") continue
                    val src = File(stgDir, rel)
                    if (src.exists() && src.isFile) {
                        val dst = File(targetLive, rel)
                        dst.parentFile?.mkdirs()
                        src.copyTo(dst, overwrite = true)
                    }
                }
            }
            runCatching { stgDir.deleteRecursively() }

            val resolvedLabel = versionLabel.ifBlank {
                val stamp = SimpleDateFormat("dd MMM HH:mm", Locale("id", "ID")).format(Date(nowMs))
                "Update $stamp"
            }

            p.edit()
                .putString(KEY_INSTALLED_SHA, newSha)
                .putString(KEY_INSTALLED_VERSION, resolvedLabel)
                .putLong(KEY_INSTALLED_AT_MS, nowMs)
                .putBoolean(KEY_PENDING_RELOAD, true)
                .apply {
                    if (respEtag.isNotBlank()) putString(KEY_ETAG, respEtag)
                    if (respLastMod.isNotBlank()) putString(KEY_LAST_MODIFIED, respLastMod)
                }
                .apply()

            if (force) {
                emitProgress(
                    onProgress, 100, "installed",
                    "Pembaruan $resolvedLabel berhasil dipasang! Memuat ulang aplikasi...",
                    done = true, updated = true, newVersion = resolvedLabel
                )
            }

            val notifTag = "ota-installed-${newSha.take(12)}"
            if (SessionPrefs.markEventSeen(appCtx, notifTag)) {
                val title = customTitle.ifBlank { "Pembaruan Fitur Terpasang" }
                val body = customMessage.ifBlank {
                    "Pembaruan & fitur terbaru Gageh Surian ($resolvedLabel) telah diunduh dan dipasang otomatis di latar belakang. Ketuk untuk memakai versi terbaru."
                }
                val payload = JSONObject().apply {
                    put("otaVersion", resolvedLabel)
                    put("sha", newSha.take(12))
                    put("installedAt", nowMs)
                    put("title", title)
                    put("message", body)
                }.toString()
                GagehNotificationEngine.notify(
                    context = appCtx,
                    title = title,
                    body = body,
                    tag = notifTag,
                    urgent = true,
                    payloadJson = payload,
                    type = "ota"
                )
            }

            onUpdateInstalledListener?.invoke(resolvedLabel, newSha)
            true
        }
    }

    private fun ensureBaselineInitialized(context: Context) {
        val appCtx = context.applicationContext
        val p = prefs(appCtx)
        val pkgUpdateTime = getAppLastUpdateTime(appCtx)
        val savedCode = p.getInt(KEY_BASE_VERSION_CODE, -1)
        val savedTime = p.getLong(KEY_BASE_UPDATE_TIME, -1L)
        val savedBundledSha = p.getString(KEY_BUNDLED_SHA, "").orEmpty()

        val needsProcessShaVerify = !baselineVerifiedThisProcess
        var precomputedBundledSha = ""
        if (needsProcessShaVerify) {
            baselineVerifiedThisProcess = true
            val bundledBytes = runCatching {
                appCtx.assets.open("www/index.html").use { it.readBytes() }
            }.getOrNull()
            precomputedBundledSha = if (bundledBytes != null) sha256Hex(bundledBytes) else ""
        }

        val apkChanged = savedCode != BuildConfig.VERSION_CODE ||
            (pkgUpdateTime > 0L && savedTime > 0L && savedTime != pkgUpdateTime)
        val metaMissing = savedBundledSha.isBlank() || (pkgUpdateTime > 0L && savedTime <= 0L)
        if (apkChanged || (metaMissing && !isLiveBundleReady(appCtx))) {
            val newBundledSha = precomputedBundledSha.ifBlank {
                val bundledBytes = runCatching {
                    appCtx.assets.open("www/index.html").use { it.readBytes() }
                }.getOrNull()
                if (bundledBytes != null) sha256Hex(bundledBytes) else ""
            }

            synchronized(fileSwapLock) {
                runCatching { liveDir(appCtx).deleteRecursively() }
                runCatching { stagingDir(appCtx).deleteRecursively() }
            }
            p.edit()
                .putInt(KEY_BASE_VERSION_CODE, BuildConfig.VERSION_CODE)
                .putLong(KEY_BASE_UPDATE_TIME, pkgUpdateTime)
                .putString(KEY_BUNDLED_SHA, newBundledSha)
                .remove(KEY_INSTALLED_SHA)
                .remove(KEY_INSTALLED_VERSION)
                .remove(KEY_ETAG)
                .remove(KEY_LAST_MODIFIED)
                .putBoolean(KEY_PENDING_RELOAD, false)
                .apply()
        } else if (metaMissing) {
            val newBundledSha = precomputedBundledSha.ifBlank { savedBundledSha }
            p.edit()
                .putInt(KEY_BASE_VERSION_CODE, BuildConfig.VERSION_CODE)
                .putLong(KEY_BASE_UPDATE_TIME, pkgUpdateTime)
                .apply {
                    if (newBundledSha.isNotBlank()) putString(KEY_BUNDLED_SHA, newBundledSha)
                }
                .apply()
        }
    }

    private fun compareOtaVersion(a: String, b: String): Int {
        val pa = a.trim().removePrefix("v").removePrefix("V").split(".")
            .map { it.filter(Char::isDigit).toIntOrNull() ?: 0 }
        val pb = b.trim().removePrefix("v").removePrefix("V").split(".")
            .map { it.filter(Char::isDigit).toIntOrNull() ?: 0 }
        val len = maxOf(pa.size, pb.size)
        for (i in 0 until len) {
            val va = pa.getOrElse(i) { 0 }
            val vb = pb.getOrElse(i) { 0 }
            if (va != vb) return va.compareTo(vb)
        }
        return 0
    }

    private fun getAppLastUpdateTime(context: Context): Long {
        return runCatching {
            val pm = context.packageManager
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(context.packageName, 0)
            }
            info.lastUpdateTime
        }.getOrDefault(0L)
    }

    private fun appendCacheBust(url: String, nowMs: Long): String {
        val sep = if (url.contains("?")) "&" else "?"
        return "$url${sep}ota_t=$nowMs"
    }

    private fun fetchOptionalManifest(url: String): JSONObject? {
        if (!url.startsWith("https://")) return null
        return try {
            val req = Request.Builder()
                .url(url)
                .header("Accept", "application/json")
                .header("Cache-Control", "no-cache")
                .get()
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val raw = resp.body?.string().orEmpty().trim()
                if (!raw.startsWith("{")) return null
                JSONObject(raw)
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun downloadBytes(url: String): ByteArray? {
        if (!url.startsWith("https://")) return null
        return try {
            val req = Request.Builder().url(url).get().build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                resp.body?.bytes()
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun isValidAppHtml(bytes: ByteArray): Boolean {
        if (bytes.size < MIN_VALID_HTML_BYTES) return false
        val text = bytes.toString(Charsets.UTF_8)
        val lowerHead = text.take(512).lowercase()
        val lowerTail = text.takeLast(1024).lowercase()
        return lowerHead.contains("<!doctype html") &&
            lowerTail.contains("</html>") &&
            text.contains("Gageh Surian") &&
            text.contains("appState") &&
            text.contains("sendNativeFcmPush") &&
            text.contains("getNativeFcmToken")
    }

    private fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { b -> "%02x".format(b) }
    }

    private fun guessMimeType(path: String): String {
        val lower = path.lowercase()
        return when {
            lower.endsWith(".html") || lower.endsWith(".htm") -> "text/html"
            lower.endsWith(".js") || lower.endsWith(".mjs") -> "application/javascript"
            lower.endsWith(".css") -> "text/css"
            lower.endsWith(".json") -> "application/json"
            lower.endsWith(".png") -> "image/png"
            lower.endsWith(".jpg") || lower.endsWith(".jpeg") -> "image/jpeg"
            lower.endsWith(".webp") -> "image/webp"
            lower.endsWith(".svg") -> "image/svg+xml"
            else -> "application/octet-stream"
        }
    }
}
