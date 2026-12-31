package com.craftglass.mcserver.runtime

import android.util.Log
import com.craftglass.mcserver.model.ServerInstance
import com.craftglass.mcserver.model.ServerLaunchMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit

/**
 * Pure, unit-testable builder for Minecraft Java Server `ProcessBuilder` commands,
 * Android Bionic JRE environment variables, Forge/NeoForge `@unix_args.txt` discovery,
 * and headless server installer execution (`--installServer`).
 */
object ServerLaunchCommandBuilder {

    const val INSTALLER_LOG_TAG = "CraftGlassInstaller"
    const val DEFAULT_INSTALLER_MAX_RAM_MB = 1024
    const val DEFAULT_INSTALLER_TIMEOUT_MS = 15L * 60L * 1000L
    const val MAX_INSTALLER_OUTPUT_LINES = 2000

    data class LaunchSpec(
        val command: List<String>,
        val environment: Map<String, String>,
        val workingDirectory: File,
        val resolvedLaunchMode: ServerLaunchMode,
        val resolvedTargetPath: String,
    )

    data class InstallerExecutionResult(
        val exitCode: Int,
        val outputLines: List<String>,
        val discoveredUnixArgsPath: String?,
        val discoveredServerJar: String?,
    )

    private val CANDIDATE_LIB_SUBDIRS = listOf(
        "lib/server",
        "lib/jli",
        "lib",
        "lib/aarch64/server",
        "lib/aarch64/jli",
        "lib/aarch64",
        "lib/arm/server",
        "lib/arm/jli",
        "lib/arm",
        "lib/aarch32/server",
        "lib/aarch32/jli",
        "lib/aarch32",
        "lib/amd64/server",
        "lib/amd64/jli",
        "lib/amd64",
        "lib/i386/server",
        "lib/i386/jli",
        "lib/i386",
        "jre/lib/server",
        "jre/lib/jli",
        "jre/lib",
    )

    /**
     * Constructs the required environment variables for executing an Android Bionic OpenJDK binary
     * from app-private storage (`filesDir`).
     */
    fun buildJreEnvironment(
        jreHome: File,
        tempDir: File,
        baseEnv: Map<String, String> = emptyMap(),
        preloadLib: File? = null,
    ): Map<String, String> {
        val libPaths = LinkedHashSet<String>()

        // Always include standard OpenJDK 17/21 library directories first so Android's dynamic
        // linker resolves libjvm.so and libjli.so cleanly.
        val defaultLibDirs = listOf(
            File(jreHome, "lib/server"),
            File(jreHome, "lib/jli"),
            File(jreHome, "lib"),
        )
        for (dir in defaultLibDirs) {
            libPaths.add(dir.absolutePath)
        }

        // Also include any architecture-specific library subdirectories that exist on disk
        for (sub in CANDIDATE_LIB_SUBDIRS) {
            val dir = File(jreHome, sub)
            if (dir.isDirectory) {
                libPaths.add(dir.absolutePath)
            }
        }

        val existingLd = baseEnv["LD_LIBRARY_PATH"]?.trim().orEmpty()
        if (existingLd.isNotEmpty()) {
            existingLd.split(':').filter { it.isNotBlank() }.forEach { libPaths.add(it) }
        }

        val binPath = File(jreHome, "bin").absolutePath
        val existingPath = baseEnv["PATH"]?.trim().orEmpty()
        val fullPath = if (existingPath.isNotEmpty()) "$binPath:$existingPath" else binPath

        val env = LinkedHashMap<String, String>()
        env["JAVA_HOME"] = jreHome.absolutePath
        env["LD_LIBRARY_PATH"] = libPaths.joinToString(":")
        if (preloadLib != null && preloadLib.isFile) {
            val existingPreload = baseEnv["LD_PRELOAD"]?.trim().orEmpty()
            env["LD_PRELOAD"] = if (existingPreload.isNotEmpty() && !existingPreload.contains(preloadLib.absolutePath)) {
                "${preloadLib.absolutePath}:$existingPreload"
            } else {
                preloadLib.absolutePath
            }
        }
        env["TMPDIR"] = tempDir.absolutePath
        env["TEMP"] = tempDir.absolutePath
        env["TMP"] = tempDir.absolutePath
        env["HOME"] = tempDir.parentFile?.absolutePath ?: tempDir.absolutePath
        env["LANG"] = "C.UTF-8"
        env["LC_ALL"] = "C.UTF-8"
        env["PATH"] = fullPath
        return env
    }

