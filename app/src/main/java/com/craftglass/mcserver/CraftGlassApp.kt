package com.craftglass.mcserver

import android.app.Application
import com.craftglass.mcserver.model.JreVersion
import com.craftglass.mcserver.model.ServerStatus
import com.craftglass.mcserver.model.TunnelStatus
import com.craftglass.mcserver.modpack.HttpHelper
import com.craftglass.mcserver.modpack.IconDiskCache
import com.craftglass.mcserver.modpack.MirrorEndpointResolver
import com.craftglass.mcserver.modpack.ModpackInstaller
import com.craftglass.mcserver.modpack.ModrinthClient
import com.craftglass.mcserver.modpack.ServerCoreCatalog
import com.craftglass.mcserver.runtime.AppSettingsStore
import com.craftglass.mcserver.runtime.AppUpdateManager
import com.craftglass.mcserver.runtime.JreManager
import com.craftglass.mcserver.runtime.MinecraftServerEngine
import com.craftglass.mcserver.runtime.ServerInstanceRepository
import com.craftglass.mcserver.runtime.ServerServiceBridge
import com.craftglass.mcserver.runtime.TunnelManager
import com.craftglass.mcserver.ui.toLiquidSurface
import dev.liquidglass.core.GlassConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File

/**
 * Application entry point wiring all CraftGlass singletons:
 * settings, Android Bionic JRE manager, server repository, real Java server process engine,
 * Modrinth client, server core catalog, modpack installer, and icon disk cache.
 */
class CraftGlassApp : Application() {

    val appScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    lateinit var settingsStore: AppSettingsStore
        private set

    lateinit var jreManager: JreManager
        private set

    lateinit var serverRepo: ServerInstanceRepository
        private set

    lateinit var serverEngine: MinecraftServerEngine
        private set

    lateinit var modrinthClient: ModrinthClient
        private set

    lateinit var serverCoreCatalog: ServerCoreCatalog
        private set

    lateinit var modpackInstaller: ModpackInstaller
        private set

    lateinit var iconCache: IconDiskCache
        private set

    lateinit var updateManager: AppUpdateManager
        private set

    lateinit var tunnelManager: TunnelManager
        private set

    @Volatile
    private var autoStartedTunnelProfileId: String? = null

