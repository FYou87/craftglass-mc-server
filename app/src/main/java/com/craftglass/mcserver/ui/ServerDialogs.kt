package com.craftglass.mcserver.ui

import android.app.Activity
import android.content.Intent
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.content.FileProvider
import com.craftglass.mcserver.CraftGlassApp
import com.craftglass.mcserver.model.JreDownloadStage
import com.craftglass.mcserver.model.JreVersion
import com.craftglass.mcserver.model.ServerInstance
import com.craftglass.mcserver.model.ServerProperties
import com.craftglass.mcserver.runtime.InstalledModFile
import com.craftglass.mcserver.runtime.NetworkUtils
import dev.liquidglass.components.GlassAccordion
import dev.liquidglass.components.GlassAccordionItem
import dev.liquidglass.components.GlassAccordionVariant
import dev.liquidglass.components.GlassButton
import dev.liquidglass.components.GlassButtonSize
import dev.liquidglass.components.GlassDialog
import dev.liquidglass.components.GlassInput
import dev.liquidglass.components.GlassSelect
import dev.liquidglass.components.GlassSlider
import dev.liquidglass.components.GlassSwitch
import dev.liquidglass.core.GlassConfig
import dev.liquidglass.core.GlassIconType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.roundToInt

/**
 * Liquid Glass modal dialogs for Server Management:
 * - [showServerPropertiesDialog]: full `server.properties` + JVM RAM & auto-restart editor
 * - [showModsManagerDialog]: `.jar` <-> `.jar.disabled` toggle, SAF `.jar` import, deletion
 * - [showBackupDialog]: world-only or full ZIP backup export, share via FileProvider, delete old backups
 * - [showDeleteServerDialog]: safe server stop + deletion confirmation
 * - [showMissingJreDialog]: one-tap missing Java 17/21 download prompt with live progress dialog
 * - [showQuickLocalImportDialog]: quick local `.mrpack`/`.zip`/`.jar` importer from Servers empty state
 */
object ServerDialogs {

    private val GAMEMODE_VALUES = listOf("survival", "creative", "adventure", "spectator")
    private val GAMEMODE_LABELS = listOf("生存 (Survival)", "创造 (Creative)", "冒险 (Adventure)", "旁观 (Spectator)")

    private val DIFFICULTY_VALUES = listOf("peaceful", "easy", "normal", "hard")
    private val DIFFICULTY_LABELS = listOf("和平 (Peaceful)", "简单 (Easy)", "普通 (Normal)", "困难 (Hard)")

    fun showServerPropertiesDialog(
        activity: Activity,
        instance: ServerInstance,
        host: HostCallbacks,
        onSaved: () -> Unit = {},
    ) {
        val app = CraftGlassApp.instance
        app.appScope.launch(Dispatchers.IO) {
            val props = app.serverRepo.readServerProperties(instance)
            val portAvailable = NetworkUtils.isPortAvailable(props.serverPort)
            withContext(Dispatchers.Main) {
                if (activity.isFinishing || activity.isDestroyed) return@withContext
                presentServerPropertiesDialog(
                    activity = activity,
                    instance = instance,
                    props = props,
                    portAvailable = portAvailable,
                    host = host,
                    onSaved = onSaved,
                )
            }
        }
    }

