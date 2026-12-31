package com.craftglass.mcserver.ui

import android.app.Activity
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.craftglass.mcserver.CraftGlassApp
import com.craftglass.mcserver.model.TunnelEngineType
import com.craftglass.mcserver.model.TunnelLogLine
import com.craftglass.mcserver.model.TunnelProfile
import com.craftglass.mcserver.model.TunnelStatus
import com.craftglass.mcserver.runtime.TunnelManager
import dev.liquidglass.components.GlassButton
import dev.liquidglass.components.GlassButtonSize
import dev.liquidglass.components.GlassDialog
import dev.liquidglass.components.GlassInput
import dev.liquidglass.components.GlassSelect
import dev.liquidglass.components.GlassSwitch
import dev.liquidglass.core.GlassConfig
import dev.liquidglass.core.GlassIconType
import dev.liquidglass.core.withAlpha
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * Liquid Glass dialogs for configuring extensible user-owned public tunnel providers
 * (standard FRP, SakuraFrp/OpenFrp args mode, self-hosted NPS, or custom binaries) and
 * inspecting live tunnel client logs.
 *
 * ZERO hardcoded servers, tokens, or personal credentials — every field is user-configured.
 */
object TunnelDialogs {

    private val ENGINE_TYPES = listOf(
        TunnelEngineType.FRPC_TOML,
        TunnelEngineType.FRPC_ARGS,
        TunnelEngineType.NPC,
        TunnelEngineType.CUSTOM_BINARY,
    )

    private val ENGINE_LABELS = listOf(
        "标准 FRP (frpc)",
        "SakuraFrp / OpenFrp (启动参数)",
        "自建 NPS (npc)",
        "自定义穿透服务商",
    )

    private val FRP_PROTOCOLS = listOf("tcp", "udp")
    private val NPC_PROTOCOLS = listOf("tcp", "tls")

