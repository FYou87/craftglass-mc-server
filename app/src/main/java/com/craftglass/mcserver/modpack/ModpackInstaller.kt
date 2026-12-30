package com.craftglass.mcserver.modpack

import com.craftglass.mcserver.model.InstallProgress
import com.craftglass.mcserver.model.InstallStage
import com.craftglass.mcserver.model.JreVersion
import com.craftglass.mcserver.model.ModpackSummary
import com.craftglass.mcserver.model.ModpackVersion
import com.craftglass.mcserver.model.ServerCoreOption
import com.craftglass.mcserver.model.ServerInstance
import com.craftglass.mcserver.model.ServerLaunchMode
import com.craftglass.mcserver.model.ServerLoader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.ZipFile
import kotlin.coroutines.coroutineContext

/**
 * End-to-end Minecraft Modpack (`.mrpack`), Server Core (Paper/Purpur/Fabric/Forge/NeoForge/Vanilla),
 * and Smart Local Package (`.mrpack` / `.zip` / `.jar`) Installation Engine.
 */
class ModpackInstaller(
    private val serversRootDir: File,
    private val httpClient: OkHttpClient = HttpHelper.defaultHttpClient(),
    private val endpoints: MirrorEndpointResolver = MirrorEndpointResolver(),
    private val coreCatalog: ServerCoreCatalog = ServerCoreCatalog(httpClient, endpoints),
    private val mrpackParser: MrpackParser = MrpackParser(),
    private val forgePreparer: ForgeInstallerPreparer = ForgeInstallerPreparer(
        httpClient = httpClient,
        endpoints = endpoints,
        coreCatalog = coreCatalog,
        mrpackParser = mrpackParser,
    ),
) {

    private val _progress = MutableStateFlow(InstallProgress())
    val progress: StateFlow<InstallProgress> = _progress.asStateFlow()

    fun resetProgress() {
        _progress.value = InstallProgress()
    }

    /**
     * One-click Modrinth `.mrpack` modpack installation:
     * 1. Downloads `.mrpack` with mirror fallback + SHA1/SHA512 verification
     * 2. Parses `modrinth.index.json` and skips client-only mods
     * 3. Installs matching server loader (Fabric direct jar / Forge & NeoForge installer hook / Quilt / Vanilla)
     * 4. Downloads all server-compatible mods in parallel (concurrency = 5, retry up to 3x, SHA1 verified)
     * 5. Safely extracts `overrides/` and `server-overrides/` (zip-slip guarded)
     * 6. Writes `eula.txt` and initial `server.properties` and returns a ready-to-run [ServerInstance]
     */
    suspend fun installModpack(
        modpack: ModpackSummary,
        version: ModpackVersion,
        serverName: String,
        maxRamMb: Int,
        autoAcceptEula: Boolean,
        useMirror: Boolean,
        runInstallerHook: suspend (installerJar: File, workDir: File, jreVersion: JreVersion) -> Result<Unit>,
        minRamMb: Int = 512,
        port: Int = 25565,
        runCustomJavaHook: (suspend (args: List<String>, workDir: File, jreVersion: JreVersion) -> Result<Unit>)? = null,
    ): Result<ServerInstance> = withContext(Dispatchers.IO) {
        val instanceId = generateInstanceId(serverName.ifBlank { modpack.title })
        val serverDir = File(serversRootDir, instanceId)
        val tempDir = File(serversRootDir, ".tmp_$instanceId")

        try {
            updateProgress(
                stage = InstallStage.PREPARING,
                message = "正在准备整合包安装目录…",
                overallProgress = 0.03f,
            )
            serverDir.mkdirs()
            tempDir.mkdirs()

            val safePackName = sanitizeFileName(version.fileName.ifBlank { "${modpack.slug.ifBlank { "pack" }}.mrpack" })
            val mrpackFile = File(tempDir, safePackName)

            updateProgress(
                stage = InstallStage.DOWNLOADING_PACK,
                message = "正在下载整合包 ${modpack.title}…",
                currentItem = safePackName,
                totalBytes = version.fileSizeBytes,
                overallProgress = 0.06f,
            )

            val packUrls = endpoints.resolveDownloadCandidates(listOf(version.downloadUrl), useMirror)
            HttpHelper.downloadFileWithFallback(
                httpClient = httpClient,
                urls = packUrls,
                destination = mrpackFile,
                expectedSha1 = version.sha1,
                expectedSha512 = version.sha512,
                maxRetries = 6,
                onProgress = { read, total ->
                    val effectiveTotal = if (total > 0) total else version.fileSizeBytes
                    val ratio = if (effectiveTotal > 0) (read.toFloat() / effectiveTotal).coerceIn(0f, 1f) else 0.5f
                    updateProgress(
                        stage = InstallStage.DOWNLOADING_PACK,
                        message = "正在下载整合包 ${modpack.title}…",
                        currentItem = safePackName,
                        bytesDownloaded = read,
                        totalBytes = effectiveTotal,
                        overallProgress = 0.06f + ratio * 0.14f,
                    )
                },
            )

            val instance = installFromLocalMrpackFile(
                mrpackFile = mrpackFile,
                instanceId = instanceId,
                serverDir = serverDir,
                tempDir = tempDir,
                serverName = serverName.ifBlank { modpack.title },
                description = modpack.description,
                iconUrl = modpack.iconUrl,
                modpackProjectId = modpack.id,
                modpackVersionId = version.id,
                modpackTitle = modpack.title,
                minRamMb = minRamMb,
                maxRamMb = maxRamMb,
                port = port,
                autoAcceptEula = autoAcceptEula,
                useMirror = useMirror,
                runInstallerHook = runInstallerHook,
                runCustomJavaHook = runCustomJavaHook,
            )

            Result.success(instance)
        } catch (ce: CancellationException) {
            serverDir.deleteRecursively()
            updateProgress(
                stage = InstallStage.FAILED,
                message = "安装已取消",
                error = "用户取消了安装",
            )
            throw ce
        } catch (e: Throwable) {
            serverDir.deleteRecursively()
            updateProgress(
                stage = InstallStage.FAILED,
                message = "整合包安装失败",
                error = e.message ?: e.javaClass.simpleName,
            )
            Result.failure(e)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    /**
     * One-click installation of a standalone Minecraft server core:
     * Paper / Purpur / Fabric / Forge / NeoForge / Vanilla.
     */
    suspend fun installServerCore(
        core: ServerCoreOption,
        serverName: String,
        maxRamMb: Int,
        autoAcceptEula: Boolean,
        useMirror: Boolean,
        runInstallerHook: suspend (installerJar: File, workDir: File, jreVersion: JreVersion) -> Result<Unit>,
        minRamMb: Int = 512,
        port: Int = 25565,
    ): Result<ServerInstance> = withContext(Dispatchers.IO) {
        val instanceId = generateInstanceId(serverName.ifBlank { core.displayName })
        val serverDir = File(serversRootDir, instanceId)
        val tempDir = File(serversRootDir, ".tmp_$instanceId")

        try {
            updateProgress(
                stage = InstallStage.PREPARING,
                message = "正在创建服务端目录…",
                overallProgress = 0.05f,
            )
            serverDir.mkdirs()
            tempDir.mkdirs()

            val safeFileName = sanitizeFileName(core.fileName.ifBlank { "server.jar" })
            val requiredJava = if (core.requiredJavaVersion > 0) {
                core.requiredJavaVersion
            } else {
                McVersionUtils.detectRequiredJavaVersion(core.mcVersion)
            }
            val requiredJre = JreVersion.fromMajor(requiredJava)

            val launchTarget: LaunchTarget = if (core.isInstaller) {
                val installerJar = File(tempDir, safeFileName)
                updateProgress(
                    stage = InstallStage.DOWNLOADING_PACK,
                    message = "正在下载 ${core.displayName} 安装器…",
                    currentItem = safeFileName,
                    overallProgress = 0.15f,
                )
                val urls = buildCoreDownloadUrls(core, useMirror)
                HttpHelper.downloadFileWithFallback(
                    httpClient = httpClient,
                    urls = urls,
                    destination = installerJar,
                    maxRetries = 3,
                    onProgress = { read, total ->
                        val ratio = if (total > 0) (read.toFloat() / total).coerceIn(0f, 1f) else 0.5f
                        updateProgress(
                            stage = InstallStage.DOWNLOADING_PACK,
                            message = "正在下载 ${core.displayName} 安装器…",
                            currentItem = safeFileName,
                            bytesDownloaded = read,
                            totalBytes = total,
                            overallProgress = 0.15f + ratio * 0.35f,
                        )
                    },
                )

                val prepared = forgePreparer.prepareForOfflineInstall(
                    installerJar = installerJar,
                    serverDir = serverDir,
                    tempDir = tempDir,
                    useMirror = useMirror,
                    onProgress = { msg, done, total, bytes, totalBytes ->
                        val ratio = if (total > 0) (done.toFloat() / total).coerceIn(0f, 1f) else 0.5f
                        updateProgress(
                            stage = InstallStage.INSTALLING_LOADER,
                            message = msg,
                            currentItem = core.displayName,
                            completedCount = done,
                            totalCount = total,
                            bytesDownloaded = bytes,
                            totalBytes = totalBytes,
                            overallProgress = 0.50f + ratio * 0.22f,
                        )
                    },
                )

                updateProgress(
                    stage = InstallStage.INSTALLING_LOADER,
                    message = if (prepared.offlineReady) {
                        "正在本地构建 ${core.loader.displayName} 服务端（已离线缓存 ${prepared.preDownloadedLibraries} 个依赖库，请稍候）…"
                    } else {
                        "正在运行 ${core.loader.displayName} 服务端安装器（可能需要1-3分钟）…"
                    },
                    currentItem = safeFileName,
                    overallProgress = 0.74f,
                )
                val hookResult = runInstallerHook(prepared.installerJar, serverDir, requiredJre)
                if (hookResult.isFailure) {
                    throw IOException(
                        "${core.loader.displayName} 安装器执行失败: ${hookResult.exceptionOrNull()?.message}",
                        hookResult.exceptionOrNull(),
                    )
                }
                detectPostInstallerLaunchTarget(serverDir, core.loader)
            } else {
                val jarFile = File(serverDir, safeFileName)
                updateProgress(
                    stage = InstallStage.DOWNLOADING_PACK,
                    message = "正在下载 ${core.displayName}…",
                    currentItem = safeFileName,
                    overallProgress = 0.15f,
                )
                val urls = buildCoreDownloadUrls(core, useMirror)
                HttpHelper.downloadFileWithFallback(
                    httpClient = httpClient,
                    urls = urls,
                    destination = jarFile,
                    maxRetries = 3,
                    onProgress = { read, total ->
                        val ratio = if (total > 0) (read.toFloat() / total).coerceIn(0f, 1f) else 0.5f
                        updateProgress(
                            stage = InstallStage.DOWNLOADING_PACK,
                            message = "正在下载 ${core.displayName}…",
                            currentItem = safeFileName,
                            bytesDownloaded = read,
                            totalBytes = total,
                            overallProgress = 0.15f + ratio * 0.65f,
                        )
                    },
                )
                LaunchTarget(
                    mode = ServerLaunchMode.JAR,
                    jarFileName = safeFileName,
                    argsFilePath = null,
                    detectedLoader = core.loader,
                )
            }

            updateProgress(
                stage = InstallStage.CONFIGURING,
                message = "正在写入服务端配置与 EULA…",
                overallProgress = 0.90f,
            )
            writeEulaFile(serverDir, autoAcceptEula)
            ensureServerProperties(serverDir, serverName.ifBlank { core.displayName }, port)

            val instance = ServerInstance(
                id = instanceId,
                name = serverName.ifBlank { core.displayName },
                description = "${core.loader.displayName} ${core.mcVersion} 服务端",
                mcVersion = core.mcVersion,
                loader = launchTarget.detectedLoader,
                loaderVersion = core.buildId,
                requiredJavaVersion = requiredJava,
                launchMode = launchTarget.mode,
                jarFileName = launchTarget.jarFileName,
                argsFilePath = launchTarget.argsFilePath,
                minRamMb = minRamMb.coerceAtMost(maxRamMb),
                maxRamMb = maxRamMb,
                port = port,
                createdAt = System.currentTimeMillis(),
                directoryPath = serverDir.absolutePath,
                installedModCount = countInstalledModsOrPlugins(serverDir),
            )

            updateProgress(
                stage = InstallStage.COMPLETED,
                message = "${instance.name} 安装完成！",
                overallProgress = 1f,
            )
            Result.success(instance)
        } catch (ce: CancellationException) {
            serverDir.deleteRecursively()
            updateProgress(
                stage = InstallStage.FAILED,
                message = "安装已取消",
                error = "用户取消了安装",
            )
            throw ce
        } catch (e: Throwable) {
            serverDir.deleteRecursively()
            updateProgress(
                stage = InstallStage.FAILED,
                message = "服务端核心安装失败",
                error = e.message ?: e.javaClass.simpleName,
            )
            Result.failure(e)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    /**
     * Smart local package importer supporting:
     * - `.mrpack` files (full Modrinth modpack installer flow!)
     * - `.zip` server packs (single-root-folder unwrap, zip-slip protection, auto-detects server `.jar` or Forge/NeoForge `unix_args.txt`!)
     * - `.jar` standalone server jars (and Forge/NeoForge installer jars!)
     */
    suspend fun importLocalPackage(
        inputStream: InputStream,
        fileName: String,
        serverName: String,
        mcVersionHint: String = "1.21.1",
        maxRamMb: Int = 1536,
        autoAcceptEula: Boolean = true,
        useMirror: Boolean = true,
        runInstallerHook: suspend (installerJar: File, workDir: File, jreVersion: JreVersion) -> Result<Unit>,
        minRamMb: Int = 512,
        port: Int = 25565,
        runCustomJavaHook: (suspend (args: List<String>, workDir: File, jreVersion: JreVersion) -> Result<Unit>)? = null,
    ): Result<ServerInstance> = withContext(Dispatchers.IO) {
        val cleanName = sanitizeFileName(fileName.ifBlank { "imported.zip" })
        val resolvedServerName = serverName.ifBlank { cleanName.substringBeforeLast('.') }
        val instanceId = generateInstanceId(resolvedServerName)
        val serverDir = File(serversRootDir, instanceId)
        val tempDir = File(serversRootDir, ".tmp_$instanceId")

        try {
            updateProgress(
                stage = InstallStage.PREPARING,
                message = "正在读取本地文件 $cleanName…",
                currentItem = cleanName,
                overallProgress = 0.05f,
            )
            serverDir.mkdirs()
            tempDir.mkdirs()

            val localFile = File(tempDir, cleanName)
            copyStreamToFile(inputStream, localFile)

            val lower = cleanName.lowercase()
            val instance = when {
                lower.endsWith(".mrpack") || (lower.endsWith(".zip") && archiveContainsMrpackIndex(localFile)) -> {
                    installFromLocalMrpackFile(
                        mrpackFile = localFile,
                        instanceId = instanceId,
                        serverDir = serverDir,
                        tempDir = tempDir,
                        serverName = resolvedServerName,
                        description = "本地导入的整合包 ($cleanName)",
                        iconUrl = null,
                        modpackProjectId = null,
                        modpackVersionId = null,
                        modpackTitle = resolvedServerName,
                        minRamMb = minRamMb,
                        maxRamMb = maxRamMb,
                        port = port,
                        autoAcceptEula = autoAcceptEula,
                        useMirror = useMirror,
                        runInstallerHook = runInstallerHook,
                        runCustomJavaHook = runCustomJavaHook,
                    )
                }

                lower.endsWith(".zip") -> {
                    importLocalServerZip(
                        zipFile = localFile,
                        instanceId = instanceId,
                        serverDir = serverDir,
                        tempDir = tempDir,
                        serverName = resolvedServerName,
                        originalFileName = cleanName,
                        mcVersionHint = mcVersionHint,
                        minRamMb = minRamMb,
                        maxRamMb = maxRamMb,
                        port = port,
                        autoAcceptEula = autoAcceptEula,
                        useMirror = useMirror,
                        runInstallerHook = runInstallerHook,
                    )
                }

                lower.endsWith(".jar") -> {
                    importLocalServerJar(
                        jarFile = localFile,
                        instanceId = instanceId,
                        serverDir = serverDir,
                        tempDir = tempDir,
                        serverName = resolvedServerName,
                        originalFileName = cleanName,
                        mcVersionHint = mcVersionHint,
                        minRamMb = minRamMb,
                        maxRamMb = maxRamMb,
                        port = port,
                        autoAcceptEula = autoAcceptEula,
                        useMirror = useMirror,
                        runInstallerHook = runInstallerHook,
                    )
                }

                else -> throw IllegalArgumentException(
                    "不支持的导入格式：$cleanName（仅支持 .mrpack、.zip、.jar）",
                )
            }

            Result.success(instance)
        } catch (ce: CancellationException) {
            serverDir.deleteRecursively()
            updateProgress(
                stage = InstallStage.FAILED,
                message = "导入已取消",
                error = "用户取消了导入",
            )
            throw ce
        } catch (e: Throwable) {
            serverDir.deleteRecursively()
            updateProgress(
                stage = InstallStage.FAILED,
                message = "本地导入失败",
                error = e.message ?: e.javaClass.simpleName,
            )
            Result.failure(e)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    private suspend fun installFromLocalMrpackFile(
        mrpackFile: File,
        instanceId: String,
        serverDir: File,
        tempDir: File,
        serverName: String,
        description: String,
        iconUrl: String?,
        modpackProjectId: String?,
        modpackVersionId: String?,
        modpackTitle: String?,
        minRamMb: Int,
        maxRamMb: Int,
        port: Int,
        autoAcceptEula: Boolean,
        useMirror: Boolean,
        runInstallerHook: suspend (installerJar: File, workDir: File, jreVersion: JreVersion) -> Result<Unit>,
        runCustomJavaHook: (suspend (args: List<String>, workDir: File, jreVersion: JreVersion) -> Result<Unit>)?,
    ): ServerInstance {
        updateProgress(
            stage = InstallStage.RESOLVING_LOADER,
            message = "正在解析 modrinth.index.json 依赖…",
            overallProgress = 0.22f,
        )
        val manifest = mrpackParser.parseFromArchive(mrpackFile)
        val deps = manifest.dependencies
        val requiredJre = JreVersion.fromMajor(manifest.requiredJavaVersion)

        updateProgress(
            stage = InstallStage.INSTALLING_LOADER,
            message = "正在安装 ${deps.loader.displayName} ${deps.minecraft} 加载器…",
            overallProgress = 0.28f,
        )
        val launchTarget = installMrpackLoader(
            deps = deps,
            requiredJre = requiredJre,
            serverDir = serverDir,
            tempDir = tempDir,
            useMirror = useMirror,
            runInstallerHook = runInstallerHook,
            runCustomJavaHook = runCustomJavaHook,
        )

        // Download all server-compatible mods & files in parallel (Semaphore concurrency = 5)
        val serverFiles = manifest.serverFiles
        val totalFiles = serverFiles.size
        val totalExpectedBytes = serverFiles.sumOf { it.fileSize.coerceAtLeast(0L) }
        val completedCounter = AtomicInteger(0)
        val bytesCounter = AtomicLong(0L)

        updateProgress(
            stage = InstallStage.DOWNLOADING_MODS,
            message = "正在并行下载 $totalFiles 个服务端模组（已自动跳过 ${manifest.skippedClientOnlyCount} 个客户端文件）…",
            completedCount = 0,
            totalCount = totalFiles,
            totalBytes = totalExpectedBytes,
            overallProgress = 0.42f,
        )

        val semaphore = Semaphore(MOD_DOWNLOAD_CONCURRENCY)
        coroutineScope {
            serverFiles.map { entry ->
                async {
                    semaphore.withPermit {
                        coroutineContext.ensureActive()
                        val targetFile = mrpackParser.resolveSafePath(serverDir, entry.path)
                        val candidateUrls = endpoints.resolveDownloadCandidates(entry.downloads, useMirror)
                        if (candidateUrls.isEmpty()) {
                            if (entry.isServerOptional()) {
                                HttpHelper.logWarn("Skipping optional modpack file with empty downloads: ${entry.path}")
                                completedCounter.incrementAndGet()
                                return@withPermit
                            }
                            throw IOException("模组 ${entry.path} 缺少有效下载地址")
                        }
                        var lastReported = 0L
                        val dlResult = runCatching {
                            HttpHelper.downloadFileWithFallback(
                                httpClient = httpClient,
                                urls = candidateUrls,
                                destination = targetFile,
                                expectedSha1 = entry.sha1,
                                expectedSha512 = entry.sha512,
                                maxRetries = 5,
                                onProgress = { read, _ ->
                                    val delta = (read - lastReported).coerceAtLeast(0L)
                                    lastReported = read
                                    if (delta > 0L) {
                                        bytesCounter.addAndGet(delta)
                                    }
                                },
                            )
                        }
                        if (dlResult.isFailure) {
                            val err = dlResult.exceptionOrNull()
                            if (err is CancellationException) throw err
                            if (entry.isServerOptional()) {
                                HttpHelper.logWarn(
                                    "Optional server file failed to download and was skipped (${entry.path}): ${err?.message}",
                                )
                            } else {
                                throw IOException(
                                    "模组 ${entry.path} 下载失败: ${err?.message}",
                                    err,
                                )
                            }
                        }
                        val done = completedCounter.incrementAndGet()
                        val modRatio = if (totalFiles > 0) done.toFloat() / totalFiles else 1f
                        updateProgress(
                            stage = InstallStage.DOWNLOADING_MODS,
                            message = "正在下载服务端模组 ($done/$totalFiles)…",
                            currentItem = entry.path.substringAfterLast('/'),
                            completedCount = done,
                            totalCount = totalFiles,
                            bytesDownloaded = bytesCounter.get(),
                            totalBytes = totalExpectedBytes,
                            overallProgress = 0.42f + modRatio * 0.40f,
                        )
                    }
                }
            }.awaitAll()
        }

        // Safely extract overrides/ then server-overrides/
        updateProgress(
            stage = InstallStage.EXTRACTING_OVERRIDES,
            message = "正在解压整合包配置覆盖文件…",
            overallProgress = 0.85f,
        )
        extractMrpackOverrides(mrpackFile, serverDir)

        updateProgress(
            stage = InstallStage.CONFIGURING,
            message = "正在生成服务端配置与 EULA…",
            overallProgress = 0.94f,
        )
        writeEulaFile(serverDir, autoAcceptEula)
        ensureServerProperties(serverDir, serverName.ifBlank { manifest.name }, port)

        val instance = ServerInstance(
            id = instanceId,
            name = serverName.ifBlank { manifest.name },
            description = description.ifBlank { manifest.summary.orEmpty() },
            iconUrl = iconUrl,
            modpackProjectId = modpackProjectId,
            modpackVersionId = modpackVersionId,
            modpackTitle = modpackTitle ?: manifest.name,
            mcVersion = deps.minecraft,
            loader = launchTarget.detectedLoader,
            loaderVersion = deps.loaderVersion,
            requiredJavaVersion = manifest.requiredJavaVersion,
            launchMode = launchTarget.mode,
            jarFileName = launchTarget.jarFileName,
            argsFilePath = launchTarget.argsFilePath,
            minRamMb = minRamMb.coerceAtMost(maxRamMb),
            maxRamMb = maxRamMb,
            port = port,
            createdAt = System.currentTimeMillis(),
            directoryPath = serverDir.absolutePath,
            installedModCount = countInstalledModsOrPlugins(serverDir),
        )

        updateProgress(
            stage = InstallStage.COMPLETED,
            message = "${instance.name} 整合包安装完成！",
            completedCount = totalFiles,
            totalCount = totalFiles,
            overallProgress = 1f,
        )
        return instance
    }

    private suspend fun installMrpackLoader(
        deps: MrpackDependencies,
        requiredJre: JreVersion,
        serverDir: File,
        tempDir: File,
        useMirror: Boolean,
        runInstallerHook: suspend (installerJar: File, workDir: File, jreVersion: JreVersion) -> Result<Unit>,
        runCustomJavaHook: (suspend (args: List<String>, workDir: File, jreVersion: JreVersion) -> Result<Unit>)?,
    ): LaunchTarget {
        return when (deps.loader) {
            ServerLoader.FABRIC -> {
                val url = coreCatalog.resolveFabricServerJarUrl(deps.minecraft, deps.loaderVersion, useMirror)
                val targetJar = File(serverDir, "fabric-server-launch.jar")
                HttpHelper.downloadFileWithFallback(
                    httpClient = httpClient,
                    urls = listOf(url),
                    destination = targetJar,
                    maxRetries = 3,
                )
                LaunchTarget(
                    mode = ServerLaunchMode.JAR,
                    jarFileName = targetJar.name,
                    argsFilePath = null,
                    detectedLoader = ServerLoader.FABRIC,
                )
            }

            ServerLoader.FORGE -> {
                val installerJar = File(tempDir, "forge-${deps.minecraft}-${deps.loaderVersion}-installer.jar")
                val urls = endpoints.forgeInstallerUrls(deps.minecraft, deps.loaderVersion, useMirror)
                HttpHelper.downloadFileWithFallback(
                    httpClient = httpClient,
                    urls = urls,
                    destination = installerJar,
                    maxRetries = 3,
                )
                val prepared = forgePreparer.prepareForOfflineInstall(
                    installerJar = installerJar,
                    serverDir = serverDir,
                    tempDir = tempDir,
                    useMirror = useMirror,
                    onProgress = { msg, done, total, bytes, totalBytes ->
                        val ratio = if (total > 0) (done.toFloat() / total).coerceIn(0f, 1f) else 0.5f
                        updateProgress(
                            stage = InstallStage.INSTALLING_LOADER,
                            message = msg,
                            currentItem = "Forge ${deps.minecraft}-${deps.loaderVersion}",
                            completedCount = done,
                            totalCount = total,
                            bytesDownloaded = bytes,
                            totalBytes = totalBytes,
                            overallProgress = 0.28f + ratio * 0.08f,
                        )
                    },
                )
                updateProgress(
                    stage = InstallStage.INSTALLING_LOADER,
                    message = if (prepared.offlineReady) {
                        "正在本地构建 Forge 服务端（已缓存 ${prepared.preDownloadedLibraries} 个依赖库）…"
                    } else {
                        "正在运行 Forge 服务端安装器（可能需要1-3分钟）…"
                    },
                    currentItem = installerJar.name,
                    overallProgress = 0.37f,
                )
                val hookResult = runInstallerHook(prepared.installerJar, serverDir, requiredJre)
                if (hookResult.isFailure) {
                    throw IOException(
                        "Forge 安装器执行失败: ${hookResult.exceptionOrNull()?.message}",
                        hookResult.exceptionOrNull(),
                    )
                }
                detectPostInstallerLaunchTarget(serverDir, ServerLoader.FORGE)
            }

            ServerLoader.NEOFORGE -> {
                val installerJar = File(tempDir, "neoforge-${deps.loaderVersion}-installer.jar")
                val urls = endpoints.neoForgeInstallerUrls(deps.loaderVersion, useMirror, deps.minecraft)
                HttpHelper.downloadFileWithFallback(
                    httpClient = httpClient,
                    urls = urls,
                    destination = installerJar,
                    maxRetries = 3,
                )
                val prepared = forgePreparer.prepareForOfflineInstall(
                    installerJar = installerJar,
                    serverDir = serverDir,
                    tempDir = tempDir,
                    useMirror = useMirror,
                    onProgress = { msg, done, total, bytes, totalBytes ->
                        val ratio = if (total > 0) (done.toFloat() / total).coerceIn(0f, 1f) else 0.5f
                        updateProgress(
                            stage = InstallStage.INSTALLING_LOADER,
                            message = msg,
                            currentItem = "NeoForge ${deps.loaderVersion}",
                            completedCount = done,
                            totalCount = total,
                            bytesDownloaded = bytes,
                            totalBytes = totalBytes,
                            overallProgress = 0.28f + ratio * 0.08f,
                        )
                    },
                )
                updateProgress(
                    stage = InstallStage.INSTALLING_LOADER,
                    message = if (prepared.offlineReady) {
                        "正在本地构建 NeoForge 服务端（已缓存 ${prepared.preDownloadedLibraries} 个依赖库）…"
                    } else {
                        "正在运行 NeoForge 服务端安装器（可能需要1-3分钟）…"
                    },
                    currentItem = installerJar.name,
                    overallProgress = 0.37f,
                )
                val hookResult = runInstallerHook(prepared.installerJar, serverDir, requiredJre)
                if (hookResult.isFailure) {
                    throw IOException(
                        "NeoForge 安装器执行失败: ${hookResult.exceptionOrNull()?.message}",
                        hookResult.exceptionOrNull(),
                    )
                }
                detectPostInstallerLaunchTarget(serverDir, ServerLoader.NEOFORGE)
            }

            ServerLoader.QUILT -> {
                val installerUrl = runCatching { coreCatalog.resolveQuiltInstallerUrl() }.getOrNull()
                if (installerUrl != null && runCustomJavaHook != null) {
                    val installerJar = File(tempDir, "quilt-installer.jar")
                    HttpHelper.downloadFileWithFallback(
                        httpClient = httpClient,
                        urls = endpoints.resolveDownloadCandidates(listOf(installerUrl), useMirror),
                        destination = installerJar,
                        maxRetries = 3,
                    )
                    val args = listOf(
                        "-jar",
                        installerJar.absolutePath,
                        "install",
                        "server",
                        deps.minecraft,
                        deps.loaderVersion,
                        "--install-dir=${serverDir.absolutePath}",
                        "--download-server",
                    )
                    val hookResult = runCustomJavaHook(args, serverDir, requiredJre)
                    if (hookResult.isSuccess) {
                        val quiltJar = File(serverDir, "quilt-server-launch.jar")
                        if (quiltJar.isFile) {
                            return LaunchTarget(
                                mode = ServerLaunchMode.JAR,
                                jarFileName = quiltJar.name,
                                argsFilePath = null,
                                detectedLoader = ServerLoader.QUILT,
                            )
                        }
                    }
                }
                // Fallback to official Vanilla server jar if Quilt installer hook is unavailable.
                val vanillaUrl = coreCatalog.resolveVanillaServerJarUrl(deps.minecraft, useMirror)
                val targetJar = File(serverDir, "server.jar")
                HttpHelper.downloadFileWithFallback(
                    httpClient = httpClient,
                    urls = endpoints.resolveDownloadCandidates(listOf(vanillaUrl), useMirror),
                    destination = targetJar,
                    maxRetries = 3,
                )
                LaunchTarget(
                    mode = ServerLaunchMode.JAR,
                    jarFileName = targetJar.name,
                    argsFilePath = null,
                    detectedLoader = ServerLoader.VANILLA,
                )
            }

            else -> {
                val vanillaUrl = coreCatalog.resolveVanillaServerJarUrl(deps.minecraft, useMirror)
                val targetJar = File(serverDir, "server.jar")
                HttpHelper.downloadFileWithFallback(
                    httpClient = httpClient,
                    urls = endpoints.resolveDownloadCandidates(listOf(vanillaUrl), useMirror),
                    destination = targetJar,
                    maxRetries = 3,
                )
                LaunchTarget(
                    mode = ServerLaunchMode.JAR,
                    jarFileName = targetJar.name,
                    argsFilePath = null,
                    detectedLoader = ServerLoader.VANILLA,
                )
            }
        }
    }

    private suspend fun importLocalServerZip(
        zipFile: File,
        instanceId: String,
        serverDir: File,
        tempDir: File,
        serverName: String,
        originalFileName: String,
        mcVersionHint: String,
        minRamMb: Int,
        maxRamMb: Int,
        port: Int,
        autoAcceptEula: Boolean,
        useMirror: Boolean,
        runInstallerHook: suspend (installerJar: File, workDir: File, jreVersion: JreVersion) -> Result<Unit>,
    ): ServerInstance {
        updateProgress(
            stage = InstallStage.EXTRACTING_OVERRIDES,
            message = "正在解压服务端压缩包 $originalFileName…",
            currentItem = originalFileName,
            overallProgress = 0.25f,
        )
        extractZipWithSingleRootUnwrap(zipFile, serverDir)

        updateProgress(
            stage = InstallStage.RESOLVING_LOADER,
            message = "正在自动识别服务端核心与启动方式…",
            overallProgress = 0.65f,
        )

        var launchTarget = detectExistingLaunchTarget(serverDir)
        var detectedMcVersion = McVersionUtils.extractMcVersionFromFileName(
            launchTarget?.jarFileName ?: launchTarget?.argsFilePath ?: originalFileName,
            fallback = McVersionUtils.extractMcVersionFromFileName(originalFileName, mcVersionHint),
        )

        if (launchTarget == null) {
            val installerJar = findInstallerJar(serverDir)
                ?: throw IOException("压缩包中未检测到服务端 .jar 或 Forge/NeoForge unix_args.txt 启动文件")
            detectedMcVersion = McVersionUtils.extractMcVersionFromFileName(installerJar.name, detectedMcVersion)
            val inferredLoader = McVersionUtils.inferLoaderFromFileName(installerJar.name)
            val requiredJre = McVersionUtils.requiredJreVersion(detectedMcVersion)

            updateProgress(
                stage = InstallStage.INSTALLING_LOADER,
                message = "检测到安装器 ${installerJar.name}，正在预缓存依赖并执行安装…",
                currentItem = installerJar.name,
                overallProgress = 0.72f,
            )
            val prepared = forgePreparer.prepareForOfflineInstall(
                installerJar = installerJar,
                serverDir = serverDir,
                tempDir = tempDir,
                useMirror = useMirror,
            )
            val hookResult = runInstallerHook(prepared.installerJar, serverDir, requiredJre)
            if (hookResult.isFailure) {
                throw IOException(
                    "服务端安装器执行失败: ${hookResult.exceptionOrNull()?.message}",
                    hookResult.exceptionOrNull(),
                )
            }
            launchTarget = detectPostInstallerLaunchTarget(serverDir, inferredLoader)
        }

        val requiredJava = McVersionUtils.detectRequiredJavaVersion(detectedMcVersion)
        updateProgress(
            stage = InstallStage.CONFIGURING,
            message = "正在写入服务端配置与 EULA…",
            overallProgress = 0.92f,
        )
        writeEulaFile(serverDir, autoAcceptEula)
        ensureServerProperties(serverDir, serverName, port)

        val instance = ServerInstance(
            id = instanceId,
            name = serverName,
            description = "本地导入的 ZIP 服务端包 ($originalFileName)",
            mcVersion = detectedMcVersion,
            loader = launchTarget.detectedLoader,
            loaderVersion = "",
            requiredJavaVersion = requiredJava,
            launchMode = launchTarget.mode,
            jarFileName = launchTarget.jarFileName,
            argsFilePath = launchTarget.argsFilePath,
            minRamMb = minRamMb.coerceAtMost(maxRamMb),
            maxRamMb = maxRamMb,
            port = port,
            createdAt = System.currentTimeMillis(),
            directoryPath = serverDir.absolutePath,
            installedModCount = countInstalledModsOrPlugins(serverDir),
        )

        updateProgress(
            stage = InstallStage.COMPLETED,
            message = "${instance.name} 导入完成！",
            overallProgress = 1f,
        )
        return instance
    }

    private suspend fun importLocalServerJar(
        jarFile: File,
        instanceId: String,
        serverDir: File,
        tempDir: File,
        serverName: String,
        originalFileName: String,
        mcVersionHint: String,
        minRamMb: Int,
        maxRamMb: Int,
        port: Int,
        autoAcceptEula: Boolean,
        useMirror: Boolean,
        runInstallerHook: suspend (installerJar: File, workDir: File, jreVersion: JreVersion) -> Result<Unit>,
    ): ServerInstance {
        val detectedMcVersion = McVersionUtils.extractMcVersionFromFileName(originalFileName, mcVersionHint)
        val inferredLoader = McVersionUtils.inferLoaderFromFileName(originalFileName)
        val requiredJava = McVersionUtils.detectRequiredJavaVersion(detectedMcVersion)

        val launchTarget = if (isInstallerJarName(originalFileName)) {
            updateProgress(
                stage = InstallStage.INSTALLING_LOADER,
                message = "检测到核心安装器 $originalFileName，正在预缓存依赖并安装服务端…",
                currentItem = originalFileName,
                overallProgress = 0.45f,
            )
            val prepared = forgePreparer.prepareForOfflineInstall(
                installerJar = jarFile,
                serverDir = serverDir,
                tempDir = tempDir,
                useMirror = useMirror,
            )
            val hookResult = runInstallerHook(prepared.installerJar, serverDir, JreVersion.fromMajor(requiredJava))
            if (hookResult.isFailure) {
                throw IOException(
                    "安装器执行失败: ${hookResult.exceptionOrNull()?.message}",
                    hookResult.exceptionOrNull(),
                )
            }
            detectPostInstallerLaunchTarget(serverDir, inferredLoader)
        } else {
            updateProgress(
                stage = InstallStage.INSTALLING_LOADER,
                message = "正在复制服务端核心 $originalFileName…",
                currentItem = originalFileName,
                overallProgress = 0.50f,
            )
            val destJar = File(serverDir, originalFileName)
            jarFile.copyTo(destJar, overwrite = true)
            LaunchTarget(
                mode = ServerLaunchMode.JAR,
                jarFileName = destJar.name,
                argsFilePath = null,
                detectedLoader = inferredLoader,
            )
        }

        updateProgress(
            stage = InstallStage.CONFIGURING,
            message = "正在写入服务端配置与 EULA…",
            overallProgress = 0.90f,
        )
        writeEulaFile(serverDir, autoAcceptEula)
        ensureServerProperties(serverDir, serverName, port)

        val instance = ServerInstance(
            id = instanceId,
            name = serverName,
            description = "本地导入的核心 JAR ($originalFileName)",
            mcVersion = detectedMcVersion,
            loader = launchTarget.detectedLoader,
            loaderVersion = "",
            requiredJavaVersion = requiredJava,
            launchMode = launchTarget.mode,
            jarFileName = launchTarget.jarFileName,
            argsFilePath = launchTarget.argsFilePath,
            minRamMb = minRamMb.coerceAtMost(maxRamMb),
            maxRamMb = maxRamMb,
            port = port,
            createdAt = System.currentTimeMillis(),
            directoryPath = serverDir.absolutePath,
            installedModCount = countInstalledModsOrPlugins(serverDir),
        )

        updateProgress(
            stage = InstallStage.COMPLETED,
            message = "${instance.name} 导入完成！",
            overallProgress = 1f,
        )
        return instance
    }

    internal fun extractMrpackOverrides(mrpackFile: File, serverDir: File) {
        ZipFile(mrpackFile).use { zip ->
            val allEntries = zip.entries().asSequence().toList()
            // Extract `overrides/` first, then `server-overrides/` second so server-specific configs win.
            extractOverridePrefix(zip, allEntries, "overrides/", serverDir)
            extractOverridePrefix(zip, allEntries, "server-overrides/", serverDir)
        }
    }

    private fun extractOverridePrefix(
        zip: ZipFile,
        entries: List<java.util.zip.ZipEntry>,
        prefix: String,
        serverDir: File,
    ) {
        for (entry in entries) {
            if (entry.isDirectory) continue
            val normalizedName = entry.name.replace('\\', '/')
            if (!normalizedName.startsWith(prefix)) continue
            val relativePath = normalizedName.removePrefix(prefix)
            if (relativePath.isBlank()) continue
            val target = mrpackParser.resolveSafePath(serverDir, relativePath)
            target.parentFile?.mkdirs()
            zip.getInputStream(entry).use { input ->
                FileOutputStream(target).use { output ->
                    input.copyTo(output, BUFFER_SIZE)
                }
            }
        }
    }

    internal fun extractZipWithSingleRootUnwrap(zipFile: File, destDir: File) {
        ZipFile(zipFile).use { zip ->
            val entries = zip.entries().asSequence()
                .filter { entry ->
                    val name = entry.name.replace('\\', '/')
                    !name.startsWith("__MACOSX/") && !name.endsWith("/.DS_Store") && name != ".DS_Store"
                }
                .toList()

            val commonPrefix = detectSingleRootPrefix(entries.map { it.name.replace('\\', '/') })

            for (entry in entries) {
                val normalized = entry.name.replace('\\', '/')
                val stripped = if (commonPrefix != null) normalized.removePrefix(commonPrefix) else normalized
                if (stripped.isBlank()) continue

                if (entry.isDirectory) {
                    val dir = mrpackParser.resolveSafePath(destDir, stripped.trimEnd('/'))
                    dir.mkdirs()
                } else {
                    val target = mrpackParser.resolveSafePath(destDir, stripped)
                    target.parentFile?.mkdirs()
                    zip.getInputStream(entry).use { input ->
                        FileOutputStream(target).use { output ->
                            input.copyTo(output, BUFFER_SIZE)
                        }
                    }
                }
            }
        }
    }

    private fun detectSingleRootPrefix(normalizedNames: List<String>): String? {
        val nonEmpty = normalizedNames.filter { it.isNotBlank() }
        if (nonEmpty.isEmpty()) return null
        val firstSegments = nonEmpty.map { name ->
            val slash = name.indexOf('/')
            if (slash <= 0) return null // Root-level file exists -> do not unwrap
            name.substring(0, slash)
        }.toSet()
        return if (firstSegments.size == 1) "${firstSegments.first()}/" else null
    }

    private fun archiveContainsMrpackIndex(file: File): Boolean = runCatching {
        ZipFile(file).use { zip ->
            zip.getEntry(MrpackParser.INDEX_FILE_NAME) != null ||
                zip.entries().asSequence().any {
                    !it.isDirectory && it.name.replace('\\', '/').endsWith("/${MrpackParser.INDEX_FILE_NAME}")
                }
        }
    }.getOrDefault(false)

    internal fun detectPostInstallerLaunchTarget(
        serverDir: File,
        expectedLoader: ServerLoader,
    ): LaunchTarget {
        val unixArgs = findUnixArgsRelativePath(serverDir)
        if (unixArgs != null) {
            val loader = when {
                unixArgs.contains("neoforged", ignoreCase = true) -> ServerLoader.NEOFORGE
                unixArgs.contains("minecraftforge", ignoreCase = true) -> ServerLoader.FORGE
                else -> expectedLoader
            }
            return LaunchTarget(
                mode = ServerLaunchMode.ARGS_FILE,
                jarFileName = "",
                argsFilePath = unixArgs,
                detectedLoader = loader,
            )
        }
        val runnableJar = findBestServerJar(serverDir)
            ?: throw IOException(
                "安装器已完成，但未在目录中找到 unix_args.txt 或可启动服务端 JAR",
            )
        return LaunchTarget(
            mode = ServerLaunchMode.JAR,
            jarFileName = runnableJar.name,
            argsFilePath = null,
            detectedLoader = expectedLoader,
        )
    }

    internal fun detectExistingLaunchTarget(serverDir: File): LaunchTarget? {
        val unixArgs = findUnixArgsRelativePath(serverDir)
        if (unixArgs != null) {
            val loader = if (unixArgs.contains("neoforged", ignoreCase = true)) {
                ServerLoader.NEOFORGE
            } else {
                ServerLoader.FORGE
            }
            return LaunchTarget(
                mode = ServerLaunchMode.ARGS_FILE,
                jarFileName = "",
                argsFilePath = unixArgs,
                detectedLoader = loader,
            )
        }
        val jar = findBestServerJar(serverDir) ?: return null
        return LaunchTarget(
            mode = ServerLaunchMode.JAR,
            jarFileName = jar.name,
            argsFilePath = null,
            detectedLoader = McVersionUtils.inferLoaderFromFileName(jar.name),
        )
    }

    internal fun findUnixArgsRelativePath(serverDir: File): String? {
        val librariesDir = File(serverDir, "libraries")
        if (!librariesDir.isDirectory) return null
        val matches = librariesDir.walkTopDown()
            .filter { it.isFile && it.name == "unix_args.txt" }
            .toList()
        if (matches.isEmpty()) return null
        val preferred = matches.firstOrNull {
            val path = it.invariantSeparatorsPath.lowercase()
            path.contains("net/neoforged/neoforge") || path.contains("net/minecraftforge/forge")
        } ?: matches.first()
        return preferred.relativeTo(serverDir).invariantSeparatorsPath
    }

    private fun findBestServerJar(serverDir: File): File? {
        val jars = serverDir.listFiles()
            ?.filter { it.isFile && it.name.endsWith(".jar", ignoreCase = true) && !isInstallerJarName(it.name) }
            .orEmpty()
        if (jars.isEmpty()) return null

        val priorityNames = listOf(
            "fabric-server-launch.jar",
            "quilt-server-launch.jar",
            "server.jar",
        )
        for (preferred in priorityNames) {
            jars.firstOrNull { it.name.equals(preferred, ignoreCase = true) }?.let { return it }
        }
        val keywordPriority = listOf("paper", "purpur", "fabric", "quilt", "neoforge", "forge", "spigot", "mohist", "arclight")
        for (kw in keywordPriority) {
            jars.firstOrNull { it.name.lowercase().contains(kw) }?.let { return it }
        }
        return jars.maxByOrNull { it.length() }
    }

    private fun findInstallerJar(serverDir: File): File? {
        return serverDir.listFiles()
            ?.firstOrNull { it.isFile && it.name.endsWith(".jar", ignoreCase = true) && isInstallerJarName(it.name) }
    }

    private fun isInstallerJarName(name: String): Boolean {
        val lower = name.lowercase()
        return lower.endsWith(".jar") && lower.contains("installer")
    }

    private fun buildCoreDownloadUrls(core: ServerCoreOption, useMirror: Boolean): List<String> {
        return when (core.loader) {
            ServerLoader.FORGE -> endpoints.forgeInstallerUrls(core.mcVersion, core.buildId, useMirror)
            ServerLoader.NEOFORGE -> endpoints.neoForgeInstallerUrls(core.buildId, useMirror, core.mcVersion)
            else -> endpoints.resolveDownloadCandidates(listOf(core.downloadUrl), useMirror)
        }
    }

    private fun writeEulaFile(serverDir: File, accepted: Boolean) {
        val eulaFile = File(serverDir, "eula.txt")
        val content = buildString {
            appendLine("# Generated by CraftGlass MC Server")
            appendLine("# By changing the setting below to TRUE you are indicating your agreement to Minecraft EULA (https://aka.ms/MinecraftEULA).")
            appendLine("eula=${if (accepted) "true" else "false"}")
        }
        eulaFile.writeText(content, StandardCharsets.UTF_8)
    }

    private fun ensureServerProperties(serverDir: File, motd: String, port: Int) {
        val propsFile = File(serverDir, "server.properties")
        if (propsFile.isFile) {
            if (port != 25565) {
                val lines = propsFile.readLines(StandardCharsets.UTF_8).toMutableList()
                val idx = lines.indexOfFirst { it.trimStart().startsWith("server-port=") }
                if (idx >= 0) {
                    lines[idx] = "server-port=$port"
                } else {
                    lines.add("server-port=$port")
                }
                propsFile.writeText(lines.joinToString("\n") + "\n", StandardCharsets.UTF_8)
            }
            return
        }
        val cleanMotd = motd.replace('\n', ' ').replace('\r', ' ').trim()
        val content = buildString {
            appendLine("# CraftGlass Minecraft Server Properties")
            appendLine("motd=$cleanMotd")
            appendLine("server-port=$port")
            appendLine("gamemode=survival")
            appendLine("difficulty=normal")
            appendLine("max-players=20")
            appendLine("online-mode=true")
            appendLine("pvp=true")
            appendLine("view-distance=8")
            appendLine("simulation-distance=6")
            appendLine("level-name=world")
            appendLine("allow-nether=true")
            appendLine("white-list=false")
            appendLine("spawn-protection=16")
            appendLine("enable-command-block=true")
        }
        propsFile.writeText(content, StandardCharsets.UTF_8)
    }

    private fun countInstalledModsOrPlugins(serverDir: File): Int {
        val modsCount = File(serverDir, "mods").listFiles()
            ?.count { it.isFile && it.name.endsWith(".jar", ignoreCase = true) } ?: 0
        val pluginsCount = File(serverDir, "plugins").listFiles()
            ?.count { it.isFile && it.name.endsWith(".jar", ignoreCase = true) } ?: 0
        return modsCount + pluginsCount
    }

    private fun copyStreamToFile(input: InputStream, dest: File) {
        dest.parentFile?.mkdirs()
        FileOutputStream(dest).use { out ->
            input.copyTo(out, BUFFER_SIZE)
            out.flush()
        }
    }

    private fun generateInstanceId(nameHint: String): String {
        val slug = nameHint.lowercase()
            .replace(Regex("[^a-z0-9]+"), "-")
            .trim('-')
            .take(24)
            .ifEmpty { "srv" }
        val suffix = UUID.randomUUID().toString().substring(0, 8)
        return "${slug}_$suffix"
    }

    private fun sanitizeFileName(raw: String): String {
        val base = raw.replace('\\', '/').substringAfterLast('/')
        return base.replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "file.bin" }
    }

    private fun updateProgress(
        stage: InstallStage,
        message: String,
        currentItem: String? = null,
        completedCount: Int = 0,
        totalCount: Int = 0,
        bytesDownloaded: Long = 0L,
        totalBytes: Long = 0L,
        overallProgress: Float = 0f,
        error: String? = null,
    ) {
        _progress.value = InstallProgress(
            stage = stage,
            message = message,
            currentItem = currentItem,
            completedCount = completedCount,
            totalCount = totalCount,
            bytesDownloaded = bytesDownloaded,
            totalBytes = totalBytes,
            overallProgress = overallProgress.coerceIn(0f, 1f),
            error = error,
        )
    }

    internal data class LaunchTarget(
        val mode: ServerLaunchMode,
        val jarFileName: String,
        val argsFilePath: String?,
        val detectedLoader: ServerLoader,
    )

    companion object {
        private const val MOD_DOWNLOAD_CONCURRENCY = 4
        private const val BUFFER_SIZE = 16 * 1024
    }
}