    private fun presentServerPropertiesDialog(
        activity: Activity,
        instance: ServerInstance,
        props: ServerProperties,
        portAvailable: Boolean,
        host: HostCallbacks,
        onSaved: () -> Unit,
    ) {
        val app = CraftGlassApp.instance
        val isDark = GlassConfig.isDark

        val totalDeviceRam = getDeviceTotalRamMb(activity)
        val recommendedRam = getRecommendedMaxRamMb(activity)
        val sliderMinRam = 512
        val sliderMaxRam = maxOf(2048, ((totalDeviceRam * 0.65f) / 128f).toInt() * 128).coerceAtMost(8192)
        var selectedMaxRam = instance.maxRamMb.coerceIn(sliderMinRam, sliderMaxRam)

        var selectedGamemode = GAMEMODE_VALUES.indexOfFirst { it.equals(props.gamemode, ignoreCase = true) }
            .let { if (it >= 0) it else 0 }
        var selectedDifficulty = DIFFICULTY_VALUES.indexOfFirst { it.equals(props.difficulty, ignoreCase = true) }
            .let { if (it >= 0) it else 2 }
        var selectedMaxPlayers = props.maxPlayers.coerceIn(1, 100)
        var selectedViewDist = props.viewDistance.coerceIn(4, 16)
        var selectedSimDist = props.simulationDistance.coerceIn(4, 12)
        var onlineMode = props.onlineMode
        var pvp = props.pvp
        var allowNether = props.allowNether
        var whiteList = props.whiteList
        var autoRestart = instance.autoRestart
        var enableIpv6 = instance.isIpv6Enabled()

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

        // 1. Instance Name
        content.addView(sectionCaption(activity, "实例名称", isDark))
        val nameInput = GlassInput(activity).apply {
            hint = "输入服务端名称"
            text = instance.name
        }
        content.addView(nameInput, matchWrap(activity, bottomDp = 10))

        // 2. MOTD
        content.addView(sectionCaption(activity, "服务器标语 (MOTD)", isDark))
        val motdInput = GlassInput(activity).apply {
            hint = "局域网列表显示的欢迎语"
            text = props.motd
        }
        content.addView(motdInput, matchWrap(activity, bottomDp = 10))

        // 3. Port
        content.addView(
            sectionCaption(
                activity,
                "服务端口 (server-port) · ${if (portAvailable) "当前空闲" else "可能被占用"}",
                isDark,
            )
        )
        val portInput = GlassInput(activity).apply {
            hint = "默认 25565"
            editText.inputType = InputType.TYPE_CLASS_NUMBER
            text = props.serverPort.toString()
        }
        content.addView(portInput, matchWrap(activity, bottomDp = 12))

        // 4. Max RAM Slider
        val ramHeader = sectionCaption(
            activity,
            "最大分配内存：${formatRamMb(selectedMaxRam)}（设备 ${formatRamMb(totalDeviceRam)} · 建议 ${formatRamMb(recommendedRam)}）",
            isDark,
        )
        content.addView(ramHeader)
        val ramSlider = GlassSlider(activity).apply {
            accentColor = CraftThemeColors.emerald(isDark)
            value = ((selectedMaxRam - sliderMinRam).toFloat() / (sliderMaxRam - sliderMinRam).coerceAtLeast(128)).coerceIn(0f, 1f)
            onValueChanged = { ratio ->
                val raw = sliderMinRam + ratio * (sliderMaxRam - sliderMinRam)
                selectedMaxRam = ((raw / 128f).roundToInt() * 128).coerceIn(sliderMinRam, sliderMaxRam)
                ramHeader.text = "最大分配内存：${formatRamMb(selectedMaxRam)}（设备 ${formatRamMb(totalDeviceRam)} · 建议 ${formatRamMb(recommendedRam)}）"
            }
        }
        content.addView(ramSlider, matchWrap(activity, bottomDp = 8))

        // 5. Gamemode & Difficulty
        content.addView(sectionCaption(activity, "游戏模式", isDark))
        val gamemodeSelect = GlassSelect(activity).apply {
            options = GAMEMODE_LABELS
            selectedIndex = selectedGamemode
            onOptionSelected = { idx, _ -> selectedGamemode = idx }
        }
        content.addView(gamemodeSelect, matchWrap(activity, bottomDp = 10))

        content.addView(sectionCaption(activity, "游戏难度", isDark))
        val difficultySelect = GlassSelect(activity).apply {
            options = DIFFICULTY_LABELS
            selectedIndex = selectedDifficulty
            onOptionSelected = { idx, _ -> selectedDifficulty = idx }
        }
        content.addView(difficultySelect, matchWrap(activity, bottomDp = 12))

        // 6. Max Players Slider
        val playersHeader = sectionCaption(activity, "最大在线人数：$selectedMaxPlayers 人", isDark)
        content.addView(playersHeader)
        val playersSlider = GlassSlider(activity).apply {
            accentColor = CraftThemeColors.cyan(isDark)
            value = ((selectedMaxPlayers - 2).coerceAtLeast(0) / 98f).coerceIn(0f, 1f)
            onValueChanged = { r ->
                selectedMaxPlayers = (2 + (r * 98f).roundToInt()).coerceIn(2, 100)
                playersHeader.text = "最大在线人数：$selectedMaxPlayers 人"
            }
        }
        content.addView(playersSlider, matchWrap(activity, bottomDp = 6))

        // 7. View Distance Slider
        val viewDistHeader = sectionCaption(activity, "区块视距 (view-distance)：$selectedViewDist 区块（手机端建议 6~10）", isDark)
        content.addView(viewDistHeader)
        val viewDistSlider = GlassSlider(activity).apply {
            accentColor = CraftThemeColors.cyan(isDark)
            value = ((selectedViewDist - 4) / 12f).coerceIn(0f, 1f)
            onValueChanged = { r ->
                selectedViewDist = (4 + (r * 12f).roundToInt()).coerceIn(4, 16)
                viewDistHeader.text = "区块视距 (view-distance)：$selectedViewDist 区块（手机端建议 6~10）"
            }
        }
        content.addView(viewDistSlider, matchWrap(activity, bottomDp = 6))

        // 8. Simulation Distance Slider
        val simDistHeader = sectionCaption(activity, "模拟距离 (simulation-distance)：$selectedSimDist 区块", isDark)
        content.addView(simDistHeader)
        val simDistSlider = GlassSlider(activity).apply {
            accentColor = CraftThemeColors.cyan(isDark)
            value = ((selectedSimDist - 4) / 8f).coerceIn(0f, 1f)
            onValueChanged = { r ->
                selectedSimDist = (4 + (r * 8f).roundToInt()).coerceIn(4, 12)
                simDistHeader.text = "模拟距离 (simulation-distance)：$selectedSimDist 区块"
            }
        }
        content.addView(simDistSlider, matchWrap(activity, bottomDp = 8))

        // 9. Switches
        content.addView(
            makeSwitchRow(
                activity,
                title = "正版验证 (online-mode)",
                subtitle = "关闭后局域网离线玩家可直接加入",
                checked = onlineMode,
                isDark = isDark,
            ) { onlineMode = it }
        )
        content.addView(
            makeSwitchRow(
                activity,
                title = "允许玩家对战 (PvP)",
                subtitle = "开启后玩家间可互相造成伤害",
                checked = pvp,
                isDark = isDark,
            ) { pvp = it }
        )
        content.addView(
            makeSwitchRow(
                activity,
                title = "启用下界维度 (allow-nether)",
                subtitle = "关闭可显著降低低内存手机负载",
                checked = allowNether,
                isDark = isDark,
            ) { allowNether = it }
        )
        content.addView(
            makeSwitchRow(
                activity,
                title = "白名单模式 (white-list)",
                subtitle = "仅允许白名单内玩家进入服务器",
                checked = whiteList,
                isDark = isDark,
            ) { whiteList = it }
        )
        content.addView(
            makeSwitchRow(
                activity,
                title = "启用 IPv6 双栈监听",
                subtitle = "开启后同时监听 IPv6 ([::]) 与 IPv4，支持公网 IPv6 直连；关闭则仅监听 IPv4",
                checked = enableIpv6,
                isDark = isDark,
            ) { enableIpv6 = it }
        )
        content.addView(
            makeSwitchRow(
                activity,
                title = "异常退出自动重启",
                subtitle = "发生崩溃时自动重新拉起（内置防循环保护）",
                checked = autoRestart,
                isDark = isDark,
            ) { autoRestart = it }
        )

        // 10. Level Seed
        content.addView(sectionCaption(activity, "世界种子 (level-seed，留空则随机生成)", isDark))
        val seedInput = GlassInput(activity).apply {
            hint = "留空随机，或输入数字/文本种子"
            text = props.levelSeed
        }
        content.addView(seedInput, matchWrap(activity, bottomDp = 10))

        // 11. Runtime diagnostics accordion
        val infoAccordion = GlassAccordion(activity).apply {
            variant = GlassAccordionVariant.TILES
            expandedIndex = -1
            items = listOf(
                GlassAccordionItem(
                    title = "实例启动与目录信息",
                    body = buildString {
                        appendLine("加载器：${instance.loader.displayName} ${instance.loaderVersion}".trim())
                        appendLine("启动模式：${instance.launchMode.name}")
                        appendLine("目标文件：${instance.argsFilePath ?: instance.jarFileName}")
                        appendLine("网络监听：${if (enableIpv6) "IPv4 + IPv6 双栈 ([::])" else "仅 IPv4 (0.0.0.0)"}")
                        appendLine("所需 Java：${instance.requiredJreVersion().displayName}")
                        append("目录：${instance.directoryPath}")
                    },
                )
            )
        }
        content.addView(infoAccordion, matchWrap(activity, bottomDp = 4))

        GlassDialog.show(
            activity = activity,
            title = "服务端配置",
            description = "${instance.name} · ${instance.loader.displayName} ${instance.mcVersion}",
            confirmText = "保存配置",
            cancelText = "取消",
            customContent = scroll,
            onConfirm = {
                val parsedPort = portInput.text.trim().toIntOrNull()?.coerceIn(1024, 65535) ?: props.serverPort
                val newName = nameInput.text.trim().ifBlank { instance.name }
                val newMotd = motdInput.text.trim().ifBlank { props.motd }
                val newSeed = seedInput.text.trim()
                val updatedProps = ServerProperties(
                    motd = newMotd,
                    serverPort = parsedPort,
                    gamemode = GAMEMODE_VALUES.getOrElse(selectedGamemode) { "survival" },
                    difficulty = DIFFICULTY_VALUES.getOrElse(selectedDifficulty) { "normal" },
                    maxPlayers = selectedMaxPlayers,
                    onlineMode = onlineMode,
                    pvp = pvp,
                    viewDistance = selectedViewDist,
                    simulationDistance = selectedSimDist,
                    levelName = props.levelName,
                    levelSeed = newSeed,
                    allowNether = allowNether,
                    whiteList = whiteList,
                    spawnProtection = props.spawnProtection,
                    extraProperties = props.extraProperties,
                )

                app.appScope.launch {
                    val saveResult = runCatching {
                        app.serverRepo.writeServerProperties(instance, updatedProps)
                        app.serverRepo.updateInstance(instance.id) { cur ->
                            cur.copy(
                                name = newName,
                                minRamMb = minOf(cur.minRamMb, selectedMaxRam).coerceAtLeast(512),
                                maxRamMb = selectedMaxRam,
                                port = parsedPort,
                                autoRestart = autoRestart,
                                enableIpv6 = enableIpv6,
                            )
                        }
                    }
                    withContext(Dispatchers.Main) {
                        if (saveResult.isSuccess) {
                            val active = app.serverEngine.runtimeState.value
                            val runningNow = active.instanceId == instance.id && active.status.isActive
                            val suffix = if (runningNow) " · 重启服务端后生效" else ""
                            host.showToast(
                                "配置已保存",
                                "$newName（端口 $parsedPort，内存 ${formatRamMb(selectedMaxRam)}）$suffix",
                            )
                            onSaved()
                        } else {
                            host.showToast(
                                "保存配置失败",
                                saveResult.exceptionOrNull()?.message ?: "写入 server.properties 出错",
                                isError = true,
                            )
                        }
                    }
                }
            },
        )
    }