    /**
     * Builds mobile-tuned G1GC / Aikar-inspired JVM flags safe for Android memory limits.
     * Avoids desktop-only `-XX:+AlwaysPreTouch` which can trigger Android LMK OOM kills.
     */
    fun buildMobileJvmFlags(
        minRamMb: Int,
        maxRamMb: Int,
        tempDir: File,
        customJvmArgs: List<String> = emptyList(),
        enableIpv6: Boolean = true,
    ): List<String> {
        val safeMin = minRamMb.coerceIn(256, 8192)
        val safeMax = maxRamMb.coerceIn(safeMin, 12288)
        val heapRegionSize = if (safeMax >= 2048) "8M" else "4M"

        val flags = mutableListOf(
            "-Xms${safeMin}M",
            "-Xmx${safeMax}M",
            "-XX:+UseG1GC",
            "-XX:+ParallelRefProcEnabled",
            "-XX:MaxGCPauseMillis=150",
            "-XX:+UnlockExperimentalVMOptions",
            "-XX:+DisableExplicitGC",
            "-XX:G1NewSizePercent=25",
            "-XX:G1MaxNewSizePercent=40",
            "-XX:G1HeapRegionSize=$heapRegionSize",
            "-XX:G1ReservePercent=15",
            "-XX:InitiatingHeapOccupancyPercent=20",
            "-XX:SurvivorRatio=32",
            "-XX:+PerfDisableSharedMem",
            "-Djava.awt.headless=true",
            "-Dfile.encoding=UTF-8",
            "-Djava.io.tmpdir=${tempDir.absolutePath}",
            "-Dterminal.jline=false",
            "-Djline.terminal=jline.UnsupportedTerminal",
        )

        val userSpecifiedIpStack = customJvmArgs.any { it.trim().startsWith("-Djava.net.preferIPv4Stack=") }
        if (!userSpecifiedIpStack) {
            if (enableIpv6) {
                // Dual-stack AF_INET6 socket ([::]:port) accepts both IPv4 and IPv6 clients on Linux/Android,
                // while preferIPv6Addresses=false keeps outbound auth/mod HTTP requests IPv4-first.
                flags.add("-Djava.net.preferIPv4Stack=false")
                if (customJvmArgs.none { it.trim().startsWith("-Djava.net.preferIPv6Addresses=") }) {
                    flags.add("-Djava.net.preferIPv6Addresses=false")
                }
            } else {
                flags.add("-Djava.net.preferIPv4Stack=true")
            }
        }

        for (arg in customJvmArgs) {
            val trimmed = arg.trim()
            if (trimmed.isNotEmpty() && trimmed !in flags) {
                flags.add(trimmed)
            }
        }
        return flags
    }

    /**
     * Auto-discovers modern Forge 1.17+ / NeoForge `unix_args.txt` under `<serverDir>/libraries/`.
     * Returns a forward-slash path relative to [serverDir] (e.g. `libraries/net/minecraftforge/.../unix_args.txt`).
     */
    fun discoverUnixArgsFile(serverDir: File): String? {
        val librariesDir = File(serverDir, "libraries")
        if (!librariesDir.isDirectory) return null
        val serverCanonical = serverDir.canonicalFile

        val matches = librariesDir.walkTopDown()
            .filter { it.isFile && it.name == "unix_args.txt" }
            .toList()

        if (matches.isEmpty()) return null

        val chosen = matches.sortedWith(
            compareByDescending<File> { it.lastModified() }
                .thenByDescending { it.absolutePath }
        ).first()

        return chosen.canonicalFile.relativeTo(serverCanonical).path.replace('\\', '/')
    }

