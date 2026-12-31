package com.craftglass.mcserver.model

enum class TunnelEngineType(
    val id: String,
    val displayName: String,
    val binaryKey: String,
) {
    FRPC_TOML("frpc_toml", "标准 FRP (frpc)", "frpc"),
    FRPC_ARGS("frpc_args", "FRP 参数模式 (SakuraFrp / OpenFrp 等)", "frpc"),
    NPC("npc", "NPS 客户端 (npc)", "npc"),
    CUSTOM_BINARY("custom", "自定义穿透服务商", "custom");

    companion object {
        fun fromId(raw: String?): TunnelEngineType {
            val normalized = raw?.trim()?.lowercase().orEmpty()
            return entries.firstOrNull {
                it.id.equals(normalized, ignoreCase = true) ||
                    it.name.equals(normalized, ignoreCase = true)
            } ?: FRPC_TOML
        }
    }
}

enum class TunnelStatus(val isActive: Boolean) {
    STOPPED(false),
    STARTING(true),
    CONNECTED(true),
    STOPPING(true),
    ERROR(false),
}

data class TunnelProfile(
    val id: String,
    val name: String,
    val providerLabel: String = "",
    val engineType: TunnelEngineType = TunnelEngineType.FRPC_TOML,
    val serverAddr: String = "",
    val serverPort: Int = 7000,
    val authToken: String = "",
    val tunnelProtocol: String = "tcp",
    val localPort: Int = 25565,
    val remotePort: Int = 25565,
    val proxyName: String = "minecraft",
    val rawConfig: String = "",
    val customArgs: String = "",
    val customBinaryUrl: String = "",
    val customBinaryPath: String = "",
    val publicAddress: String = "",
    val followServerPort: Boolean = true,
    val autoStartWithServer: Boolean = false,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
)

data class TunnelBinaryInfo(
    val binaryKey: String,
    val displayName: String,
    val installed: Boolean,
    val binaryPath: String = "",
    val versionHint: String = "",
    val sizeBytes: Long = 0L,
    val abi: String = "",
)

enum class TunnelDownloadStage {
    IDLE,
    DOWNLOADING,
    EXTRACTING,
    VERIFYING,
    COMPLETED,
    FAILED,
}

data class TunnelBinaryProgress(
    val binaryKey: String,
    val stage: TunnelDownloadStage,
    val bytesDownloaded: Long = 0L,
    val totalBytes: Long = -1L,
    val progress: Float = 0f,
    val message: String = "",
    val error: String? = null,
)

data class TunnelRuntimeState(
    val profileId: String? = null,
    val profileName: String = "",
    val status: TunnelStatus = TunnelStatus.STOPPED,
    val publicAddress: String = "",
    val localPort: Int = 25565,
    val startedAtMs: Long? = null,
    val errorMessage: String? = null,
) {
    companion object {
        val IDLE = TunnelRuntimeState()
    }
}

data class TunnelLogLine(
    val id: Long,
    val timestampMs: Long,
    val isError: Boolean,
    val text: String,
)