    override fun onCreate() {
        super.onCreate()
        instance = this

        settingsStore = AppSettingsStore(this)
        val initialSettings = settingsStore.current
        GlassConfig.setTheme(
            dark = initialSettings.darkTheme,
            surface = initialSettings.glassStyle.toLiquidSurface(),
        )

        val sharedHttp = HttpHelper.defaultHttpClient()
        val endpoints = MirrorEndpointResolver(
            customMirrorBase = initialSettings.customMirrorUrl,
        )
        appScope.launch {
            settingsStore.settings.collect { updated ->
                endpoints.customMirrorBase = updated.customMirrorUrl
            }
        }

        jreManager = JreManager(this)
        serverRepo = ServerInstanceRepository(this)
        serverEngine = MinecraftServerEngine(
            jreManager = jreManager,
            repository = serverRepo,
            appContext = this,
            scope = appScope,
        )

        // Ensure foreground-service stop notification action always reaches the active server engine
        ServerServiceBridge.onStopRequested = {
            appScope.launch {
                serverEngine.stopServer()
                val autoId = autoStartedTunnelProfileId
                if (autoId != null && tunnelManager.runtimeState.value.profileId == autoId) {
                    autoStartedTunnelProfileId = null
                    runCatching { tunnelManager.stopTunnel() }
                }
            }
        }

        modrinthClient = ModrinthClient(
            httpClient = sharedHttp,
            endpoints = endpoints,
        )
        serverCoreCatalog = ServerCoreCatalog(
            httpClient = sharedHttp,
            endpoints = endpoints,
        )
        modpackInstaller = ModpackInstaller(
            serversRootDir = serverRepo.getServersRootDirectory(),
            httpClient = sharedHttp,
            endpoints = endpoints,
            coreCatalog = serverCoreCatalog,
        )
        iconCache = IconDiskCache(
            cacheRootDir = cacheDir,
            httpClient = sharedHttp,
            endpoints = endpoints,
        )
        updateManager = AppUpdateManager(
            context = this,
            httpClient = sharedHttp,
        )
        tunnelManager = TunnelManager(
            context = this,
            httpClient = sharedHttp,
            scope = appScope,
        )

        // Auto-start user's preferred tunnel when MC server transitions to RUNNING
        appScope.launch {
            var prevStatus = ServerStatus.STOPPED
            serverEngine.runtimeState.collect { state ->
                val becameRunning = state.status == ServerStatus.RUNNING && prevStatus != ServerStatus.RUNNING
                val becameStopped = !state.status.isActive && prevStatus.isActive
                prevStatus = state.status

                if (becameRunning && tunnelManager.runtimeState.value.status == TunnelStatus.STOPPED) {
                    val autoProfile = tunnelManager.findAutoStartProfile()
                    if (autoProfile != null && tunnelManager.isBinaryInstalledForProfile(autoProfile)) {
                        autoStartedTunnelProfileId = autoProfile.id
                        val s = settingsStore.current
                        runCatching {
                            tunnelManager.startTunnel(
                                profile = autoProfile,
                                activeMcPort = state.port,
                                useMirror = s.useChinaMirror,
                                customMirrorUrl = s.customMirrorUrl,
                            )
                        }
                    }
                } else if (becameStopped) {
                    val autoId = autoStartedTunnelProfileId
                    if (autoId != null && tunnelManager.runtimeState.value.profileId == autoId) {
                        autoStartedTunnelProfileId = null
                        runCatching { tunnelManager.stopTunnel() }
                    }
                }
            }
        }
    }

    /**
     * Creates a `runInstallerHook` lambda suitable for [ModpackInstaller.installModpack],
     * [ModpackInstaller.installServerCore], and [ModpackInstaller.importLocalPackage].
     *
     * When [autoInstallMissingJre] is true and the required [JreVersion] is not yet installed,
     * automatically downloads & extracts the matching Android Bionic JRE first (respecting
     * China mirror settings) before running Forge/NeoForge `--installServer`.
     */
    fun createInstallerHook(
        autoInstallMissingJre: Boolean = true,
        onOutputLine: ((String) -> Unit)? = null,
    ): suspend (installerJar: File, workDir: File, jreVersion: JreVersion) -> Result<Unit> =
        { installerJar, workDir, jreVersion ->
            if (!jreManager.isInstalled(jreVersion)) {
                if (autoInstallMissingJre) {
                    val s = settingsStore.current
                    onOutputLine?.invoke("未检测到 ${jreVersion.displayName}，正在自动下载并安装运行环境…")
                    val installRes = jreManager.installJre(
                        version = jreVersion,
                        useMirror = s.useChinaMirror,
                        customMirrorUrl = s.customMirrorUrl,
                    )
                    if (installRes.isFailure) {
                        val err = installRes.exceptionOrNull()
                            ?: IllegalStateException("${jreVersion.displayName} 自动安装失败")
                        Result.failure(err)
                    } else {
                        jreManager.runModLoaderInstaller(
                            installerJar = installerJar,
                            workDir = workDir,
                            jreVersion = jreVersion,
                            onOutputLine = onOutputLine,
                        ).map { Unit }
                    }
                } else {
                    Result.failure(
                        IllegalStateException("需要先安装 ${jreVersion.displayName} 运行环境才能执行加载器安装器")
                    )
                }
            } else {
                jreManager.runModLoaderInstaller(
                    installerJar = installerJar,
                    workDir = workDir,
                    jreVersion = jreVersion,
                    onOutputLine = onOutputLine,
                ).map { Unit }
            }
        }

    companion object {
        lateinit var instance: CraftGlassApp
            private set
    }
}