    /**
     * Locates the best runnable server `.jar` in [serverDir], avoiding Forge/NeoForge installer jars.
     */
    fun discoverServerJar(serverDir: File, preferredName: String = "server.jar"): String? {
        if (preferredName.isNotBlank()) {
            val preferred = File(serverDir, preferredName)
            if (preferred.isFile) return preferredName
        }

        val rootJars = serverDir.listFiles()
            ?.filter { it.isFile && it.name.endsWith(".jar", ignoreCase = true) }
            .orEmpty()
        if (rootJars.isEmpty()) return null

        val nonInstallers = rootJars.filterNot {
            it.name.contains("installer", ignoreCase = true)
        }
        val pool = nonInstallers.ifEmpty { rootJars }

        val priorityNames = listOf(
            "fabric-server-launch.jar",
            "quilt-server-launch.jar",
            "server.jar",
        )
        for (name in priorityNames) {
            pool.firstOrNull { it.name.equals(name, ignoreCase = true) }?.let { return it.name }
        }

        val priorityPrefixes = listOf("paper", "purpur", "fabric", "quilt", "forge", "neoforge", "minecraft_server")
        for (prefix in priorityPrefixes) {
            pool.firstOrNull { it.name.startsWith(prefix, ignoreCase = true) }?.let { return it.name }
        }

        return pool.maxByOrNull { it.length() }?.name
    }

    /**
     * Builds the complete [LaunchSpec] for launching [instance].
     */
    fun buildLaunchSpec(
        instance: ServerInstance,
        javaBinary: File,
        jreHome: File,
        serverDir: File,
        tempDir: File = File(serverDir, ".tmp"),
        baseEnv: Map<String, String> = System.getenv(),
        preloadLib: File? = null,
    ): Result<LaunchSpec> {
        if (!serverDir.isDirectory) {
            return Result.failure(IllegalStateException("服务端目录不存在: ${serverDir.absolutePath}"))
        }
        if (!tempDir.exists()) {
            tempDir.mkdirs()
        }

        val jvmFlags = buildMobileJvmFlags(
            minRamMb = instance.minRamMb,
            maxRamMb = instance.maxRamMb,
            tempDir = tempDir,
            customJvmArgs = instance.customJvmArgs,
            enableIpv6 = instance.isIpv6Enabled(),
        )
        val env = buildJreEnvironment(
            jreHome = jreHome,
            tempDir = tempDir,
            baseEnv = baseEnv,
            preloadLib = preloadLib,
        )

        return when (instance.launchMode) {
            ServerLaunchMode.ARGS_FILE -> buildArgsFileSpec(
                instance = instance,
                javaBinary = javaBinary,
                serverDir = serverDir,
                jvmFlags = jvmFlags,
                env = env,
            )

            ServerLaunchMode.JAR -> buildJarOrFallbackSpec(
                instance = instance,
                javaBinary = javaBinary,
                serverDir = serverDir,
                jvmFlags = jvmFlags,
                env = env,
            )

            ServerLaunchMode.CUSTOM_ARGS -> buildCustomArgsSpec(
                instance = instance,
                javaBinary = javaBinary,
                serverDir = serverDir,
                jvmFlags = jvmFlags,
                env = env,
            )
        }
    }

    private fun buildArgsFileSpec(
        instance: ServerInstance,
        javaBinary: File,
        serverDir: File,
        jvmFlags: List<String>,
        env: Map<String, String>,
    ): Result<LaunchSpec> {
        val relativeArgsPath = resolveArgsFileRelativePath(serverDir, instance.argsFilePath)
            ?: return Result.failure(
                IllegalStateException(
                    "未找到 Forge/NeoForge 启动参数文件 (libraries/.../unix_args.txt)，请确认加载器已安装完成"
                )
            )

        val command = buildList {
            add(javaBinary.absolutePath)
            addAll(jvmFlags)
            add("@$relativeArgsPath")
            add("nogui")
        }

        return Result.success(
            LaunchSpec(
                command = command,
                environment = env,
                workingDirectory = serverDir,
                resolvedLaunchMode = ServerLaunchMode.ARGS_FILE,
                resolvedTargetPath = relativeArgsPath,
            )
        )
    }

