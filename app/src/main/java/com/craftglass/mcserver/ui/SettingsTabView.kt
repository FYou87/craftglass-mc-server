package com.craftglass.mcserver.ui

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.PowerManager
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.craftglass.mcserver.BuildConfig
import com.craftglass.mcserver.CraftGlassApp
import com.craftglass.mcserver.model.AppSettings
import com.craftglass.mcserver.model.BackdropStyle
import com.craftglass.mcserver.model.GlassStyle
import com.craftglass.mcserver.model.JreDownloadProgress
import com.craftglass.mcserver.model.JreDownloadStage
import com.craftglass.mcserver.model.JreRuntimeInfo
import com.craftglass.mcserver.model.JreVersion
import com.craftglass.mcserver.model.TunnelBinaryInfo
import com.craftglass.mcserver.model.TunnelBinaryProgress
import com.craftglass.mcserver.model.TunnelDownloadStage
import com.craftglass.mcserver.model.TunnelProfile
import com.craftglass.mcserver.model.TunnelRuntimeState
import com.craftglass.mcserver.model.TunnelStatus
import com.craftglass.mcserver.model.UpdateCheckState
import com.craftglass.mcserver.runtime.NetworkUtils
import com.craftglass.mcserver.runtime.TunnelBinarySpec
import com.craftglass.mcserver.runtime.TunnelManager
import dev.liquidglass.components.GlassButton
import dev.liquidglass.components.GlassButtonSize
import dev.liquidglass.components.GlassCard
import dev.liquidglass.components.GlassDialog
import dev.liquidglass.components.GlassInput
import dev.liquidglass.components.GlassSlider
import dev.liquidglass.components.GlassSwitch
import dev.liquidglass.components.GlassTabs
import dev.liquidglass.core.GlassConfig
import dev.liquidglass.core.GlassIconType
import dev.liquidglass.core.GlassMaterial
import dev.liquidglass.core.glassHapticClick
import dev.liquidglass.core.withAlpha
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Tab 3 — 外观设置、Android Bionic Java 运行环境 (JRE 17 / JRE 21)、下载镜像与开服默认参数.
 */
