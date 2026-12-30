package com.craftglass.mcserver.runtime

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import com.craftglass.mcserver.BuildConfig
import com.craftglass.mcserver.model.AppUpdateInfo
import com.craftglass.mcserver.model.UpdateCheckState
import com.craftglass.mcserver.model.UpdateDownloadState
import com.craftglass.mcserver.modpack.HttpHelper
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import java.io.File
import java.io.IOException
import java.util.Locale

/**
 * Persistence abstraction for [AppUpdateManager] so unit tests can run on JVM without Robolectric.
 */
interface UpdatePrefsStore {
    fun getIgnoredTag(): String?
    fun setIgnoredTag(tag: String?)
    fun getLastCheckedAtMs(): Long
    fun setLastCheckedAtMs(timestampMs: Long)
}

class SharedPrefsUpdateStore(
    private val prefs: SharedPreferences,
) : UpdatePrefsStore {
    override fun getIgnoredTag(): String? = prefs.getString(KEY_IGNORED_TAG, null)
    override fun setIgnoredTag(tag: String?) {
        prefs.edit().apply {
            if (tag.isNullOrBlank()) remove(KEY_IGNORED_TAG) else putString(KEY_IGNORED_TAG, tag.trim())
        }.apply()
    }

    override fun getLastCheckedAtMs(): Long = prefs.getLong(KEY_LAST_CHECKED_AT_MS, 0L)
    override fun setLastCheckedAtMs(timestampMs: Long) {
        prefs.edit().putLong(KEY_LAST_CHECKED_AT_MS, timestampMs).apply()
    }

    companion object {
        private const val KEY_IGNORED_TAG = "ignored_version_tag"
        private const val KEY_LAST_CHECKED_AT_MS = "last_checked_at_ms"
    }
}

class InMemoryUpdatePrefsStore : UpdatePrefsStore {
    @Volatile
    private var ignoredTag: String? = null

    @Volatile
    private var lastCheckedAtMs: Long = 0L

    override fun getIgnoredTag(): String? = ignoredTag
    override fun setIgnoredTag(tag: String?) {
        ignoredTag = tag?.trim()?.takeIf { it.isNotEmpty() }
    }

    override fun getLastCheckedAtMs(): Long = lastCheckedAtMs
    override fun setLastCheckedAtMs(timestampMs: Long) {
        lastCheckedAtMs = timestampMs
    }
}

/**
 * GitHub Releases in-app auto-updater supporting:
 * - Silent startup checks (6-hour throttle) and manual checks
 * - Graceful 0-releases / 404 handling (reports UpToDate instead of scary 404 errors)
 * - Smart ABI APK asset selection (`arm64-v8a` / `universal` / fallback `.apk`)
 * - Companion `.sha256` asset or release-body SHA-256 verification
 * - China GitHub proxy mirrors (`gh-proxy.com`, `ghproxy.net`, `ghfast.top`, custom mirror)
 *   with automatic fallback to direct GitHub + HTTP Range `206` resume via [HttpHelper]
 * - Safe Android FileProvider APK installation intents and unknown-sources permission check
 */