    private fun buildJarOrFallbackSpec(
        instance: ServerInstance,
        javaBinary: File,
        serverDir: File,
        jvmFlags: List<String>,
        env: Map<String, String>,
    ): Result<LaunchSpec> {
        val configuredJar = instance.jarFileName.trim()
        val configuredFile = if (configuredJar.isNotEmpty()) File(serverDir, configuredJar) else null

        if (configuredFile != null && configuredFile.isFile) {
            val command = buildList {
                add(javaBinary.absolutePath)
                addAll(jvmFlags)
                add("-jar")
                add(configuredJar)
                add("nogui")
            }
            return Result.success(
                LaunchSpec(
                    command = command,
                    environment = env,
                    workingDirectory = serverDir,
                    resolvedLaunchMode = ServerLaunchMode.JAR,
                    resolvedTargetPath = configuredJar,
                )
            )
        }

        // Auto-discover unix_args.txt if this is actually a modern Forge/NeoForge server directory
        val autoArgs = discoverUnixArgsFile(serverDir)
        if (autoArgs != null) {
            val command = buildList {
                add(javaBinary.absolutePath)
                addAll(jvmFlags)
                add("@$autoArgs")
                add("nogui")
            }
            return Result.success(
                LaunchSpec(
                    command = command,
                    environment = env,
                    workingDirectory = serverDir,
                    resolvedLaunchMode = ServerLaunchMode.ARGS_FILE,
                    resolvedTargetPath = autoArgs,
                )
            )
        }

        val discoveredJar = discoverServerJar(serverDir, configuredJar)
            ?: return Result.failure(
                IllegalStateException(
                    "未找到服务端核心 JAR (${configuredJar.ifEmpty { "server.jar" }}) 或 unix_args.txt"
                )
            )

        val command = buildList {
            add(javaBinary.absolutePath)
            addAll(jvmFlags)
            add("-jar")
            add(discoveredJar)
            add("nogui")
        }
        return Result.success(
            LaunchSpec(
                command = command,
                environment = env,
                workingDirectory = serverDir,
                resolvedLaunchMode = ServerLaunchMode.JAR,
                resolvedTargetPath = discoveredJar,
            )
        )
    }

    private fun buildCustomArgsSpec(
        instance: ServerInstance,
        javaBinary: File,
        serverDir: File,
        jvmFlags: List<String>,
        env: Map<String, String>,
    ): Result<LaunchSpec> {
        val argsPath = resolveArgsFileRelativePath(serverDir, instance.argsFilePath)
        if (argsPath != null) {
            val command = buildList {
                add(javaBinary.absolutePath)
                addAll(jvmFlags)
                add("@$argsPath")
                add("nogui")
            }
            return Result.success(
                LaunchSpec(
                    command = command,
                    environment = env,
                    workingDirectory = serverDir,
                    resolvedLaunchMode = ServerLaunchMode.CUSTOM_ARGS,
                    resolvedTargetPath = argsPath,
                )
            )
        }

        val jarName = discoverServerJar(serverDir, instance.jarFileName)
        if (jarName != null) {
            val command = buildList {
                add(javaBinary.absolutePath)
                addAll(jvmFlags)
                add("-jar")
                add(jarName)
                add("nogui")
            }
            return Result.success(
                LaunchSpec(
                    command = command,
                    environment = env,
                    workingDirectory = serverDir,
                    resolvedLaunchMode = ServerLaunchMode.CUSTOM_ARGS,
                    resolvedTargetPath = jarName,
                )
            )
        }

        if (instance.customJvmArgs.isNotEmpty()) {
            val command = buildList {
                add(javaBinary.absolutePath)
                addAll(jvmFlags)
            }
            return Result.success(
                LaunchSpec(
                    command = command,
                    environment = env,
                    workingDirectory = serverDir,
                    resolvedLaunchMode = ServerLaunchMode.CUSTOM_ARGS,
                    resolvedTargetPath = "custom",
                )
            )
        }

        return Result.failure(IllegalStateException("自定义启动模式缺少 JAR 或启动参数配置"))
    }