class SettingsTabView(
    context: Context,
    private val host: HostCallbacks,
) : FrameLayout(context), ThemeableTab {

    private val app = CraftGlassApp.instance
    private var viewScope: CoroutineScope? = null
    private var currentDark = GlassConfig.isDark
    private var suppressSyncCallbacks = false
    private var lastSyncedMinRamMb = -1
    private var lastSyncedMaxRamMb = -1

    private val totalDeviceRamMb = getDeviceTotalRamMb(context)
    private val recommendedRamMb = getRecommendedMaxRamMb(context)
    private val maxRamSliderMb = (totalDeviceRamMb * 0.65f).toInt().coerceIn(2048, 8192).let {
        ((it / 256) * 256).coerceAtLeast(2048)
    }
    private val minRamLowerBound = 256
    private val minRamUpperBound = minOf(4096, maxRamSliderMb)
    private val maxRamLowerBound = 512

    // Lists of themed text/divider references for zero-rebuild in-place applyTheme()
    private val primaryLabels = mutableListOf<TextView>()
    private val secondaryLabels = mutableListOf<TextView>()
    private val mutedLabels = mutableListOf<TextView>()
    private val dividers = mutableListOf<View>()

    // Section 1: Appearance & Liquid Glass
    private lateinit var themeSwitch: GlassSwitch
    private lateinit var themeQuickButton: GlassButton
    private lateinit var glassStyleTabs: GlassTabs
    private lateinit var backdropStyleTabs: GlassTabs

    // Section 2: Java Runtimes (JRE 17 & JRE 21)
    private lateinit var abiBadge: TextView
    private val jreCards = LinkedHashMap<JreVersion, JreSlotViews>()
    private var latestRuntimes: Map<JreVersion, JreRuntimeInfo> = emptyMap()
    private var latestJreProgress: JreDownloadProgress? = null

    // Section 2.5: Public Internet Access (IPv6 + Multi-Provider Tunneling)
    private lateinit var addTunnelBtn: GlassButton
    private lateinit var netPanelBox: LinearLayout
    private lateinit var lanIpv4Pill: TextView
    private lateinit var publicIpv6Pill: TextView
    private lateinit var ipv6HintLabel: TextView
    private lateinit var refreshNetBtn: GlassButton
    private val tunnelBinarySlots = LinkedHashMap<String, TunnelBinarySlotViews>()
    private lateinit var tunnelProfilesContainer: LinearLayout
    private lateinit var tunnelEmptyContainer: LinearLayout
    private lateinit var addFirstTunnelBtn: GlassButton
    private val renderedTunnelCards = mutableListOf<TunnelProfileCardViews>()
    private var cachedLanIpv4: String? = null
    private var cachedPublicIpv6: String? = null
    private var latestTunnelBinaries: Map<String, TunnelBinaryInfo> = emptyMap()
    private var latestTunnelDownload: TunnelBinaryProgress? = null
    private var latestTunnelProfiles: List<TunnelProfile> = emptyList()
    private var latestTunnelRuntime: TunnelRuntimeState = TunnelRuntimeState.IDLE

    // Section 3: Mirror & Server Defaults
    private lateinit var mirrorSwitch: GlassSwitch
    private lateinit var customMirrorInput: GlassInput
    private lateinit var saveMirrorBtn: GlassButton
    private lateinit var minRamValueLabel: TextView
    private lateinit var minRamSlider: GlassSlider
    private lateinit var maxRamValueLabel: TextView
    private lateinit var maxRamSlider: GlassSlider
    private lateinit var autoEulaSwitch: GlassSwitch

    // Section 4: Battery optimization keep-alive
    private lateinit var batteryStatusBadge: TextView
    private lateinit var batteryActionBtn: GlassButton

    // Section 5: App updates & GitHub repository
    private lateinit var updateStatusBadge: TextView
    private lateinit var updateDetailLabel: TextView
    private lateinit var autoCheckUpdateSwitch: GlassSwitch
    private lateinit var checkUpdateBtn: GlassButton
    private lateinit var githubRepoBtn: GlassButton
    private var latestUpdateCheckState: UpdateCheckState = UpdateCheckState.Idle

    private val glassStylesOrder = listOf(
        GlassStyle.HYBRID,
        GlassStyle.LIQUID,
        GlassStyle.CLEAR,
        GlassStyle.FROSTED,
    )
    private val backdropStylesOrder = listOf(
        BackdropStyle.AURORA,
        BackdropStyle.GRID,
    )

    init {
        clipChildren = false
        clipToPadding = false

        val scroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            clipToPadding = false
            clipChildren = true
            setPadding(14.dp(context), 10.dp(context), 14.dp(context), 112.dp(context))
        }

        val col = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
        }

        // Page header
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(6.dp(context), 0, 6.dp(context), 12.dp(context))
        }
        header.addView(primaryLabel("设置与运行环境", 23f, bold = true))
        header.addView(
            secondaryLabel("液态玻璃渲染层级：${GlassConfig.tierLabel}", 12.5f).apply {
                setPadding(0, 3.dp(context), 0, 0)
            },
        )
        col.addView(header)

        // Section 1: 外观与液态玻璃
        col.addView(buildAppearanceCard())

        // Section 2: Java 运行时环境 (JRE 17 & JRE 21)
        col.addView(buildJavaRuntimesCard())

        // Section 2.5: 公网联机与内网穿透 (Public IPv6 + FRP / NPS / Custom Providers)
        col.addView(buildPublicTunnelCard())

        // Section 3: 下载加速与开服默认参数
        col.addView(buildMirrorAndDefaultsCard())

        // Section 4: 后台防杀保活
        col.addView(buildKeepAliveCard())

        // Section 5: 应用更新与开源仓库
        col.addView(buildUpdateAndAboutCard())

        // Footer
        col.addView(buildFooterSection())

        scroll.addView(col, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        addView(scroll, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        syncSettingsUi(app.settingsStore.current)
        refreshBatteryStatusBadge()
        latestTunnelBinaries = app.tunnelManager.binaries.value
        latestTunnelDownload = app.tunnelManager.downloadProgress.value
        latestTunnelProfiles = app.tunnelManager.profiles.value
        latestTunnelRuntime = app.tunnelManager.runtimeState.value
        renderNetworkEndpoints()
        renderTunnelBinarySlots()
        renderTunnelProfiles()
        renderUpdateState(app.updateManager.checkState.value)
        applyTheme(currentDark)
    }

    private fun buildAppearanceCard(): GlassCard {
        val card = makeSectionCard()
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
        }

        box.addView(sectionHeading("外观与液态玻璃", "丝滑径向波纹主题切换与实时玻璃材质调节"))

        // Theme switch row
        val themeRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 8.dp(context), 0, 6.dp(context))
        }
        val themeTextCol = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        themeTextCol.addView(primaryLabel("深色主题", 15f, bold = true))
        themeTextCol.addView(secondaryLabel("切换明暗主题时触发液态波纹过渡", 12f).apply {
            setPadding(0, 2.dp(context), 0, 0)
        })
        themeRow.addView(themeTextCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        themeSwitch = GlassSwitch(context).apply {
            activeColor = CraftThemeColors.cyan(currentDark)
            onCheckedChanged = { dark ->
                if (!suppressSyncCallbacks) {
                    host.setTheme(dark, this)
                }
            }
        }
        themeRow.addView(themeSwitch)
        box.addView(themeRow)

        themeQuickButton = GlassButton(context).apply {
            text = if (currentDark) "立即切换到浅色模式" else "立即切换到深色模式"
            icon = if (currentDark) GlassIconType.SUN else GlassIconType.MOON
            buttonSize = GlassButtonSize.SM
            shadowInsetDp = 4f
            pull = false
            onClick = { host.toggleTheme(this) }
        }
        box.addView(
            themeQuickButton,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = 10.dp(context)
            },
        )

        box.addView(makeDivider())

        // Glass style tabs
        box.addView(secondaryLabel("玻璃材质（实时全局生效）", 12.5f, bold = true).apply {
            setPadding(2.dp(context), 8.dp(context), 0, 2.dp(context))
        })
        glassStyleTabs = GlassTabs(context).apply {
            options = glassStylesOrder.map { it.displayNameCn() }
            onSelectionChanged = { idx, _ ->
                if (!suppressSyncCallbacks) {
                    val style = glassStylesOrder.getOrElse(idx) { GlassStyle.HYBRID }
                    host.setGlassStyle(style, this)
                }
            }
        }
        box.addView(
            glassStyleTabs,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT),
        )

        // Backdrop style tabs
        box.addView(secondaryLabel("背景氛围风格", 12.5f, bold = true).apply {
            setPadding(2.dp(context), 6.dp(context), 0, 2.dp(context))
        })
        backdropStyleTabs = GlassTabs(context).apply {
            options = backdropStylesOrder.map { it.displayNameCn() }
            onSelectionChanged = { idx, _ ->
                if (!suppressSyncCallbacks) {
                    val style = backdropStylesOrder.getOrElse(idx) { BackdropStyle.AURORA }
                    host.setBackdropStyle(style)
                }
            }
        }
        box.addView(
            backdropStyleTabs,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT),
        )

        card.addView(box)
        return card
    }

    private fun buildJavaRuntimesCard(): GlassCard {
        val card = makeSectionCard()
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
        }

        val headerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleCol = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        titleCol.addView(primaryLabel("Java 运行时环境", 17f, bold = true))
        titleCol.addView(secondaryLabel("原生 Android Bionic OpenJDK（免 Root 直接执行）", 12f).apply {
            setPadding(0, 2.dp(context), 0, 0)
        })
        headerRow.addView(titleCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            rightMargin = 8.dp(context)
        })

        abiBadge = makePillTag(
            context = context,
            text = "ABI: ${app.jreManager.getPrimaryAbi()}",
            accentColor = CraftThemeColors.purple(currentDark),
            isDark = currentDark,
        )
        headerRow.addView(abiBadge)
        box.addView(headerRow)

        box.addView(
            mutedLabel("• Java 17 适用于 MC 1.17 – 1.20.4；Java 21 适用于 MC 1.20.5 – 1.21.x 及 26.x。", 11.5f).apply {
                setPadding(0, 8.dp(context), 0, 12.dp(context))
            },
        )

        val jre17Views = buildJreSlot(
            version = JreVersion.JAVA_17,
            title = "Java 17 (LTS)",
            mcRangeHint = "适用于 Minecraft ≤ 1.20.4",
        )
        jreCards[JreVersion.JAVA_17] = jre17Views
        box.addView(
            jre17Views.container,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = 10.dp(context)
            },
        )

        val jre21Views = buildJreSlot(
            version = JreVersion.JAVA_21,
            title = "Java 21 (LTS)",
            mcRangeHint = "适用于 Minecraft ≥ 1.20.5 / 26.x",
        )
        jreCards[JreVersion.JAVA_21] = jre21Views
        box.addView(
            jre21Views.container,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT),
        )

        card.addView(box)
        return card
    }

    private fun buildJreSlot(
        version: JreVersion,
        title: String,
        mcRangeHint: String,
    ): JreSlotViews {
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(16.dp(context), 14.dp(context), 16.dp(context), 14.dp(context))
            clipChildren = false
            clipToPadding = false
        }

        val topRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleCol = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        val titleView = primaryLabel(title, 15f, bold = true)
        val rangeView = secondaryLabel(mcRangeHint, 12f).apply { setPadding(0, 2.dp(context), 0, 0) }
        titleCol.addView(titleView)
        titleCol.addView(rangeView)
        topRow.addView(titleCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            rightMargin = 8.dp(context)
        })

        val statusPill = makePillTag(context, "未安装", CraftThemeColors.textMuted(currentDark), currentDark)
        topRow.addView(statusPill)
        container.addView(topRow)

        val infoLabel = mutedLabel("尚未安装，可一键在线下载或导入本地 JRE 压缩包。", 11.5f).apply {
            setLineSpacing(2f.dpF(context), 1f)
            setPadding(0, 6.dp(context), 0, 8.dp(context))
        }
        container.addView(infoLabel)

        // Live download/extract progress sub-box
        val progressBox = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(0, 0, 0, 8.dp(context))
        }
        val progressText = secondaryLabel("", 12f)
        val progressTrack = FrameLayout(context).apply {
            background = GradientDrawable().apply {
                cornerRadius = 999f.dpF(context)
                setColor(withAlpha(if (currentDark) Color.WHITE else Color.BLACK, 0.12f))
            }
        }
        val progressFill = View(context).apply {
            background = GradientDrawable().apply {
                cornerRadius = 999f.dpF(context)
                setColor(CraftThemeColors.cyan(currentDark))
            }
        }
        progressTrack.addView(progressFill, LayoutParams(0, LayoutParams.MATCH_PARENT))
        progressBox.addView(progressText)
        progressBox.addView(
            progressTrack,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 7.dp(context)).apply {
                topMargin = 5.dp(context)
            },
        )
        container.addView(progressBox)

        // Action row 1: One-tap download + Local import
        val row1 = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val installBtn = GlassButton(context).apply {
            text = "一键下载安装"
            buttonSize = GlassButtonSize.SM
            material = GlassMaterial.TINTED
            tintColor = CraftThemeColors.emerald(currentDark)
            tintMix = 0.82f
            shadowInsetDp = 4f
            pull = false
            onClick = { startJreInstall(version) }
        }
        val importBtn = GlassButton(context).apply {
            text = "本地导入"
            buttonSize = GlassButtonSize.SM
            shadowInsetDp = 4f
            pull = false
            onClick = { startJreLocalImport(version) }
        }
        row1.addView(installBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.15f).apply {
            rightMargin = 6.dp(context)
        })
        row1.addView(importBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.85f))
        container.addView(row1)

        // Action row 2 (visible when installed): Verify + Uninstall
        val row2 = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            setPadding(0, 4.dp(context), 0, 0)
        }
        val verifyBtn = GlassButton(context).apply {
            text = "验证 Java"
            buttonSize = GlassButtonSize.XS
            shadowInsetDp = 4f
            pull = false
            onClick = { verifyJre(version) }
        }
        val uninstallBtn = GlassButton(context).apply {
            text = "卸载"
            buttonSize = GlassButtonSize.XS
            material = GlassMaterial.TINTED
            tintColor = CraftThemeColors.red(currentDark)
            tintMix = 0.72f
            shadowInsetDp = 4f
            pull = false
            onClick = { confirmUninstallJre(version) }
        }
        row2.addView(verifyBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            rightMargin = 6.dp(context)
        })
        row2.addView(uninstallBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.65f))
        container.addView(row2)

        return JreSlotViews(
            version = version,
            container = container,
            statusPill = statusPill,
            infoLabel = infoLabel,
            progressBox = progressBox,
            progressText = progressText,
            progressTrack = progressTrack,
            progressFill = progressFill,
            installBtn = installBtn,
            importBtn = importBtn,
            installedActionsRow = row2,
            verifyBtn = verifyBtn,
            uninstallBtn = uninstallBtn,
        )
    }

    private fun buildPublicTunnelCard(): GlassCard {
        val card = makeSectionCard()
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
        }

        // Header row + "+ 添加服务商" button
        val headerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleCol = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        titleCol.addView(primaryLabel("公网联机与内网穿透", 17f, bold = true))
        titleCol.addView(
            secondaryLabel("IPv6 公网直连 · FRP / NPS / 自定义穿透服务商", 12f).apply {
                setPadding(0, 2.dp(context), 0, 0)
            },
        )
        headerRow.addView(titleCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            rightMargin = 8.dp(context)
        })

        addTunnelBtn = GlassButton(context).apply {
            text = "+ 添加服务商"
            buttonSize = GlassButtonSize.XS
            material = GlassMaterial.TINTED
            tintColor = CraftThemeColors.emerald(currentDark)
            tintMix = 0.84f
            shadowInsetDp = 4f
            pull = false
            onClick = { host.openTunnelProfileDialog(null) }
        }
        headerRow.addView(addTunnelBtn)
        box.addView(headerRow)

        // Network endpoints mini-panel (LAN IPv4 + Public IPv6 + Refresh)
        netPanelBox = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(14.dp(context), 12.dp(context), 14.dp(context), 12.dp(context))
            clipChildren = false
            clipToPadding = false
        }
        val netTopRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        netTopRow.addView(
            primaryLabel("当前网络地址", 13.5f, bold = true),
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )
        refreshNetBtn = GlassButton(context).apply {
            text = "刷新"
            buttonSize = GlassButtonSize.XS
            shadowInsetDp = 3f
            pull = false
            onClick = { refreshNetworkAddressesAsync(notifyUser = true) }
        }
        netTopRow.addView(refreshNetBtn)
        netPanelBox.addView(netTopRow)

        val pillsRow = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 6.dp(context), 0, 0)
        }
        lanIpv4Pill = makePillTag(context, "局域网 IPv4：检测中…", CraftThemeColors.cyan(currentDark), currentDark).apply {
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            isClickable = true
            isFocusable = true
            setOnClickListener {
                glassHapticClick()
                val ip = cachedLanIpv4
                if (ip.isNullOrBlank()) {
                    host.showToast("暂未检测到局域网 IPv4", "请确认已连接 Wi-Fi 或开启热点")
                } else {
                    val port = app.serverEngine.runtimeState.value.port
                    host.copyToClipboard("局域网 IPv4 地址", NetworkUtils.formatHostPort(ip, port))
                }
            }
        }
        pillsRow.addView(
            lanIpv4Pill,
            LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = 6.dp(context)
            },
        )

        publicIpv6Pill = makePillTag(context, "公网 IPv6：--", CraftThemeColors.emerald(currentDark), currentDark).apply {
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            isClickable = true
            isFocusable = true
            visibility = View.GONE
            setOnClickListener {
                glassHapticClick()
                val ip6 = cachedPublicIpv6
                if (!ip6.isNullOrBlank()) {
                    val port = app.serverEngine.runtimeState.value.port
                    host.copyToClipboard("公网 IPv6 直连地址", NetworkUtils.formatHostPort(ip6, port))
                }
            }
        }
        pillsRow.addView(publicIpv6Pill, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))

        ipv6HintLabel = mutedLabel("未检测到公网 IPv6，可使用下方内网穿透", 11.5f).apply {
            setPadding(2.dp(context), 2.dp(context), 0, 0)
        }
        pillsRow.addView(ipv6HintLabel)
        netPanelBox.addView(pillsRow)

        box.addView(
            netPanelBox,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = 10.dp(context)
                bottomMargin = 10.dp(context)
            },
        )

        // Built-in client binaries (frpc & npc)
        box.addView(
            secondaryLabel("内置穿透客户端程序（自动匹配 ${app.tunnelManager.getPrimaryAbi()}）", 12f, bold = true).apply {
                setPadding(2.dp(context), 0, 0, 6.dp(context))
            },
        )

        val frpcSlot = buildTunnelBinarySlot(
            binaryKey = TunnelBinarySpec.BINARY_FRPC,
            title = "FRP 客户端 (frpc)",
            subtitle = "适用于标准 FRP / SakuraFrp / OpenFrp 等",
        )
        tunnelBinarySlots[TunnelBinarySpec.BINARY_FRPC] = frpcSlot
        box.addView(
            frpcSlot.container,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = 8.dp(context)
            },
        )

        val npcSlot = buildTunnelBinarySlot(
            binaryKey = TunnelBinarySpec.BINARY_NPC,
            title = "NPS 客户端 (npc)",
            subtitle = "适用于自建 NPS 服务端（vkey 密钥连接）",
        )
        tunnelBinarySlots[TunnelBinarySpec.BINARY_NPC] = npcSlot
        box.addView(
            npcSlot.container,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = 10.dp(context)
            },
        )

        box.addView(makeDivider())

        box.addView(
            secondaryLabel("已保存的穿透服务商配置", 12.5f, bold = true).apply {
                setPadding(2.dp(context), 6.dp(context), 0, 6.dp(context))
            },
        )

        // Empty state guide
        tunnelEmptyContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(8.dp(context), 10.dp(context), 8.dp(context), 6.dp(context))
        }
        tunnelEmptyContainer.addView(
            mutedLabel(
                "暂未添加内网穿透配置\n点击右上角「+ 添加服务商」即可填入自建 FRP / NPS、SakuraFrp、OpenFrp 或任意自定义穿透服务商配置。",
                12f,
            ).apply {
                gravity = Gravity.CENTER
                setLineSpacing(3f.dpF(context), 1f)
                setPadding(0, 0, 0, 10.dp(context))
            },
        )
        addFirstTunnelBtn = GlassButton(context).apply {
            text = "+ 添加第一个穿透配置"
            buttonSize = GlassButtonSize.SM
            material = GlassMaterial.TINTED
            tintColor = CraftThemeColors.emerald(currentDark)
            tintMix = 0.82f
            shadowInsetDp = 4f
            pull = false
            onClick = { host.openTunnelProfileDialog(null) }
        }
        tunnelEmptyContainer.addView(addFirstTunnelBtn)
        box.addView(tunnelEmptyContainer)

        // Dynamic saved tunnel profiles container
        tunnelProfilesContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
            visibility = View.GONE
        }
        box.addView(
            tunnelProfilesContainer,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT),
        )

        card.addView(box)
        return card
    }

    private fun buildTunnelBinarySlot(
        binaryKey: String,
        title: String,
        subtitle: String,
    ): TunnelBinarySlotViews {
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(14.dp(context), 11.dp(context), 14.dp(context), 10.dp(context))
            clipChildren = false
            clipToPadding = false
        }

        val topRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val textCol = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        textCol.addView(primaryLabel(title, 14f, bold = true))
        val infoLabel = mutedLabel(subtitle, 11.5f).apply {
            setPadding(0, 2.dp(context), 0, 0)
        }
        textCol.addView(infoLabel)
        topRow.addView(textCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            rightMargin = 8.dp(context)
        })

        val statusPill = makePillTag(context, "未安装", CraftThemeColors.textMuted(currentDark), currentDark)
        topRow.addView(statusPill)
        container.addView(topRow)

        val progressBox = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(0, 6.dp(context), 0, 2.dp(context))
        }
        val progressText = secondaryLabel("", 11.5f)
        val progressTrack = FrameLayout(context).apply {
            background = GradientDrawable().apply {
                cornerRadius = 999f.dpF(context)
                setColor(withAlpha(if (currentDark) Color.WHITE else Color.BLACK, 0.12f))
            }
        }
        val progressFill = View(context).apply {
            background = GradientDrawable().apply {
                cornerRadius = 999f.dpF(context)
                setColor(CraftThemeColors.cyan(currentDark))
            }
        }
        progressTrack.addView(progressFill, LayoutParams(0, LayoutParams.MATCH_PARENT))
        progressBox.addView(progressText)
        progressBox.addView(
            progressTrack,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 6.dp(context)).apply {
                topMargin = 4.dp(context)
            },
        )
        container.addView(progressBox)

        val btnRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 8.dp(context), 0, 0)
        }
        val downloadBtn = GlassButton(context).apply {
            text = "下载"
            buttonSize = GlassButtonSize.XS
            material = GlassMaterial.TINTED
            tintColor = CraftThemeColors.cyan(currentDark)
            tintMix = 0.80f
            shadowInsetDp = 4f
            pull = false
            onClick = { downloadBuiltInTunnelBinary(binaryKey) }
        }
        val importBtn = GlassButton(context).apply {
            text = "本地导入"
            buttonSize = GlassButtonSize.XS
            shadowInsetDp = 4f
            pull = false
            onClick = { importBuiltInTunnelBinary(binaryKey) }
        }
        btnRow.addView(downloadBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            rightMargin = 6.dp(context)
        })
        btnRow.addView(importBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        container.addView(btnRow)

        return TunnelBinarySlotViews(
            binaryKey = binaryKey,
            defaultSubtitle = subtitle,
            container = container,
            statusPill = statusPill,
            infoLabel = infoLabel,
            progressBox = progressBox,
            progressText = progressText,
            progressTrack = progressTrack,
            progressFill = progressFill,
            downloadBtn = downloadBtn,
            importBtn = importBtn,
        )
    }

    private fun buildMirrorAndDefaultsCard(): GlassCard {
        val card = makeSectionCard()
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
        }

        box.addView(sectionHeading("下载加速与开服默认参数", "网络镜像加速与新建服务端默认配置"))

        // China mirror switch
        val mirrorRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 8.dp(context), 0, 4.dp(context))
        }
        val mirrorTextCol = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        mirrorTextCol.addView(primaryLabel("国内镜像加速", 15f, bold = true))
        mirrorTextCol.addView(
            secondaryLabel("优先使用 MCIM / BMCLAPI / GitHub 代理，失败自动回退官方源", 12f).apply {
                setPadding(0, 2.dp(context), 0, 0)
            },
        )
        mirrorRow.addView(mirrorTextCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        mirrorSwitch = GlassSwitch(context).apply {
            activeColor = CraftThemeColors.emerald(currentDark)
            onCheckedChanged = { enabled ->
                if (!suppressSyncCallbacks) {
                    app.settingsStore.setUseChinaMirror(enabled)
                    host.showToast(if (enabled) "已开启国内镜像加速" else "已切换为官方直连源")
                }
            }
        }
        mirrorRow.addView(mirrorSwitch)
        box.addView(mirrorRow)

        // Custom mirror prefix
        box.addView(secondaryLabel("自定义 GitHub / 下载镜像前缀（可选）", 12f, bold = true).apply {
            setPadding(2.dp(context), 6.dp(context), 0, 2.dp(context))
        })
        val mirrorInputRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
            clipToPadding = false
        }
        customMirrorInput = GlassInput(context).apply {
            hint = "如 https://gh-proxy.com"
        }
        saveMirrorBtn = GlassButton(context).apply {
            text = "保存"
            buttonSize = GlassButtonSize.MD
            shadowInsetDp = 4f
            pull = false
            onClick = {
                val url = customMirrorInput.text.trim()
                if (url.isNotEmpty() && !url.startsWith("http://") && !url.startsWith("https://")) {
                    host.showToast("镜像地址格式无效", "请以 https:// 或 http:// 开头，或留空使用内置镜像", isError = true)
                } else {
                    app.settingsStore.setCustomMirrorUrl(url)
                    host.showToast("已保存镜像设置", if (url.isEmpty()) "已恢复默认内置镜像列表" else url)
                }
            }
        }
        mirrorInputRow.addView(customMirrorInput, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            rightMargin = 4.dp(context)
        })
        mirrorInputRow.addView(saveMirrorBtn)
        box.addView(mirrorInputRow)

        box.addView(makeDivider())

        // RAM defaults
        box.addView(
            mutedLabel(
                "本机总内存 ${formatRamMb(totalDeviceRamMb)} · 推荐默认最大内存 ${formatRamMb(recommendedRamMb)}",
                12f,
            ).apply { setPadding(2.dp(context), 8.dp(context), 0, 6.dp(context)) },
        )

        // Min RAM slider
        val minRamRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        minRamRow.addView(
            primaryLabel("默认最小内存 (-Xms)", 14f, bold = true),
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )
        minRamValueLabel = makeGlassLabel(context, "512 MB", 13.5f, bold = true, color = CraftThemeColors.cyan(currentDark))
        minRamRow.addView(minRamValueLabel)
        box.addView(minRamRow)

        minRamSlider = GlassSlider(context).apply {
            accentColor = CraftThemeColors.cyan(currentDark)
            onValueChanged = { f ->
                if (!suppressSyncCallbacks) {
                    val raw = minRamLowerBound + ((minRamUpperBound - minRamLowerBound) * f).toInt()
                    val stepped = (((raw + 64) / 128) * 128).coerceIn(minRamLowerBound, minRamUpperBound)
                    val curMax = app.settingsStore.current.defaultMaxRamMb.coerceAtLeast(stepped)
                    lastSyncedMinRamMb = stepped
                    minRamValueLabel.text = formatRamMb(stepped)
                    maxRamValueLabel.text = formatRamMb(curMax)
                    app.settingsStore.setDefaultRam(stepped, curMax)
                }
            }
        }
        box.addView(minRamSlider, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        // Max RAM slider
        val maxRamRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 4.dp(context), 0, 0)
        }
        maxRamRow.addView(
            primaryLabel("默认最大内存 (-Xmx)", 14f, bold = true),
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )
        maxRamValueLabel = makeGlassLabel(context, "1.5 GB", 13.5f, bold = true, color = CraftThemeColors.emerald(currentDark))
        maxRamRow.addView(maxRamValueLabel)
        box.addView(maxRamRow)

        maxRamSlider = GlassSlider(context).apply {
            accentColor = CraftThemeColors.emerald(currentDark)
            onValueChanged = { f ->
                if (!suppressSyncCallbacks) {
                    val raw = maxRamLowerBound + ((maxRamSliderMb - maxRamLowerBound) * f).toInt()
                    val stepped = (((raw + 128) / 256) * 256).coerceIn(maxRamLowerBound, maxRamSliderMb)
                    val curMin = app.settingsStore.current.defaultMinRamMb.coerceAtMost(stepped)
                    lastSyncedMaxRamMb = stepped
                    minRamValueLabel.text = formatRamMb(curMin)
                    maxRamValueLabel.text = formatRamMb(stepped)
                    app.settingsStore.setDefaultRam(curMin, stepped)
                }
            }
        }
        box.addView(maxRamSlider, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        box.addView(makeDivider())

        // Auto-accept EULA switch
        val eulaRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 6.dp(context), 0, 0)
        }
        val eulaCol = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        eulaCol.addView(primaryLabel("自动同意 Minecraft EULA", 15f, bold = true))
        eulaCol.addView(secondaryLabel("部署整合包与启动服务端时自动写入 eula=true", 12f).apply {
            setPadding(0, 2.dp(context), 0, 0)
        })
        eulaRow.addView(eulaCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        autoEulaSwitch = GlassSwitch(context).apply {
            activeColor = CraftThemeColors.emerald(currentDark)
            onCheckedChanged = { enabled ->
                if (!suppressSyncCallbacks) {
                    app.settingsStore.setAutoAcceptEula(enabled)
                }
            }
        }
        eulaRow.addView(autoEulaSwitch)
        box.addView(eulaRow)

        card.addView(box)
        return card
    }

    private fun buildKeepAliveCard(): GlassCard {
        val card = makeSectionCard()
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
        }

        val topRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val col = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        col.addView(primaryLabel("后台防杀与保活", 17f, bold = true))
        col.addView(secondaryLabel("保持熄屏后局域网联机不断线", 12f).apply {
            setPadding(0, 2.dp(context), 0, 0)
        })
        topRow.addView(col, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            rightMargin = 8.dp(context)
        })

        batteryStatusBadge = makePillTag(context, "待优化", CraftThemeColors.amber(currentDark), currentDark)
        topRow.addView(batteryStatusBadge)
        box.addView(topRow)

        box.addView(
            secondaryLabel(
                "Android 系统在锁屏或切换后台时可能会冻结 Java 服务端进程。建议将 CraftGlass 加入电池优化白名单，并在多任务卡片中锁定本应用。",
                12.5f,
            ).apply {
                setLineSpacing(2.5f.dpF(context), 1f)
                setPadding(0, 8.dp(context), 0, 12.dp(context))
            },
        )

        batteryActionBtn = GlassButton(context).apply {
            text = "关闭电池优化 / 保活设置"
            buttonSize = GlassButtonSize.SM
            icon = GlassIconType.SPARKLE
            material = GlassMaterial.TINTED
            tintColor = CraftThemeColors.cyan(currentDark)
            tintMix = 0.80f
            shadowInsetDp = 4f
            pull = false
            onClick = { host.requestBatteryOptimizationExemption() }
        }
        box.addView(batteryActionBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        card.addView(box)
        return card
    }

    private fun buildUpdateAndAboutCard(): GlassCard {
        val card = makeSectionCard()
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
        }

        val topRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleCol = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        titleCol.addView(primaryLabel("应用更新与开源仓库", 17f, bold = true))
        titleCol.addView(
            secondaryLabel(
                "当前版本 v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) · ${BuildConfig.GITHUB_OWNER}/${BuildConfig.GITHUB_REPO}",
                12f,
            ).apply {
                setPadding(0, 2.dp(context), 0, 0)
            },
        )
        topRow.addView(titleCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            rightMargin = 8.dp(context)
        })

        updateStatusBadge = makePillTag(context, "待检查", CraftThemeColors.textMuted(currentDark), currentDark)
        topRow.addView(updateStatusBadge)
        box.addView(topRow)

        updateDetailLabel = mutedLabel("从 GitHub Releases 检查更新，下载安装包支持国内镜像加速。", 12f).apply {
            setLineSpacing(2f.dpF(context), 1f)
            setPadding(0, 8.dp(context), 0, 6.dp(context))
        }
        box.addView(updateDetailLabel)

        val autoRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 4.dp(context), 0, 8.dp(context))
        }
        val autoCol = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        autoCol.addView(primaryLabel("启动时自动检查更新", 15f, bold = true))
        autoCol.addView(secondaryLabel("静默检查 GitHub 最新版本并提醒升级", 12f).apply {
            setPadding(0, 2.dp(context), 0, 0)
        })
        autoRow.addView(autoCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        autoCheckUpdateSwitch = GlassSwitch(context).apply {
            activeColor = CraftThemeColors.emerald(currentDark)
            onCheckedChanged = { enabled ->
                if (!suppressSyncCallbacks) {
                    app.settingsStore.setAutoCheckUpdates(enabled)
                }
            }
        }
        autoRow.addView(autoCheckUpdateSwitch)
        box.addView(autoRow)

        val btnRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
            clipToPadding = false
        }
        checkUpdateBtn = GlassButton(context).apply {
            text = "检查更新"
            buttonSize = GlassButtonSize.SM
            material = GlassMaterial.TINTED
            tintColor = CraftThemeColors.cyan(currentDark)
            tintMix = 0.82f
            shadowInsetDp = 4f
            pull = false
            onClick = {
                val state = latestUpdateCheckState
                if (state is UpdateCheckState.UpdateAvailable) {
                    host.openUpdateDialog(state.info)
                } else {
                    host.checkForAppUpdates(manual = true)
                }
            }
        }
        githubRepoBtn = GlassButton(context).apply {
            text = "GitHub 仓库"
            buttonSize = GlassButtonSize.SM
            shadowInsetDp = 4f
            pull = false
            onClick = { host.openUrlInBrowser(BuildConfig.GITHUB_REPO_URL) }
        }
        btnRow.addView(checkUpdateBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.15f).apply {
            rightMargin = 6.dp(context)
        })
        btnRow.addView(githubRepoBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.85f))
        box.addView(btnRow)

        card.addView(box)
        return card
    }

    private fun buildFooterSection(): LinearLayout {
        val footer = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(6.dp(context), 4.dp(context), 6.dp(context), 8.dp(context))
        }
        footer.addView(
            mutedLabel("CraftGlass MC Server v${BuildConfig.VERSION_NAME}", 12f),
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )
        val resetBtn = GlassButton(context).apply {
            text = "恢复默认设置"
            buttonSize = GlassButtonSize.XS
            shadowInsetDp = 3f
            pull = false
            onClick = {
                GlassDialog.show(
                    activity = host.requireActivity(),
                    title = "恢复默认设置？",
                    description = "将重置镜像、内存默认值与主题偏好（不会删除已安装的 Java 运行环境或服务端存档）。",
                    confirmText = "恢复默认",
                    cancelText = "取消",
                    onConfirm = {
                        val defaults = app.settingsStore.resetToDefaults()
                        host.setBackdropStyle(defaults.backdropStyle)
                        host.setGlassStyle(defaults.glassStyle, this)
                        host.setTheme(defaults.darkTheme, this)
                        host.showToast("已恢复默认设置")
                    },
                )
            }
        }
        footer.addView(resetBtn)
        return footer
    }

    private fun makeSectionCard(): GlassCard = GlassCard(context).apply {
        clearExplicitSurface()
        cornerRadiusDp = 26f
        setPadding(22.dp(context), 20.dp(context), 22.dp(context), 20.dp(context))
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { bottomMargin = 14.dp(context) }
    }

    private fun sectionHeading(title: String, subtitle: String): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(0, 0, 0, 4.dp(context))
        addView(primaryLabel(title, 17f, bold = true))
        addView(secondaryLabel(subtitle, 12f).apply { setPadding(0, 2.dp(context), 0, 0) })
    }

    private fun makeDivider(): View = View(context).apply {
        setBackgroundColor(CraftThemeColors.divider(currentDark))
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 1.dp(context)).apply {
            topMargin = 4.dp(context)
            bottomMargin = 4.dp(context)
        }
        dividers.add(this)
    }

    private fun primaryLabel(text: String, sizeSp: Float, bold: Boolean = false): TextView =
        makeGlassLabel(context, text, sizeSp, bold, CraftThemeColors.textPrimary(currentDark)).also {
            primaryLabels.add(it)
        }

    private fun secondaryLabel(text: String, sizeSp: Float, bold: Boolean = false): TextView =
        makeGlassLabel(context, text, sizeSp, bold, CraftThemeColors.textSecondary(currentDark)).also {
            secondaryLabels.add(it)
        }

    private fun mutedLabel(text: String, sizeSp: Float, bold: Boolean = false): TextView =
        makeGlassLabel(context, text, sizeSp, bold, CraftThemeColors.textMuted(currentDark)).also {
            mutedLabels.add(it)
        }

    private fun startJreInstall(version: JreVersion) {
        val settings = app.settingsStore.current
        host.showToast("开始下载 ${version.displayName}", "正在连接镜像下载 Android Bionic JRE…")
        app.appScope.launch {
            val res = app.jreManager.installJre(
                version = version,
                useMirror = settings.useChinaMirror,
                customMirrorUrl = settings.customMirrorUrl,
            )
            viewScope?.launch {
                res.onSuccess {
                    host.showToast("${version.displayName} 安装完成", "已通过 java -version 可执行性校验")
                }.onFailure { err ->
                    host.showToast("${version.displayName} 安装失败", err.message ?: "请检查网络或尝试本地导入", isError = true)
                }
            }
        }
    }

    private fun startJreLocalImport(version: JreVersion) {
        host.launchOpenDocument(
            arrayOf(
                "application/x-xz",
                "application/gzip",
                "application/x-gzip",
                "application/zip",
                "application/octet-stream",
                "*/*",
            ),
        ) { uri, fileName ->
            host.showToast("正在导入 ${version.displayName}", fileName)
            app.appScope.launch {
                val res = app.jreManager.importLocalJre(version, uri)
                viewScope?.launch {
                    res.onSuccess {
                        host.showToast("${version.displayName} 导入成功", "已通过二进制校验并准备就绪")
                    }.onFailure { err ->
                        host.showToast("JRE 本地导入失败", err.message ?: "请确认压缩包包含有效 bin/java", isError = true)
                    }
                }
            }
        }
    }

    private fun verifyJre(version: JreVersion) {
        host.showToast("正在验证 ${version.displayName}…")
        viewScope?.launch {
            val res = app.jreManager.verifyJavaBinary(version)
            res.onSuccess { output ->
                val firstLine = output.lineSequence().firstOrNull().orEmpty().ifBlank { "执行正常" }
                host.showToast("${version.displayName} 验证通过", firstLine)
            }.onFailure { err ->
                host.showToast("${version.displayName} 验证失败", err.message ?: "二进制无法执行", isError = true)
            }
        }
    }

    private fun confirmUninstallJre(version: JreVersion) {
        GlassDialog.show(
            activity = host.requireActivity(),
            title = "卸载 ${version.displayName}？",
            description = "将删除本地 ${version.displayName} 运行环境文件以释放存储空间，后续可随时重新下载或导入。",
            confirmText = "卸载",
            cancelText = "取消",
            onConfirm = {
                app.appScope.launch {
                    app.jreManager.uninstallJre(version)
                    viewScope?.launch {
                        host.showToast("已卸载 ${version.displayName}")
                    }
                }
            },
        )
    }

    private fun syncSettingsUi(settings: AppSettings) {
        suppressSyncCallbacks = true
        try {
            if (themeSwitch.checked != settings.darkTheme) {
                themeSwitch.setCheckedImmediate(settings.darkTheme)
            }
            themeQuickButton.text = if (settings.darkTheme) "立即切换到浅色模式" else "立即切换到深色模式"
            themeQuickButton.icon = if (settings.darkTheme) GlassIconType.SUN else GlassIconType.MOON

            val styleIdx = glassStylesOrder.indexOf(settings.glassStyle).coerceAtLeast(0)
            if (glassStyleTabs.selectedIndex != styleIdx) {
                glassStyleTabs.select(styleIdx, notify = false)
            }
            val bgIdx = backdropStylesOrder.indexOf(settings.backdropStyle).coerceAtLeast(0)
            if (backdropStyleTabs.selectedIndex != bgIdx) {
                backdropStyleTabs.select(bgIdx, notify = false)
            }

            if (mirrorSwitch.checked != settings.useChinaMirror) {
                mirrorSwitch.setCheckedImmediate(settings.useChinaMirror)
            }
            if (customMirrorInput.text != settings.customMirrorUrl && !customMirrorInput.editText.hasFocus()) {
                customMirrorInput.text = settings.customMirrorUrl
            }

            minRamValueLabel.text = formatRamMb(settings.defaultMinRamMb)
            maxRamValueLabel.text = formatRamMb(settings.defaultMaxRamMb)
            if (lastSyncedMinRamMb != settings.defaultMinRamMb) {
                lastSyncedMinRamMb = settings.defaultMinRamMb
                val minNorm = ((settings.defaultMinRamMb - minRamLowerBound).toFloat() /
                    (minRamUpperBound - minRamLowerBound).coerceAtLeast(128)).coerceIn(0f, 1f)
                minRamSlider.value = minNorm
            }
            if (lastSyncedMaxRamMb != settings.defaultMaxRamMb) {
                lastSyncedMaxRamMb = settings.defaultMaxRamMb
                val maxNorm = ((settings.defaultMaxRamMb - maxRamLowerBound).toFloat() /
                    (maxRamSliderMb - maxRamLowerBound).coerceAtLeast(256)).coerceIn(0f, 1f)
                maxRamSlider.value = maxNorm
            }

            if (autoEulaSwitch.checked != settings.autoAcceptEula) {
                autoEulaSwitch.setCheckedImmediate(settings.autoAcceptEula)
            }
            if (autoCheckUpdateSwitch.checked != settings.autoCheckUpdates) {
                autoCheckUpdateSwitch.setCheckedImmediate(settings.autoCheckUpdates)
            }
        } finally {
            suppressSyncCallbacks = false
        }
    }

    private fun renderJreSlots() {
        val activeProgress = latestJreProgress
        val isAnyBusy = activeProgress != null && (
            activeProgress.stage == JreDownloadStage.RESOLVING ||
                activeProgress.stage == JreDownloadStage.DOWNLOADING ||
                activeProgress.stage == JreDownloadStage.EXTRACTING ||
                activeProgress.stage == JreDownloadStage.VERIFYING
            )

        jreCards.forEach { (version, views) ->
            val info = latestRuntimes[version]
            val installed = info?.installed == true
            val slotProgress = activeProgress?.takeIf { it.version == version }
            val slotBusy = slotProgress != null && (
                slotProgress.stage == JreDownloadStage.RESOLVING ||
                    slotProgress.stage == JreDownloadStage.DOWNLOADING ||
                    slotProgress.stage == JreDownloadStage.EXTRACTING ||
                    slotProgress.stage == JreDownloadStage.VERIFYING
                )

            // Status pill
            val (badgeText, badgeColor) = when {
                slotProgress?.stage == JreDownloadStage.RESOLVING -> "解析中" to CraftThemeColors.cyan(currentDark)
                slotProgress?.stage == JreDownloadStage.DOWNLOADING -> "下载中" to CraftThemeColors.cyan(currentDark)
                slotProgress?.stage == JreDownloadStage.EXTRACTING -> "解压中" to CraftThemeColors.amber(currentDark)
                slotProgress?.stage == JreDownloadStage.VERIFYING -> "校验中" to CraftThemeColors.purple(currentDark)
                slotProgress?.stage == JreDownloadStage.FAILED && !installed -> "安装失败" to CraftThemeColors.red(currentDark)
                installed -> "已安装" to CraftThemeColors.emerald(currentDark)
                else -> "未安装" to CraftThemeColors.textMuted(currentDark)
            }
            views.statusPill.text = badgeText
            updatePillTag(views.statusPill, badgeColor, currentDark)

            // Info line
            views.infoLabel.text = if (installed && info != null) {
                val verLine = info.versionOutput?.lineSequence()?.firstOrNull()?.take(72)
                buildString {
                    append("占用空间：${formatBytes(info.diskSizeBytes)} · 架构：${info.abi.ifBlank { app.jreManager.getPrimaryAbi() }}")
                    if (!verLine.isNullOrBlank()) {
                        append("\n版本：$verLine")
                    }
                }
            } else {
                "尚未安装，点击下方按钮一键在线下载（支持国内镜像）或导入本地 .tar.xz / .zip 包。"
            }

            // Progress bar area
            if (slotProgress != null && slotProgress.stage != JreDownloadStage.IDLE && slotProgress.stage != JreDownloadStage.READY) {
                views.progressBox.visibility = View.VISIBLE
                val pct = (slotProgress.progress.coerceIn(0f, 1f) * 100).toInt()
                views.progressText.text = if (slotProgress.stage == JreDownloadStage.FAILED) {
                    "失败：${slotProgress.error ?: slotProgress.message}"
                } else {
                    "${slotProgress.message} ($pct%)"
                }
                views.progressText.setTextColor(
                    if (slotProgress.stage == JreDownloadStage.FAILED) {
                        CraftThemeColors.red(currentDark)
                    } else {
                        CraftThemeColors.textSecondary(currentDark)
                    },
                )
                val fillDrawable = views.progressFill.background as? GradientDrawable
                fillDrawable?.setColor(
                    if (slotProgress.stage == JreDownloadStage.FAILED) {
                        CraftThemeColors.red(currentDark)
                    } else {
                        CraftThemeColors.cyan(currentDark)
                    },
                )
                val ratio = slotProgress.progress.coerceIn(0f, 1f)
                val updateW = {
                    val tw = views.progressTrack.width
                    if (tw > 0) {
                        val lp = views.progressFill.layoutParams
                        val targetW = (tw * ratio).toInt().coerceAtLeast(if (ratio > 0.01f) 6.dp(context) else 0)
                        if (lp.width != targetW) {
                            lp.width = targetW
                            views.progressFill.layoutParams = lp
                        }
                    }
                }
                if (views.progressTrack.width > 0) updateW() else views.progressTrack.post { updateW() }
            } else {
                views.progressBox.visibility = View.GONE
            }

            // Buttons state
            views.installBtn.text = when {
                slotBusy -> "安装中…"
                installed -> "重新安装"
                else -> "一键下载安装"
            }
            views.installBtn.isEnabled = !isAnyBusy
            views.importBtn.isEnabled = !isAnyBusy
            views.installedActionsRow.visibility = if (installed) View.VISIBLE else View.GONE
            views.verifyBtn.isEnabled = !isAnyBusy
            views.uninstallBtn.isEnabled = !isAnyBusy
        }
    }

    private fun renderUpdateState(state: UpdateCheckState) {
        latestUpdateCheckState = state
        when (state) {
            is UpdateCheckState.Idle -> {
                updateStatusBadge.text = "待检查"
                updatePillTag(updateStatusBadge, CraftThemeColors.textMuted(currentDark), currentDark)
                updateDetailLabel.text = "从 GitHub Releases 检查更新，下载安装包支持国内镜像加速。"
                checkUpdateBtn.text = "检查更新"
                checkUpdateBtn.tintColor = CraftThemeColors.cyan(currentDark)
                checkUpdateBtn.isEnabled = true
            }

            is UpdateCheckState.Checking -> {
                updateStatusBadge.text = "检查中…"
                updatePillTag(updateStatusBadge, CraftThemeColors.cyan(currentDark), currentDark)
                updateDetailLabel.text = "正在连接 GitHub Releases 获取最新版本信息…"
                checkUpdateBtn.text = "检查中…"
                checkUpdateBtn.tintColor = CraftThemeColors.cyan(currentDark)
                checkUpdateBtn.isEnabled = false
            }

            is UpdateCheckState.UpToDate -> {
                updateStatusBadge.text = "已是最新"
                updatePillTag(updateStatusBadge, CraftThemeColors.emerald(currentDark), currentDark)
                val latestHint = state.latestTag?.takeIf { it.isNotBlank() }?.let { "（云端最新：$it）" } ?: "（仓库暂未发布更新包）"
                updateDetailLabel.text = "当前 v${state.currentVersion} 已是最新版本 $latestHint"
                checkUpdateBtn.text = "检查更新"
                checkUpdateBtn.tintColor = CraftThemeColors.cyan(currentDark)
                checkUpdateBtn.isEnabled = true
            }

            is UpdateCheckState.UpdateAvailable -> {
                val tag = state.info.tagName.ifBlank { "v${state.info.versionName}" }
                updateStatusBadge.text = "有新版本 $tag"
                updatePillTag(updateStatusBadge, CraftThemeColors.emerald(currentDark), currentDark)
                val sizeHint = if (state.info.apkSizeBytes > 0L) " · ${formatBytes(state.info.apkSizeBytes)}" else ""
                updateDetailLabel.text = "发现新版本 $tag$sizeHint，点击下方按钮查看更新日志并一键下载安装。"
                checkUpdateBtn.text = "立即更新 $tag"
                checkUpdateBtn.tintColor = CraftThemeColors.emerald(currentDark)
                checkUpdateBtn.isEnabled = true
            }

            is UpdateCheckState.Error -> {
                updateStatusBadge.text = "检查失败"
                updatePillTag(updateStatusBadge, CraftThemeColors.red(currentDark), currentDark)
                updateDetailLabel.text = "检查更新失败：${state.message}"
                checkUpdateBtn.text = "重试检查"
                checkUpdateBtn.tintColor = CraftThemeColors.amber(currentDark)
                checkUpdateBtn.isEnabled = true
            }
        }
    }

    private fun refreshNetworkAddressesAsync(notifyUser: Boolean = false) {
        viewScope?.launch {
            val (lanIp, pubIp6) = withContext(Dispatchers.IO) {
                NetworkUtils.getActiveLanIpv4Address() to NetworkUtils.getActivePublicIpv6Address()
            }
            cachedLanIpv4 = lanIp
            cachedPublicIpv6 = pubIp6
            renderNetworkEndpoints()
            if (notifyUser) {
                val summary = if (!pubIp6.isNullOrBlank()) {
                    "已检测到公网 IPv6 直连地址"
                } else {
                    "局域网 IPv4：${lanIp ?: "未连接"}"
                }
                host.showToast("已刷新网络地址", summary)
            }
        }
    }

    private fun renderNetworkEndpoints() {
        val port = app.serverEngine.runtimeState.value.port
        val lanIp = cachedLanIpv4
        lanIpv4Pill.text = if (!lanIp.isNullOrBlank()) {
            "⧉ 局域网 IPv4：${NetworkUtils.formatHostPort(lanIp, port)}"
        } else {
            "局域网 IPv4：未检测到 Wi-Fi / 热点"
        }
        updatePillTag(lanIpv4Pill, CraftThemeColors.cyan(currentDark), currentDark)

        val ip6 = cachedPublicIpv6
        if (!ip6.isNullOrBlank()) {
            publicIpv6Pill.text = "⧉ 公网 IPv6：${NetworkUtils.formatHostPort(ip6, port)}"
            updatePillTag(publicIpv6Pill, CraftThemeColors.emerald(currentDark), currentDark)
            publicIpv6Pill.visibility = View.VISIBLE
            ipv6HintLabel.visibility = View.GONE
        } else {
            publicIpv6Pill.visibility = View.GONE
            ipv6HintLabel.visibility = View.VISIBLE
        }
    }

    private fun downloadBuiltInTunnelBinary(binaryKey: String) {
        val settings = app.settingsStore.current
        host.showToast("开始下载 $binaryKey", "正在连接镜像下载适配当前架构的客户端…")
        app.appScope.launch {
            val res = app.tunnelManager.installBuiltInBinary(
                binaryKey = binaryKey,
                useMirror = settings.useChinaMirror,
                customMirrorUrl = settings.customMirrorUrl,
            )
            viewScope?.launch {
                res.onSuccess {
                    host.showToast("$binaryKey 安装完成", "现在可以直接启动对应类型的内网穿透")
                }.onFailure { err ->
                    host.showToast("$binaryKey 下载失败", err.message ?: "请检查网络或尝试本地导入", isError = true)
                }
            }
        }
    }

    private fun importBuiltInTunnelBinary(binaryKey: String) {
        host.launchOpenDocument(
            arrayOf(
                "application/gzip",
                "application/x-gzip",
                "application/x-xz",
                "application/zip",
                "application/octet-stream",
                "*/*",
            ),
        ) { uri, fileName ->
            host.showToast("正在导入 $binaryKey", fileName)
            app.appScope.launch {
                val res = runCatching {
                    val stream = context.contentResolver.openInputStream(uri)
                        ?: throw IllegalStateException("无法读取所选文件：$fileName")
                    stream.use { input ->
                        app.tunnelManager.importLocalBinary(
                            binaryKeyOrProfileId = binaryKey,
                            isCustomProfile = false,
                            inputStream = input,
                            fileName = fileName,
                        ).getOrThrow()
                    }
                }
                viewScope?.launch {
                    res.onSuccess {
                        host.showToast("$binaryKey 导入成功", "已设置可执行权限并准备就绪")
                    }.onFailure { err ->
                        host.showToast("$binaryKey 导入失败", err.message ?: "请确认所选为有效的可执行程序或压缩包", isError = true)
                    }
                }
            }
        }
    }

    private fun startOrStopTunnelProfile(profile: TunnelProfile) {
        val runtime = latestTunnelRuntime
        val isThisActive = runtime.profileId == profile.id && runtime.status.isActive
        if (isThisActive) {
            app.appScope.launch {
                app.tunnelManager.stopTunnel()
                viewScope?.launch {
                    host.showToast("已停止内网穿透", profile.name)
                }
            }
            return
        }

        val settings = app.settingsStore.current
        val mcPort = app.serverEngine.runtimeState.value.port
        host.showToast("正在启动穿透：${profile.name}", "若客户端未安装将自动下载")
        app.appScope.launch {
            val res = app.tunnelManager.startTunnel(
                profile = profile,
                activeMcPort = mcPort,
                useMirror = settings.useChinaMirror,
                customMirrorUrl = settings.customMirrorUrl,
            )
            viewScope?.launch {
                res.onFailure { err ->
                    host.showToast("穿透启动失败", err.message ?: "请检查参数配置与客户端程序", isError = true)
                }
            }
        }
    }

    private fun confirmDeleteTunnelProfile(profile: TunnelProfile) {
        GlassDialog.show(
            activity = host.requireActivity(),
            title = "删除穿透配置「${profile.name}」？",
            description = "删除后将停止该隧道并移除其配置记录（不会删除内置 frpc/npc 程序）。",
            confirmText = "删除",
            cancelText = "取消",
            onConfirm = {
                app.appScope.launch {
                    app.tunnelManager.deleteProfile(profile.id)
                    viewScope?.launch {
                        host.showToast("已删除穿透配置", profile.name)
                    }
                }
            },
        )
    }

    private fun renderTunnelBinarySlots() {
        val activeDl = latestTunnelDownload
        val isAnyBusy = activeDl != null && (
            activeDl.stage == TunnelDownloadStage.DOWNLOADING ||
                activeDl.stage == TunnelDownloadStage.EXTRACTING ||
                activeDl.stage == TunnelDownloadStage.VERIFYING
            )

        tunnelBinarySlots.forEach { (key, slot) ->
            val info = latestTunnelBinaries[key]
            val installed = info?.installed == true
            val slotDl = activeDl?.takeIf { it.binaryKey == key }
            val slotBusy = slotDl != null && (
                slotDl.stage == TunnelDownloadStage.DOWNLOADING ||
                    slotDl.stage == TunnelDownloadStage.EXTRACTING ||
                    slotDl.stage == TunnelDownloadStage.VERIFYING
                )

            val (badgeText, badgeCol) = when {
                slotDl?.stage == TunnelDownloadStage.DOWNLOADING -> "下载中" to CraftThemeColors.cyan(currentDark)
                slotDl?.stage == TunnelDownloadStage.EXTRACTING -> "解压中" to CraftThemeColors.amber(currentDark)
                slotDl?.stage == TunnelDownloadStage.VERIFYING -> "校验中" to CraftThemeColors.purple(currentDark)
                slotDl?.stage == TunnelDownloadStage.FAILED && !installed -> "下载失败" to CraftThemeColors.red(currentDark)
                installed -> "已安装" to CraftThemeColors.emerald(currentDark)
                else -> "未安装" to CraftThemeColors.textMuted(currentDark)
            }
            slot.statusPill.text = badgeText
            updatePillTag(slot.statusPill, badgeCol, currentDark)

            slot.infoLabel.text = if (installed && info != null) {
                val verPart = info.versionHint.takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty()
                "已就绪 (${formatBytes(info.sizeBytes)}$verPart)"
            } else {
                slot.defaultSubtitle
            }

            if (slotDl != null && slotDl.stage != TunnelDownloadStage.IDLE && slotDl.stage != TunnelDownloadStage.COMPLETED) {
                slot.progressBox.visibility = View.VISIBLE
                val pct = (slotDl.progress.coerceIn(0f, 1f) * 100).toInt()
                slot.progressText.text = if (slotDl.stage == TunnelDownloadStage.FAILED) {
                    "失败：${slotDl.error ?: slotDl.message}"
                } else {
                    "${slotDl.message} ($pct%)"
                }
                slot.progressText.setTextColor(
                    if (slotDl.stage == TunnelDownloadStage.FAILED) {
                        CraftThemeColors.red(currentDark)
                    } else {
                        CraftThemeColors.textSecondary(currentDark)
                    },
                )
                (slot.progressFill.background as? GradientDrawable)?.setColor(
                    if (slotDl.stage == TunnelDownloadStage.FAILED) {
                        CraftThemeColors.red(currentDark)
                    } else {
                        CraftThemeColors.cyan(currentDark)
                    },
                )
                val ratio = slotDl.progress.coerceIn(0f, 1f)
                val updateW = {
                    val tw = slot.progressTrack.width
                    if (tw > 0) {
                        val lp = slot.progressFill.layoutParams
                        val targetW = (tw * ratio).toInt().coerceAtLeast(if (ratio > 0.01f) 6.dp(context) else 0)
                        if (lp.width != targetW) {
                            lp.width = targetW
                            slot.progressFill.layoutParams = lp
                        }
                    }
                }
                if (slot.progressTrack.width > 0) updateW() else slot.progressTrack.post { updateW() }
            } else {
                slot.progressBox.visibility = View.GONE
            }

            slot.downloadBtn.text = when {
                slotBusy -> "下载中…"
                installed -> "重新下载"
                else -> "下载"
            }
            slot.downloadBtn.isEnabled = !isAnyBusy
            slot.importBtn.isEnabled = !isAnyBusy
        }
    }

    private fun renderTunnelProfiles() {
        val profiles = latestTunnelProfiles
        if (profiles.isEmpty()) {
            tunnelEmptyContainer.visibility = View.VISIBLE
            tunnelProfilesContainer.visibility = View.GONE
            tunnelProfilesContainer.removeAllViews()
            renderedTunnelCards.clear()
            return
        }

        tunnelEmptyContainer.visibility = View.GONE
        tunnelProfilesContainer.visibility = View.VISIBLE
        tunnelProfilesContainer.removeAllViews()
        renderedTunnelCards.clear()

        profiles.forEachIndexed { idx, profile ->
            val cardViews = buildTunnelProfileRow(profile)
            renderedTunnelCards.add(cardViews)
            tunnelProfilesContainer.addView(
                cardViews.container,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply {
                    if (idx < profiles.lastIndex) bottomMargin = 10.dp(context)
                },
            )
        }
        updateTunnelProfileCardsThemeAndState()
    }

    private fun buildTunnelProfileRow(profile: TunnelProfile): TunnelProfileCardViews {
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(14.dp(context), 12.dp(context), 14.dp(context), 11.dp(context))
            clipChildren = false
            clipToPadding = false
        }

        // Top row: Name + status pill
        val topRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val nameTv = makeGlassLabel(
            context = context,
            text = profile.name,
            sizeSp = 15f,
            bold = true,
            color = CraftThemeColors.textPrimary(currentDark),
            maxLines = 1,
        )
        topRow.addView(nameTv, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            rightMargin = 8.dp(context)
        })
        val statusPill = makePillTag(context, "未启动", CraftThemeColors.textMuted(currentDark), currentDark)
        topRow.addView(statusPill)
        container.addView(topRow)

        // Badges row: Provider label + optional auto-start badge
        val badgeRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 6.dp(context), 0, 4.dp(context))
        }
        val providerText = profile.providerLabel.ifBlank { profile.engineType.displayName }
        val providerPill = makePillTag(context, providerText, CraftThemeColors.purple(currentDark), currentDark)
        badgeRow.addView(
            providerPill,
            LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                rightMargin = 6.dp(context)
            },
        )
        val autoStartPill = if (profile.autoStartWithServer) {
            makePillTag(context, "随服自启", CraftThemeColors.emerald(currentDark), currentDark).also {
                badgeRow.addView(it)
            }
        } else {
            null
        }
        container.addView(badgeRow)

        // Summary line (server address + local port)
        val effectiveLocalPort = if (profile.followServerPort) {
            app.serverEngine.runtimeState.value.port
        } else {
            profile.localPort.takeIf { it in 1..65535 } ?: 25565
        }
        val serverPart = if (profile.serverAddr.isNotBlank()) {
            "节点 ${profile.serverAddr}:${profile.serverPort} · "
        } else {
            ""
        }
        val localPart = if (profile.followServerPort) "本地跟随服务端 ($effectiveLocalPort)" else "本地端口 $effectiveLocalPort"
        val summaryTv = makeGlassLabel(
            context = context,
            text = "$serverPart$localPart",
            sizeSp = 11.5f,
            color = CraftThemeColors.textMuted(currentDark),
            maxLines = 2,
        ).apply { setPadding(0, 2.dp(context), 0, 6.dp(context)) }
        container.addView(summaryTv)

        // Public address tap-to-copy pill
        val publicAddrPill = makePillTag(context, "", CraftThemeColors.cyan(currentDark), currentDark).apply {
            isClickable = true
            isFocusable = true
            visibility = View.GONE
            setOnClickListener {
                glassHapticClick()
                val runtimeAddr = latestTunnelRuntime
                    .takeIf { it.profileId == profile.id && it.publicAddress.isNotBlank() }
                    ?.publicAddress
                val addr = runtimeAddr ?: TunnelManager.computeDisplayPublicAddress(profile)
                if (addr.isNotBlank()) {
                    host.copyToClipboard("公网穿透地址", addr)
                }
            }
        }
        container.addView(
            publicAddrPill,
            LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = 8.dp(context)
            },
        )

        val errorTv = makeGlassLabel(
            context = context,
            text = "",
            sizeSp = 11.5f,
            color = CraftThemeColors.red(currentDark),
            maxLines = 2,
        ).apply {
            setPadding(0, 0, 0, 6.dp(context))
            visibility = View.GONE
        }
        container.addView(errorTv)

        // Action row: Start/Stop | Logs | Edit | Delete
        val actionRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
            clipToPadding = false
        }
        val toggleBtn = GlassButton(context).apply {
            text = "启动"
            buttonSize = GlassButtonSize.XS
            material = GlassMaterial.TINTED
            tintColor = CraftThemeColors.emerald(currentDark)
            tintMix = 0.82f
            shadowInsetDp = 4f
            pull = false
            onClick = { startOrStopTunnelProfile(profile) }
        }
        val logsBtn = GlassButton(context).apply {
            text = "日志"
            buttonSize = GlassButtonSize.XS
            shadowInsetDp = 4f
            pull = false
            onClick = { host.openTunnelLogsDialog() }
        }
        val editBtn = GlassButton(context).apply {
            text = "编辑"
            buttonSize = GlassButtonSize.XS
            shadowInsetDp = 4f
            pull = false
            onClick = { host.openTunnelProfileDialog(profile) }
        }
        val deleteBtn = GlassButton(context).apply {
            text = "删除"
            buttonSize = GlassButtonSize.XS
            material = GlassMaterial.TINTED
            tintColor = CraftThemeColors.red(currentDark)
            tintMix = 0.70f
            shadowInsetDp = 4f
            pull = false
            onClick = { confirmDeleteTunnelProfile(profile) }
        }

        actionRow.addView(toggleBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.1f).apply {
            rightMargin = 4.dp(context)
        })
        actionRow.addView(logsBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.9f).apply {
            rightMargin = 4.dp(context)
        })
        actionRow.addView(editBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.9f).apply {
            rightMargin = 4.dp(context)
        })
        actionRow.addView(deleteBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.9f))
        container.addView(actionRow)

        return TunnelProfileCardViews(
            profile = profile,
            container = container,
            nameTv = nameTv,
            statusPill = statusPill,
            providerPill = providerPill,
            autoStartPill = autoStartPill,
            summaryTv = summaryTv,
            publicAddrPill = publicAddrPill,
            errorTv = errorTv,
            toggleBtn = toggleBtn,
            deleteBtn = deleteBtn,
        )
    }

    private fun updateTunnelProfileCardsThemeAndState() {
        val runtime = latestTunnelRuntime
        val isDark = currentDark

        renderedTunnelCards.forEach { card ->
            val bg = (card.container.background as? GradientDrawable) ?: GradientDrawable().also {
                it.cornerRadius = 18f.dpF(context)
                card.container.background = it
            }
            val isTarget = runtime.profileId == card.profile.id
            val effectiveStatus = if (isTarget) runtime.status else TunnelStatus.STOPPED
            val activeAccent = CraftThemeColors.tunnelStatusColor(effectiveStatus, isDark)

            bg.setColor(withAlpha(if (isDark) Color.WHITE else Color.BLACK, if (isDark) 0.055f else 0.035f))
            bg.setStroke(
                1.dp(context),
                if (effectiveStatus.isActive) withAlpha(activeAccent, 0.50f) else CraftThemeColors.divider(isDark),
            )

            card.nameTv.setTextColor(CraftThemeColors.textPrimary(isDark))
            card.summaryTv.setTextColor(CraftThemeColors.textMuted(isDark))
            updatePillTag(card.providerPill, CraftThemeColors.purple(isDark), isDark)
            card.autoStartPill?.let { updatePillTag(it, CraftThemeColors.emerald(isDark), isDark) }

            card.statusPill.text = CraftThemeColors.tunnelStatusLabel(effectiveStatus)
            updatePillTag(card.statusPill, activeAccent, isDark)

            val publicAddr = (if (isTarget) runtime.publicAddress else "").ifBlank {
                TunnelManager.computeDisplayPublicAddress(card.profile)
            }
            if (publicAddr.isNotBlank()) {
                card.publicAddrPill.text = "⧉ 公网：$publicAddr"
                val addrColor = if (effectiveStatus == TunnelStatus.CONNECTED) {
                    CraftThemeColors.emerald(isDark)
                } else {
                    CraftThemeColors.cyan(isDark)
                }
                updatePillTag(card.publicAddrPill, addrColor, isDark)
                card.publicAddrPill.visibility = View.VISIBLE
            } else {
                card.publicAddrPill.visibility = View.GONE
            }

            val errMsg = if (isTarget && effectiveStatus == TunnelStatus.ERROR) runtime.errorMessage else null
            if (!errMsg.isNullOrBlank()) {
                card.errorTv.text = "⚠ $errMsg"
                card.errorTv.setTextColor(CraftThemeColors.red(isDark))
                card.errorTv.visibility = View.VISIBLE
            } else {
                card.errorTv.visibility = View.GONE
            }

            if (effectiveStatus.isActive) {
                card.toggleBtn.text = if (effectiveStatus == TunnelStatus.STOPPING) "停止中" else "停止"
                card.toggleBtn.tintColor = CraftThemeColors.amber(isDark)
                card.toggleBtn.isEnabled = effectiveStatus != TunnelStatus.STOPPING
            } else {
                card.toggleBtn.text = "启动"
                card.toggleBtn.tintColor = CraftThemeColors.emerald(isDark)
                card.toggleBtn.isEnabled = true
            }
            card.deleteBtn.tintColor = CraftThemeColors.red(isDark)
        }
    }

    private fun refreshBatteryStatusBadge() {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val ignoring = runCatching { pm?.isIgnoringBatteryOptimizations(context.packageName) == true }
            .getOrDefault(false)
        if (ignoring) {
            batteryStatusBadge.text = "已加入白名单"
            updatePillTag(batteryStatusBadge, CraftThemeColors.emerald(currentDark), currentDark)
            batteryActionBtn.text = "查看电池优化设置"
        } else {
            batteryStatusBadge.text = "建议关闭优化"
            updatePillTag(batteryStatusBadge, CraftThemeColors.amber(currentDark), currentDark)
            batteryActionBtn.text = "关闭电池优化 / 保活设置"
        }
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (hasWindowFocus) {
            refreshBatteryStatusBadge()
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        viewScope?.cancel()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        viewScope = scope

        scope.launch {
            app.settingsStore.settings.collect { settings ->
                syncSettingsUi(settings)
            }
        }
        scope.launch {
            app.jreManager.runtimes.collect { map ->
                latestRuntimes = map
                renderJreSlots()
            }
        }
        scope.launch {
            app.jreManager.downloadProgress.collect { progress ->
                latestJreProgress = progress
                renderJreSlots()
            }
        }
        scope.launch {
            app.updateManager.checkState.collect { state ->
                renderUpdateState(state)
            }
        }
        scope.launch {
            app.tunnelManager.binaries.collect { map ->
                latestTunnelBinaries = map
                renderTunnelBinarySlots()
            }
        }
        scope.launch {
            app.tunnelManager.downloadProgress.collect { progress ->
                latestTunnelDownload = progress
                renderTunnelBinarySlots()
            }
        }
        scope.launch {
            app.tunnelManager.profiles.collect { list ->
                latestTunnelProfiles = list
                renderTunnelProfiles()
            }
        }
        scope.launch {
            app.tunnelManager.runtimeState.collect { state ->
                latestTunnelRuntime = state
                updateTunnelProfileCardsThemeAndState()
            }
        }
        refreshNetworkAddressesAsync(notifyUser = false)
        refreshBatteryStatusBadge()
    }

    override fun onDetachedFromWindow() {
        viewScope?.cancel()
        viewScope = null
        super.onDetachedFromWindow()
    }

    override fun applyTheme(isDark: Boolean) {
        currentDark = isDark

        primaryLabels.forEach { it.setTextColor(CraftThemeColors.textPrimary(isDark)) }
        secondaryLabels.forEach { it.setTextColor(CraftThemeColors.textSecondary(isDark)) }
        mutedLabels.forEach { it.setTextColor(CraftThemeColors.textMuted(isDark)) }
        dividers.forEach { it.setBackgroundColor(CraftThemeColors.divider(isDark)) }

        themeSwitch.activeColor = CraftThemeColors.cyan(isDark)
        themeQuickButton.text = if (isDark) "立即切换到浅色模式" else "立即切换到深色模式"
        themeQuickButton.icon = if (isDark) GlassIconType.SUN else GlassIconType.MOON

        updatePillTag(abiBadge, CraftThemeColors.purple(isDark), isDark)

        jreCards.values.forEach { slot ->
            val bg = (slot.container.background as? GradientDrawable) ?: GradientDrawable().also {
                it.cornerRadius = 18f.dpF(context)
                slot.container.background = it
            }
            bg.setColor(withAlpha(if (isDark) Color.WHITE else Color.BLACK, if (isDark) 0.055f else 0.035f))
            bg.setStroke(1.dp(context), CraftThemeColors.divider(isDark))
            (slot.progressTrack.background as? GradientDrawable)?.setColor(
                withAlpha(if (isDark) Color.WHITE else Color.BLACK, if (isDark) 0.14f else 0.09f),
            )
            slot.installBtn.tintColor = CraftThemeColors.emerald(isDark)
            slot.uninstallBtn.tintColor = CraftThemeColors.red(isDark)
        }
        renderJreSlots()

        // Public tunnel & IPv6 section in-place theme update
        addTunnelBtn.tintColor = CraftThemeColors.emerald(isDark)
        addFirstTunnelBtn.tintColor = CraftThemeColors.emerald(isDark)
        val netBg = (netPanelBox.background as? GradientDrawable) ?: GradientDrawable().also {
            it.cornerRadius = 18f.dpF(context)
            netPanelBox.background = it
        }
        netBg.setColor(withAlpha(if (isDark) Color.WHITE else Color.BLACK, if (isDark) 0.055f else 0.035f))
        netBg.setStroke(1.dp(context), CraftThemeColors.divider(isDark))
        renderNetworkEndpoints()

        tunnelBinarySlots.values.forEach { slot ->
            val bg = (slot.container.background as? GradientDrawable) ?: GradientDrawable().also {
                it.cornerRadius = 18f.dpF(context)
                slot.container.background = it
            }
            bg.setColor(withAlpha(if (isDark) Color.WHITE else Color.BLACK, if (isDark) 0.055f else 0.035f))
            bg.setStroke(1.dp(context), CraftThemeColors.divider(isDark))
            (slot.progressTrack.background as? GradientDrawable)?.setColor(
                withAlpha(if (isDark) Color.WHITE else Color.BLACK, if (isDark) 0.14f else 0.09f),
            )
            slot.downloadBtn.tintColor = CraftThemeColors.cyan(isDark)
        }
        renderTunnelBinarySlots()
        updateTunnelProfileCardsThemeAndState()

        mirrorSwitch.activeColor = CraftThemeColors.emerald(isDark)
        minRamValueLabel.setTextColor(CraftThemeColors.cyan(isDark))
        minRamSlider.accentColor = CraftThemeColors.cyan(isDark)
        maxRamValueLabel.setTextColor(CraftThemeColors.emerald(isDark))
        maxRamSlider.accentColor = CraftThemeColors.emerald(isDark)
        autoEulaSwitch.activeColor = CraftThemeColors.emerald(isDark)
        batteryActionBtn.tintColor = CraftThemeColors.cyan(isDark)
        autoCheckUpdateSwitch.activeColor = CraftThemeColors.emerald(isDark)
        refreshBatteryStatusBadge()
        renderUpdateState(latestUpdateCheckState)
    }

    private data class JreSlotViews(
        val version: JreVersion,
        val container: LinearLayout,
        val statusPill: TextView,
        val infoLabel: TextView,
        val progressBox: LinearLayout,
        val progressText: TextView,
        val progressTrack: FrameLayout,
        val progressFill: View,
        val installBtn: GlassButton,
        val importBtn: GlassButton,
        val installedActionsRow: LinearLayout,
        val verifyBtn: GlassButton,
        val uninstallBtn: GlassButton,
    )

    private data class TunnelBinarySlotViews(
        val binaryKey: String,
        val defaultSubtitle: String,
        val container: LinearLayout,
        val statusPill: TextView,
        val infoLabel: TextView,
        val progressBox: LinearLayout,
        val progressText: TextView,
        val progressTrack: FrameLayout,
        val progressFill: View,
        val downloadBtn: GlassButton,
        val importBtn: GlassButton,
    )

    private data class TunnelProfileCardViews(
        val profile: TunnelProfile,
        val container: LinearLayout,
        val nameTv: TextView,
        val statusPill: TextView,
        val providerPill: TextView,
        val autoStartPill: TextView?,
        val summaryTv: TextView,
        val publicAddrPill: TextView,
        val errorTv: TextView,
        val toggleBtn: GlassButton,
        val deleteBtn: GlassButton,
    )
}