class AppUpdateManager internal constructor(
    private val cacheDir: File,
    private val prefsStore: UpdatePrefsStore,
    private val httpClient: OkHttpClient,
    private val repoOwner: String,
    private val repoName: String,
    private val currentVersionName: String,
    private val apiBaseUrl: String,
    private val supportedAbisProvider: () -> List<String>,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {

    constructor(
        context: Context,
        httpClient: OkHttpClient = HttpHelper.defaultHttpClient(),
        repoOwner: String = BuildConfig.GITHUB_OWNER,
        repoName: String = BuildConfig.GITHUB_REPO,
        currentVersionName: String = BuildConfig.VERSION_NAME,
        apiBaseUrl: String = DEFAULT_GITHUB_API_BASE,
    ) : this(
        cacheDir = context.applicationContext.cacheDir,
        prefsStore = SharedPrefsUpdateStore(
            context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        ),
        httpClient = httpClient,
        repoOwner = repoOwner,
        repoName = repoName,
        currentVersionName = currentVersionName,
        apiBaseUrl = apiBaseUrl,
        supportedAbisProvider = { Build.SUPPORTED_ABIS?.toList().orEmpty() },
    )

    constructor(
        cacheDir: File,
        prefsStore: UpdatePrefsStore? = null,
        httpClient: OkHttpClient = HttpHelper.defaultHttpClient(),
        repoOwner: String = BuildConfig.GITHUB_OWNER,
        repoName: String = BuildConfig.GITHUB_REPO,
        currentVersionName: String = BuildConfig.VERSION_NAME,
        apiBaseUrl: String = DEFAULT_GITHUB_API_BASE,
        supportedAbis: List<String> = listOf("arm64-v8a"),
    ) : this(
        cacheDir = cacheDir,
        prefsStore = prefsStore ?: InMemoryUpdatePrefsStore(),
        httpClient = httpClient,
        repoOwner = repoOwner,
        repoName = repoName,
        currentVersionName = currentVersionName,
        apiBaseUrl = apiBaseUrl,
        supportedAbisProvider = { supportedAbis },
    )

    private val checkMutex = Mutex()
    private val downloadMutex = Mutex()

    @Volatile
    private var activeDownloadJob: Job? = null

    private val _checkState = MutableStateFlow<UpdateCheckState>(UpdateCheckState.Idle)
    val checkState: StateFlow<UpdateCheckState> = _checkState.asStateFlow()

    private val _downloadState = MutableStateFlow<UpdateDownloadState>(UpdateDownloadState.Idle)
    val downloadState: StateFlow<UpdateDownloadState> = _downloadState.asStateFlow()

    fun isVersionIgnored(tagName: String): Boolean {
        val ignored = prefsStore.getIgnoredTag()?.trim() ?: return false
        return ignored.equals(tagName.trim(), ignoreCase = true) ||
            normalizeVersion(ignored).equals(normalizeVersion(tagName), ignoreCase = true)
    }

    fun ignoreVersion(tagName: String) {
        prefsStore.setIgnoredTag(tagName)
        val cur = _checkState.value
        if (cur is UpdateCheckState.UpdateAvailable && isVersionIgnored(cur.info.tagName)) {
            _checkState.value = UpdateCheckState.UpToDate(
                currentVersion = currentVersionName,
                latestTag = cur.info.tagName,
                checkedAtMs = clockMs(),
            )
        }
    }

    fun clearIgnoredVersion() {
        prefsStore.setIgnoredTag(null)
    }

    /**
     * Checks GitHub Releases for a newer version of the app.
     *
     * When [manual] is `false`, skips hitting the network if a successful check occurred within
     * the last 6 hours (unless previous state was [UpdateCheckState.Error] or never checked).
     */
    suspend fun checkForUpdates(
        manual: Boolean,
        useMirror: Boolean = true,
        customMirrorUrl: String = "",
    ): UpdateCheckState = checkMutex.withLock {
        withContext(Dispatchers.IO) {
            val now = clockMs()
            val lastChecked = prefsStore.getLastCheckedAtMs()
            val prevState = _checkState.value
            if (!manual &&
                lastChecked > 0L &&
                now - lastChecked < AUTO_CHECK_INTERVAL_MS &&
                prevState !is UpdateCheckState.Error
            ) {
                if (prevState is UpdateCheckState.Idle) {
                    val cached = UpdateCheckState.UpToDate(
                        currentVersion = currentVersionName,
                        latestTag = null,
                        checkedAtMs = lastChecked,
                    )
                    _checkState.value = cached
                    return@withContext cached
                }
                return@withContext prevState
            }

            _checkState.value = UpdateCheckState.Checking

            try {
                val releaseJson = fetchLatestReleaseObject()
                prefsStore.setLastCheckedAtMs(now)

                if (releaseJson == null) {
                    val upToDate = UpdateCheckState.UpToDate(
                        currentVersion = currentVersionName,
                        latestTag = null,
                        checkedAtMs = now,
                    )
                    _checkState.value = upToDate
                    return@withContext upToDate
                }

                val parsed = parseRelease(
                    releaseObj = releaseJson,
                    supportedAbis = supportedAbisProvider(),
                    useMirror = useMirror,
                    customMirrorUrl = customMirrorUrl,
                )

                if (parsed == null) {
                    val tag = releaseJson.optStr("tag_name").ifBlank { null }
                    val upToDate = UpdateCheckState.UpToDate(
                        currentVersion = currentVersionName,
                        latestTag = tag,
                        checkedAtMs = now,
                    )
                    _checkState.value = upToDate
                    return@withContext upToDate
                }

                val isNewer = compareSemver(parsed.versionName, currentVersionName) > 0
                val shouldSuppressIgnored = !manual && isVersionIgnored(parsed.tagName)
                val nextState = if (isNewer && !shouldSuppressIgnored) {
                    UpdateCheckState.UpdateAvailable(parsed)
                } else {
                    UpdateCheckState.UpToDate(
                        currentVersion = currentVersionName,
                        latestTag = parsed.tagName,
                        checkedAtMs = now,
                    )
                }
                _checkState.value = nextState
                nextState
            } catch (ce: CancellationException) {
                if (_checkState.value is UpdateCheckState.Checking) {
                    _checkState.value = prevState
                }
                throw ce
            } catch (e: Throwable) {
                val errState = UpdateCheckState.Error(toFriendlyChineseError(e))
                _checkState.value = errState
                errState
            }
        }
    }

    /**
     * Downloads the APK for [info] into `cacheDir/updates/<apkFileName>` using mirror-first
     * GitHub proxy candidates with automatic direct-GitHub fallback and HTTP Range resume.
     * Verifies SHA-256 when [AppUpdateInfo.apkSha256] is present.
     */
    suspend fun downloadUpdate(
        info: AppUpdateInfo,
        useMirror: Boolean = true,
        customMirrorUrl: String = "",
    ): Result<File> = downloadMutex.withLock {
        withContext(Dispatchers.IO) {
            val job = currentCoroutineContext()[Job]
            activeDownloadJob = job
            val updatesDir = File(cacheDir, UPDATES_SUBDIR).apply { mkdirs() }
            val safeFileName = sanitizeFileName(
                info.apkFileName.ifBlank { "CraftGlass-MCServer-${info.tagName}.apk" }
            )
            val targetApk = File(updatesDir, safeFileName)

            try {
                // Clean up stale older APK files before downloading (keep targetApk if already valid)
                cleanupStaleApks(updatesDir, keepFileName = safeFileName)

                val candidateUrls = JreDownloadSpec.buildMirrorCandidates(
                    targetUrl = info.apkDownloadUrl,
                    useChinaMirror = useMirror,
                    customMirrorUrl = customMirrorUrl,
                )
                if (candidateUrls.isEmpty()) {
                    throw IOException("安装包下载地址为空")
                }

                // Fast-path: if targetApk is already downloaded & matches expected SHA-256 (or size)
                if (targetApk.isFile && targetApk.length() > 0L) {
                    val expectedSha = info.apkSha256?.trim()?.takeIf { it.isNotEmpty() }
                    if (expectedSha != null) {
                        _downloadState.value = UpdateDownloadState.Verifying("正在校验已缓存的安装包 SHA-256…")
                        val actual = HttpHelper.computeHash(targetApk, "SHA-256")
                        if (actual.equals(expectedSha, ignoreCase = true)) {
                            _downloadState.value = UpdateDownloadState.ReadyToInstall(
                                apkPath = targetApk.absolutePath,
                                info = info,
                            )
                            return@withContext Result.success(targetApk)
                        } else {
                            targetApk.delete()
                        }
                    } else if (info.apkSizeBytes > 0L && targetApk.length() == info.apkSizeBytes) {
                        _downloadState.value = UpdateDownloadState.ReadyToInstall(
                            apkPath = targetApk.absolutePath,
                            info = info,
                        )
                        return@withContext Result.success(targetApk)
                    } else {
                        targetApk.delete()
                    }
                }

                val mirrorLabel = if (useMirror && candidateUrls.size > 1) "（镜像加速）" else ""
                _downloadState.value = UpdateDownloadState.Downloading(
                    bytesDownloaded = 0L,
                    totalBytes = info.apkSizeBytes,
                    progress = 0.02f,
                    message = "正在连接更新下载源$mirrorLabel…",
                )

                var lastEmitMs = 0L
                val downloadedFile = HttpHelper.downloadFileWithFallback(
                    httpClient = httpClient,
                    urls = candidateUrls,
                    destination = targetApk,
                    expectedSha256 = info.apkSha256,
                    maxRetries = 4,
                    onProgress = { read, total ->
                        val now = System.currentTimeMillis()
                        val effectiveTotal = if (total > 0L) total else info.apkSizeBytes
                        if (now - lastEmitMs >= 100L || (effectiveTotal > 0L && read >= effectiveTotal)) {
                            lastEmitMs = now
                            val ratio = if (effectiveTotal > 0L) {
                                (read.toFloat() / effectiveTotal.toFloat()).coerceIn(0f, 0.96f)
                            } else {
                                0.35f
                            }
                            _downloadState.value = UpdateDownloadState.Downloading(
                                bytesDownloaded = read,
                                totalBytes = effectiveTotal.coerceAtLeast(0L),
                                progress = ratio,
                                message = "正在下载 ${info.tagName}$mirrorLabel…",
                            )
                        }
                    },
                )

                // Explicit SHA-256 verification stage for clear UI feedback (and double-check integrity)
                val expectedSha = info.apkSha256?.trim()?.takeIf { it.isNotEmpty() }
                if (expectedSha != null) {
                    _downloadState.value = UpdateDownloadState.Verifying("正在校验安装包 SHA-256 完整性…")
                    val actualSha = HttpHelper.computeHash(downloadedFile, "SHA-256")
                    if (!actualSha.equals(expectedSha, ignoreCase = true)) {
                        downloadedFile.delete()
                        throw IOException("安装包 SHA-256 校验失败，请重试下载")
                    }
                } else {
                    _downloadState.value = UpdateDownloadState.Verifying("正在检查安装包文件完整性…")
                    if (!isValidZipApkHeader(downloadedFile)) {
                        downloadedFile.delete()
                        throw IOException("下载的文件不是有效的 APK 安装包")
                    }
                }

                _downloadState.value = UpdateDownloadState.ReadyToInstall(
                    apkPath = downloadedFile.absolutePath,
                    info = info,
                )
                Result.success(downloadedFile)
            } catch (ce: CancellationException) {
                _downloadState.value = UpdateDownloadState.Idle
                throw ce
            } catch (e: Throwable) {
                val friendly = toFriendlyChineseError(e)
                _downloadState.value = UpdateDownloadState.Failed(friendly)
                Result.failure(IOException(friendly, e))
            } finally {
                if (activeDownloadJob === job) {
                    activeDownloadJob = null
                }
            }
        }
    }

    fun cancelDownload() {
        activeDownloadJob?.cancel(CancellationException("用户取消了更新下载"))
        activeDownloadJob = null
        if (_downloadState.value is UpdateDownloadState.Downloading ||
            _downloadState.value is UpdateDownloadState.Verifying
        ) {
            _downloadState.value = UpdateDownloadState.Idle
        }
    }

    fun resetDownloadState() {
        if (_downloadState.value !is UpdateDownloadState.Downloading &&
            _downloadState.value !is UpdateDownloadState.Verifying
        ) {
            _downloadState.value = UpdateDownloadState.Idle
        }
    }

    /**
     * Fetches the latest GitHub Release JSON object.
     * - First queries `/repos/{owner}/{repo}/releases/latest`.
     * - If HTTP 404 (no stable release yet or only prereleases), falls back to `/releases?per_page=5`.
     * - Returns `null` cleanly when the repository has 0 published releases (never throws 404 error).
     */
    private suspend fun fetchLatestReleaseObject(): JsonObject? {
        val base = apiBaseUrl.trimEnd('/')
        val latestUrl = "$base/repos/$repoOwner/$repoName/releases/latest"
        val listUrl = "$base/repos/$repoOwner/$repoName/releases?per_page=5"

        try {
            val latestBody = HttpHelper.getStringWithFallback(
                httpClient = httpClient,
                urls = listOf(latestUrl),
                retriesPerUrl = 1,
            )
            val parsed = JsonParser.parseString(latestBody)
            if (parsed.isJsonObject) {
                val obj = parsed.asJsonObject
                if (!obj.optBool("draft", false)) {
                    return obj
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Throwable) {
            val msg = e.message.orEmpty()
            val is404 = msg.contains("HTTP 404")
            if (!is404) {
                throw e
            }
            // Fall through immediately to /releases?per_page=5 when /releases/latest returns 404
        }

        val listBody = try {
            HttpHelper.getStringWithFallback(
                httpClient = httpClient,
                urls = listOf(listUrl),
                retriesPerUrl = 1,
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Throwable) {
            if (e.message.orEmpty().contains("HTTP 404")) {
                return null
            }
            throw e
        }

        val listElement = runCatching { JsonParser.parseString(listBody) }.getOrNull() ?: return null
        if (!listElement.isJsonArray) return null
        val releases = listElement.asJsonArray
            .mapNotNull { it.takeIf(JsonElement::isJsonObject)?.asJsonObject }
            .filterNot { it.optBool("draft", false) }

        if (releases.isEmpty()) return null
        // Prefer first non-prerelease if any, otherwise newest prerelease
        return releases.firstOrNull { !it.optBool("prerelease", false) } ?: releases.first()
    }

    private suspend fun parseRelease(
        releaseObj: JsonObject,
        supportedAbis: List<String>,
        useMirror: Boolean,
        customMirrorUrl: String,
    ): AppUpdateInfo? {
        val tagName = releaseObj.optStr("tag_name").trim()
        if (tagName.isEmpty()) return null

        val versionName = normalizeVersion(tagName)
        val releaseTitle = releaseObj.optStr("name").trim().ifEmpty { tagName }
        val releaseNotes = releaseObj.optStr("body").trim()
        val publishedAt = releaseObj.optStr("published_at").trim()
        val htmlUrl = releaseObj.optStr("html_url").trim()
            .ifEmpty { "https://github.com/$repoOwner/$repoName/releases/tag/$tagName" }
        val isPrerelease = releaseObj.optBool("prerelease", false)

        val assetsArray = releaseObj.getAsJsonArray("assets") ?: return null
        val assets = assetsArray.mapNotNull { el ->
            val obj = el.takeIf(JsonElement::isJsonObject)?.asJsonObject ?: return@mapNotNull null
            val name = obj.optStr("name").trim()
            val url = obj.optStr("browser_download_url").trim()
            if (name.isEmpty() || url.isEmpty()) return@mapNotNull null
            ReleaseAsset(
                name = name,
                downloadUrl = url,
                sizeBytes = obj.optLong("size", 0L),
            )
        }

        val selectedApk = selectBestApkAsset(assets, supportedAbis) ?: return null

        // Resolve optional SHA-256: prefer release body token first (0 extra HTTP calls),
        // then companion `.sha256` asset if present.
        var sha256 = extractSha256FromText(releaseNotes)
        if (sha256 == null) {
            val shaAsset = findCompanionSha256Asset(assets, selectedApk.name)
            if (shaAsset != null) {
                sha256 = fetchCompanionSha256(
                    shaAssetUrl = shaAsset.downloadUrl,
                    useMirror = useMirror,
                    customMirrorUrl = customMirrorUrl,
                )
            }
        }

        return AppUpdateInfo(
            tagName = tagName,
            versionName = versionName,
            releaseTitle = releaseTitle,
            releaseNotes = releaseNotes,
            publishedAt = publishedAt,
            htmlUrl = htmlUrl,
            apkDownloadUrl = selectedApk.downloadUrl,
            apkFileName = selectedApk.name,
            apkSizeBytes = selectedApk.sizeBytes,
            apkSha256 = sha256,
            isPrerelease = isPrerelease,
        )
    }

    private suspend fun fetchCompanionSha256(
        shaAssetUrl: String,
        useMirror: Boolean,
        customMirrorUrl: String,
    ): String? {
        val urls = JreDownloadSpec.buildMirrorCandidates(
            targetUrl = shaAssetUrl,
            useChinaMirror = useMirror,
            customMirrorUrl = customMirrorUrl,
        )
        return runCatching {
            val content = HttpHelper.getStringWithFallback(
                httpClient = httpClient,
                urls = urls,
                retriesPerUrl = 1,
            )
            extractSha256FromText(content)
        }.getOrNull()
    }

    private fun cleanupStaleApks(updatesDir: File, keepFileName: String) {
        updatesDir.listFiles()?.forEach { file ->
            if (file.isFile &&
                file.name != keepFileName &&
                file.name != "$keepFileName.part" &&
                (file.name.endsWith(".apk", ignoreCase = true) ||
                    file.name.endsWith(".apk.part", ignoreCase = true))
            ) {
                file.delete()
            }
        }
    }

    private fun isValidZipApkHeader(file: File): Boolean {
        if (!file.isFile || file.length() < 4L) return false
        val header = ByteArray(4)
        val read = runCatching { file.inputStream().use { it.read(header) } }.getOrDefault(0)
        return read == 4 &&
            header[0] == 0x50.toByte() &&
            header[1] == 0x4B.toByte() &&
            (header[2] == 0x03.toByte() || header[2] == 0x05.toByte())
    }

    private fun sanitizeFileName(raw: String): String {
        val clean = raw.substringAfterLast('/').substringAfterLast('\\')
            .replace(Regex("[^A-Za-z0-9._-]"), "_")
            .trim('_')
        return clean.ifBlank { "craftglass-update.apk" }
    }

    private fun toFriendlyChineseError(t: Throwable): String {
        val msg = t.message.orEmpty()
        return when {
            msg.contains("HTTP 403") && msg.contains("github", ignoreCase = true) ->
                "GitHub API 访问频率受限，请稍后再试或点击前往浏览器查看"
            msg.contains("Unable to resolve host", ignoreCase = true) ||
                msg.contains("UnknownHost", ignoreCase = true) ->
                "无法解析更新服务器域名，请检查网络连接"
            msg.contains("timeout", ignoreCase = true) ||
                msg.contains("timed out", ignoreCase = true) ->
                "连接更新服务器超时，请检查网络或开启国内镜像加速"
            msg.contains("SHA-256", ignoreCase = true) ->
                "安装包校验失败，文件可能已损坏，请重新下载"
            msg.isNotBlank() -> msg
            else -> "检查或下载更新失败 (${t.javaClass.simpleName})"
        }
    }

    internal data class ReleaseAsset(
        val name: String,
        val downloadUrl: String,
        val sizeBytes: Long,
    )

    companion object {
        const val DEFAULT_GITHUB_API_BASE = "https://api.github.com"
        const val AUTO_CHECK_INTERVAL_MS = 6L * 60L * 60L * 1000L
        const val UPDATES_SUBDIR = "updates"
        private const val PREFS_NAME = "craftglass_app_updates"

        private val HEX_64_REGEX = Regex("""\b([a-fA-F0-9]{64})\b""")
        private val SHA256_LABELED_REGEX = Regex(
            """(?i)sha[-_]?256\s*[:=]\s*`?([a-f0-9]{64})`?"""
        )

        /**
         * Strips leading `v`/`V` prefix and whitespace from a release tag/version.
         */
        fun normalizeVersion(raw: String): String =
            raw.trim().removePrefix("v").removePrefix("V").trim()

        /**
         * Compares two semantic version strings (`remoteVersion` vs `currentVersion`).
         * Returns `> 0` if [remoteVersion] is newer, `0` if equal, `< 0` if older.
         *
         * Handles:
         * - Leading `v` prefix (`v1.0.1 > 1.0.0`, `1.0.0 == v1.0.0`)
         * - Numeric multi-digit segments (`1.10.0 > 1.2.0`)
         * - Prerelease precedence (`1.0.0 > 1.0.0-beta.1`, `1.0.0-beta.2 > 1.0.0-beta.1`, `1.0.0-rc.1 > 1.0.0-beta.9`)
         * - Build metadata (`+...`) ignored per SemVer 2.0.0
         */
        fun compareSemver(remoteVersion: String, currentVersion: String): Int {
            val a = parseSemver(remoteVersion)
            val b = parseSemver(currentVersion)

            val maxCore = maxOf(a.core.size, b.core.size)
            for (i in 0 until maxCore) {
                val va = a.core.getOrElse(i) { 0 }
                val vb = b.core.getOrElse(i) { 0 }
                if (va != vb) return va.compareTo(vb)
            }

            // Equal core numbers: stable release > prerelease
            val aPre = a.prerelease
            val bPre = b.prerelease
            if (aPre.isEmpty() && bPre.isEmpty()) return 0
            if (aPre.isEmpty()) return 1
            if (bPre.isEmpty()) return -1

            val maxPre = maxOf(aPre.size, bPre.size)
            for (i in 0 until maxPre) {
                val sa = aPre.getOrNull(i) ?: return -1
                val sb = bPre.getOrNull(i) ?: return 1
                val na = sa.toLongOrNull()
                val nb = sb.toLongOrNull()
                val cmp = when {
                    na != null && nb != null -> na.compareTo(nb)
                    na != null -> -1 // Numeric identifiers have lower precedence than alphanumeric
                    nb != null -> 1
                    else -> sa.compareTo(sb, ignoreCase = true)
                }
                if (cmp != 0) return cmp
            }
            return 0
        }

        private data class ParsedSemver(
            val core: List<Int>,
            val prerelease: List<String>,
        )

        private fun parseSemver(raw: String): ParsedSemver {
            val stripped = normalizeVersion(raw).substringBefore('+').trim()
            val hyphenIdx = stripped.indexOf('-')
            val corePart = if (hyphenIdx >= 0) stripped.substring(0, hyphenIdx) else stripped
            val prePart = if (hyphenIdx >= 0) stripped.substring(hyphenIdx + 1) else ""

            val coreNums = corePart.split('.')
                .map { seg -> seg.takeWhile { it.isDigit() }.toIntOrNull() ?: 0 }
                .ifEmpty { listOf(0) }
            val preParts = if (prePart.isBlank()) {
                emptyList()
            } else {
                prePart.split('.', '-').filter { it.isNotBlank() }
            }
            return ParsedSemver(coreNums, preParts)
        }

        /**
         * Selects the best `.apk` release asset for [supportedAbis]:
         * 1. Exact primary/supported ABI match (`arm64-v8a` / `aarch64`, `armeabi-v7a`, `x86_64`, `x86`)
         * 2. Universal / ABI-agnostic APK (no foreign ABI token in filename)
         * 3. Fallback to first `.apk` asset
         */
        internal fun selectBestApkAsset(
            assets: List<ReleaseAsset>,
            supportedAbis: List<String>,
        ): ReleaseAsset? {
            val apkAssets = assets.filter { it.name.endsWith(".apk", ignoreCase = true) }
            if (apkAssets.isEmpty()) return null
            if (apkAssets.size == 1) return apkAssets.first()

            val normalizedAbis = supportedAbis.mapNotNull { JreDownloadSpec.normalizeAbi(it) }.distinct()
            val allAbiTokens = mapOf(
                "arm64-v8a" to listOf("arm64-v8a", "arm64", "aarch64"),
                "armeabi-v7a" to listOf("armeabi-v7a", "armv7", "armeabi"),
                "x86_64" to listOf("x86_64", "amd64"),
                "x86" to listOf("x86", "i386", "i686"),
            )

            // 1. Prefer device's highest-priority ABI match
            for (abi in normalizedAbis) {
                val tokens = allAbiTokens[abi].orEmpty()
                val match = apkAssets.firstOrNull { asset ->
                    val lower = asset.name.lowercase(Locale.US)
                    tokens.any { token ->
                        lower.contains(token) && !(token == "x86" && lower.contains("x86_64"))
                    }
                }
                if (match != null) return match
            }

            // 2. Prefer explicitly universal APK
            apkAssets.firstOrNull { it.name.contains("universal", ignoreCase = true) }?.let { return it }

            // 3. Prefer ABI-agnostic APK (doesn't mention another ABI)
            val flatTokens = allAbiTokens.values.flatten()
            apkAssets.firstOrNull { asset ->
                val lower = asset.name.lowercase(Locale.US)
                flatTokens.none { lower.contains(it) }
            }?.let { return it }

            // 4. Fallback to first APK
            return apkAssets.first()
        }

        internal fun findCompanionSha256Asset(
            assets: List<ReleaseAsset>,
            apkFileName: String,
        ): ReleaseAsset? {
            val exact = assets.firstOrNull {
                it.name.equals("$apkFileName.sha256", ignoreCase = true) ||
                    it.name.equals("$apkFileName.sha256sum", ignoreCase = true)
            }
            if (exact != null) return exact

            val stem = apkFileName.removeSuffix(".apk").removeSuffix(".APK")
            return assets.firstOrNull { asset ->
                val lower = asset.name.lowercase(Locale.US)
                (lower.endsWith(".sha256") || lower.endsWith(".sha256sum")) &&
                    lower.contains(stem.lowercase(Locale.US))
            } ?: assets.firstOrNull { asset ->
                val lower = asset.name.lowercase(Locale.US)
                lower.endsWith(".sha256") || lower.endsWith(".sha256sum")
            }
        }

        internal fun extractSha256FromText(text: String?): String? {
            if (text.isNullOrBlank()) return null
            SHA256_LABELED_REGEX.find(text)?.let { return it.groupValues[1].lowercase(Locale.US) }
            // Also support raw `.sha256` file content: "<64-hex>  CraftGlass-MCServer-v1.0.1.apk"
            val firstLine = text.lineSequence().firstOrNull { it.isNotBlank() }?.trim().orEmpty()
            val firstToken = firstLine.substringBefore(' ').substringBefore('\t').trim()
            if (firstToken.length == 64 && HEX_64_REGEX.matches(firstToken)) {
                return firstToken.lowercase(Locale.US)
            }
            return null
        }

        fun canRequestPackageInstalls(context: Context): Boolean {
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                runCatching { context.packageManager.canRequestPackageInstalls() }.getOrDefault(false)
            } else {
                true
            }
        }

        fun buildUnknownSourcesSettingsIntent(context: Context): Intent {
            return Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}"),
            ).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }

        fun buildInstallApkIntent(context: Context, apkFile: File): Intent {
            val contentUri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                apkFile,
            )
            return Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(contentUri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }

        private fun JsonObject.optStr(key: String): String {
            val el = get(key) ?: return ""
            return if (el.isJsonPrimitive) el.asString else ""
        }

        private fun JsonObject.optBool(key: String, default: Boolean): Boolean {
            val el = get(key) ?: return default
            return if (el.isJsonPrimitive) runCatching { el.asBoolean }.getOrDefault(default) else default
        }

        private fun JsonObject.optLong(key: String, default: Long): Long {
            val el = get(key) ?: return default
            return if (el.isJsonPrimitive) runCatching { el.asLong }.getOrDefault(default) else default
        }
    }
}
