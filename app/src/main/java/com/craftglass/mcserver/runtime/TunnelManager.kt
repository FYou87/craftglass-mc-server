package com.craftglass.mcserver.runtime

import android.content.Context
import android.os.Build
import com.craftglass.mcserver.model.TunnelBinaryInfo
import com.craftglass.mcserver.model.TunnelBinaryProgress
import com.craftglass.mcserver.model.TunnelDownloadStage
import com.craftglass.mcserver.model.TunnelEngineType
import com.craftglass.mcserver.model.TunnelLogLine
import com.craftglass.mcserver.model.TunnelProfile
import com.craftglass.mcserver.model.TunnelRuntimeState
import com.craftglass.mcserver.model.TunnelStatus
import com.craftglass.mcserver.modpack.HttpHelper
import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.reflect.TypeToken
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.util.ArrayDeque
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Extensible user-configured tunnel client manager supporting:
 * - Standard FRP (`frpc -c <toml>`)
 * - FRP CLI argument mode (SakuraFrp / OpenFrp / ChmlFrp / custom `frpc` forks)
 * - NPS (`npc -server=... -vkey=... -type=...`)
 * - Arbitrary custom tunneling providers (custom binary URL or local import + CLI template)
 *
 * ZERO hardcoded personal servers, tokens, or credentials.
 */