    fun showTunnelProfileDialog(
        activity: Activity,
        editProfile: TunnelProfile? = null,
        host: HostCallbacks,
        onSaved: ((TunnelProfile) -> Unit)? = null,
    ) {
        val app = CraftGlassApp.instance
        val isDark = GlassConfig.isDark
        val profileId = editProfile?.id ?: "tunnel_${UUID.randomUUID().toString().take(8)}"
        val dialogScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

        var selectedEngine = editProfile?.engineType ?: TunnelEngineType.FRPC_TOML
        var frpProtocol = editProfile?.tunnelProtocol?.takeIf { it in FRP_PROTOCOLS } ?: "tcp"
        var npcProtocol = editProfile?.tunnelProtocol?.takeIf { it in NPC_PROTOCOLS } ?: "tcp"
        var followServerPort = editProfile?.followServerPort ?: true
        var autoStartWithServer = editProfile?.autoStartWithServer ?: false
        var importedBinaryPath = editProfile?.customBinaryPath.orEmpty()

        val scroll = ScrollView(activity).apply {
            isVerticalScrollBarEnabled = false
            isNestedScrollingEnabled = true
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(4.dp(activity), 6.dp(activity), 4.dp(activity), 12.dp(activity))
        }
        scroll.addView(content)

        // ==================== PROVIDER PRESET SELECTOR ====================
        content.addView(sectionCaption(activity, "穿透引擎 / 服务商模式", isDark))
        val engineSelect = GlassSelect(activity).apply {
            options = ENGINE_LABELS
            selectedIndex = ENGINE_TYPES.indexOf(selectedEngine).coerceAtLeast(0)
        }
        content.addView(engineSelect, matchWrap(activity, bottomDp = 10))

        // ==================== COMMON IDENTITY FIELDS ====================
        content.addView(sectionCaption(activity, "配置名称（必填）", isDark))
        val nameInput = GlassInput(activity).apply {
            hint = "如：我的公网隧道 / 自建 NPS"
            text = editProfile?.name.orEmpty()
        }
        content.addView(nameInput, matchWrap(activity, bottomDp = 8))

        content.addView(sectionCaption(activity, "服务商标签（可选）", isDark))
        val providerLabelInput = GlassInput(activity).apply {
            hint = "如：自建 FRP、自建 NPS、SakuraFrp、OpenFrp"
            text = editProfile?.providerLabel.orEmpty()
        }
        content.addView(providerLabelInput, matchWrap(activity, bottomDp = 10))

        // ==================== FRPC_TOML SECTION ====================
        val frpcTomlSection = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        frpcTomlSection.addView(sectionCaption(activity, "FRP 服务器地址 (serverAddr)", isDark))
        val frpServerAddrInput = GlassInput(activity).apply {
            hint = "域名或公网 IP（如 frp.example.com）"
            text = if (selectedEngine == TunnelEngineType.FRPC_TOML) editProfile?.serverAddr.orEmpty() else ""
        }
        frpcTomlSection.addView(frpServerAddrInput, matchWrap(activity, bottomDp = 8))

        frpcTomlSection.addView(sectionCaption(activity, "FRP 控制端口 (serverPort)", isDark))
        val frpServerPortInput = GlassInput(activity).apply {
            hint = "默认 7000"
            editText.inputType = InputType.TYPE_CLASS_NUMBER
            text = if (selectedEngine == TunnelEngineType.FRPC_TOML && editProfile != null) {
                editProfile.serverPort.toString()
            } else {
                "7000"
            }
        }
        frpcTomlSection.addView(frpServerPortInput, matchWrap(activity, bottomDp = 8))

        frpcTomlSection.addView(sectionCaption(activity, "认证密钥 Token（如服务端开启鉴权）", isDark))
        val frpTokenInput = GlassInput(activity).apply {
            hint = "留空表示无 Token"
            text = if (selectedEngine == TunnelEngineType.FRPC_TOML) editProfile?.authToken.orEmpty() else ""
        }
        frpcTomlSection.addView(frpTokenInput, matchWrap(activity, bottomDp = 8))

        frpcTomlSection.addView(sectionCaption(activity, "远程公网端口 (remotePort)", isDark))
        val frpRemotePortInput = GlassInput(activity).apply {
            hint = "默认 25565"
            editText.inputType = InputType.TYPE_CLASS_NUMBER
            text = (editProfile?.remotePort ?: 25565).toString()
        }
        frpcTomlSection.addView(frpRemotePortInput, matchWrap(activity, bottomDp = 8))

        frpcTomlSection.addView(sectionCaption(activity, "代理名称 (proxyName)", isDark))
        val frpProxyNameInput = GlassInput(activity).apply {
            hint = "默认 minecraft"
            text = editProfile?.proxyName?.ifBlank { "minecraft" } ?: "minecraft"
        }
        frpcTomlSection.addView(frpProxyNameInput, matchWrap(activity, bottomDp = 8))

        frpcTomlSection.addView(sectionCaption(activity, "传输协议", isDark))
        val frpProtoSelect = GlassSelect(activity).apply {
            options = listOf("TCP（Minecraft Java 默认）", "UDP")
            selectedIndex = FRP_PROTOCOLS.indexOf(frpProtocol).coerceAtLeast(0)
            onOptionSelected = { idx, _ -> frpProtocol = FRP_PROTOCOLS.getOrElse(idx) { "tcp" } }
        }
        frpcTomlSection.addView(frpProtoSelect, matchWrap(activity, bottomDp = 8))

        frpcTomlSection.addView(sectionCaption(activity, "高级原始 TOML/INI 配置（可选，填写则覆盖上方字段）", isDark))
        val frpRawConfigInput = GlassInput(activity).apply {
            hint = "粘贴完整 frpc.toml / frpc.ini（支持 {local_port}）"
            editText.isSingleLine = false
            editText.maxLines = 4
            editText.gravity = Gravity.TOP or Gravity.START
            text = editProfile?.rawConfig.orEmpty()
        }
        frpcTomlSection.addView(frpRawConfigInput, matchWrap(activity, bottomDp = 10))
        content.addView(frpcTomlSection, matchWrap(activity))

        // ==================== NPC SECTION ====================
        val npcSection = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        npcSection.addView(sectionCaption(activity, "NPS 服务器地址 (-server)", isDark))
        val npcServerAddrInput = GlassInput(activity).apply {
            hint = "域名或公网 IP（如 nps.example.com）"
            text = if (selectedEngine == TunnelEngineType.NPC) editProfile?.serverAddr.orEmpty() else ""
        }
        npcSection.addView(npcServerAddrInput, matchWrap(activity, bottomDp = 8))

        npcSection.addView(sectionCaption(activity, "NPS 桥接端口（默认 8024）", isDark))
        val npcServerPortInput = GlassInput(activity).apply {
            hint = "默认 8024"
            editText.inputType = InputType.TYPE_CLASS_NUMBER
            text = if (selectedEngine == TunnelEngineType.NPC && editProfile != null) {
                editProfile.serverPort.toString()
            } else {
                "8024"
            }
        }
        npcSection.addView(npcServerPortInput, matchWrap(activity, bottomDp = 8))

        npcSection.addView(sectionCaption(activity, "客户端唯一验证密钥 vkey (-vkey)", isDark))
        val npcVkeyInput = GlassInput(activity).apply {
            hint = "在 NPS 网页后台新建客户端获取 vkey"
            text = if (selectedEngine == TunnelEngineType.NPC) editProfile?.authToken.orEmpty() else ""
        }
        npcSection.addView(npcVkeyInput, matchWrap(activity, bottomDp = 8))

        npcSection.addView(sectionCaption(activity, "桥接传输类型 (-type)", isDark))
        val npcProtoSelect = GlassSelect(activity).apply {
            options = listOf("tcp（默认）", "tls（加密通道）")
            selectedIndex = NPC_PROTOCOLS.indexOf(npcProtocol).coerceAtLeast(0)
            onOptionSelected = { idx, _ -> npcProtocol = NPC_PROTOCOLS.getOrElse(idx) { "tcp" } }
        }
        npcSection.addView(npcProtoSelect, matchWrap(activity, bottomDp = 8))

        npcSection.addView(sectionCaption(activity, "额外启动参数（可选）", isDark))
        val npcExtraArgsInput = GlassInput(activity).apply {
            hint = "如：-debug=false"
            text = if (selectedEngine == TunnelEngineType.NPC) editProfile?.customArgs.orEmpty() else ""
        }
        npcSection.addView(npcExtraArgsInput, matchWrap(activity, bottomDp = 10))
        content.addView(npcSection, matchWrap(activity))

        // ==================== FRPC_ARGS SECTION ====================
        val frpcArgsSection = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        frpcArgsSection.addView(sectionCaption(activity, "启动参数（支持 {local_port} 占位符）", isDark))
        val frpArgsInput = GlassInput(activity).apply {
            hint = "如：-f 你的访问密钥:隧道ID 或 -u Token -p 隧道ID"
            text = if (selectedEngine == TunnelEngineType.FRPC_ARGS) editProfile?.customArgs.orEmpty() else ""
        }
        frpcArgsSection.addView(frpArgsInput, matchWrap(activity, bottomDp = 8))

        frpcArgsSection.addView(sectionCaption(activity, "服务商专用客户端下载地址（可选，留空用内置 frpc）", isDark))
        val frpArgsBinaryUrlInput = GlassInput(activity).apply {
            hint = "SakuraFrp / OpenFrp 修改版 ARM64 frpc 链接"
            text = if (selectedEngine == TunnelEngineType.FRPC_ARGS) editProfile?.customBinaryUrl.orEmpty() else ""
        }
        frpcArgsSection.addView(frpArgsBinaryUrlInput, matchWrap(activity, bottomDp = 10))
        content.addView(frpcArgsSection, matchWrap(activity))

        // ==================== CUSTOM_BINARY SECTION ====================
        val customSection = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        customSection.addView(sectionCaption(activity, "客户端程序下载地址（支持 ELF / .tar.gz / .zip）", isDark))
        val customBinaryUrlInput = GlassInput(activity).apply {
            hint = "输入 ARM64 Linux/Android 程序直链（或下方导入本地文件）"
            text = if (selectedEngine == TunnelEngineType.CUSTOM_BINARY) editProfile?.customBinaryUrl.orEmpty() else ""
        }
        customSection.addView(customBinaryUrlInput, matchWrap(activity, bottomDp = 8))

        val importStatusTv = makeGlassLabel(
            activity,
            text = if (importedBinaryPath.isNotBlank()) {
                "已导入本地程序：${File(importedBinaryPath).name}"
            } else {
                "尚未导入本地客户端程序"
            },
            sizeSp = 12f,
            color = if (importedBinaryPath.isNotBlank()) CraftThemeColors.emerald(isDark) else CraftThemeColors.textMuted(isDark),
            maxLines = 2,
        )
        val importLocalBinBtn = GlassButton(activity).apply {
            text = "或导入本地客户端程序"
            icon = GlassIconType.PLUS
            buttonSize = GlassButtonSize.XS
            tintColor = CraftThemeColors.cyan(isDark)
            tintMix = 0.25f
            shadowInsetDp = 4f
            pull = false
            onClick = {
                host.launchOpenDocument(arrayOf("*/*")) { uri, fileName ->
                    dialogScope.launch {
                        host.showToast("正在导入客户端", fileName)
                        val res = withContext(Dispatchers.IO) {
                            activity.contentResolver.openInputStream(uri)?.use { stream ->
                                app.tunnelManager.importLocalBinary(
                                    binaryKeyOrProfileId = profileId,
                                    isCustomProfile = true,
                                    inputStream = stream,
                                    fileName = fileName,
                                )
                            } ?: Result.failure(IllegalStateException("无法读取所选文件"))
                        }
                        if (res.isSuccess) {
                            val file = res.getOrThrow()
                            importedBinaryPath = file.absolutePath
                            importStatusTv.text = "已导入本地程序：${file.name} (${formatBytes(file.length())})"
                            importStatusTv.setTextColor(CraftThemeColors.emerald(isDark))
                            host.showToast("导入成功", file.name)
                        } else {
                            host.showToast(
                                "导入失败",
                                res.exceptionOrNull()?.message ?: "无法提取或写入可执行程序",
                                isError = true,
                            )
                        }
                    }
                }
            }
        }
        customSection.addView(importLocalBinBtn, matchWrap(activity, bottomDp = 4))
        customSection.addView(importStatusTv, matchWrap(activity, bottomDp = 8))

        customSection.addView(
            sectionCaption(
                activity,
                "启动参数模板（可用 {local_port} {server_addr} {server_port} {remote_port} {token}）",
                isDark,
            )
        )
        val customArgsInput = GlassInput(activity).apply {
            hint = "如：-s {server_addr}:{server_port} -t {token} -l 127.0.0.1:{local_port}"
            text = if (selectedEngine == TunnelEngineType.CUSTOM_BINARY) editProfile?.customArgs.orEmpty() else ""
        }
        customSection.addView(customArgsInput, matchWrap(activity, bottomDp = 8))

        customSection.addView(sectionCaption(activity, "模板变量：服务器地址（可选）", isDark))
        val customServerAddrInput = GlassInput(activity).apply {
            hint = "用于替换 {server_addr}"
            text = if (selectedEngine == TunnelEngineType.CUSTOM_BINARY) editProfile?.serverAddr.orEmpty() else ""
        }
        customSection.addView(customServerAddrInput, matchWrap(activity, bottomDp = 8))

        customSection.addView(sectionCaption(activity, "模板变量：服务器端口 / 远程端口（可选）", isDark))
        val customServerPortInput = GlassInput(activity).apply {
            hint = "控制端口 {server_port}（默认 7000）"
            editText.inputType = InputType.TYPE_CLASS_NUMBER
            text = if (selectedEngine == TunnelEngineType.CUSTOM_BINARY && editProfile != null) {
                editProfile.serverPort.toString()
            } else {
                "7000"
            }
        }
        customSection.addView(customServerPortInput, matchWrap(activity, bottomDp = 8))

        customSection.addView(sectionCaption(activity, "模板变量：Token / 密钥（可选）", isDark))
        val customTokenInput = GlassInput(activity).apply {
            hint = "用于替换 {token} / {vkey}"
            text = if (selectedEngine == TunnelEngineType.CUSTOM_BINARY) editProfile?.authToken.orEmpty() else ""
        }
        customSection.addView(customTokenInput, matchWrap(activity, bottomDp = 10))
        content.addView(customSection, matchWrap(activity))

        // ==================== COMMON NETWORK & LIFECYCLE FIELDS ====================
        content.addView(sectionCaption(activity, "公网联机地址（用于展示与一键复制给好友）", isDark))
        val publicAddrInput = GlassInput(activity).apply {
            hint = "如：play.example.com:25565（标准 FRP 留空将自动拼接）"
            text = editProfile?.publicAddress.orEmpty()
        }
        content.addView(publicAddrInput, matchWrap(activity, bottomDp = 8))

        val manualPortSection = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            visibility = if (followServerPort) View.GONE else View.VISIBLE
        }
        manualPortSection.addView(sectionCaption(activity, "手动指定本地 Minecraft 端口", isDark))
        val localPortInput = GlassInput(activity).apply {
            hint = "默认 25565"
            editText.inputType = InputType.TYPE_CLASS_NUMBER
            text = (editProfile?.localPort?.takeIf { it > 0 } ?: 25565).toString()
        }
        manualPortSection.addView(localPortInput, matchWrap(activity, bottomDp = 8))

