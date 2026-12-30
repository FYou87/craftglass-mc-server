package com.craftglass.mcserver.runtime

import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import com.craftglass.mcserver.model.JreDownloadProgress
import com.craftglass.mcserver.model.JreDownloadStage
import com.craftglass.mcserver.model.JreRuntimeInfo
import com.craftglass.mcserver.model.JreVersion
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit

/**
 * Manages real Android Bionic OpenJDK JRE 17 & JRE 21 runtimes stored under:
 * - `filesDir/runtimes/jre17`
 * - `filesDir/runtimes/jre21`
 *
 * Supports one-click download from verified GitHub releases with China mirror prefix fallback,
 * local `.tar.xz`/`.tar.gz`/`.zip` archive import, POSIX permission repair (`chmod 0755`),
 * `LD_LIBRARY_PATH` environment setup, and live `java -version` verification.
 */
class JreManager internal constructor(
    private val runtimesRootDir: File,
    private val cacheRootDir: File,
    private val okHttpClient: OkHttpClient,
    private val supportedAbisProvider: () -> List<String>,
    private val appContext: Context? = null,
) {

    constructor(
        context: Context,
        okHttpClient: OkHttpClient = defaultOkHttpClient(),
    ) : this(
        runtimesRootDir = File(context.filesDir, "runtimes"),
        cacheRootDir = File(context.cacheDir, "jre-downloads"),
        okHttpClient = okHttpClient,
        supportedAbisProvider = { Build.SUPPORTED_ABIS?.toList().orEmpty() },
        appContext = context.applicationContext,
    )

    private val operationMutex = Mutex()

    private val _runtimes = MutableStateFlow<Map<JreVersion, JreRuntimeInfo>>(emptyMap())
    val runtimes: StateFlow<Map<JreVersion, JreRuntimeInfo>> = _runtimes.asStateFlow()

    private val _downloadProgress = MutableStateFlow<JreDownloadProgress?>(null)
    val downloadProgress: StateFlow<JreDownloadProgress?> = _downloadProgress.asStateFlow()

    init {
        refreshRuntimes()
    }

    fun getPrimaryAbi(): String = JreDownloadSpec.resolveBestAbi(supportedAbisProvider())

    /**
     * Ensures the ARM64 Bionic heap-tagging preload shim (`libcraftglass_notags.so`) is installed
     * on Android 11+ ARM64 devices so standalone OpenJDK 17/21 child processes never abort with
     * `Pointer tag for ... was truncated`.
     */
    fun getHeapTaggingPreloadLib(): File? = Arm64HeapTaggingFix.ensureInstalled(
        runtimesRootDir = runtimesRootDir,
        abi = getPrimaryAbi(),
    )

    fun getRuntimeDirectory(version: JreVersion): File = when (version) {
        JreVersion.JAVA_17 -> File(runtimesRootDir, "jre17")
        JreVersion.JAVA_21 -> File(runtimesRootDir, "jre21")
    }

    /**
     * Locates the effective `JAVA_HOME` for an installed [version] (handles both root `bin/java`
     * and nested `jre/bin/java` layouts from custom imports).
     */
    fun getJreHome(version: JreVersion): File? {
        val dir = getRuntimeDirectory(version)
        return resolveJreHomeInDirectory(dir)
    }

    /**
     * Locates the `bin/java` executable for an installed [version], or returns `null` if absent.
     */
    fun getJavaBinary(version: JreVersion): File? {
        val home = getJreHome(version) ?: return null
        val javaBin = File(home, "bin/java")
        return javaBin.takeIf { it.isFile }
    }

    fun isInstalled(version: JreVersion): Boolean = getJavaBinary(version) != null

    /**
     * Scans disk for installed JRE 17 & JRE 21 runtimes and updates [runtimes].
     */
    fun refreshRuntimes(): Map<JreVersion, JreRuntimeInfo> {
        val abi = getPrimaryAbi()
        val result = LinkedHashMap<JreVersion, JreRuntimeInfo>()
        for (version in JreVersion.entries) {
            result[version] = inspectRuntime(version, abi)
        }
        _runtimes.value = result
        return result
    }

    fun clearDownloadProgress() {
        _downloadProgress.value = null
    }

    /**
     * Downloads, extracts, repairs permissions, and verifies the real Android Bionic JRE [version].
     * Automatically tries China GitHub mirrors first when [useMirror] is true and falls back to
     * direct GitHub release URLs if any mirror fails.
     */
    suspend fun installJre(
        version: JreVersion,
        useMirror: Boolean = true,
        customMirrorUrl: String = "",
    ): Result<JreRuntimeInfo> = operationMutex.withLock {
        withContext(Dispatchers.IO) {
            val abi = getPrimaryAbi()
            val candidates = JreDownloadSpec.buildCandidateUrls(
                version = version,
                abi = abi,
                useChinaMirror = useMirror,
                customMirrorUrl = customMirrorUrl,
            )

            emitProgress(
                JreDownloadProgress(
                    version = version,
                    stage = JreDownloadStage.RESOLVING,
                    progress = 0.02f,
                    message = "正在解析 ${version.displayName} ($abi) 下载源...",
                )
            )

            if (!cacheRootDir.exists()) cacheRootDir.mkdirs()
            val archiveFile = File(cacheRootDir, "jre${version.major}-$abi.tar.xz.download")

            var downloadSuccess = false
            val errors = mutableListOf<String>()

            for ((index, url) in candidates.withIndex()) {
                val sourceLabel = describeSource(url)
                emitProgress(
                    JreDownloadProgress(
                        version = version,
                        stage = JreDownloadStage.DOWNLOADING,
                        progress = 0.05f,
                        message = "正在从 $sourceLabel 下载 (${index + 1}/${candidates.size})...",
                    )
                )

                val attempt = downloadWithProgress(
                    url = url,
                    targetFile = archiveFile,
                    version = version,
                    sourceLabel = sourceLabel,
                )
                if (attempt.isSuccess) {
                    downloadSuccess = true
                    break
                } else {
                    val err = attempt.exceptionOrNull()?.message ?: "未知网络错误"
                    errors.add("$sourceLabel: $err")
                    archiveFile.delete()
                }
            }

            if (!downloadSuccess) {
                val summary = "所有下载源均失败 (${errors.take(3).joinToString(" | ")})"
                emitProgress(
                    JreDownloadProgress(
                        version = version,
                        stage = JreDownloadStage.FAILED,
                        progress = 0f,
                        message = "下载失败，可尝试切换镜像源或本地导入 JRE 压缩包",
                        error = summary,
                    )
                )
                return@withContext Result.failure(IOException(summary))
            }

            try {
                installFromArchiveFile(
                    version = version,
                    archiveFile = archiveFile,
                    fileNameHint = "jre${version.major}-android-$abi.tar.xz",
                )
            } finally {
                archiveFile.delete()
            }
        }
    }

    /**
     * Imports a user-provided local `.tar.xz`, `.tar.gz`, or `.zip` JRE archive from [inputStream].
     */
    suspend fun importLocalJre(
        version: JreVersion,
        inputStream: InputStream,
        fileName: String,
    ): Result<JreRuntimeInfo> = operationMutex.withLock {
        withContext(Dispatchers.IO) {
            if (!cacheRootDir.exists()) cacheRootDir.mkdirs()
            val tempArchive = File(cacheRootDir, "import-jre${version.major}-${System.currentTimeMillis()}.bin")
            try {
                emitProgress(
                    JreDownloadProgress(
                        version = version,
                        stage = JreDownloadStage.DOWNLOADING,
                        progress = 0.15f,
                        message = "正在读取本地 JRE 压缩包: $fileName",
                    )
                )
                BufferedOutputStream(FileOutputStream(tempArchive), 64 * 1024).use { bos ->
                    inputStream.copyTo(bos, 64 * 1024)
                }
                installFromArchiveFile(
                    version = version,
                    archiveFile = tempArchive,
                    fileNameHint = fileName,
                )
            } catch (t: Throwable) {
                emitProgress(
                    JreDownloadProgress(
                        version = version,
                        stage = JreDownloadStage.FAILED,
                        message = "本地导入失败",
                        error = t.message ?: t.javaClass.simpleName,
                    )
                )
                Result.failure(t)
            } finally {
                tempArchive.delete()
            }
        }
    }

    /**
     * Convenience SAF [Uri] overload for Android UI file pickers.
     */
    suspend fun importLocalJre(version: JreVersion, uri: Uri): Result<JreRuntimeInfo> {
        val ctx = appContext
            ?: return Result.failure(IllegalStateException("Context 不可用，无法读取 Uri"))
        val fileName = resolveDisplayName(ctx, uri) ?: "jre-import.tar.xz"
        val stream = ctx.contentResolver.openInputStream(uri)
            ?: return Result.failure(IOException("无法打开所选文件: $fileName"))
        return stream.use { importLocalJre(version, it, fileName) }
    }

    /**
     * Runs `java -version` using the configured Bionic `LD_LIBRARY_PATH` environment to verify
     * that the extracted JRE actually executes on this device.
     */
    suspend fun verifyJavaBinary(version: JreVersion): Result<String> = withContext(Dispatchers.IO) {
        val jreHome = getJreHome(version)
            ?: return@withContext Result.failure(
                IllegalStateException("${version.displayName} 尚未安装")
            )
        val javaBin = File(jreHome, "bin/java")
        if (!javaBin.isFile) {
            return@withContext Result.failure(
                IllegalStateException("未找到 Java 可执行文件: ${javaBin.absolutePath}")
            )
        }

        fixJrePermissions(jreHome)

        val tempDir = File(cacheRootDir, "verify-tmp").apply { mkdirs() }
        val env = ServerLaunchCommandBuilder.buildJreEnvironment(
            jreHome = jreHome,
            tempDir = tempDir,
            baseEnv = System.getenv(),
            preloadLib = getHeapTaggingPreloadLib(),
        )

        val pb = ProcessBuilder(javaBin.absolutePath, "-Djava.net.preferIPv4Stack=true", "-version")
        pb.directory(jreHome)
        pb.redirectErrorStream(true)
        env.forEach { (k, v) -> pb.environment()[k] = v }

        var process: Process? = null
        try {
            process = pb.start()
            val activeProc = process
            val output = StringBuilder()
            runInterruptible(Dispatchers.IO) {
                BufferedReader(InputStreamReader(activeProc.inputStream, StandardCharsets.UTF_8)).use { br ->
                    while (true) {
                        val line = br.readLine() ?: break
                        if (output.isNotEmpty()) output.append('\n')
                        output.append(line)
                    }
                }
            }
            val finished = runInterruptible(Dispatchers.IO) {
                activeProc.waitFor(15, TimeUnit.SECONDS)
            }
            if (!finished) {
                activeProc.destroyForcibly()
                return@withContext Result.failure(IOException("验证 java -version 超时"))
            }
            val exitCode = activeProc.exitValue()
            val text = output.toString().trim()
            if (exitCode != 0) {
                return@withContext Result.failure(
                    IOException("java -version 执行失败 (exit=$exitCode): $text")
                )
            }

            // Persist verified output for instant inspection on next app launch
            runCatching {
                File(getRuntimeDirectory(version), VERSION_MARKER_FILE)
                    .writeText(text, StandardCharsets.UTF_8)
            }
            refreshRuntimes()
            Result.success(text)
        } catch (ce: CancellationException) {
            process?.destroyForcibly()
            throw ce
        } catch (t: Throwable) {
            process?.destroyForcibly()
            Result.failure(
                IOException(
                    "无法执行 Java 二进制 (${t.message})。请确认设备架构与 targetSdk=28 环境正常。",
                    t,
                )
            )
        }
    }

    suspend fun uninstallJre(version: JreVersion): Boolean = operationMutex.withLock {
        withContext(Dispatchers.IO) {
            val dir = getRuntimeDirectory(version)
            val deleted = !dir.exists() || dir.deleteRecursively()
            refreshRuntimes()
            deleted
        }
    }

    /**
     * Convenience bridge allowing `modpack-engine` or `app-ui` to execute Forge/NeoForge/Quilt
     * server installers using the installed Android Bionic JRE.
     */
    suspend fun runModLoaderInstaller(
        installerJar: File,
        workDir: File,
        jreVersion: JreVersion,
        extraArgs: List<String> = listOf("--installServer"),
        mirrorUrl: String? = null,
        maxRamMb: Int = ServerLaunchCommandBuilder.DEFAULT_INSTALLER_MAX_RAM_MB,
        timeoutMs: Long = ServerLaunchCommandBuilder.DEFAULT_INSTALLER_TIMEOUT_MS,
        onOutputLine: ((String) -> Unit)? = null,
    ): Result<ServerLaunchCommandBuilder.InstallerExecutionResult> {
        val jreHome = getJreHome(jreVersion)
            ?: return Result.failure(
                IllegalStateException("需要先安装 ${jreVersion.displayName} 运行环境才能执行加载器安装器")
            )
        val javaBin = File(jreHome, "bin/java")
        fixJrePermissions(jreHome)
        return ServerLaunchCommandBuilder.runServerInstaller(
            javaBin = javaBin,
            installerJar = installerJar,
            workDir = workDir,
            jreHome = jreHome,
            tempDir = File(workDir, ".tmp"),
            extraArgs = extraArgs,
            maxRamMb = maxRamMb,
            timeoutMs = timeoutMs,
            mirrorUrl = mirrorUrl,
            preloadLib = getHeapTaggingPreloadLib(),
            onOutputLine = onOutputLine,
        )
    }

    private suspend fun installFromArchiveFile(
        version: JreVersion,
        archiveFile: File,
        fileNameHint: String,
    ): Result<JreRuntimeInfo> {
        val targetDir = getRuntimeDirectory(version)
        val stagingDir = File(runtimesRootDir, "${targetDir.name}.staging")
        val backupDir = File(runtimesRootDir, "${targetDir.name}.old")

        if (stagingDir.exists()) stagingDir.deleteRecursively()
        stagingDir.mkdirs()

        try {
            emitProgress(
                JreDownloadProgress(
                    version = version,
                    stage = JreDownloadStage.EXTRACTING,
                    progress = 0.72f,
                    message = "正在解压 ${version.displayName} 运行环境...",
                )
            )

            ArchiveExtractor.extract(
                archiveFile = archiveFile,
                destinationDir = stagingDir,
                fileNameHint = fileNameHint,
            ) { count, _ ->
                if (count % 40 == 0) {
                    val estProgress = (0.72f + (count / 600f).coerceAtMost(0.20f))
                    emitProgress(
                        JreDownloadProgress(
                            version = version,
                            stage = JreDownloadStage.EXTRACTING,
                            progress = estProgress,
                            message = "正在解压运行环境文件 ($count 项)...",
                        )
                    )
                }
            }

            ArchiveExtractor.unwrapSingleTopLevelDirectoryIfNeeded(stagingDir, "bin/java")
            val stagingHome = resolveJreHomeInDirectory(stagingDir)
                ?: throw IOException("压缩包内未找到 bin/java，请确认是有效的 Android/Linux JRE 压缩包")

            fixJrePermissions(stagingHome)

            // Atomic swap into final runtimes directory
            if (backupDir.exists()) backupDir.deleteRecursively()
            if (targetDir.exists()) {
                if (!targetDir.renameTo(backupDir)) {
                    targetDir.deleteRecursively()
                }
            }
            if (!stagingDir.renameTo(targetDir)) {
                stagingDir.copyRecursively(targetDir, overwrite = true)
                stagingDir.deleteRecursively()
            }
            if (backupDir.exists()) backupDir.deleteRecursively()

            emitProgress(
                JreDownloadProgress(
                    version = version,
                    stage = JreDownloadStage.VERIFYING,
                    progress = 0.95f,
                    message = "正在校验 ${version.displayName} 二进制可执行性...",
                )
            )

            val verifyResult = verifyJavaBinary(version)
            val updatedMap = refreshRuntimes()
            val info = updatedMap.getValue(version)

            if (verifyResult.isFailure) {
                val warnMsg = verifyResult.exceptionOrNull()?.message ?: "校验未通过"
                // On non-Android JVM tests or mismatched arch imports, report clear failure if binary cannot run
                emitProgress(
                    JreDownloadProgress(
                        version = version,
                        stage = JreDownloadStage.FAILED,
                        progress = 1f,
                        message = "已解压但校验失败：$warnMsg",
                        error = warnMsg,
                    )
                )
                return Result.failure(IOException("JRE 解压完成但无法执行校验: $warnMsg"))
            }

            emitProgress(
                JreDownloadProgress(
                    version = version,
                    stage = JreDownloadStage.READY,
                    progress = 1f,
                    message = "${version.displayName} 安装并校验完成",
                )
            )
            return Result.success(info)
        } catch (t: Throwable) {
            stagingDir.deleteRecursively()
            if (!targetDir.exists() && backupDir.exists()) {
                backupDir.renameTo(targetDir)
            }
            emitProgress(
                JreDownloadProgress(
                    version = version,
                    stage = JreDownloadStage.FAILED,
                    progress = 0f,
                    message = "安装失败",
                    error = t.message ?: t.javaClass.simpleName,
                )
            )
            return Result.failure(t)
        }
    }

    private fun downloadWithProgress(
        url: String,
        targetFile: File,
        version: JreVersion,
        sourceLabel: String,
    ): Result<Unit> {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", "CraftGlassMCServer/1.0 Android")
            .get()
            .build()

        return try {
            okHttpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    return Result.failure(IOException("HTTP ${response.code}"))
                }
                val contentType = response.header("Content-Type").orEmpty().lowercase()
                if (contentType.contains("text/html")) {
                    return Result.failure(IOException("镜像返回了无效 HTML 页面而非压缩包"))
                }
                val body = response.body
                    ?: return Result.failure(IOException("响应体为空"))
                val totalBytes = body.contentLength()
                if (totalBytes in 1 until 1024 * 1024) {
                    return Result.failure(IOException("文件体积异常过小 ($totalBytes B)"))
                }

                targetFile.parentFile?.mkdirs()
                val buffer = ByteArray(64 * 1024)
                var downloaded = 0L
                var lastEmitTime = 0L

                BufferedOutputStream(FileOutputStream(targetFile), 64 * 1024).use { bos ->
                    body.byteStream().use { input ->
                        while (true) {
                            val read = input.read(buffer)
                            if (read <= 0) break
                            bos.write(buffer, 0, read)
                            downloaded += read

                            val now = System.currentTimeMillis()
                            if (now - lastEmitTime >= 120L) {
                                lastEmitTime = now
                                val ratio = if (totalBytes > 0L) {
                                    (downloaded.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
                                } else {
                                    0.35f
                                }
                                emitProgress(
                                    JreDownloadProgress(
                                        version = version,
                                        stage = JreDownloadStage.DOWNLOADING,
                                        bytesDownloaded = downloaded,
                                        totalBytes = totalBytes.coerceAtLeast(0L),
                                        progress = 0.05f + ratio * 0.65f,
                                        message = "正在从 $sourceLabel 下载 (${formatMb(downloaded)} / ${
                                            if (totalBytes > 0) formatMb(totalBytes) else "未知"
                                        })",
                                    )
                                )
                            }
                        }
                    }
                }

                if (downloaded < 64 * 1024L && totalBytes <= 0L) {
                    return Result.failure(IOException("下载的文件过小，可能不是有效 JRE 压缩包"))
                }
                Result.success(Unit)
            }
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    /**
     * Repairs POSIX executable bits (`0755`) on binaries in `bin/`, `lib/jspawnhelper`, `lib/jexec`,
     * and shared libraries (`.so`) so Android's dynamic linker and `execve()` succeed cleanly.
     */
    internal fun fixJrePermissions(jreHome: File) {
        val binDir = File(jreHome, "bin")
        if (binDir.isDirectory) {
            binDir.listFiles()?.forEach { file ->
                if (file.isFile) {
                    chmodExecutable(file)
                }
            }
        }

        val libDir = File(jreHome, "lib")
        if (libDir.isDirectory) {
            libDir.walkTopDown().forEach { file ->
                if (file.isFile) {
                    val name = file.name
                    if (name == "jspawnhelper" ||
                        name == "jexec" ||
                        name.endsWith(".so") ||
                        name.contains(".so.")
                    ) {
                        chmodExecutable(file)
                    } else {
                        file.setReadable(true, false)
                    }
                }
            }
        }
    }

    private fun chmodExecutable(file: File) {
        file.setReadable(true, false)
        file.setExecutable(true, false)
        // Use Android's android.system.Os.chmod(path, 0755) via reflection so JVM tests stay clean
        runCatching {
            val osClass = Class.forName("android.system.Os")
            val chmodMethod = osClass.getMethod("chmod", String::class.java, Int::class.javaPrimitiveType)
            chmodMethod.invoke(null, file.absolutePath, 493) // 0755 octal
        }
    }

    private fun inspectRuntime(version: JreVersion, abi: String): JreRuntimeInfo {
        val dir = getRuntimeDirectory(version)
        val home = resolveJreHomeInDirectory(dir)
        val javaBin = home?.let { File(it, "bin/java") }?.takeIf { it.isFile }
        val installed = javaBin != null
        val versionMarker = File(dir, VERSION_MARKER_FILE)
        val versionOutput = if (installed && versionMarker.isFile) {
            runCatching { versionMarker.readText(StandardCharsets.UTF_8).trim() }.getOrNull()
                ?.takeIf { it.isNotBlank() }
        } else {
            null
        }
        val sizeBytes = if (installed && dir.isDirectory) computeDirectorySize(dir) else 0L

        return JreRuntimeInfo(
            version = version,
            installed = installed,
            binaryPath = javaBin?.absolutePath,
            versionOutput = versionOutput,
            diskSizeBytes = sizeBytes,
            abi = abi,
        )
    }

    private fun resolveJreHomeInDirectory(rootDir: File): File? {
        if (!rootDir.isDirectory) return null
        if (File(rootDir, "bin/java").isFile) return rootDir
        if (File(rootDir, "jre/bin/java").isFile) return File(rootDir, "jre")
        val nested = rootDir.listFiles()?.firstOrNull {
            it.isDirectory && File(it, "bin/java").isFile
        }
        return nested
    }

    private fun computeDirectorySize(dir: File): Long {
        var total = 0L
        dir.walkTopDown().forEach { f ->
            if (f.isFile) total += f.length()
        }
        return total
    }

    private fun resolveDisplayName(context: Context, uri: Uri): String? {
        return runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (idx >= 0) cursor.getString(idx) else null
                    } else null
                }
        }.getOrNull() ?: uri.lastPathSegment
    }

    private fun describeSource(url: String): String = when {
        url.contains("gh-proxy.com") -> "国内镜像 (gh-proxy)"
        url.contains("ghproxy.net") -> "国内镜像 (ghproxy)"
        url.contains("ghfast.top") -> "国内镜像 (ghfast)"
        url.startsWith("https://github.com/") -> "GitHub 官方源"
        else -> "自定义镜像源"
    }

    private fun formatMb(bytes: Long): String {
        val mb = bytes / (1024.0 * 1024.0)
        return String.format("%.1f MB", mb)
    }

    private fun emitProgress(progress: JreDownloadProgress) {
        _downloadProgress.value = progress
    }

    companion object {
        private const val VERSION_MARKER_FILE = ".version_output"

        fun defaultOkHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(90, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }
}