class TunnelManager internal constructor(
    private val filesDir: File,
    private val cacheDir: File,
    private val httpClient: OkHttpClient,
    private val supportedAbisProvider: () -> List<String>,
    private val scope: CoroutineScope,
) {

    constructor(
        context: Context,
        httpClient: OkHttpClient = HttpHelper.defaultHttpClient(),
        scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    ) : this(
        filesDir = context.applicationContext.filesDir,
        cacheDir = context.applicationContext.cacheDir,
        httpClient = httpClient,
        supportedAbisProvider = { Build.SUPPORTED_ABIS?.toList().orEmpty() },
        scope = scope,
    )

    constructor(
        filesDir: File,
        cacheDir: File = File(filesDir, "cache"),
        httpClient: OkHttpClient = HttpHelper.defaultHttpClient(),
        supportedAbis: List<String> = listOf("arm64-v8a"),
        scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    ) : this(
        filesDir = filesDir,
        cacheDir = cacheDir,
        httpClient = httpClient,
        supportedAbisProvider = { supportedAbis },
        scope = scope,
    )

    private val tunnelsRootDir = File(filesDir, "tunnels")
    private val binDir = File(tunnelsRootDir, "bin")
    private val configsDir = File(tunnelsRootDir, "configs")
    private val tempDir = File(tunnelsRootDir, ".tmp")
    private val downloadsCacheDir = File(cacheDir, "tunnel-downloads")
    private val profilesFile = File(tunnelsRootDir, "profiles.json")
    private val profilesBackupFile = File(tunnelsRootDir, "profiles.json.bak")

    private val gson: Gson = GsonBuilder().setPrettyPrinting().create()
    private val profileMutex = Mutex()
    private val binaryMutex = Mutex()
    private val processMutex = Mutex()
    private val logLock = Any()
    private val logBuffer = ArrayDeque<TunnelLogLine>(MAX_LOG_LINES)
    private val logIdCounter = AtomicLong(0L)
    private val userRequestedStop = AtomicBoolean(false)

    @Volatile
    private var activeProcess: Process? = null
    private var readerJob: Job? = null
    private var watcherJob: Job? = null
    private var flushJob: Job? = null

    private val _profiles = MutableStateFlow<List<TunnelProfile>>(emptyList())
    val profiles: StateFlow<List<TunnelProfile>> = _profiles.asStateFlow()

    private val _binaries = MutableStateFlow<Map<String, TunnelBinaryInfo>>(emptyMap())
    val binaries: StateFlow<Map<String, TunnelBinaryInfo>> = _binaries.asStateFlow()

    private val _downloadProgress = MutableStateFlow<TunnelBinaryProgress?>(null)
    val downloadProgress: StateFlow<TunnelBinaryProgress?> = _downloadProgress.asStateFlow()

    private val _runtimeState = MutableStateFlow(TunnelRuntimeState.IDLE)
    val runtimeState: StateFlow<TunnelRuntimeState> = _runtimeState.asStateFlow()

    private val _logs = MutableStateFlow<List<TunnelLogLine>>(emptyList())
    val logs: StateFlow<List<TunnelLogLine>> = _logs.asStateFlow()

    init {
        tunnelsRootDir.mkdirs()
        binDir.mkdirs()
        configsDir.mkdirs()
        _profiles.value = loadProfilesFromDisk()
        refreshBinaries()
    }

    fun getPrimaryAbi(): String = JreDownloadSpec.resolveBestAbi(supportedAbisProvider())

    fun getAllProfiles(): List<TunnelProfile> = _profiles.value

    fun getProfileById(id: String): TunnelProfile? = _profiles.value.firstOrNull { it.id == id }

    fun findAutoStartProfile(): TunnelProfile? = _profiles.value.firstOrNull { it.autoStartWithServer }

    fun getBinaryFile(binaryKey: String): File = File(binDir, sanitizeName(binaryKey))

    fun getCustomBinaryFile(profileId: String): File = File(binDir, "custom_${sanitizeName(profileId)}")

    /**
     * Resolves the executable binary for [profile] if already installed on disk.
     */
    fun resolveBinaryForProfile(profile: TunnelProfile): File? {
        if (profile.customBinaryPath.isNotBlank()) {
            val imported = File(profile.customBinaryPath)
            if (imported.isFile && imported.length() > 0L) return imported
        }
        val customFile = getCustomBinaryFile(profile.id)
        if (customFile.isFile && customFile.length() > 0L) return customFile

        if (profile.engineType != TunnelEngineType.CUSTOM_BINARY && profile.customBinaryUrl.isBlank()) {
            val builtIn = getBinaryFile(profile.engineType.binaryKey)
            if (builtIn.isFile && builtIn.length() > 0L) return builtIn
        }
        return null
    }

    fun isBinaryInstalledForProfile(profile: TunnelProfile): Boolean = resolveBinaryForProfile(profile) != null

    suspend fun saveProfile(profile: TunnelProfile): TunnelProfile = profileMutex.withLock {
        withContext(Dispatchers.IO) {
            val now = System.currentTimeMillis()
            val normalized = profile.copy(
                id = profile.id.trim().ifBlank { "tunnel_${now}" },
                name = profile.name.trim().ifBlank { profile.providerLabel.ifBlank { profile.engineType.displayName } },
                providerLabel = profile.providerLabel.trim(),
                serverAddr = profile.serverAddr.trim(),
                authToken = profile.authToken.trim(),
                tunnelProtocol = profile.tunnelProtocol.trim().ifBlank { "tcp" },
                proxyName = profile.proxyName.trim().ifBlank { "minecraft" },
                customArgs = profile.customArgs.trim(),
                customBinaryUrl = profile.customBinaryUrl.trim(),
                customBinaryPath = profile.customBinaryPath.trim(),
                publicAddress = profile.publicAddress.trim(),
                updatedAt = now,
            )

            val updated = _profiles.value.toMutableList()
            val idx = updated.indexOfFirst { it.id == normalized.id }
            if (idx >= 0) {
                updated[idx] = normalized
            } else {
                updated.add(0, normalized)
            }
            // Only one profile should be autoStartWithServer at a time to avoid launch contention
            val finalList = if (normalized.autoStartWithServer) {
                updated.map {
                    if (it.id != normalized.id && it.autoStartWithServer) it.copy(autoStartWithServer = false) else it
                }
            } else {
                updated
            }

            persistProfilesAtomically(finalList)
            _profiles.value = finalList
            normalized
        }
    }

    suspend fun deleteProfile(id: String): Boolean {
        if (_runtimeState.value.profileId == id && _runtimeState.value.status.isActive) {
            stopTunnel()
        }
        return profileMutex.withLock {
            withContext(Dispatchers.IO) {
                val current = _profiles.value.toMutableList()
                val idx = current.indexOfFirst { it.id == id }
                if (idx < 0) return@withContext false
                current.removeAt(idx)
                persistProfilesAtomically(current)
                _profiles.value = current
                runCatching { getCustomBinaryFile(id).delete() }
                runCatching { File(configsDir, "frpc_${sanitizeName(id)}.toml").delete() }
                true
            }
        }
    }

    fun refreshBinaries(): Map<String, TunnelBinaryInfo> {
        val abi = getPrimaryAbi()
        val map = LinkedHashMap<String, TunnelBinaryInfo>()
        for (key in TunnelBinarySpec.BUILT_IN_KEYS) {
            val file = getBinaryFile(key)
            val installed = file.isFile && file.length() > 0L
            map[key] = TunnelBinaryInfo(
                binaryKey = key,
                displayName = TunnelBinarySpec.displayNameFor(key),
                installed = installed,
                binaryPath = if (installed) file.absolutePath else "",
                versionHint = TunnelBinarySpec.versionHintFor(key),
                sizeBytes = if (installed) file.length() else 0L,
                abi = abi,
            )
        }
        _binaries.value = map
        return map
    }

    fun clearDownloadProgress() {
        val stage = _downloadProgress.value?.stage
        if (stage != TunnelDownloadStage.DOWNLOADING &&
            stage != TunnelDownloadStage.EXTRACTING &&
            stage != TunnelDownloadStage.VERIFYING
        ) {
            _downloadProgress.value = null
        }
    }

    /**
     * Downloads and extracts a built-in client binary (`"frpc"` or `"npc"`) for the device ABI,
     * routing through China GitHub proxies when [useMirror] is enabled with direct fallback.
     */
    suspend fun installBuiltInBinary(
        binaryKey: String,
        useMirror: Boolean = true,
        customMirrorUrl: String = "",
    ): Result<File> = binaryMutex.withLock {
        withContext(Dispatchers.IO) {
            val key = binaryKey.trim().lowercase(Locale.US)
            val abi = getPrimaryAbi()
            val urls = TunnelBinarySpec.buildCandidateUrls(
                binaryKey = key,
                abi = abi,
                useChinaMirror = useMirror,
                customMirrorUrl = customMirrorUrl,
            )
            if (urls.isEmpty()) {
                val msg = "当前设备架构 ($abi) 暂不支持自动下载 $key，请使用本地导入"
                _downloadProgress.value = TunnelBinaryProgress(
                    binaryKey = key,
                    stage = TunnelDownloadStage.FAILED,
                    message = msg,
                    error = msg,
                )
                return@withContext Result.failure(IOException(msg))
            }

            downloadAndInstallBinary(
                binaryKey = key,
                candidateUrls = urls,
                targetFile = getBinaryFile(key),
                expectedExecutableName = key,
            )
        }
    }

    /**
     * Downloads and installs a provider-specific custom binary (raw ELF or `.tar.gz`/`.tar.xz`/`.zip`)
     * for [profileId] under `filesDir/tunnels/bin/custom_<profileId>`.
     */
    suspend fun installCustomBinaryFromUrl(
        profileId: String,
        url: String,
        useMirror: Boolean = true,
        customMirrorUrl: String = "",
    ): Result<File> = binaryMutex.withLock {
        withContext(Dispatchers.IO) {
            val cleanUrl = url.trim()
            if (cleanUrl.isEmpty()) {
                return@withContext Result.failure(IllegalArgumentException("自定义客户端下载地址不能为空"))
            }
            val candidateUrls = JreDownloadSpec.buildMirrorCandidates(
                targetUrl = cleanUrl,
                useChinaMirror = useMirror,
                customMirrorUrl = customMirrorUrl,
            )
            val key = "custom_${sanitizeName(profileId)}"
            downloadAndInstallBinary(
                binaryKey = key,
                candidateUrls = candidateUrls,
                targetFile = getCustomBinaryFile(profileId),
                expectedExecutableName = null,
            )
        }
    }

    /**
     * Imports a local executable binary or archive (`.tar.gz`, `.tar.xz`, `.zip`) from SAF [inputStream].
     */
    suspend fun importLocalBinary(
        binaryKeyOrProfileId: String,
        isCustomProfile: Boolean,
        inputStream: InputStream,
        fileName: String,
    ): Result<File> = binaryMutex.withLock {
        withContext(Dispatchers.IO) {
            val key = if (isCustomProfile) {
                "custom_${sanitizeName(binaryKeyOrProfileId)}"
            } else {
                binaryKeyOrProfileId.trim().lowercase(Locale.US)
            }
            val targetFile = if (isCustomProfile) {
                getCustomBinaryFile(binaryKeyOrProfileId)
            } else {
                getBinaryFile(key)
            }
            val expectedName = if (isCustomProfile) null else key

            downloadsCacheDir.mkdirs()
            val stagedDownload = File(downloadsCacheDir, "import_${key}_${System.currentTimeMillis()}.bin")
            try {
                _downloadProgress.value = TunnelBinaryProgress(
                    binaryKey = key,
                    stage = TunnelDownloadStage.EXTRACTING,
                    progress = 0.35f,
                    message = "正在读取本地程序 $fileName…",
                )
                BufferedOutputStream(FileOutputStream(stagedDownload), 64 * 1024).use { bos ->
                    inputStream.copyTo(bos, 64 * 1024)
                }
                val installed = finalizeDownloadedPayload(
                    binaryKey = key,
                    payloadFile = stagedDownload,
                    fileNameHint = fileName,
                    targetFile = targetFile,
                    expectedExecutableName = expectedName,
                )
                refreshBinaries()
                _downloadProgress.value = TunnelBinaryProgress(
                    binaryKey = key,
                    stage = TunnelDownloadStage.COMPLETED,
                    progress = 1f,
                    message = "导入成功 (${installed.name})",
                )
                Result.success(installed)
            } catch (ce: CancellationException) {
                _downloadProgress.value = null
                throw ce
            } catch (e: Throwable) {
                val msg = e.message ?: "本地程序导入失败"
                _downloadProgress.value = TunnelBinaryProgress(
                    binaryKey = key,
                    stage = TunnelDownloadStage.FAILED,
                    message = msg,
                    error = msg,
                )
                Result.failure(e)
            } finally {
                stagedDownload.delete()
            }
        }
    }

    fun deleteBinary(binaryKey: String): Boolean {
        val file = getBinaryFile(binaryKey)
        val deleted = !file.exists() || file.delete()
        refreshBinaries()
        return deleted
    }

    /**
     * Starts a tunnel client process for [profile].
     * - Stops any active tunnel cleanly first.
     * - Auto-downloads missing built-in (`frpc`/`npc`) or `customBinaryUrl` binaries when needed.
     * - Pre-resolves domain names to IPv4 for static Go clients without `/etc/resolv.conf`.
     * - Never passes `LD_PRELOAD` (Go binaries run standalone without JVM heap-tagging shim).
     */
    suspend fun startTunnel(
        profile: TunnelProfile,
        activeMcPort: Int? = null,
        useMirror: Boolean = true,
        customMirrorUrl: String = "",
    ): Result<Unit> = processMutex.withLock {
        withContext(Dispatchers.IO) {
            if (activeProcess?.isAlive == true) {
                appendLog("正在切换隧道配置，先停止当前运行的穿透进程…", isError = false)
                stopActiveProcessLocked()
            }

            val effectiveLocalPort = if (profile.followServerPort && activeMcPort != null && activeMcPort in 1..65535) {
                activeMcPort
            } else {
                profile.localPort.coerceIn(1, 65535)
            }

            // Ensure executable binary is available
            var binaryFile = resolveBinaryForProfile(profile)
            if (binaryFile == null) {
                val installResult = when {
                    profile.customBinaryUrl.isNotBlank() -> {
                        appendLog("未检测到自定义客户端，正在从配置地址下载…", isError = false)
                        installCustomBinaryFromUrl(profile.id, profile.customBinaryUrl, useMirror, customMirrorUrl)
                    }
                    profile.engineType != TunnelEngineType.CUSTOM_BINARY -> {
                        appendLog("未检测到 ${profile.engineType.binaryKey}，正在自动下载…", isError = false)
                        installBuiltInBinary(profile.engineType.binaryKey, useMirror, customMirrorUrl)
                    }
                    else -> {
                        Result.failure(IllegalStateException("请先配置自定义穿透程序的下载地址或导入本地程序"))
                    }
                }
                binaryFile = installResult.getOrElse { err ->
                    val msg = err.message ?: "无法准备穿透客户端程序"
                    failTunnelStart(profile, effectiveLocalPort, msg)
                    return@withContext Result.failure(err)
                }
            }

            chmodExecutable(binaryFile)

            // Pre-resolve server hostname to IPv4 when non-TLS so static Go binaries never fail on missing /etc/resolv.conf
            val rawServerAddr = profile.serverAddr.trim()
            val shouldPreResolve = rawServerAddr.isNotEmpty() &&
                !profile.tunnelProtocol.equals("tls", ignoreCase = true) &&
                !rawServerAddr.contains(':') &&
                !NetworkUtils.isIpv4Literal(rawServerAddr)

            val resolvedServerAddr = if (shouldPreResolve) {
                NetworkUtils.resolveHostnameToIpv4(rawServerAddr) ?: rawServerAddr
            } else {
                rawServerAddr
            }
            if (resolvedServerAddr != rawServerAddr && rawServerAddr.isNotEmpty()) {
                appendLog("已预解析服务器域名: $rawServerAddr -> $resolvedServerAddr", isError = false)
            }

            val configFile: File? = if (profile.engineType == TunnelEngineType.FRPC_TOML) {
                configsDir.mkdirs()
                val file = File(configsDir, "frpc_${sanitizeName(profile.id)}.toml")
                val toml = buildFrpcToml(
                    profile = profile,
                    effectiveLocalPort = effectiveLocalPort,
                    resolvedServerIp = resolvedServerAddr.takeIf { it.isNotBlank() },
                )
                file.writeText(toml, StandardCharsets.UTF_8)
                file
            } else {
                null
            }

            val command = try {
                buildCommand(
                    binaryFile = binaryFile,
                    profile = profile,
                    effectiveLocalPort = effectiveLocalPort,
                    configFile = configFile,
                    resolvedServerAddr = resolvedServerAddr,
                )
            } catch (e: Throwable) {
                val msg = e.message ?: "穿透启动参数无效"
                failTunnelStart(profile, effectiveLocalPort, msg)
                return@withContext Result.failure(e)
            }

            clearLogs()
            userRequestedStop.set(false)
            tempDir.mkdirs()

            val displayPublicAddr = computeDisplayPublicAddress(profile)
            appendLog(
                "正在启动穿透 [${profile.name}] (${profile.engineType.displayName}) · 本地端口 $effectiveLocalPort",
                isError = false,
            )

            val pb = ProcessBuilder(command)
            pb.directory(tunnelsRootDir)
            pb.redirectErrorStream(true)
            val env = pb.environment()
            env["TMPDIR"] = tempDir.absolutePath
            env["HOME"] = tunnelsRootDir.absolutePath
            env.remove("LD_PRELOAD") // Never inject JVM heap-tagging preload into Go static binaries

            val process = try {
                pb.start()
            } catch (t: Throwable) {
                val msg = "无法启动穿透客户端 (${t.message ?: t.javaClass.simpleName})"
                failTunnelStart(profile, effectiveLocalPort, msg)
                return@withContext Result.failure(IOException(msg, t))
            }

            activeProcess = process
            val startingState = TunnelRuntimeState(
                profileId = profile.id,
                profileName = profile.name,
                status = TunnelStatus.STARTING,
                publicAddress = displayPublicAddr,
                localPort = effectiveLocalPort,
                startedAtMs = System.currentTimeMillis(),
                errorMessage = null,
            )
            _runtimeState.value = startingState

            startOutputReader(process, profile)
            startExitWatcher(process, profile)

            Result.success(Unit)
        }
    }

    suspend fun stopTunnel() = processMutex.withLock {
        withContext(Dispatchers.IO) {
            stopActiveProcessLocked()
        }
    }

    fun clearLogs() {
        synchronized(logLock) {
            logBuffer.clear()
        }
        _logs.value = emptyList()
    }

    private suspend fun stopActiveProcessLocked() {
        userRequestedStop.set(true)
        val proc = activeProcess
        if (proc == null) {
            _runtimeState.value = TunnelRuntimeState.IDLE
            ServerServiceBridge.publishTunnelAddress(null)
            return
        }

        _runtimeState.value = _runtimeState.value.copy(status = TunnelStatus.STOPPING)
        appendLog("正在停止内网穿透进程…", isError = false)
        runCatching { proc.destroy() }
        val exited = runCatching { proc.waitFor(3, TimeUnit.SECONDS) }.getOrDefault(false)
        if (!exited && proc.isAlive) {
            runCatching { proc.destroyForcibly() }
            runCatching { proc.waitFor(2, TimeUnit.SECONDS) }
        }

        activeProcess = null
        watcherJob?.cancel()
        runCatching { withTimeoutOrNull(1500L) { readerJob?.join() } }
        flushLogsNow()
        _runtimeState.value = TunnelRuntimeState.IDLE
        ServerServiceBridge.publishTunnelAddress(null)
        appendLog("内网穿透已停止。", isError = false)
    }

    private fun startOutputReader(process: Process, profile: TunnelProfile) {
        readerJob?.cancel()
        readerJob = scope.launch(Dispatchers.IO) {
            try {
                BufferedReader(InputStreamReader(process.inputStream, StandardCharsets.UTF_8)).use { br ->
                    while (true) {
                        val rawLine = br.readLine() ?: break
                        val clean = ServerLogParser.stripFormatting(rawLine).trimEnd('\r', '\n')
                        if (clean.isEmpty()) continue

                        val parsed = parseLogLineForState(clean)
                        appendLog(clean, isError = parsed.isError, immediate = parsed.detectedStatus != null)

                        val cur = _runtimeState.value
                        if (cur.profileId == profile.id && cur.status.isActive) {
                            val updatedPublicAddr = parsed.detectedPublicAddress
                                ?.takeIf { it.isNotBlank() && cur.publicAddress.isBlank() }
                                ?: cur.publicAddress

                            when (parsed.detectedStatus) {
                                TunnelStatus.CONNECTED -> {
                                    val next = cur.copy(
                                        status = TunnelStatus.CONNECTED,
                                        publicAddress = updatedPublicAddr,
                                        errorMessage = null,
                                    )
                                    _runtimeState.value = next
                                    if (next.publicAddress.isNotBlank()) {
                                        ServerServiceBridge.publishTunnelAddress(next.publicAddress)
                                    }
                                }

                                TunnelStatus.ERROR -> {
                                    _runtimeState.value = cur.copy(
                                        errorMessage = parsed.errorDetail ?: clean,
                                    )
                                }

                                else -> {
                                    if (updatedPublicAddr != cur.publicAddress) {
                                        _runtimeState.value = cur.copy(publicAddress = updatedPublicAddr)
                                        if (cur.status == TunnelStatus.CONNECTED) {
                                            ServerServiceBridge.publishTunnelAddress(updatedPublicAddr)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            } catch (_: Throwable) {
                // Stream closed
            } finally {
                flushLogsNow()
            }
        }
    }

    private fun startExitWatcher(process: Process, profile: TunnelProfile) {
        watcherJob?.cancel()
        watcherJob = scope.launch(Dispatchers.IO) {
            val exitCode = runCatching { process.waitFor() }.getOrDefault(-1)
            runCatching { readerJob?.join() }
            if (activeProcess !== process) return@launch

            activeProcess = null
            ServerServiceBridge.publishTunnelAddress(null)

            val intentional = userRequestedStop.get()
            if (intentional || exitCode == 0) {
                appendLog("穿透进程已退出 (exit=$exitCode)", isError = false)
                _runtimeState.value = TunnelRuntimeState.IDLE
            } else {
                val lastErr = _runtimeState.value.errorMessage
                    ?: synchronized(logLock) { logBuffer.lastOrNull()?.text }
                    ?: "进程异常退出 (exit=$exitCode)"
                val msg = "穿透连接异常中断 (exit=$exitCode)：$lastErr"
                appendLog(msg, isError = true)
                _runtimeState.value = TunnelRuntimeState(
                    profileId = profile.id,
                    profileName = profile.name,
                    status = TunnelStatus.ERROR,
                    publicAddress = _runtimeState.value.publicAddress,
                    localPort = _runtimeState.value.localPort,
                    startedAtMs = null,
                    errorMessage = lastErr,
                )
            }
        }
    }

    private fun failTunnelStart(profile: TunnelProfile, localPort: Int, message: String) {
        appendLog(message, isError = true)
        _runtimeState.value = TunnelRuntimeState(
            profileId = profile.id,
            profileName = profile.name,
            status = TunnelStatus.ERROR,
            publicAddress = computeDisplayPublicAddress(profile),
            localPort = localPort,
            errorMessage = message,
        )
        ServerServiceBridge.publishTunnelAddress(null)
    }

    private suspend fun downloadAndInstallBinary(
        binaryKey: String,
        candidateUrls: List<String>,
        targetFile: File,
        expectedExecutableName: String?,
    ): Result<File> {
        downloadsCacheDir.mkdirs()
        val firstUrlName = candidateUrls.first().substringAfterLast('/').substringBefore('?').ifBlank { "$binaryKey.tar.gz" }
        val tempDownload = File(downloadsCacheDir, "${binaryKey}_${System.currentTimeMillis()}.download")

        try {
            _downloadProgress.value = TunnelBinaryProgress(
                binaryKey = binaryKey,
                stage = TunnelDownloadStage.DOWNLOADING,
                progress = 0.04f,
                message = "正在下载 ${TunnelBinarySpec.displayNameFor(binaryKey)}…",
            )

            var lastEmitMs = 0L
            HttpHelper.downloadFileWithFallback(
                httpClient = httpClient,
                urls = candidateUrls,
                destination = tempDownload,
                maxRetries = 3,
                onProgress = { read, total ->
                    val now = System.currentTimeMillis()
                    if (now - lastEmitMs >= 100L || (total > 0L && read >= total)) {
                        lastEmitMs = now
                        val ratio = if (total > 0L) (read.toFloat() / total.toFloat()).coerceIn(0f, 1f) else 0.4f
                        _downloadProgress.value = TunnelBinaryProgress(
                            binaryKey = binaryKey,
                            stage = TunnelDownloadStage.DOWNLOADING,
                            bytesDownloaded = read,
                            totalBytes = total,
                            progress = 0.05f + ratio * 0.65f,
                            message = "正在下载 ${TunnelBinarySpec.displayNameFor(binaryKey)}…",
                        )
                    }
                },
            )

            val installed = finalizeDownloadedPayload(
                binaryKey = binaryKey,
                payloadFile = tempDownload,
                fileNameHint = firstUrlName,
                targetFile = targetFile,
                expectedExecutableName = expectedExecutableName,
            )

            refreshBinaries()
            _downloadProgress.value = TunnelBinaryProgress(
                binaryKey = binaryKey,
                stage = TunnelDownloadStage.COMPLETED,
                progress = 1f,
                message = "${TunnelBinarySpec.displayNameFor(binaryKey)} 安装完成",
            )
            return Result.success(installed)
        } catch (ce: CancellationException) {
            _downloadProgress.value = null
            throw ce
        } catch (e: Throwable) {
            val msg = e.message ?: "下载安装穿透客户端失败"
            _downloadProgress.value = TunnelBinaryProgress(
                binaryKey = binaryKey,
                stage = TunnelDownloadStage.FAILED,
                message = msg,
                error = msg,
            )
            return Result.failure(e)
        } finally {
            tempDownload.delete()
        }
    }

    private fun finalizeDownloadedPayload(
        binaryKey: String,
        payloadFile: File,
        fileNameHint: String,
        targetFile: File,
        expectedExecutableName: String?,
    ): File {
        if (!payloadFile.isFile || payloadFile.length() == 0L) {
            throw IOException("下载或导入的文件为空")
        }

        targetFile.parentFile?.mkdirs()

        // 1. Raw ELF binary? Copy directly!
        if (isElfBinary(payloadFile)) {
            _downloadProgress.value = TunnelBinaryProgress(
                binaryKey = binaryKey,
                stage = TunnelDownloadStage.VERIFYING,
                progress = 0.85f,
                message = "正在安装可执行程序并设置权限…",
            )
            return installAtomically(payloadFile, targetFile)
        }

        // 2. Archive (.tar.gz / .tar.xz / .zip)? Extract into staging dir and locate executable!
        val stagingDir = File(downloadsCacheDir, "extract_${binaryKey}_${System.currentTimeMillis()}")
        try {
            _downloadProgress.value = TunnelBinaryProgress(
                binaryKey = binaryKey,
                stage = TunnelDownloadStage.EXTRACTING,
                progress = 0.75f,
                message = "正在解压穿透客户端压缩包…",
            )
            ArchiveExtractor.extract(
                archiveFile = payloadFile,
                destinationDir = stagingDir,
                fileNameHint = fileNameHint,
            )

            _downloadProgress.value = TunnelBinaryProgress(
                binaryKey = binaryKey,
                stage = TunnelDownloadStage.VERIFYING,
                progress = 0.90f,
                message = "正在定位并校验客户端二进制…",
            )
            val located = findExecutableInExtractedDir(stagingDir, expectedExecutableName)
                ?: throw IOException(
                    "压缩包中未找到可用的客户端可执行程序" +
                        if (expectedExecutableName != null) " ($expectedExecutableName)" else ""
                )

            return installAtomically(located, targetFile)
        } finally {
            stagingDir.deleteRecursively()
        }
    }

    private fun findExecutableInExtractedDir(dir: File, expectedName: String?): File? {
        val allFiles = dir.walkTopDown().filter { it.isFile && it.length() > 0L }.toList()
        if (allFiles.isEmpty()) return null

        if (!expectedName.isNullOrBlank()) {
            allFiles.firstOrNull { it.name.equals(expectedName, ignoreCase = true) }?.let { return it }
            allFiles.firstOrNull {
                it.name.lowercase(Locale.US).startsWith(expectedName.lowercase(Locale.US)) &&
                    !it.name.endsWith(".toml", ignoreCase = true) &&
                    !it.name.endsWith(".ini", ignoreCase = true) &&
                    !it.name.endsWith(".conf", ignoreCase = true) &&
                    !it.name.endsWith(".txt", ignoreCase = true) &&
                    !it.name.endsWith(".md", ignoreCase = true)
            }?.let { return it }
        }

        // Prefer ELF binaries, picking the largest (ignoring frps/nps server binaries when a client exists)
        val elfs = allFiles.filter { isElfBinary(it) }
        if (elfs.isNotEmpty()) {
            val clientElfs = elfs.filterNot {
                it.name.equals("frps", ignoreCase = true) || it.name.equals("nps", ignoreCase = true)
            }
            return (clientElfs.ifEmpty { elfs }).maxByOrNull { it.length() }
        }

        // Fallback for non-ELF test stubs: largest non-config file
        return allFiles.filterNot {
            val lower = it.name.lowercase(Locale.US)
            lower.endsWith(".toml") || lower.endsWith(".ini") || lower.endsWith(".conf") ||
                lower.endsWith(".txt") || lower.endsWith(".md") || lower.endsWith(".json")
        }.maxByOrNull { it.length() }
    }

    private fun installAtomically(source: File, targetFile: File): File {
        val tmp = File(targetFile.parentFile, "${targetFile.name}.tmp")
        source.copyTo(tmp, overwrite = true)
        chmodExecutable(tmp)
        if (targetFile.exists()) targetFile.delete()
        if (!tmp.renameTo(targetFile)) {
            tmp.copyTo(targetFile, overwrite = true)
            tmp.delete()
        }
        chmodExecutable(targetFile)
        return targetFile
    }

    private fun isElfBinary(file: File): Boolean {
        if (!file.isFile || file.length() < 4L) return false
        val magic = ByteArray(4)
        val read = runCatching { file.inputStream().use { it.read(magic) } }.getOrDefault(0)
        return read == 4 &&
            magic[0] == 0x7F.toByte() &&
            magic[1] == 'E'.code.toByte() &&
            magic[2] == 'L'.code.toByte() &&
            magic[3] == 'F'.code.toByte()
    }

    private fun chmodExecutable(file: File) {
        file.setReadable(true, false)
        file.setExecutable(true, false)
        runCatching {
            val osClass = Class.forName("android.system.Os")
            val chmodMethod = osClass.getMethod("chmod", String::class.java, Int::class.javaPrimitiveType)
            chmodMethod.invoke(null, file.absolutePath, 493) // 0755 octal
        }
    }

    private fun appendLog(text: String, isError: Boolean, immediate: Boolean = true) {
        val line = TunnelLogLine(
            id = logIdCounter.incrementAndGet(),
            timestampMs = System.currentTimeMillis(),
            isError = isError,
            text = text,
        )
        synchronized(logLock) {
            if (logBuffer.size >= MAX_LOG_LINES) {
                logBuffer.removeFirst()
            }
            logBuffer.addLast(line)
        }
        if (immediate) {
            flushLogsNow()
        } else if (flushJob?.isActive != true) {
            flushJob = scope.launch(Dispatchers.Default) {
                delay(60L)
                flushLogsNow()
            }
        }
    }

    private fun flushLogsNow() {
        _logs.value = synchronized(logLock) { logBuffer.toList() }
    }

    private fun loadProfilesFromDisk(): List<TunnelProfile> {
        val type = object : TypeToken<List<TunnelProfile>>() {}.type
        for (candidate in listOf(profilesFile, profilesBackupFile)) {
            if (!candidate.isFile) continue
            val parsed = runCatching {
                gson.fromJson<List<TunnelProfile>>(candidate.readText(StandardCharsets.UTF_8), type)
            }.getOrNull()
            if (parsed != null) return parsed
        }
        return emptyList()
    }

    private fun persistProfilesAtomically(list: List<TunnelProfile>) {
        tunnelsRootDir.mkdirs()
        val json = gson.toJson(list)
        val tmp = File(tunnelsRootDir, "profiles.json.tmp")
        FileOutputStream(tmp).use { fos ->
            fos.write(json.toByteArray(StandardCharsets.UTF_8))
            fos.flush()
            runCatching { fos.fd.sync() }
        }
        if (profilesFile.isFile) {
            runCatching { profilesFile.copyTo(profilesBackupFile, overwrite = true) }
        }
        if (!tmp.renameTo(profilesFile)) {
            tmp.copyTo(profilesFile, overwrite = true)
            tmp.delete()
        }
    }

    private fun sanitizeName(raw: String): String {
        val cleaned = raw.trim().replace(Regex("[^A-Za-z0-9._-]"), "_")
        return cleaned.ifBlank { "default" }.take(64)
    }

    data class ParsedTunnelLog(
        val detectedStatus: TunnelStatus? = null,
        val detectedPublicAddress: String? = null,
        val isError: Boolean = false,
        val errorDetail: String? = null,
    )

    companion object {
        const val MAX_LOG_LINES = 500

        private val CONNECTED_REGEX = Regex(
            """(?i)(start proxy success|login to server success|successful connection with server|connect to server .* success|tunnel started|隧道启动成功|连接成功|节点连接成功)"""
        )

        private val FATAL_ERROR_REGEX = Regex(
            """(?i)(login to server failed|start proxy error|authorization failed|validation key .* (invalid|incorrect)|connect to server error|dial tcp .* (refused|i/o timeout|no such host)|token .* invalid|failed to connect|认证失败|连接失败|密钥错误)"""
        )

        private val LOG_ERROR_LEVEL_REGEX = Regex(
            """(?i)(\[E\]|\bERROR\b|\bFATAL\b|failed|error:|refused|invalid|denied)"""
        )

        // Keep ':' away from '[' and ']' inside character classes so Android ICU PatternNative
        // never misinterprets '[:' or ':]' as a POSIX Unicode property expression.
        private val AUTO_ADDR_REGEX = Regex(
            """(?i)(?:remote(?:_addr|\s+address)?|public\s+address|连接地址|公网地址)\s*[=:：]\s*((?:\[[0-9:A-Fa-f]+\]|[A-Za-z0-9.-]+):\d{2,5})"""
        )

        fun computeDisplayPublicAddress(profile: TunnelProfile): String {
            if (profile.publicAddress.isNotBlank()) return profile.publicAddress.trim()
            if (profile.engineType == TunnelEngineType.FRPC_TOML &&
                profile.serverAddr.isNotBlank() &&
                profile.remotePort in 1..65535
            ) {
                return NetworkUtils.formatHostPort(profile.serverAddr, profile.remotePort)
            }
            return ""
        }

        /**
         * Builds the `frpc.toml` config for [TunnelEngineType.FRPC_TOML].
         * If [TunnelProfile.rawConfig] is non-blank, returns it verbatim after expanding `{local_port}`
         * and standard placeholders so power users can paste any TOML/INI config directly.
         */
        fun buildFrpcToml(
            profile: TunnelProfile,
            effectiveLocalPort: Int,
            resolvedServerIp: String? = null,
        ): String {
            val serverHost = resolvedServerIp?.takeIf { it.isNotBlank() } ?: profile.serverAddr.trim()
            if (profile.rawConfig.isNotBlank()) {
                return expandPlaceholders(
                    template = profile.rawConfig,
                    profile = profile,
                    effectiveLocalPort = effectiveLocalPort,
                    resolvedServerAddr = serverHost,
                )
            }

            val proto = profile.tunnelProtocol.trim().lowercase(Locale.US)
                .takeIf { it == "tcp" || it == "udp" } ?: "tcp"
            val proxyName = profile.proxyName.trim().ifBlank { "minecraft" }

            return buildString {
                appendLine("serverAddr = \"${escapeTomlString(serverHost)}\"")
                appendLine("serverPort = ${profile.serverPort.coerceIn(1, 65535)}")
                if (profile.authToken.isNotBlank()) {
                    appendLine("auth.method = \"token\"")
                    appendLine("auth.token = \"${escapeTomlString(profile.authToken.trim())}\"")
                }
                appendLine()
                appendLine("[[proxies]]")
                appendLine("name = \"${escapeTomlString(proxyName)}\"")
                appendLine("type = \"$proto\"")
                appendLine("localIP = \"127.0.0.1\"")
                appendLine("localPort = ${effectiveLocalPort.coerceIn(1, 65535)}")
                appendLine("remotePort = ${profile.remotePort.coerceIn(1, 65535)}")
            }
        }

        /**
         * Tokenizes a CLI argument string supporting single quotes `'...'`, double quotes `"..."`,
         * and backslash escapes inside double quotes.
         */
        fun tokenizeArgs(raw: String): List<String> {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return emptyList()

            val tokens = ArrayList<String>()
            val current = StringBuilder()
            var inSingle = false
            var inDouble = false
            var hasToken = false
            var i = 0

            while (i < trimmed.length) {
                val ch = trimmed[i]
                when {
                    inSingle -> {
                        if (ch == '\'') {
                            inSingle = false
                        } else {
                            current.append(ch)
                        }
                    }

                    inDouble -> {
                        if (ch == '\\' && i + 1 < trimmed.length) {
                            val next = trimmed[i + 1]
                            if (next == '"' || next == '\\') {
                                current.append(next)
                                i++
                            } else {
                                current.append(ch)
                            }
                        } else if (ch == '"') {
                            inDouble = false
                        } else {
                            current.append(ch)
                        }
                    }

                    ch == '\'' -> {
                        inSingle = true
                        hasToken = true
                    }

                    ch == '"' -> {
                        inDouble = true
                        hasToken = true
                    }

                    ch.isWhitespace() -> {
                        if (hasToken || current.isNotEmpty()) {
                            tokens.add(current.toString())
                            current.setLength(0)
                            hasToken = false
                        }
                    }

                    else -> {
                        current.append(ch)
                        hasToken = true
                    }
                }
                i++
            }

            if (hasToken || current.isNotEmpty()) {
                tokens.add(current.toString())
            }
            return tokens
        }

        /**
         * Expands template placeholders (`{local_port}`, `{server_addr}`, `{server_port}`,
         * `{remote_port}`, `{token}`, `{vkey}`).
         */
        fun expandPlaceholders(
            template: String,
            profile: TunnelProfile,
            effectiveLocalPort: Int,
            resolvedServerAddr: String = profile.serverAddr.trim(),
        ): String {
            return template
                .replace("{local_port}", effectiveLocalPort.toString())
                .replace("{server_addr}", resolvedServerAddr)
                .replace("{server_port}", profile.serverPort.toString())
                .replace("{remote_port}", profile.remotePort.toString())
                .replace("{token}", profile.authToken.trim())
                .replace("{vkey}", profile.authToken.trim())
        }

        /**
         * Builds the exact command vector for all 4 [TunnelEngineType] modes.
         */
        fun buildCommand(
            binaryFile: File,
            profile: TunnelProfile,
            effectiveLocalPort: Int,
            configFile: File? = null,
            resolvedServerAddr: String = profile.serverAddr.trim(),
        ): List<String> {
            return when (profile.engineType) {
                TunnelEngineType.FRPC_TOML -> {
                    val cfg = configFile
                        ?: throw IllegalArgumentException("FRPC_TOML 模式缺少配置文件路径")
                    listOf(binaryFile.absolutePath, "-c", cfg.absolutePath)
                }

                TunnelEngineType.FRPC_ARGS -> {
                    val expanded = expandPlaceholders(
                        template = profile.customArgs,
                        profile = profile,
                        effectiveLocalPort = effectiveLocalPort,
                        resolvedServerAddr = resolvedServerAddr,
                    )
                    val args = tokenizeArgs(expanded)
                    if (args.isEmpty()) {
                        throw IllegalArgumentException("请填写 FRP 启动参数（例如 -f 密钥:隧道ID 或 -u Token -p 隧道ID）")
                    }
                    listOf(binaryFile.absolutePath) + args
                }

                TunnelEngineType.NPC -> {
                    val host = resolvedServerAddr.trim()
                    if (host.isEmpty()) {
                        throw IllegalArgumentException("请填写 NPS 服务器地址")
                    }
                    if (profile.authToken.isBlank()) {
                        throw IllegalArgumentException("请填写 NPS 客户端密钥 (vkey)")
                    }
                    val endpoint = NetworkUtils.formatHostPort(host, profile.serverPort.coerceIn(1, 65535))
                    val type = profile.tunnelProtocol.trim().lowercase(Locale.US)
                        .takeIf { it == "tcp" || it == "tls" || it == "kcp" } ?: "tcp"
                    val base = mutableListOf(
                        binaryFile.absolutePath,
                        "-server=$endpoint",
                        "-vkey=${profile.authToken.trim()}",
                        "-type=$type",
                    )
                    if (profile.customArgs.isNotBlank()) {
                        val expandedExtra = expandPlaceholders(
                            template = profile.customArgs,
                            profile = profile,
                            effectiveLocalPort = effectiveLocalPort,
                            resolvedServerAddr = host,
                        )
                        base.addAll(tokenizeArgs(expandedExtra))
                    }
                    base
                }

                TunnelEngineType.CUSTOM_BINARY -> {
                    val expanded = expandPlaceholders(
                        template = profile.customArgs,
                        profile = profile,
                        effectiveLocalPort = effectiveLocalPort,
                        resolvedServerAddr = resolvedServerAddr,
                    )
                    val args = tokenizeArgs(expanded)
                    listOf(binaryFile.absolutePath) + args
                }
            }
        }

        /**
         * Classifies a single stdout/stderr line from `frpc`, `npc`, or custom tunnel clients
         * into connection status transitions, optional auto-detected public address, and error flags.
         */
        fun parseLogLineForState(line: String): ParsedTunnelLog {
            val clean = ServerLogParser.stripFormatting(line).trim()
            if (clean.isEmpty()) return ParsedTunnelLog()

            val detectedAddr = AUTO_ADDR_REGEX.find(clean)?.groupValues?.getOrNull(1)?.trim()

            if (FATAL_ERROR_REGEX.containsMatchIn(clean)) {
                return ParsedTunnelLog(
                    detectedStatus = TunnelStatus.ERROR,
                    detectedPublicAddress = detectedAddr,
                    isError = true,
                    errorDetail = clean,
                )
            }

            if (CONNECTED_REGEX.containsMatchIn(clean)) {
                return ParsedTunnelLog(
                    detectedStatus = TunnelStatus.CONNECTED,
                    detectedPublicAddress = detectedAddr,
                    isError = false,
                )
            }

            val isErr = LOG_ERROR_LEVEL_REGEX.containsMatchIn(clean)
            return ParsedTunnelLog(
                detectedStatus = null,
                detectedPublicAddress = detectedAddr,
                isError = isErr,
            )
        }

        private fun escapeTomlString(raw: String): String =
            raw.replace("\\", "\\\\").replace("\"", "\\\"")
    }
}