        content.addView(
            makeSwitchRow(
                activity,
                title = "自动跟随当前服务端端口",
                subtitle = "开启后 {local_port} 自动绑定运行中的 Minecraft 端口",
                checked = followServerPort,
                isDark = isDark,
            ) { checked ->
                followServerPort = checked
                manualPortSection.visibility = if (checked) View.GONE else View.VISIBLE
            }
        )
        content.addView(manualPortSection, matchWrap(activity))

        content.addView(
            makeSwitchRow(
                activity,
                title = "开服时自动启动此穿透",
                subtitle = "Minecraft 服务端就绪后自动建立公网通道",
                checked = autoStartWithServer,
                isDark = isDark,
            ) { autoStartWithServer = it }
        )

        fun syncEngineVisibility() {
            frpcTomlSection.visibility = if (selectedEngine == TunnelEngineType.FRPC_TOML) View.VISIBLE else View.GONE
            npcSection.visibility = if (selectedEngine == TunnelEngineType.NPC) View.VISIBLE else View.GONE
            frpcArgsSection.visibility = if (selectedEngine == TunnelEngineType.FRPC_ARGS) View.VISIBLE else View.GONE
            customSection.visibility = if (selectedEngine == TunnelEngineType.CUSTOM_BINARY) View.VISIBLE else View.GONE
        }
        syncEngineVisibility()

