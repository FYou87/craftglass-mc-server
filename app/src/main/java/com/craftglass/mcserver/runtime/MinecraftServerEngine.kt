package com.craftglass.mcserver.runtime

import android.content.Context
import com.craftglass.mcserver.model.ConsoleLine
import com.craftglass.mcserver.model.ConsoleLogLevel
import com.craftglass.mcserver.model.ServerInstance
import com.craftglass.mcserver.model.ServerRuntimeState
import com.craftglass.mcserver.model.ServerStatus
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
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.nio.charset.StandardCharsets
import java.util.ArrayDeque
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Real Minecraft Java Server lifecycle & process engine for Android.
 *
 * - Runs a single active server [Process] at a time to protect Android RAM (cleanly stops any
 *   currently running instance before starting a new one).
 * - Streams merged stdout/stderr into a bounded 1,500-line ring buffer ([consoleLines]) with
 *   real-time [ServerLogParser] level classification, startup detection (`Done (...)! For help`),
 *   player join/leave tracking, and TPS hints.
 * - Supports interactive console commands (`sendCommand`), graceful shutdown (`stopServer` with
 *   20s timeout fallback to `destroyForcibly`), forced termination (`killServer`), and live
 *   [ServerForegroundService] synchronization.
 */
class MinecraftServerEngine(
    private val jreManager: JreManager,
    private val repository: ServerInstanceRepository,
    private val appContext: Context? = null,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val maxConsoleLines: Int = DEFAULT_MAX_CONSOLE_LINES,
) {
    private val lifecycleMutex = Mutex()
    private val consoleLock = Any()
    private val consoleBuffer = ArrayDeque<ConsoleLine>(maxConsoleLines)
    private val lineIdCounter = AtomicLong(0L)

    @Volatile
    private var activeProcess: Process? = null

    @Volatile
    private var activeWriter: BufferedWriter? = null

    @Volatile
    private var activeInstance: ServerInstance? = null

    private val userRequestedStop = AtomicBoolean(false)
    private var outputReaderJob: Job? = null
    private var processWatcherJob: Job? = null
    private var flushJob: Job? = null
    private var consecutiveCrashCount = 0
    private var lastCrashTimeMs = 0L

    private val _runtimeState = MutableStateFlow(ServerRuntimeState.IDLE)
    val runtimeState: StateFlow<ServerRuntimeState> = _runtimeState.asStateFlow()

    private val _consoleLines = MutableStateFlow<List<ConsoleLine>>(emptyList())
    val consoleLines: StateFlow<List<ConsoleLine>> = _consoleLines.asStateFlow()

    init {
        ServerServiceBridge.onStopRequested = {
            scope.launch { stopServer() }
        }
    }

    /**
     * Starts [instance] using its required Android Bionic JRE (Java 17 or Java 21).
     * If another server is currently active, it is gracefully stopped first.
     */
    suspend fun startServer(
        instance: ServerInstance,
        autoAcceptEula: Boolean = true,
    ): Result<Unit> = lifecycleMutex.withLock {
        startServerInternal(instance = instance, autoAcceptEula = autoAcceptEula, isAutoRestart = false)
    }

    private suspend fun startServerInternal(
        instance: ServerInstance,
        autoAcceptEula: Boolean,
        isAutoRestart: Boolean,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        if (activeProcess?.isAlive == true) {
            appendSystemLog("检测到已有运行中的服务端，正在安全停止旧实例...", ConsoleLogLevel.SYSTEM)
            stopActiveProcessLocked(timeoutMs = 15_000L)
        }

        val serverDir = repository.getServerDirectory(instance)
        if (!serverDir.isDirectory) {
            val msg = "服务端目录不存在：${serverDir.absolutePath}"
            failStart(instance, msg)
            return@withContext Result.failure(IllegalStateException(msg))
        }

        val requiredJre = instance.requiredJreVersion()
        val jreHome = jreManager.getJreHome(requiredJre)
        val javaBinary = jreManager.getJavaBinary(requiredJre)
        if (jreHome == null || javaBinary == null) {
            val msg = "未安装 ${requiredJre.displayName} 运行环境，请先在「设置 -> Java 运行环境」中一键下载或导入。"
            failStart(instance, msg)
            return@withContext Result.failure(IllegalStateException(msg))
        }

        jreManager.fixJrePermissions(jreHome)

        // Ensure EULA is accepted when enabled
        if (autoAcceptEula && !repository.isEulaAccepted(serverDir)) {
            repository.writeEula(serverDir, accepted = true)
            appendSystemLog("已自动写入 eula.txt (eula=true)", ConsoleLogLevel.SYSTEM)
        }

        // Read actual port and max players from server.properties
        val propsFile = File(serverDir, "server.properties")
        val props = if (propsFile.isFile) {
            ServerPropertiesStore.read(propsFile)
        } else {
            val initial = com.craftglass.mcserver.model.ServerProperties(
                motd = "${instance.name} · Powered by CraftGlass",
                serverPort = instance.port,
            )
            ServerPropertiesStore.write(propsFile, initial)
            initial
        }

        if (!NetworkUtils.isPortAvailable(props.serverPort)) {
            appendSystemLog(
                "警告：本地端口 ${props.serverPort} 可能正被占用，若绑定失败请在设置中更换端口。",
                ConsoleLogLevel.WARN,
            )
        }

        val tempDir = File(serverDir, ".tmp").apply { mkdirs() }
        val launchSpecResult = ServerLaunchCommandBuilder.buildLaunchSpec(
            instance = instance,
            javaBinary = javaBinary,
            jreHome = jreHome,
            serverDir = serverDir,
            tempDir = tempDir,
            preloadLib = jreManager.getHeapTaggingPreloadLib(),
        )
        val launchSpec = launchSpecResult.getOrElse { err ->
            failStart(instance, err.message ?: "无法构建服务端启动命令")
            return@withContext Result.failure(err)
        }

        if (!isAutoRestart) {
            clearConsole()
            consecutiveCrashCount = 0
        }

        userRequestedStop.set(false)
        val lanIp = NetworkUtils.getActiveLanIpv4Address()

        appendSystemLog(
            "正在启动 [${instance.name}] (${instance.loader.displayName} ${instance.mcVersion}, " +
                "${requiredJre.displayName}, ${instance.minRamMb}MB~${instance.maxRamMb}MB)",
            ConsoleLogLevel.SYSTEM,
        )
        appendSystemLog(
            "启动模式：${launchSpec.resolvedLaunchMode.name} -> ${launchSpec.resolvedTargetPath}",
            ConsoleLogLevel.SYSTEM,
        )

        val pb = ServerLaunchCommandBuilder.buildProcessBuilder(launchSpec)
        val process = try {
            pb.start()
        } catch (t: Throwable) {
            val msg = "启动 Java 进程失败: ${t.message ?: t.javaClass.simpleName}"
            failStart(instance, msg)
            return@withContext Result.failure(IOException(msg, t))
        }

        val pid = extractPidSafely(process)
        activeProcess = process
        activeInstance = instance
        activeWriter = BufferedWriter(OutputStreamWriter(process.outputStream, StandardCharsets.UTF_8))

        val startingState = ServerRuntimeState(
            instanceId = instance.id,
            status = ServerStatus.STARTING,
            pid = pid,
            startedAtMs = System.currentTimeMillis(),
            onlinePlayers = emptyList(),
            maxPlayers = props.maxPlayers,
            lanAddress = lanIp,
            port = props.serverPort,
            tpsHint = null,
            heapUsedMb = null,
            errorMessage = null,
        )
        _runtimeState.value = startingState
        notifyForegroundService(instance.name, startingState)

        // Persist lastPlayedAt asynchronously
        scope.launch { repository.touchLastPlayed(instance.id) }

        startStreamReader(process, instance)
        startExitWatcher(process, instance, autoAcceptEula)

        Result.success(Unit)
    }

    /**
     * Sends a console command (e.g. `say hello`, `op Steve`, `list`, `save-all`) to the running server.
     */
    suspend fun sendCommand(command: String): Result<Unit> = withContext(Dispatchers.IO) {
        val trimmed = command.trim()
        if (trimmed.isEmpty()) return@withContext Result.success(Unit)

        val process = activeProcess
        val writer = activeWriter
        if (process == null || !process.isAlive || writer == null) {
            return@withContext Result.failure(IllegalStateException("当前没有正在运行的服务端"))
        }

        appendLineInternal(trimmed, ConsoleLogLevel.COMMAND, immediateFlush = true)
        return@withContext try {
            synchronized(writer) {
                writer.write(trimmed)
                writer.newLine()
                writer.flush()
            }
            Result.success(Unit)
        } catch (t: Throwable) {
            appendSystemLog("命令发送失败: ${t.message}", ConsoleLogLevel.ERROR)
            Result.failure(t)
        }
    }

    /**
     * Gracefully stops the active server by sending `stop\n`, waiting up to [timeoutMs] (default 20s),
     * and falling back to `destroyForcibly()` if the JVM hangs.
     */
    suspend fun stopServer(timeoutMs: Long = DEFAULT_GRACEFUL_STOP_TIMEOUT_MS): Result<Unit> =
        lifecycleMutex.withLock {
            withContext(Dispatchers.IO) {
                stopActiveProcessLocked(timeoutMs)
            }
        }

    /**
     * Immediately terminates the running server process using `destroyForcibly()`.
     */
    suspend fun killServer(): Result<Unit> = lifecycleMutex.withLock {
        withContext(Dispatchers.IO) {
            userRequestedStop.set(true)
            val process = activeProcess
            if (process == null) {
                resetToStoppedState(errorMessage = null)
                return@withContext Result.success(Unit)
            }

            appendSystemLog("正在强制结束服务端进程...", ConsoleLogLevel.WARN)
            runCatching { activeWriter?.close() }
            activeWriter = null
            runCatching { process.destroyForcibly() }
            runCatching { process.waitFor(3, TimeUnit.SECONDS) }

            outputReaderJob?.cancel()
            processWatcherJob?.cancel()
            activeProcess = null
            activeInstance = null
            resetToStoppedState(errorMessage = null)
            appendSystemLog("服务端已被强制结束。", ConsoleLogLevel.SYSTEM)
            Result.success(Unit)
        }
    }

    fun clearConsole() {
        synchronized(consoleLock) {
            consoleBuffer.clear()
        }
        _consoleLines.value = emptyList()
    }

    fun appendSystemLog(message: String, level: ConsoleLogLevel = ConsoleLogLevel.SYSTEM) {
        appendLineInternal(message, level, immediateFlush = true)
    }

    private suspend fun stopActiveProcessLocked(timeoutMs: Long): Result<Unit> {
        userRequestedStop.set(true)
        val process = activeProcess ?: run {
            resetToStoppedState(errorMessage = null)
            return Result.success(Unit)
        }
        val instanceName = activeInstance?.name ?: "Minecraft 服务端"

        val stoppingState = _runtimeState.value.copy(status = ServerStatus.STOPPING)
        _runtimeState.value = stoppingState
        notifyForegroundService(instanceName, stoppingState)
        appendSystemLog("正在向服务端发送 stop 指令以安全保存存档...", ConsoleLogLevel.SYSTEM)

        // Send "stop" command to stdin
        val writer = activeWriter
        if (writer != null) {
            runCatching {
                synchronized(writer) {
                    writer.write("stop")
                    writer.newLine()
                    writer.flush()
                }
            }
        }

        val exitedCleanly = runCatching {
            process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
        }.getOrDefault(false)

        if (!exitedCleanly && process.isAlive) {
            appendSystemLog(
                "服务端在 ${timeoutMs / 1000} 秒内未退出，正在执行强制终止...",
                ConsoleLogLevel.WARN,
            )
            runCatching { process.destroyForcibly() }
            runCatching { process.waitFor(5, TimeUnit.SECONDS) }
        }

        runCatching { activeWriter?.close() }
        activeWriter = null
        activeProcess = null
        activeInstance = null
        processWatcherJob?.cancel()
        runCatching {
            kotlinx.coroutines.withTimeoutOrNull(2_000L) { outputReaderJob?.join() }
        }
        flushConsoleNow()
        resetToStoppedState(errorMessage = null)
        return Result.success(Unit)
    }

    private fun startStreamReader(process: Process, instance: ServerInstance) {
        outputReaderJob?.cancel()
        outputReaderJob = scope.launch(Dispatchers.IO) {
            try {
                BufferedReader(
                    InputStreamReader(process.inputStream, StandardCharsets.UTF_8)
                ).use { reader ->
                    while (true) {
                        val rawLine = reader.readLine() ?: break
                        handleServerOutputLine(rawLine, instance)
                    }
                }
            } catch (_: Throwable) {
                // Stream closed on process exit
            } finally {
                flushConsoleNow()
            }
        }
    }

    private fun startExitWatcher(
        process: Process,
        instance: ServerInstance,
        autoAcceptEula: Boolean,
    ) {
        processWatcherJob?.cancel()
        processWatcherJob = scope.launch(Dispatchers.IO) {
            val exitCode = runCatching { process.waitFor() }.getOrDefault(-1)
            // Wait briefly for stdout reader to drain remaining lines
            runCatching { outputReaderJob?.join() }

            if (activeProcess !== process) {
                // Process already cleaned up by stopServer()/killServer()
                return@launch
            }

            runCatching { activeWriter?.close() }
            activeWriter = null
            activeProcess = null
            activeInstance = null

            val intentional = userRequestedStop.get()
            if (intentional || exitCode == 0) {
                appendSystemLog("服务端已停止 (exitCode=$exitCode)", ConsoleLogLevel.SYSTEM)
                resetToStoppedState(errorMessage = null)
                return@launch
            }

            val errMsg = "服务端异常退出 (exitCode=$exitCode)"
            appendSystemLog(errMsg, ConsoleLogLevel.ERROR)

            val shouldAutoRestart = instance.autoRestart && canAutoRestartNow()
            if (shouldAutoRestart) {
                consecutiveCrashCount++
                lastCrashTimeMs = System.currentTimeMillis()
                appendSystemLog(
                    "已开启崩溃自动重启，将在 5 秒后尝试重启 ($consecutiveCrashCount/$MAX_AUTO_RESTARTS)...",
                    ConsoleLogLevel.WARN,
                )
                resetToStoppedState(errorMessage = errMsg, status = ServerStatus.ERROR)
                delay(5_000L)
                if (!userRequestedStop.get()) {
                    lifecycleMutex.withLock {
                        if (!userRequestedStop.get() && activeProcess == null) {
                            startServerInternal(
                                instance = instance,
                                autoAcceptEula = autoAcceptEula,
                                isAutoRestart = true,
                            )
                        }
                    }
                }
            } else {
                resetToStoppedState(errorMessage = errMsg, status = ServerStatus.ERROR)
            }
        }
    }

    private fun handleServerOutputLine(rawLine: String, instance: ServerInstance) {
        val parsed = ServerLogParser.parse(rawLine)
        val isHighPriorityEvent = parsed.event != null
        appendLineInternal(parsed.cleanText, parsed.level, immediateFlush = isHighPriorityEvent)

        when (val event = parsed.event) {
            is ServerLogEvent.ServerDone -> {
                consecutiveCrashCount = 0
                val refreshedIp = NetworkUtils.getActiveLanIpv4Address() ?: _runtimeState.value.lanAddress
                val runningState = _runtimeState.value.copy(
                    status = ServerStatus.RUNNING,
                    lanAddress = refreshedIp,
                    errorMessage = null,
                )
                _runtimeState.value = runningState
                notifyForegroundService(instance.name, runningState)
                val secHint = event.startupSeconds?.let { String.format(" (耗时 %.1fs)", it) }.orEmpty()
                appendSystemLog(
                    "服务端启动完成$secHint！局域网连接地址：${NetworkUtils.formatLanEndpoint(refreshedIp, runningState.port)}",
                    ConsoleLogLevel.SYSTEM,
                )
            }

            is ServerLogEvent.PlayerJoined -> {
                val current = _runtimeState.value
                val players = (current.onlinePlayers + event.playerName).distinct()
                val updated = current.copy(onlinePlayers = players)
                _runtimeState.value = updated
                notifyForegroundService(instance.name, updated)
            }

            is ServerLogEvent.PlayerLeft -> {
                val current = _runtimeState.value
                val players = current.onlinePlayers.filterNot { it.equals(event.playerName, ignoreCase = true) }
                val updated = current.copy(onlinePlayers = players)
                _runtimeState.value = updated
                notifyForegroundService(instance.name, updated)
            }

            is ServerLogEvent.ServerStopping -> {
                val current = _runtimeState.value
                if (current.status != ServerStatus.STOPPING) {
                    val updated = current.copy(status = ServerStatus.STOPPING)
                    _runtimeState.value = updated
                    notifyForegroundService(instance.name, updated)
                }
            }

            is ServerLogEvent.BindFailed -> {
                val updated = _runtimeState.value.copy(
                    errorMessage = "端口 ${_runtimeState.value.port} 绑定失败，可能已被其他进程占用",
                )
                _runtimeState.value = updated
            }

            is ServerLogEvent.EulaRequired -> {
                val updated = _runtimeState.value.copy(
                    errorMessage = "未同意 Minecraft EULA，请开启自动同意 EULA 后重启",
                )
                _runtimeState.value = updated
            }

            is ServerLogEvent.TpsSample -> {
                _runtimeState.value = _runtimeState.value.copy(tpsHint = event.tps)
            }

            null -> Unit
        }
    }

    private fun appendLineInternal(
        text: String,
        level: ConsoleLogLevel,
        immediateFlush: Boolean,
    ) {
        val line = ConsoleLine(
            id = lineIdCounter.incrementAndGet(),
            timestampMs = System.currentTimeMillis(),
            level = level,
            rawText = text,
        )
        synchronized(consoleLock) {
            if (consoleBuffer.size >= maxConsoleLines) {
                consoleBuffer.removeFirst()
            }
            consoleBuffer.addLast(line)
        }
        if (immediateFlush) {
            flushConsoleNow()
        } else {
            scheduleConsoleFlush()
        }
    }

    private fun scheduleConsoleFlush() {
        if (flushJob?.isActive == true) return
        flushJob = scope.launch(Dispatchers.Default) {
            delay(CONSOLE_FLUSH_INTERVAL_MS)
            flushConsoleNow()
        }
    }

    private fun flushConsoleNow() {
        val snapshot = synchronized(consoleLock) { consoleBuffer.toList() }
        _consoleLines.value = snapshot
    }

    private fun failStart(instance: ServerInstance, errorMessage: String) {
        appendSystemLog(errorMessage, ConsoleLogLevel.ERROR)
        _runtimeState.value = ServerRuntimeState(
            instanceId = instance.id,
            status = ServerStatus.ERROR,
            port = instance.port,
            lanAddress = NetworkUtils.getActiveLanIpv4Address(),
            errorMessage = errorMessage,
        )
        stopForegroundServiceIfNeeded()
    }

    private fun resetToStoppedState(
        errorMessage: String?,
        status: ServerStatus = ServerStatus.STOPPED,
    ) {
        val prev = _runtimeState.value
        _runtimeState.value = ServerRuntimeState(
            instanceId = prev.instanceId,
            status = status,
            pid = null,
            startedAtMs = null,
            onlinePlayers = emptyList(),
            maxPlayers = prev.maxPlayers,
            lanAddress = prev.lanAddress,
            port = prev.port,
            tpsHint = null,
            heapUsedMb = null,
            errorMessage = errorMessage,
        )
        stopForegroundServiceIfNeeded()
    }

    private fun notifyForegroundService(serverName: String, state: ServerRuntimeState) {
        val snapshot = ServerServiceBridge.NotificationSnapshot(
            serverName = serverName,
            status = state.status,
            onlinePlayers = state.onlinePlayers.size,
            maxPlayers = state.maxPlayers,
            lanAddress = state.lanAddress,
            port = state.port,
        )
        val ctx = appContext
        if (ctx != null && state.status.isActive) {
            ServerForegroundService.startOrUpdate(ctx, snapshot)
        } else {
            ServerServiceBridge.publishSnapshot(snapshot)
        }
    }

    private fun stopForegroundServiceIfNeeded() {
        val ctx = appContext
        if (ctx != null) {
            ServerForegroundService.stop(ctx)
        } else {
            ServerServiceBridge.publishSnapshot(
                ServerServiceBridge.lastSnapshot.copy(status = ServerStatus.STOPPED, onlinePlayers = 0)
            )
        }
    }

    private fun canAutoRestartNow(): Boolean {
        val now = System.currentTimeMillis()
        if (now - lastCrashTimeMs > AUTO_RESTART_WINDOW_MS) {
            consecutiveCrashCount = 0
        }
        return consecutiveCrashCount < MAX_AUTO_RESTARTS
    }

    private fun extractPidSafely(process: Process): Long? {
        // Java 9+ / Android API 34+ Process.pid()
        val viaMethod = runCatching {
            val method = Process::class.java.getMethod("pid")
            (method.invoke(process) as? Number)?.toLong()
        }.getOrNull()
        if (viaMethod != null) return viaMethod

        // Android API 26-33 UNIXProcess private int pid field fallback
        return runCatching {
            var cls: Class<*>? = process.javaClass
            while (cls != null) {
                val field = cls.declaredFields.firstOrNull { it.name == "pid" }
                if (field != null) {
                    field.isAccessible = true
                    return@runCatching (field.get(process) as? Number)?.toLong()
                }
                cls = cls.superclass
            }
            null
        }.getOrNull()
    }

    companion object {
        const val DEFAULT_MAX_CONSOLE_LINES = 1500
        const val DEFAULT_GRACEFUL_STOP_TIMEOUT_MS = 20_000L
        private const val CONSOLE_FLUSH_INTERVAL_MS = 50L
        private const val MAX_AUTO_RESTARTS = 3
        private const val AUTO_RESTART_WINDOW_MS = 5 * 60 * 1000L
    }
}
