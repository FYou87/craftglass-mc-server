package com.craftglass.mcserver.model

enum class ServerLoader(
    val id: String,
    val displayName: String,
    val supportsMods: Boolean,
    val supportsPlugins: Boolean,
) {
    VANILLA("vanilla", "Vanilla", supportsMods = false, supportsPlugins = false),
    PAPER("paper", "Paper", supportsMods = false, supportsPlugins = true),
    PURPUR("purpur", "Purpur", supportsMods = false, supportsPlugins = true),
    FABRIC("fabric", "Fabric", supportsMods = true, supportsPlugins = false),
    FORGE("forge", "Forge", supportsMods = true, supportsPlugins = false),
    NEOFORGE("neoforge", "NeoForge", supportsMods = true, supportsPlugins = false),
    QUILT("quilt", "Quilt", supportsMods = true, supportsPlugins = false),
    CUSTOM("custom", "Custom", supportsMods = true, supportsPlugins = true);

    companion object {
        fun fromId(raw: String?): ServerLoader {
            val normalized = raw?.trim()?.lowercase().orEmpty()
            return when (normalized) {
                "vanilla", "minecraft" -> VANILLA
                "paper", "papermc" -> PAPER
                "purpur" -> PURPUR
                "fabric", "fabric-loader" -> FABRIC
                "forge" -> FORGE
                "neoforge", "neo-forge", "neoforged" -> NEOFORGE
                "quilt", "quilt-loader" -> QUILT
                "custom" -> CUSTOM
                else -> entries.firstOrNull {
                    it.id.equals(normalized, ignoreCase = true) ||
                        it.name.equals(normalized, ignoreCase = true) ||
                        it.displayName.equals(normalized, ignoreCase = true)
                } ?: CUSTOM
            }
        }
    }
}

enum class ServerStatus {
    STOPPED,
    STARTING,
    RUNNING,
    STOPPING,
    INSTALLING,
    ERROR;

    val isActive: Boolean
        get() = this == STARTING || this == RUNNING || this == STOPPING
}

enum class ServerLaunchMode {
    JAR,
    ARGS_FILE,
    CUSTOM_ARGS,
}

data class ServerInstance(
    val id: String,
    val name: String,
    val description: String = "",
    val iconUrl: String? = null,
    val modpackProjectId: String? = null,
    val modpackVersionId: String? = null,
    val modpackTitle: String? = null,
    val mcVersion: String,
    val loader: ServerLoader = ServerLoader.PAPER,
    val loaderVersion: String = "",
    val requiredJavaVersion: Int = 21,
    val launchMode: ServerLaunchMode = ServerLaunchMode.JAR,
    val jarFileName: String = "server.jar",
    val argsFilePath: String? = null,
    val minRamMb: Int = 512,
    val maxRamMb: Int = 1536,
    val port: Int = 25565,
    val autoRestart: Boolean = false,
    /** Nullable for Gson backward compatibility with pre-v1.0.5 `instances.json`; `null` defaults to enabled. */
    val enableIpv6: Boolean? = true,
    val createdAt: Long = System.currentTimeMillis(),
    val lastPlayedAt: Long? = null,
    val directoryPath: String = "",
    val installedModCount: Int = 0,
    val customJvmArgs: List<String> = emptyList(),
) {
    fun requiredJreVersion(): JreVersion = JreVersion.fromMajor(requiredJavaVersion)

    fun isIpv6Enabled(): Boolean = enableIpv6 != false
}

data class ServerRuntimeState(
    val instanceId: String? = null,
    val status: ServerStatus = ServerStatus.STOPPED,
    val pid: Long? = null,
    val startedAtMs: Long? = null,
    val onlinePlayers: List<String> = emptyList(),
    val maxPlayers: Int = 20,
    val lanAddress: String? = null,
    val port: Int = 25565,
    val tpsHint: Double? = null,
    val heapUsedMb: Int? = null,
    val errorMessage: String? = null,
) {
    companion object {
        val IDLE = ServerRuntimeState()
    }
}

enum class ConsoleLogLevel {
    INFO,
    WARN,
    ERROR,
    COMMAND,
    SYSTEM,
}

data class ConsoleLine(
    val id: Long,
    val timestampMs: Long,
    val level: ConsoleLogLevel = ConsoleLogLevel.INFO,
    val rawText: String,
)

data class ServerProperties(
    val motd: String = "A CraftGlass Minecraft Server",
    val serverPort: Int = 25565,
    val gamemode: String = "survival",
    val difficulty: String = "normal",
    val maxPlayers: Int = 20,
    val onlineMode: Boolean = true,
    val pvp: Boolean = true,
    val viewDistance: Int = 8,
    val simulationDistance: Int = 6,
    val levelName: String = "world",
    val levelSeed: String = "",
    val allowNether: Boolean = true,
    val whiteList: Boolean = false,
    val spawnProtection: Int = 16,
    val extraProperties: Map<String, String> = emptyMap(),
)