        engineSelect.onOptionSelected = { idx, _ ->
            selectedEngine = ENGINE_TYPES.getOrElse(idx) { TunnelEngineType.FRPC_TOML }
            syncEngineVisibility()
        }

        GlassDialog.show(
            activity = activity,
            title = if (editProfile == null) "添加内网穿透服务商" else "编辑穿透配置",
            description = "所有地址与密钥均由您自行填写，仅保存在本机应用目录。",
            confirmText = "保存配置",
            cancelText = "取消",
            customContent = scroll,
            onCancel = { dialogScope.cancel() },
            onConfirm = {
                val chosenName = nameInput.text.trim()
                val chosenProvider = providerLabelInput.text.trim()
                val parsedLocalPort = if (followServerPort) {
                    25565
                } else {
                    localPortInput.text.trim().toIntOrNull()?.coerceIn(1, 65535) ?: 25565
                }

                val builtProfile: TunnelProfile? = when (selectedEngine) {
                    TunnelEngineType.FRPC_TOML -> {
                        val rawCfg = frpRawConfigInput.text.trim()
                        val addr = frpServerAddrInput.text.trim()
                        val sPort = frpServerPortInput.text.trim().toIntOrNull()?.coerceIn(1, 65535) ?: 7000
                        val rPort = frpRemotePortInput.text.trim().toIntOrNull()?.coerceIn(1, 65535) ?: 25565
                        if (rawCfg.isEmpty() && addr.isEmpty()) {
                            host.showToast("请完善 FRP 配置", "请填写 FRP 服务器地址或粘贴原始 TOML/INI 配置", isError = true)
                            null
                        } else {
                            val pub = publicAddrInput.text.trim().ifBlank {
                                if (addr.isNotBlank()) "$addr:$rPort" else ""
                            }
                            TunnelProfile(
                                id = profileId,
                                name = chosenName.ifBlank { chosenProvider.ifBlank { "FRP 隧道" } },
                                providerLabel = chosenProvider.ifBlank { "标准 FRP" },
                                engineType = TunnelEngineType.FRPC_TOML,
                                serverAddr = addr,
                                serverPort = sPort,
                                authToken = frpTokenInput.text.trim(),
                                tunnelProtocol = frpProtocol,
                                localPort = parsedLocalPort,
                                remotePort = rPort,
                                proxyName = frpProxyNameInput.text.trim().ifBlank { "minecraft" },
                                rawConfig = rawCfg,
                                publicAddress = pub,
                                followServerPort = followServerPort,
                                autoStartWithServer = autoStartWithServer,
                                createdAt = editProfile?.createdAt ?: System.currentTimeMillis(),
                                updatedAt = System.currentTimeMillis(),
                            )
                        }
                    }

                    TunnelEngineType.NPC -> {
                        val addr = npcServerAddrInput.text.trim()
                        val sPort = npcServerPortInput.text.trim().toIntOrNull()?.coerceIn(1, 65535) ?: 8024
                        val vkey = npcVkeyInput.text.trim()
                        if (addr.isEmpty() || vkey.isEmpty()) {
                            host.showToast("请完善 NPS 配置", "NPS 服务器地址与客户端 vkey 均为必填项", isError = true)
                            null
                        } else {
                            TunnelProfile(
                                id = profileId,
                                name = chosenName.ifBlank { chosenProvider.ifBlank { "自建 NPS" } },
                                providerLabel = chosenProvider.ifBlank { "NPS 客户端" },
                                engineType = TunnelEngineType.NPC,
                                serverAddr = addr,
                                serverPort = sPort,
                                authToken = vkey,
                                tunnelProtocol = npcProtocol,
                                localPort = parsedLocalPort,
                                customArgs = npcExtraArgsInput.text.trim(),
                                publicAddress = publicAddrInput.text.trim(),
                                followServerPort = followServerPort,
                                autoStartWithServer = autoStartWithServer,
                                createdAt = editProfile?.createdAt ?: System.currentTimeMillis(),
                                updatedAt = System.currentTimeMillis(),
                            )
                        }
                    }

                    TunnelEngineType.FRPC_ARGS -> {
                        val args = frpArgsInput.text.trim()
                        if (args.isEmpty()) {
                            host.showToast("请填写启动参数", "请输入服务商提供的启动参数（如 -f 密钥:隧道ID）", isError = true)
                            null
                        } else {
                            TunnelProfile(
                                id = profileId,
                                name = chosenName.ifBlank { chosenProvider.ifBlank { "FRP 参数隧道" } },
                                providerLabel = chosenProvider.ifBlank { "FRP 参数模式" },
                                engineType = TunnelEngineType.FRPC_ARGS,
                                localPort = parsedLocalPort,
                                customArgs = args,
                                customBinaryUrl = frpArgsBinaryUrlInput.text.trim(),
                                customBinaryPath = importedBinaryPath,
                                publicAddress = publicAddrInput.text.trim(),
                                followServerPort = followServerPort,
                                autoStartWithServer = autoStartWithServer,
                                createdAt = editProfile?.createdAt ?: System.currentTimeMillis(),
                                updatedAt = System.currentTimeMillis(),
                            )
                        }
                    }

                    TunnelEngineType.CUSTOM_BINARY -> {
                        val binUrl = customBinaryUrlInput.text.trim()
                        val args = customArgsInput.text.trim()
                        if (binUrl.isEmpty() && importedBinaryPath.isBlank()) {
                            host.showToast("缺少客户端程序", "请填写客户端下载地址或先导入本地可执行程序", isError = true)
                            null
                        } else {
                            TunnelProfile(
                                id = profileId,
                                name = chosenName.ifBlank { chosenProvider.ifBlank { "自定义穿透" } },
                                providerLabel = chosenProvider.ifBlank { "自定义服务商" },
                                engineType = TunnelEngineType.CUSTOM_BINARY,
                                serverAddr = customServerAddrInput.text.trim(),
                                serverPort = customServerPortInput.text.trim().toIntOrNull()?.coerceIn(1, 65535) ?: 7000,
                                authToken = customTokenInput.text.trim(),
                                localPort = parsedLocalPort,
                                customArgs = args,
                                customBinaryUrl = binUrl,
                                customBinaryPath = importedBinaryPath,
                                publicAddress = publicAddrInput.text.trim(),
                                followServerPort = followServerPort,
                                autoStartWithServer = autoStartWithServer,
                                createdAt = editProfile?.createdAt ?: System.currentTimeMillis(),
                                updatedAt = System.currentTimeMillis(),
                            )
                        }
                    }
                }

                if (builtProfile != null) {
                    app.appScope.launch {
                        val saveRes = runCatching { app.tunnelManager.saveProfile(builtProfile) }
                        withContext(Dispatchers.Main) {
                            dialogScope.cancel()
                            if (saveRes.isSuccess) {
                                val saved = saveRes.getOrThrow()
                                host.showToast("穿透配置已保存", saved.name)
                                onSaved?.invoke(saved)
                            } else {
                                host.showToast(
                                    "保存失败",
                                    saveRes.exceptionOrNull()?.message ?: "无法写入 profiles.json",
                                    isError = true,
                                )
                            }
                        }
                    }
                } else {
                    dialogScope.cancel()
                }
            },
        )
    }

    fun showTunnelLogsDialog(
        activity: Activity,
        host: HostCallbacks,
    ) {
        val app = CraftGlassApp.instance
        val isDark = GlassConfig.isDark
        val dialogScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }

        // Top status + actions bar
        val topRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val statusPill = makePillTag(
            activity,
            text = CraftThemeColors.tunnelStatusLabel(app.tunnelManager.runtimeState.value.status),
            accentColor = CraftThemeColors.tunnelStatusColor(app.tunnelManager.runtimeState.value.status, isDark),
            isDark = isDark,
        )
        val profileInfoTv = makeGlassLabel(
            activity,
            text = app.tunnelManager.runtimeState.value.profileName.ifBlank { "穿透客户端日志" },
            sizeSp = 13f,
            bold = true,
            color = CraftThemeColors.textPrimary(isDark),
            maxLines = 1,
        )
        topRow.addView(statusPill, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            rightMargin = 8.dp(activity)
        })
        topRow.addView(profileInfoTv, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(topRow, matchWrap(activity, bottomDp = 8))

        // Quick controls row
        val btnRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val copyBtn = GlassButton(activity).apply {
            text = "复制日志"
            buttonSize = GlassButtonSize.XS
            shadowInsetDp = 4f
            pull = false
            onClick = {
                val lines = app.tunnelManager.logs.value
                if (lines.isEmpty()) {
                    host.showToast("暂无日志可复制")
                } else {
                    val joined = lines.joinToString("\n") { "[${timeFmt.format(Date(it.timestampMs))}] ${it.text}" }
                    host.copyToClipboard("穿透日志", joined)
                }
            }
        }
        val clearBtn = GlassButton(activity).apply {
            text = "清空"
            buttonSize = GlassButtonSize.XS
            shadowInsetDp = 4f
            pull = false
            onClick = { app.tunnelManager.clearLogs() }
        }
        val stopBtn = GlassButton(activity).apply {
            text = "停止穿透"
            buttonSize = GlassButtonSize.XS
            tintColor = CraftThemeColors.red(isDark)
            tintMix = 0.28f
            shadowInsetDp = 4f
            pull = false
            onClick = {
                host.showToast("正在停止穿透", "关闭公网隧道连接…")
                app.appScope.launch { app.tunnelManager.stopTunnel() }
            }
        }
        btnRow.addView(copyBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = 4.dp(activity) })
        btnRow.addView(clearBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.75f).apply { rightMargin = 4.dp(activity) })
        btnRow.addView(stopBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(btnRow, matchWrap(activity, bottomDp = 8))

        // Monospace scrollable terminal container
        val logTextTv = TextView(activity).apply {
            typeface = Typeface.MONOSPACE
            textSize = 11.5f
            setTextColor(CraftThemeColors.textPrimary(isDark))
            setLineSpacing(2.5f.dpF(activity), 1f)
            setTextIsSelectable(true)
            text = "等待穿透客户端输出日志…"
        }
        val logScroll = ScrollView(activity).apply {
            isVerticalScrollBarEnabled = true
            isNestedScrollingEnabled = true
            setPadding(12.dp(activity), 10.dp(activity), 12.dp(activity), 10.dp(activity))
            background = GradientDrawable().apply {
                cornerRadius = 14f.dpF(activity)
                setColor(CraftThemeColors.consoleSurface(isDark))
                setStroke(1.dp(activity), CraftThemeColors.chipStroke(isDark))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                minOf(320.dp(activity), (activity.resources.displayMetrics.heightPixels * 0.44f).toInt()),
            )
            addView(logTextTv, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
        root.addView(logScroll)

        dialogScope.launch {
            app.tunnelManager.runtimeState.collectLatest { st ->
                statusPill.text = CraftThemeColors.tunnelStatusLabel(st.status)
                updatePillTag(statusPill, CraftThemeColors.tunnelStatusColor(st.status, isDark), isDark)
                profileInfoTv.text = buildString {
                    append(st.profileName.ifBlank { "穿透客户端" })
                    if (st.publicAddress.isNotBlank()) {
                        append(" · ${st.publicAddress}")
                    }
                }
                stopBtn.visibility = if (st.status.isActive) View.VISIBLE else View.GONE
            }
        }

        dialogScope.launch {
            app.tunnelManager.logs.collectLatest { lines: List<TunnelLogLine> ->
                if (lines.isEmpty()) {
                    logTextTv.text = "暂无穿透日志。在「设置 -> 公网联机与内网穿透」中启动配置后将实时显示输出。"
                    return@collectLatest
                }
                val sb = StringBuilder(lines.size * 64)
                lines.takeLast(250).forEach { entry ->
                    sb.append('[')
                    sb.append(timeFmt.format(Date(entry.timestampMs)))
                    sb.append(if (entry.isError) "] [ERR] " else "] ")
                    sb.appendLine(entry.text)
                }
                logTextTv.text = sb.toString().trimEnd()
                logScroll.post { logScroll.fullScroll(View.FOCUS_DOWN) }
            }
        }

        GlassDialog.show(
            activity = activity,
            title = "内网穿透实时日志",
            description = "排查 FRP / NPS / 自定义客户端连接与鉴权状态",
            confirmText = "关闭",
            cancelText = "返回",
            customContent = root,
            onConfirm = { dialogScope.cancel() },
            onCancel = { dialogScope.cancel() },
        )
    }

    private fun sectionCaption(activity: Activity, text: String, isDark: Boolean): TextView =
        makeGlassLabel(
            activity,
            text = text,
            sizeSp = 12.5f,
            bold = true,
            color = CraftThemeColors.textSecondary(isDark),
        ).apply {
            setPadding(2.dp(activity), 0, 2.dp(activity), 4.dp(activity))
        }

    private fun makeSwitchRow(
        activity: Activity,
        title: String,
        subtitle: String,
        checked: Boolean,
        isDark: Boolean,
        onToggle: (Boolean) -> Unit,
    ): LinearLayout {
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(2.dp(activity), 6.dp(activity), 2.dp(activity), 6.dp(activity))
        }
        val col = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        col.addView(
            makeGlassLabel(
                activity,
                text = title,
                sizeSp = 14f,
                bold = true,
                color = CraftThemeColors.textPrimary(isDark),
            )
        )
        col.addView(
            makeGlassLabel(
                activity,
                text = subtitle,
                sizeSp = 11.5f,
                color = CraftThemeColors.textMuted(isDark),
            ),
            matchWrap(activity, topDp = 2),
        )
        row.addView(
            col,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = 10.dp(activity)
            },
        )
        val sw = GlassSwitch(activity).apply {
            this.checked = checked
            activeColor = CraftThemeColors.emerald(isDark)
            onCheckedChanged = onToggle
        }
        row.addView(
            sw,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )
        return row
    }

    private fun matchWrap(
        activity: Activity,
        topDp: Int = 0,
        bottomDp: Int = 0,
    ): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply {
            topMargin = topDp.dp(activity)
            bottomMargin = bottomDp.dp(activity)
        }
}