    private fun resolveArgsFileRelativePath(serverDir: File, configuredPath: String?): String? {
        val trimmed = configuredPath?.trim().orEmpty().removePrefix("@")
        if (trimmed.isNotEmpty()) {
            val candidate = File(trimmed)
            val resolved = if (candidate.isAbsolute) candidate else File(serverDir, trimmed)
            if (resolved.isFile) {
                val serverCanonical = serverDir.canonicalFile
                val resolvedCanonical = resolved.canonicalFile
                return if (resolvedCanonical.toPath().startsWith(serverCanonical.toPath())) {
                    resolvedCanonical.relativeTo(serverCanonical).path.replace('\\', '/')
                } else {
                    resolvedCanonical.absolutePath
                }
            }
        }
        return discoverUnixArgsFile(serverDir)
    }

    fun buildProcessBuilder(spec: LaunchSpec): ProcessBuilder {
        val pb = ProcessBuilder(spec.command)
        pb.directory(spec.workingDirectory)
        pb.redirectErrorStream(true)
        val env = pb.environment()
        spec.environment.forEach { (k, v) -> env[k] = v }
        return pb
    }

    /**
     * Runs a headless mod loader server installer (e.g. Forge / NeoForge `--installServer` or
     * Quilt `install server ...`) using the provided Bionic [javaBin] and returns the execution
     * result plus any discovered `unix_args.txt` or server JAR.
     */
    suspend fun runServerInstaller(
        javaBin: File,
        installerJar: File,
        workDir: File,
        jreHome: File = javaBin.parentFile?.parentFile ?: workDir,
        tempDir: File = File(workDir, ".tmp"),
        extraArgs: List<String> = listOf("--installServer"),
        maxRamMb: Int = DEFAULT_INSTALLER_MAX_RAM_MB,
        timeoutMs: Long = DEFAULT_INSTALLER_TIMEOUT_MS,
        mirrorUrl: String? = null,
        preloadLib: File? = null,
        onOutputLine: ((String) -> Unit)? = null,
    ): Result<InstallerExecutionResult> = withContext(Dispatchers.IO) {
        if (!javaBin.isFile) {
            return@withContext Result.failure(
                IllegalStateException("Java 可执行文件不存在: ${javaBin.absolutePath}")
            )
        }
        if (!installerJar.isFile) {
            return@withContext Result.failure(
                IllegalStateException("安装器 JAR 不存在: ${installerJar.absolutePath}")
            )
        }
        if (!workDir.exists()) workDir.mkdirs()
        if (!tempDir.exists()) tempDir.mkdirs()

        val effectiveArgs = buildList<String> {
            addAll(extraArgs)
            val cleanMirror = mirrorUrl?.trim().orEmpty()
            if (cleanMirror.isNotEmpty() && extraArgs.none { it == "--mirror" || it.startsWith("--mirror=") }) {
                add("--mirror")
                add(cleanMirror)
            }
        }

        val command = buildList {
            add(javaBin.absolutePath)
            add("-Xms128M")
            add("-Xmx${maxRamMb.coerceIn(256, 2048)}M")
            add("-XX:+PerfDisableSharedMem")
            add("-Djava.awt.headless=true")
            add("-Dfile.encoding=UTF-8")
            add("-Djava.net.preferIPv4Stack=true")
            add("-Djava.io.tmpdir=${tempDir.absolutePath}")
            add("-jar")
            add(installerJar.absolutePath)
            addAll(effectiveArgs)
        }

        val env = buildJreEnvironment(
            jreHome = jreHome,
            tempDir = tempDir,
            baseEnv = System.getenv(),
            preloadLib = preloadLib,
        )
        val pb = ProcessBuilder(command)
        pb.directory(workDir)
        pb.redirectErrorStream(true)
        env.forEach { (k, v) -> pb.environment()[k] = v }

        logInstallerInfo(
            "Starting installer in ${workDir.absolutePath}: ${command.joinToString(" ")} " +
                "(LD_PRELOAD=${env["LD_PRELOAD"] ?: "none"})"
        )

        val outputLines = java.util.ArrayDeque<String>(256)
        var process: Process? = null
        var readerThread: Thread? = null
        try {
            process = pb.start()
            val activeProc = process
            readerThread = Thread {
                try {
                    BufferedReader(
                        InputStreamReader(activeProc.inputStream, StandardCharsets.UTF_8)
                    ).use { reader ->
                        while (true) {
                            val line = reader.readLine() ?: break
                            synchronized(outputLines) {
                                if (outputLines.size >= MAX_INSTALLER_OUTPUT_LINES) {
                                    outputLines.removeFirst()
                                }
                                outputLines.addLast(line)
                            }
                            if (isInstallerWarningOrError(line)) {
                                logInstallerWarn(line)
                            } else {
                                logInstallerInfo(line)
                            }
                            onOutputLine?.invoke(line)
                        }
                    }
                } catch (_: Throwable) {
                    // Process destroyed or stream closed
                }
            }.apply {
                isDaemon = true
                name = "craftglass-installer-reader"
                start()
            }

            val finished = runInterruptible(Dispatchers.IO) {
                activeProc.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            }
            if (!finished) {
                activeProc.destroyForcibly()
                readerThread.join(1500)
                val msg = "服务端安装器执行超时 (${timeoutMs / 1000}s)"
                logInstallerWarn(msg)
                return@withContext Result.failure(IllegalStateException(msg))
            }
            runInterruptible(Dispatchers.IO) {
                readerThread.join(3000)
            }

            val exitCode = activeProc.exitValue()
            val snapshot = synchronized(outputLines) { outputLines.toList() }
            if (exitCode != 0) {
                val tail = snapshot.takeLast(12).joinToString("\n")
                val hint = when (exitCode) {
                    134 -> " [进程 SIGABRT 异常中止]"
                    137 -> " [进程被系统内存管理终止/OOM]"
                    else -> ""
                }
                val errMsg = "服务端安装器退出异常 (exit=$exitCode$hint):\n$tail"
                logInstallerWarn(errMsg)
                return@withContext Result.failure(IllegalStateException(errMsg))
            }

            val discoveredArgs = discoverUnixArgsFile(workDir)
            val discoveredJar = discoverServerJar(workDir)
            logInstallerInfo(
                "Installer succeeded (exit=0). unix_args=$discoveredArgs, serverJar=$discoveredJar"
            )

            Result.success(
                InstallerExecutionResult(
                    exitCode = exitCode,
                    outputLines = snapshot,
                    discoveredUnixArgsPath = discoveredArgs,
                    discoveredServerJar = discoveredJar,
                )
            )
        } catch (ce: CancellationException) {
            logInstallerWarn("Installer cancelled; destroying process")
            process?.destroyForcibly()
            readerThread?.interrupt()
            throw ce
        } catch (t: Throwable) {
            logInstallerWarn("Installer failed with exception: ${t.message}")
            process?.destroyForcibly()
            readerThread?.interrupt()
            Result.failure(t)
        }
    }

    private fun isInstallerWarningOrError(line: String): Boolean {
        val lower = line.lowercase()
        return lower.contains("error") ||
            lower.contains("exception") ||
            lower.contains("failed") ||
            lower.contains("fatal") ||
            lower.contains("warn") ||
            lower.contains("pointer tag") ||
            lower.contains("aborted")
    }

    private fun logInstallerInfo(message: String) {
        runCatching { Log.i(INSTALLER_LOG_TAG, message) }
    }

    private fun logInstallerWarn(message: String) {
        runCatching { Log.w(INSTALLER_LOG_TAG, message) }
    }
}