    fun showModsManagerDialog(
        activity: Activity,
        instance: ServerInstance,
        host: HostCallbacks,
        onChanged: () -> Unit = {},
    ) {
        val app = CraftGlassApp.instance
        val isDark = GlassConfig.isDark
        val isPluginServer = instance.loader.supportsPlugins && !instance.loader.supportsMods
        val itemWord = if (isPluginServer) "插件" else "模组"
        val dialogScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }

        val summaryRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val summaryLabel = makeGlassLabel(
            activity,
            text = "正在扫描 $itemWord…",
            sizeSp = 13f,
            bold = true,
            color = CraftThemeColors.textSecondary(isDark),
        )
        summaryRow.addView(
            summaryLabel,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )

        lateinit var reloadList: () -> Unit

        val importBtn = GlassButton(activity).apply {
            text = "导入 .jar"
            icon = GlassIconType.PLUS
            buttonSize = GlassButtonSize.XS
            tintColor = CraftThemeColors.emerald(isDark)
            tintMix = 0.28f
            pull = false
            onClick = {
                host.launchOpenDocument(
                    arrayOf("application/java-archive", "application/octet-stream", "*/*")
                ) { uri: Uri, fileName: String ->
                    dialogScope.launch {
                        val res = withContext(Dispatchers.IO) {
                            activity.contentResolver.openInputStream(uri)?.use { stream ->
                                app.serverRepo.importModFile(instance, stream, fileName)
                            } ?: Result.failure(IllegalStateException("无法读取所选文件"))
                        }
                        if (res.isSuccess) {
                            host.showToast("导入成功", "已添加 $fileName")
                            reloadList()
                            onChanged()
                        } else {
                            host.showToast(
                                "导入失败",
                                res.exceptionOrNull()?.message ?: "请确认选择的是 .jar 文件",
                                isError = true,
                            )
                        }
                    }
                }
            }
        }
        summaryRow.addView(importBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        root.addView(summaryRow, matchWrap(activity, bottomDp = 10))

        val listContainer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(2.dp(activity), 2.dp(activity), 2.dp(activity), 8.dp(activity))
        }
        val scroll = ScrollView(activity).apply {
            isVerticalScrollBarEnabled = false
            isNestedScrollingEnabled = true
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (activity.resources.displayMetrics.heightPixels * 0.44f).toInt(),
            )
            addView(listContainer)
        }
        root.addView(scroll)

        fun renderEntries(entries: List<InstalledModFile>) {
            listContainer.removeAllViews()
            val enabledCount = entries.count { it.enabled }
            summaryLabel.text = "共 ${entries.size} 个$itemWord（已启用 $enabledCount）"

            if (entries.isEmpty()) {
                val emptyTv = makeGlassLabel(
                    activity,
                    text = "暂未发现已安装的$itemWord\n点击右上角「导入 .jar」添加，或通过整合包自动部署。",
                    sizeSp = 13.5f,
                    color = CraftThemeColors.textMuted(isDark),
                ).apply {
                    gravity = Gravity.CENTER
                    setPadding(12.dp(activity), 36.dp(activity), 12.dp(activity), 36.dp(activity))
                }
                listContainer.addView(emptyTv, matchWrap(activity))
                return
            }

            entries.forEach { mod ->
                val row = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(10.dp(activity), 10.dp(activity), 8.dp(activity), 10.dp(activity))
                    background = GradientDrawable().apply {
                        cornerRadius = 14f.dpF(activity)
                        setColor(CraftThemeColors.chipSurface(isDark))
                        setStroke(1.dp(activity), CraftThemeColors.chipStroke(isDark))
                    }
                }
                val infoCol = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                }
                val nameTv = makeGlassLabel(
                    activity,
                    text = mod.displayName,
                    sizeSp = 13.5f,
                    bold = true,
                    color = if (mod.enabled) CraftThemeColors.textPrimary(isDark) else CraftThemeColors.textMuted(isDark),
                    maxLines = 2,
                )
                val metaTv = makeGlassLabel(
                    activity,
                    text = "${mod.folderName}/ · ${formatBytes(mod.sizeBytes)} · ${if (mod.enabled) "已启用" else "已禁用"}",
                    sizeSp = 11.5f,
                    color = CraftThemeColors.textMuted(isDark),
                    maxLines = 1,
                )
                infoCol.addView(nameTv)
                infoCol.addView(metaTv, matchWrap(activity, topDp = 3))
                row.addView(
                    infoCol,
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        rightMargin = 8.dp(activity)
                    },
                )

                val toggle = GlassSwitch(activity).apply {
                    checked = mod.enabled
                    activeColor = CraftThemeColors.emerald(isDark)
                    onCheckedChanged = { newEnabled ->
                        dialogScope.launch {
                            val result = app.serverRepo.setModEnabled(
                                instanceId = instance.id,
                                modFile = File(mod.absolutePath),
                                enabled = newEnabled,
                            )
                            if (result.isSuccess) {
                                reloadList()
                                onChanged()
                            } else {
                                host.showToast(
                                    "切换失败",
                                    result.exceptionOrNull()?.message ?: "无法重命名文件",
                                    isError = true,
                                )
                                reloadList()
                            }
                        }
                    }
                }
                row.addView(
                    toggle,
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply {
                        rightMargin = 2.dp(activity)
                    },
                )

                val delBtn = GlassButton(activity).apply {
                    text = ""
                    icon = GlassIconType.TRASH
                    buttonSize = GlassButtonSize.XS
                    customTextColor = CraftThemeColors.red(isDark)
                    pull = false
                    onClick = {
                        dialogScope.launch {
                            val ok = app.serverRepo.deleteModFile(instance.id, File(mod.absolutePath))
                            if (ok) {
                                host.showToast("已删除", mod.displayName)
                                reloadList()
                                onChanged()
                            } else {
                                host.showToast("删除失败", mod.displayName, isError = true)
                            }
                        }
                    }
                }
                row.addView(delBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))

                listContainer.addView(row, matchWrap(activity, bottomDp = 8))
            }
        }

        reloadList = {
            dialogScope.launch {
                val items = withContext(Dispatchers.IO) {
                    app.serverRepo.listModsAndPlugins(app.serverRepo.getServerDirectory(instance))
                }
                renderEntries(items)
            }
        }
        reloadList()

        GlassDialog.show(
            activity = activity,
            title = "${itemWord}管理",
            description = "${instance.name}（重启服务端后生效）",
            confirmText = "完成",
            cancelText = "关闭",
            customContent = root,
            onConfirm = { dialogScope.cancel() },
            onCancel = { dialogScope.cancel() },
        )
    }

    fun showBackupDialog(
        activity: Activity,
        instance: ServerInstance,
        host: HostCallbacks,
    ) {
        val app = CraftGlassApp.instance
        val isDark = GlassConfig.isDark
        var worldOnly = true
        val dialogScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }

        root.addView(
            makeSwitchRow(
                activity,
                title = "仅备份世界存档 (world)",
                subtitle = "开启后仅打包主世界/下界/末地，关闭则备份整个服务端目录",
                checked = worldOnly,
                isDark = isDark,
            ) { worldOnly = it }
        )

        val existingHeader = sectionCaption(activity, "已有备份档案（点击可分享）", isDark)
        root.addView(existingHeader, matchWrap(activity, topDp = 6, bottomDp = 6))

        val backupsContainer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(2.dp(activity), 2.dp(activity), 2.dp(activity), 6.dp(activity))
        }
        val scroll = ScrollView(activity).apply {
            isVerticalScrollBarEnabled = false
            isNestedScrollingEnabled = true
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                minOf(190.dp(activity), (activity.resources.displayMetrics.heightPixels * 0.25f).toInt()),
            )
            addView(backupsContainer)
        }
        root.addView(scroll)

        fun refreshBackups() {
            dialogScope.launch {
                val files = withContext(Dispatchers.IO) {
                    app.serverRepo.listBackups()
                }
                if (activity.isFinishing || activity.isDestroyed) return@launch
                backupsContainer.removeAllViews()
                if (files.isEmpty()) {
                    backupsContainer.addView(
                        makeGlassLabel(
                            activity,
                            text = "暂无历史备份，点击下方「导出 ZIP」立即创建。",
                            sizeSp = 12.5f,
                            color = CraftThemeColors.textMuted(isDark),
                        ).apply {
                            setPadding(4.dp(activity), 14.dp(activity), 4.dp(activity), 14.dp(activity))
                        }
                    )
                    return@launch
                }

                files.take(10).forEach { zipFile ->
                    val row = LinearLayout(activity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(10.dp(activity), 8.dp(activity), 8.dp(activity), 8.dp(activity))
                        background = GradientDrawable().apply {
                            cornerRadius = 12f.dpF(activity)
                            setColor(CraftThemeColors.chipSurface(isDark))
                        }
                    }
                    val textCol = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
                    textCol.addView(
                        makeGlassLabel(
                            activity,
                            text = zipFile.name,
                            sizeSp = 12.5f,
                            bold = true,
                            color = CraftThemeColors.textPrimary(isDark),
                            maxLines = 1,
                        )
                    )
                    textCol.addView(
                        makeGlassLabel(
                            activity,
                            text = formatBytes(zipFile.length()),
                            sizeSp = 11f,
                            color = CraftThemeColors.textMuted(isDark),
                        )
                    )
                    row.addView(
                        textCol,
                        LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                            rightMargin = 6.dp(activity)
                        },
                    )

                    val shareBtn = GlassButton(activity).apply {
                        text = "分享"
                        icon = GlassIconType.SHARE
                        buttonSize = GlassButtonSize.XS
                        pull = false
                        onClick = { shareBackupFile(activity, zipFile, host) }
                    }
                    row.addView(
                        shareBtn,
                        LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                        ).apply {
                            rightMargin = 4.dp(activity)
                        },
                    )

                    val delBtn = GlassButton(activity).apply {
                        text = ""
                        icon = GlassIconType.TRASH
                        buttonSize = GlassButtonSize.XS
                        customTextColor = CraftThemeColors.red(isDark)
                        pull = false
                        onClick = {
                            dialogScope.launch {
                                val deleted = withContext(Dispatchers.IO) {
                                    app.serverRepo.deleteBackup(zipFile)
                                }
                                if (deleted) {
                                    host.showToast("已删除备份", zipFile.name)
                                    refreshBackups()
                                }
                            }
                        }
                    }
                    row.addView(delBtn)
                    backupsContainer.addView(row, matchWrap(activity, bottomDp = 6))
                }
            }
        }
        refreshBackups()

        GlassDialog.show(
            activity = activity,
            title = "备份与导出 ZIP",
            description = "将「${instance.name}」打包为 ZIP 备份（保存在应用 backups 目录，支持一键分享）。",
            confirmText = "导出 ZIP",
            cancelText = "关闭",
            customContent = root,
            onConfirm = {
                dialogScope.cancel()
                host.showToast("正在打包备份", "${instance.name}（${if (worldOnly) "仅世界存档" else "完整服务端"}）…")
                app.appScope.launch {
                    val res = app.serverRepo.exportServerBackupZip(instance, worldOnly = worldOnly)
                    withContext(Dispatchers.Main) {
                        if (res.isSuccess) {
                            val zip = res.getOrThrow()
                            host.showToast(
                                "备份完成",
                                "${zip.name} (${formatBytes(zip.length())})",
                            )
                            shareBackupFile(activity, zip, host)
                        } else {
                            host.showToast(
                                "备份失败",
                                res.exceptionOrNull()?.message ?: "无法创建 ZIP 备份",
                                isError = true,
                            )
                        }
                    }
                }
            },
            onCancel = { dialogScope.cancel() },
        )
    }

    fun showDeleteServerDialog(
        activity: Activity,
        instance: ServerInstance,
        host: HostCallbacks,
        onDeleted: () -> Unit = {},
    ) {
        val app = CraftGlassApp.instance
        val isDark = GlassConfig.isDark
        var deleteFiles = true

        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        box.addView(
            makeSwitchRow(
                activity,
                title = "同时删除本地存档与服务端文件",
                subtitle = "删除后世界存档、模组与配置将无法恢复",
                checked = deleteFiles,
                isDark = isDark,
            ) { deleteFiles = it }
        )

        GlassDialog.show(
            activity = activity,
            title = "删除服务端？",
            description = "确定要移除「${instance.name}」（${instance.loader.displayName} ${instance.mcVersion}）吗？",
            confirmText = "确认删除",
            cancelText = "取消",
            customContent = box,
            onConfirm = {
                app.appScope.launch {
                    val active = app.serverEngine.runtimeState.value
                    if (active.instanceId == instance.id && active.status.isActive) {
                        app.serverEngine.stopServer(timeoutMs = 8_000L)
                    }
                    val ok = app.serverRepo.deleteInstance(instance.id, deleteFiles = deleteFiles)
                    withContext(Dispatchers.Main) {
                        if (ok) {
                            host.showToast("已删除服务端", instance.name)
                            onDeleted()
                        } else {
                            host.showToast("删除失败", "未找到对应服务端记录", isError = true)
                        }
                    }
                }
            },
        )
    }

    /**
     * Prompts the user when the required Android Bionic JRE is missing before launching a server.
     * Supports one-tap download (with live progress modal) or jumping to Settings tab for manual import.
     */
    fun showMissingJreDialog(
        activity: Activity,
        instance: ServerInstance,
        requiredJre: JreVersion,
        host: HostCallbacks,
        onJreReady: () -> Unit,
    ) {
        val app = CraftGlassApp.instance
        val isDark = GlassConfig.isDark
        val abi = app.jreManager.getPrimaryAbi()
        val mirrorText = if (app.settingsStore.current.useChinaMirror) "已开启国内镜像加速" else "直连 GitHub 官方源"

        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }

        val infoCard = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(12.dp(activity), 10.dp(activity), 12.dp(activity), 10.dp(activity))
            background = GradientDrawable().apply {
                cornerRadius = 14f.dpF(activity)
                setColor(CraftThemeColors.chipSurface(isDark))
                setStroke(1.dp(activity), CraftThemeColors.chipStroke(isDark))
            }
            addView(
                makeGlassLabel(
                    activity,
                    text = "需要运行环境：${requiredJre.displayName}",
                    sizeSp = 13.5f,
                    bold = true,
                    color = CraftThemeColors.amber(isDark),
                )
            )
            addView(
                makeGlassLabel(
                    activity,
                    text = "设备架构：$abi · $mirrorText\n下载包体积约 38~48 MB，安装完成后将自动启动服务端。",
                    sizeSp = 12.5f,
                    color = CraftThemeColors.textSecondary(isDark),
                ),
                matchWrap(activity, topDp = 4),
            )
        }
        box.addView(infoCard, matchWrap(activity, bottomDp = 10))

        val settingsJumpBtn = GlassButton(activity).apply {
            text = "前往「设置」手动导入 JRE 压缩包"
            icon = GlassIconType.SLIDERS
            buttonSize = GlassButtonSize.SM
            pull = false
        }
        box.addView(settingsJumpBtn, matchWrap(activity))

        var dismissPrompt: (() -> Unit)? = null
        settingsJumpBtn.onClick = {
            dismissPrompt?.invoke()
            host.switchTab(3)
        }

        dismissPrompt = GlassDialog.show(
            activity = activity,
            title = "缺少 ${requiredJre.displayName}",
            description = "「${instance.name}」(MC ${instance.mcVersion}) 需要 ${requiredJre.displayName} 才能运行。",
            confirmText = "一键下载并启动",
            cancelText = "取消",
            customContent = box,
            onConfirm = {
                showJreInstallProgressDialog(activity, requiredJre, host, onJreReady)
            },
        )
    }

    private fun showJreInstallProgressDialog(
        activity: Activity,
        requiredJre: JreVersion,
        host: HostCallbacks,
        onJreReady: () -> Unit,
    ) {
        val app = CraftGlassApp.instance
        val isDark = GlassConfig.isDark
        val progressScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(2.dp(activity), 4.dp(activity), 2.dp(activity), 4.dp(activity))
        }
        val stageTv = makeGlassLabel(
            activity,
            text = "正在解析 ${requiredJre.displayName} 下载地址…",
            sizeSp = 13.5f,
            bold = true,
            color = CraftThemeColors.textPrimary(isDark),
        )
        val detailTv = makeGlassLabel(
            activity,
            text = "请保持网络连接，支持国内镜像自动回退",
            sizeSp = 12f,
            color = CraftThemeColors.textMuted(isDark),
        )

        // Clean vector progress bar
        val track = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            background = GradientDrawable().apply {
                cornerRadius = 999f.dpF(activity)
                setColor(CraftThemeColors.chipSurface(isDark))
            }
            setPadding(2.dp(activity), 2.dp(activity), 2.dp(activity), 2.dp(activity))
        }
        val fillView = View(activity).apply {
            background = GradientDrawable().apply {
                cornerRadius = 999f.dpF(activity)
                setColor(CraftThemeColors.emerald(isDark))
            }
        }
        val fillLp = LinearLayout.LayoutParams(0, 8.dp(activity), 0.05f)
        val remainLp = LinearLayout.LayoutParams(0, 8.dp(activity), 0.95f)
        track.addView(fillView, fillLp)
        track.addView(View(activity), remainLp)

        box.addView(stageTv)
        box.addView(track, matchWrap(activity, topDp = 12, bottomDp = 8))
        box.addView(detailTv)

        var collectorJob: Job? = null
        var cancelledByUser = false
        var dialogDismissed = false

        val dismissDialog = GlassDialog.show(
            activity = activity,
            title = "正在安装 ${requiredJre.displayName}",
            description = "安装完成后将自动启动服务端",
            confirmText = "后台继续",
            cancelText = "前往设置",
            customContent = box,
            onConfirm = {
                dialogDismissed = true
                collectorJob?.cancel()
                progressScope.cancel()
            },
            onCancel = {
                cancelledByUser = true
                dialogDismissed = true
                collectorJob?.cancel()
                progressScope.cancel()
                host.switchTab(3)
            },
        )

        collectorJob = progressScope.launch {
            app.jreManager.downloadProgress.collectLatest { p ->
                if (p == null || p.version != requiredJre) return@collectLatest
                val pct = (p.progress.coerceIn(0.03f, 1f) * 100f).roundToInt()
                fillLp.weight = p.progress.coerceIn(0.03f, 1f)
                remainLp.weight = (1f - fillLp.weight).coerceAtLeast(0.001f)
                track.requestLayout()

                stageTv.text = when (p.stage) {
                    JreDownloadStage.RESOLVING -> "正在选择最快节点 ($pct%)"
                    JreDownloadStage.DOWNLOADING -> "正在下载运行环境 ($pct%)"
                    JreDownloadStage.EXTRACTING -> "正在解压文件 ($pct%)"
                    JreDownloadStage.VERIFYING -> "正在校验可执行权限 ($pct%)"
                    JreDownloadStage.READY -> "安装校验完成！"
                    JreDownloadStage.FAILED -> "安装失败"
                    JreDownloadStage.IDLE -> "准备中…"
                }
                detailTv.text = p.error ?: p.message.ifBlank {
                    if (p.totalBytes > 0) "${formatBytes(p.bytesDownloaded)} / ${formatBytes(p.totalBytes)}" else ""
                }
            }
        }

        val settings = app.settingsStore.current
        app.appScope.launch {
            val res = app.jreManager.installJre(
                version = requiredJre,
                useMirror = settings.useChinaMirror,
                customMirrorUrl = settings.customMirrorUrl,
            )
            withContext(Dispatchers.Main) {
                collectorJob.cancel()
                progressScope.cancel()
                val activityAlive = !activity.isFinishing && !activity.isDestroyed
                if (!dialogDismissed && activityAlive) {
                    dialogDismissed = true
                    dismissDialog()
                }
                if (!activityAlive) return@withContext

                if (res.isSuccess) {
                    if (cancelledByUser) {
                        host.showToast("${requiredJre.displayName} 已安装完成", "可随时回到服务端列表启动实例")
                    } else {
                        host.showToast("${requiredJre.displayName} 已就绪", "正在自动启动服务端…")
                        onJreReady()
                    }
                } else {
                    host.showToast(
                        "${requiredJre.displayName} 安装失败",
                        res.exceptionOrNull()?.message ?: "请检查网络或在设置中本地导入",
                        isError = true,
                    )
                }
            }
        }
    }

    /**
     * Quick local `.mrpack` / `.zip` / `.jar` import flow accessible right from Servers empty state.
     */
    fun showQuickLocalImportDialog(
        activity: Activity,
        uri: Uri,
        fileName: String,
        host: HostCallbacks,
        onImported: (ServerInstance) -> Unit = {},
    ) {
        val app = CraftGlassApp.instance
        val isDark = GlassConfig.isDark
        val settings = app.settingsStore.current
        val defaultName = fileName.substringBeforeLast('.').ifBlank { "本地服务端" }
        var maxRam = settings.defaultMaxRamMb.coerceIn(512, getRecommendedMaxRamMb(activity) * 2)
        var autoEula = settings.autoAcceptEula

        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        box.addView(sectionCaption(activity, "已选文件：$fileName", isDark))

        val nameInput = GlassInput(activity).apply {
            hint = "服务端名称"
            text = defaultName
        }
        box.addView(nameInput, matchWrap(activity, topDp = 6, bottomDp = 8))

        val mcInput = GlassInput(activity).apply {
            hint = "MC 版本提示（如 1.21.1 / 1.20.1）"
            text = "1.21.1"
        }
        box.addView(mcInput, matchWrap(activity, bottomDp = 8))

        val sliderMax = maxOf(2048, ((getDeviceTotalRamMb(activity) * 0.6f) / 128f).toInt() * 128).coerceAtMost(8192)
        val ramLabel = sectionCaption(activity, "最大内存：${formatRamMb(maxRam)}", isDark)
        box.addView(ramLabel)
        val ramSlider = GlassSlider(activity).apply {
            accentColor = CraftThemeColors.emerald(isDark)
            value = ((maxRam - 512).toFloat() / (sliderMax - 512).coerceAtLeast(128)).coerceIn(0f, 1f)
            onValueChanged = { r ->
                maxRam = (512 + ((r * (sliderMax - 512)) / 128f).roundToInt() * 128).coerceIn(512, sliderMax)
                ramLabel.text = "最大内存：${formatRamMb(maxRam)}"
            }
        }
        box.addView(ramSlider, matchWrap(activity, bottomDp = 6))

        box.addView(
            makeSwitchRow(
                activity,
                title = "自动同意 Minecraft EULA",
                subtitle = "导入完成后自动写入 eula=true",
                checked = autoEula,
                isDark = isDark,
            ) { autoEula = it }
        )

        GlassDialog.show(
            activity = activity,
            title = "导入本地服务端/整合包",
            description = "支持 .mrpack 整合包、服务端 .zip 压缩包或独立 .jar 核心。",
            confirmText = "开始导入",
            cancelText = "取消",
            customContent = box,
            onConfirm = {
                val chosenName = nameInput.text.trim().ifBlank { defaultName }
                val mcHint = mcInput.text.trim().ifBlank { "1.21.1" }
                host.showToast("正在导入", "正在解析并部署 $fileName …")
                app.appScope.launch {
                    val res = try {
                        activity.contentResolver.openInputStream(uri)?.use { stream ->
                            app.modpackInstaller.importLocalPackage(
                                inputStream = stream,
                                fileName = fileName,
                                serverName = chosenName,
                                mcVersionHint = mcHint,
                                maxRamMb = maxRam,
                                autoAcceptEula = autoEula,
                                useMirror = settings.useChinaMirror,
                                runInstallerHook = app.createInstallerHook(autoInstallMissingJre = true),
                            )
                        } ?: Result.failure(IllegalStateException("无法读取所选本地文件"))
                    } catch (t: Throwable) {
                        Result.failure(t)
                    }

                    if (res.isSuccess) {
                        val saved = app.serverRepo.saveInstance(res.getOrThrow())
                        withContext(Dispatchers.Main) {
                            host.showToast("导入完成", "「${saved.name}」已添加到服务端列表")
                            onImported(saved)
                        }
                    } else {
                        withContext(Dispatchers.Main) {
                            host.showToast(
                                "导入失败",
                                res.exceptionOrNull()?.message ?: "无法解析该文件",
                                isError = true,
                            )
                        }
                    }
                }
            },
        )
    }

    private fun shareBackupFile(activity: Activity, zipFile: File, host: HostCallbacks) {
        runCatching {
            val uri = FileProvider.getUriForFile(
                activity,
                "${activity.packageName}.fileprovider",
                zipFile,
            )
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "application/zip"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, zipFile.name)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            activity.startActivity(Intent.createChooser(intent, "分享或导出服务端备份"))
        }.onFailure { err ->
            host.showToast("无法调起分享", err.message ?: zipFile.absolutePath, isError = true)
        }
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
        heightDp: Int = -2,
        topDp: Int = 0,
        bottomDp: Int = 0,
    ): LinearLayout.LayoutParams {
        val h = if (heightDp == -2) LinearLayout.LayoutParams.WRAP_CONTENT else heightDp.dp(activity)
        return LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, h).apply {
            topMargin = topDp.dp(activity)
            bottomMargin = bottomDp.dp(activity)
        }
    }
}
