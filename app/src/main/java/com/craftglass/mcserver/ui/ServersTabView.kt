package com.craftglass.mcserver.ui

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.craftglass.mcserver.CraftGlassApp
import com.craftglass.mcserver.model.JreRuntimeInfo
import com.craftglass.mcserver.model.JreVersion
import com.craftglass.mcserver.model.ServerInstance
import com.craftglass.mcserver.model.ServerRuntimeState
import com.craftglass.mcserver.model.ServerStatus
import com.craftglass.mcserver.model.TunnelRuntimeState
import com.craftglass.mcserver.model.TunnelStatus
import com.craftglass.mcserver.runtime.NetworkUtils
import dev.liquidglass.components.GlassAccordion
import dev.liquidglass.components.GlassAccordionItem
import dev.liquidglass.components.GlassAccordionVariant
import dev.liquidglass.components.GlassBadge
import dev.liquidglass.components.GlassButton
import dev.liquidglass.components.GlassButtonSize
import dev.liquidglass.components.GlassCard
import dev.liquidglass.core.GlassConfig
import dev.liquidglass.core.GlassCounter
import dev.liquidglass.core.GlassIconType
import dev.liquidglass.core.GlassMaterial
import dev.liquidglass.core.withAlpha
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Tab 0 — "服务端" (Server Dashboard & Instance Manager).
 *
 * Features:
 * - Live active server hero [GlassCard] with animated status [GlassBadge], rolling online player
 *   [GlassCounter], live uptime clock, tap-to-copy LAN `IP:port`, Jump to Console, Stop & Force Kill.
 * - Full server instance list with cached modpack icons, loader/MC/Java/RAM/mod pills, one-tap
 *   Start/Stop, `server.properties` editor, Mods/Plugins manager, ZIP backup & share, Delete dialog.
 * - Friendly empty state with direct Modpacks browse and Local `.mrpack`/`.zip`/`.jar` import.
 * - Zero view rebuild on [applyTheme]: every text, pill, divider, and icon tint updates IN PLACE.
 */
class ServersTabView(
    context: Context,
    private val host: HostCallbacks,
) : FrameLayout(context), ThemeableTab {

    private val app = CraftGlassApp.instance
    private var uiScope: CoroutineScope? = null
    private var uptimeTickerJob: Job? = null
    private var isDark: Boolean = GlassConfig.isDark

    private var currentInstances: List<ServerInstance> = emptyList()
    private var currentRuntime: ServerRuntimeState = ServerRuntimeState.IDLE
    private var currentRuntimes: Map<JreVersion, JreRuntimeInfo> = emptyMap()
    private var currentTunnelState: TunnelRuntimeState = TunnelRuntimeState.IDLE
    private var cachedPublicIpv6: String? = null

    // Scroll root & main vertical stack
    private val scrollView: ScrollView
    private val contentColumn: LinearLayout

    // --- Hero Active Server Card ---
    private val heroCard: GlassCard
    private val heroTitleTv: TextView
    private val heroSubtitleTv: TextView
    private val heroStatusBadge: GlassBadge
    private val heroPlayersCounter: GlassCounter
    private val heroPlayersLabelTv: TextView
    private val heroUptimeValueTv: TextView
    private val heroUptimeLabelTv: TextView
    private val heroEndpointBox: LinearLayout
    private val heroEndpointValueTv: TextView
    private val heroEndpointHintTv: TextView
    private val heroIpv6Pill: TextView
    private val heroTunnelBox: LinearLayout
    private val heroTunnelValueTv: TextView
    private val heroTunnelHintTv: TextView
    private val heroTunnelStatusPill: TextView
    private val heroConfigPublicPill: TextView
    private val heroErrorTv: TextView
    private val heroConsoleBtn: GlassButton
    private val heroStopBtn: GlassButton
    private val heroKillBtn: GlassButton
    private val heroDivider: View

    // --- Section Header ---
    private val sectionTitleTv: TextView
    private val instanceCountPill: TextView
    private val jreStatusPill: TextView
    private val addServerBtn: GlassButton

    // --- Dynamic Instance List ---
    private val instancesContainer: LinearLayout
    private val instanceHolders = mutableListOf<InstanceCardHolder>()

    // --- Empty State Card ---
    private val emptyCard: GlassCard
    private val emptyIconBadge: TextView
    private val emptyTitleTv: TextView
    private val emptyDescTv: TextView
    private val emptyBrowseBtn: GlassButton
    private val emptyImportBtn: GlassButton

    // --- Help Accordion ---
    private val helpAccordion: GlassAccordion

    init {
        clipChildren = false
        clipToPadding = false

        contentColumn = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
            setPadding(14.dp(context), 10.dp(context), 14.dp(context), 112.dp(context))
        }

        scrollView = ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = OVER_SCROLL_IF_CONTENT_SCROLLS
            clipToPadding = false
            clipChildren = false
            addView(
                contentColumn,
                LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT),
            )
        }
        addView(scrollView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        // ==================== 1. HERO ACTIVE SERVER CARD ====================
        heroCard = GlassCard(context).apply {
            clearExplicitSurface()
            cornerRadiusDp = 28f
            val hPad = 22.dp(context)
            val vPad = 20.dp(context)
            setPadding(hPad, vPad, hPad, vPad)
            visibility = View.GONE
        }

        val heroInner = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }

        val heroTopRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val heroTitleCol = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        heroTitleTv = makeGlassLabel(context, "Minecraft 服务端", sizeSp = 18f, bold = true, maxLines = 1)
        heroSubtitleTv = makeGlassLabel(context, "本地 Java 服务端实例", sizeSp = 12.5f, maxLines = 1)
        heroTitleCol.addView(heroTitleTv)
        heroTitleCol.addView(heroSubtitleTv, lpWrap(topDp = 3))

        heroStatusBadge = GlassBadge(context).apply {
            text = "运行中"
            marquee = false
            tintColor = CraftThemeColors.emerald(isDark)
            tintMix = 0.84f
        }
        heroTopRow.addView(
            heroTitleCol,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = 8.dp(context)
            },
        )
        heroTopRow.addView(heroStatusBadge)
        heroInner.addView(heroTopRow, lpMatchWrap())

        // Metrics row: Players counter + Uptime
        val metricsRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val playersCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.START
        }
        heroPlayersCounter = GlassCounter(context).apply {
            textSizeSp = 28f
            suffix = "/ 20 人"
            suffixScale = 0.48f
            setValue(0.0, animate = false)
        }
        heroPlayersLabelTv = makeGlassLabel(context, "在线玩家", sizeSp = 11.5f)
        playersCol.addView(heroPlayersCounter)
        playersCol.addView(heroPlayersLabelTv, lpWrap(topDp = 2))

        val uptimeCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.END
        }
        heroUptimeValueTv = makeGlassLabel(context, "00:00", sizeSp = 22f, bold = true).apply {
            fontFeatureSettings = "tnum"
        }
        heroUptimeLabelTv = makeGlassLabel(context, "持续运行时间", sizeSp = 11.5f)
        uptimeCol.addView(heroUptimeValueTv)
        uptimeCol.addView(heroUptimeLabelTv, lpWrap(topDp = 4))

        metricsRow.addView(playersCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        metricsRow.addView(uptimeCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        heroInner.addView(metricsRow, lpMatchWrap(topDp = 12))

        // LAN endpoint one-tap copy pill
        heroEndpointBox = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(12.dp(context), 10.dp(context), 12.dp(context), 10.dp(context))
            isClickable = true
            isFocusable = true
            setOnClickListener {
                val ep = NetworkUtils.formatLanEndpoint(currentRuntime.lanAddress, currentRuntime.port)
                host.copyToClipboard("局域网联机地址", ep)
            }
        }
        val epTextCol = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        heroEndpointValueTv = makeGlassLabel(context, "127.0.0.1:25565", sizeSp = 14.5f, bold = true, maxLines = 1).apply {
            typeface = Typeface.MONOSPACE
        }
        heroEndpointHintTv = makeGlassLabel(context, "局域网联机地址 · 点击一键复制给同 Wi-Fi / 热点好友", sizeSp = 11.5f, maxLines = 1)
        epTextCol.addView(heroEndpointValueTv)
        epTextCol.addView(heroEndpointHintTv, lpWrap(topDp = 2))
        heroEndpointBox.addView(epTextCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        heroInner.addView(heroEndpointBox, lpMatchWrap(topDp = 12))

        // Public IPv6 direct-connect badge (visible when device has global unicast IPv6)
        heroIpv6Pill = makePillTag(context, "公网 IPv6", CraftThemeColors.cyan(isDark), isDark).apply {
            visibility = View.GONE
            isClickable = true
            isFocusable = true
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
            setOnClickListener {
                val ipv6 = cachedPublicIpv6 ?: return@setOnClickListener
                val formatted = NetworkUtils.formatHostPort(ipv6, currentRuntime.port)
                host.copyToClipboard("公网 IPv6 地址", formatted)
            }
        }
        heroInner.addView(heroIpv6Pill, lpMatchWrap(topDp = 8))

        // Active Public Tunnel strip (visible when tunnel is STARTING or CONNECTED)
        heroTunnelBox = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(12.dp(context), 10.dp(context), 12.dp(context), 10.dp(context))
            visibility = View.GONE
            isClickable = true
            isFocusable = true
            setOnClickListener {
                val pub = currentTunnelState.publicAddress.trim()
                if (pub.isNotEmpty()) {
                    host.copyToClipboard("公网穿透地址", pub)
                } else {
                    host.openTunnelLogsDialog()
                }
            }
        }
        val tunnelTextCol = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        heroTunnelValueTv = makeGlassLabel(context, "", sizeSp = 13.5f, bold = true, maxLines = 1).apply {
            typeface = Typeface.MONOSPACE
        }
        heroTunnelHintTv = makeGlassLabel(context, "公网穿透地址 · 点击复制给外网好友", sizeSp = 11.5f, maxLines = 1)
        tunnelTextCol.addView(heroTunnelValueTv)
        tunnelTextCol.addView(heroTunnelHintTv, lpWrap(topDp = 2))
        heroTunnelStatusPill = makePillTag(context, "已穿透", CraftThemeColors.emerald(isDark), isDark)
        heroTunnelBox.addView(
            tunnelTextCol,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = 8.dp(context)
            },
        )
        heroTunnelBox.addView(heroTunnelStatusPill)
        heroInner.addView(heroTunnelBox, lpMatchWrap(topDp = 8))

        // Compact pill when tunnel is stopped, letting user jump to public-access setup
        heroConfigPublicPill = makePillTag(context, "配置公网联机（IPv6 / FRP / NPS）→", CraftThemeColors.purple(isDark), isDark).apply {
            visibility = View.GONE
            isClickable = true
            isFocusable = true
            setOnClickListener { host.switchTab(3) }
        }
        heroInner.addView(heroConfigPublicPill, lpWrap(topDp = 8))

        // Error hint banner (visible only on error)
        heroErrorTv = makeGlassLabel(context, "", sizeSp = 12.5f, maxLines = 3).apply {
            visibility = View.GONE
        }
        heroInner.addView(heroErrorTv, lpMatchWrap(topDp = 8))

        heroDivider = View(context)
        heroInner.addView(
            heroDivider,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 1.dp(context)).apply {
                topMargin = 14.dp(context)
                bottomMargin = 12.dp(context)
            },
        )

        // Hero action buttons
        val heroActionsRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        heroConsoleBtn = GlassButton(context).apply {
            text = "控制台"
            icon = GlassIconType.ARROW_RIGHT
            iconAtStart = false
            buttonSize = GlassButtonSize.SM
            shadowInsetDp = 4f
            tintColor = CraftThemeColors.cyan(isDark)
            tintMix = 0.24f
            pull = false
            onClick = { host.switchTab(2) }
        }
        heroStopBtn = GlassButton(context).apply {
            text = "安全停止"
            buttonSize = GlassButtonSize.SM
            shadowInsetDp = 4f
            tintColor = CraftThemeColors.amber(isDark)
            tintMix = 0.26f
            pull = false
            onClick = {
                host.showToast("正在安全停止", "已发送 stop 指令保存区块…")
                app.appScope.launch { app.serverEngine.stopServer() }
            }
        }
        heroKillBtn = GlassButton(context).apply {
            text = "强杀"
            buttonSize = GlassButtonSize.SM
            shadowInsetDp = 4f
            tintColor = CraftThemeColors.red(isDark)
            tintMix = 0.28f
            pull = false
            onClick = {
                host.showToast("已发送强杀指令", "正在强制结束服务端进程", isError = true)
                app.appScope.launch { app.serverEngine.killServer() }
            }
        }
        heroActionsRow.addView(
            heroConsoleBtn,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.15f).apply {
                rightMargin = 6.dp(context)
            },
        )
        heroActionsRow.addView(
            heroStopBtn,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = 6.dp(context)
            },
        )
        heroActionsRow.addView(
            heroKillBtn,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.78f),
        )
        heroInner.addView(heroActionsRow, lpMatchWrap())

        heroCard.addView(heroInner, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        contentColumn.addView(heroCard, lpMatchWrap(bottomDp = 14))

        // ==================== 2. SECTION HEADER ====================
        val sectionRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(4.dp(context), 4.dp(context), 4.dp(context), 10.dp(context))
        }
        val titleCluster = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        sectionTitleTv = makeGlassLabel(context, "服务端列表", sizeSp = 17f, bold = true)
        instanceCountPill = makePillTag(context, "0", CraftThemeColors.cyan(isDark), isDark)
        jreStatusPill = makePillTag(context, "检查 JRE…", CraftThemeColors.amber(isDark), isDark).apply {
            isClickable = true
            isFocusable = true
            setOnClickListener { host.switchTab(3) }
        }
        titleCluster.addView(sectionTitleTv)
        titleCluster.addView(instanceCountPill, lpWrap(leftDp = 8))
        titleCluster.addView(jreStatusPill, lpWrap(leftDp = 6))

        addServerBtn = GlassButton(context).apply {
            text = "新建"
            icon = GlassIconType.PLUS
            buttonSize = GlassButtonSize.XS
            tintColor = CraftThemeColors.emerald(isDark)
            tintMix = 0.25f
            pull = false
            onClick = { host.switchTab(1) }
        }
        sectionRow.addView(titleCluster, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        sectionRow.addView(addServerBtn)
        contentColumn.addView(sectionRow, lpMatchWrap())

        // ==================== 3. INSTANCES LIST ====================
        instancesContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
        }
        contentColumn.addView(instancesContainer, lpMatchWrap())

        // ==================== 4. EMPTY STATE CARD ====================
        emptyCard = GlassCard(context).apply {
            clearExplicitSurface()
            cornerRadiusDp = 28f
            setPadding(24.dp(context), 24.dp(context), 24.dp(context), 24.dp(context))
        }
        val emptyInner = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }
        emptyIconBadge = TextView(context).apply {
            text = "MC"
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(Color.WHITE)
        }
        emptyTitleTv = makeGlassLabel(context, "开启你的第一台手机服务端", sizeSp = 17.5f, bold = true).apply {
            gravity = Gravity.CENTER
        }
        emptyDescTv = makeGlassLabel(
            context,
            text = "支持一键部署 Modrinth 热门整合包与 Paper / Fabric / Forge / NeoForge 官方核心，或导入本地压缩包，局域网即可直连！",
            sizeSp = 13.5f,
        ).apply {
            gravity = Gravity.CENTER
            setLineSpacing(3.5f.dpF(context), 1f)
        }

        emptyBrowseBtn = GlassButton(context).apply {
            text = "浏览整合包与服务端核心"
            icon = GlassIconType.SPARKLE
            buttonSize = GlassButtonSize.MD
            material = GlassMaterial.TINTED
            tintColor = CraftThemeColors.emerald(isDark)
            tintMix = 0.72f
            pull = false
            onClick = { host.switchTab(1) }
        }
        emptyImportBtn = GlassButton(context).apply {
            text = "直接导入本地 .mrpack / .zip / .jar"
            icon = GlassIconType.PLUS
            buttonSize = GlassButtonSize.SM
            pull = false
            onClick = {
                host.launchOpenDocument(
                    arrayOf(
                        "application/zip",
                        "application/java-archive",
                        "application/octet-stream",
                        "*/*",
                    )
                ) { uri, fileName ->
                    ServerDialogs.showQuickLocalImportDialog(
                        activity = host.requireActivity(),
                        uri = uri,
                        fileName = fileName,
                        host = host,
                    )
                }
            }
        }

        emptyInner.addView(emptyIconBadge, LinearLayout.LayoutParams(62.dp(context), 62.dp(context)).apply {
            bottomMargin = 14.dp(context)
        })
        emptyInner.addView(emptyTitleTv, lpWrap(bottomDp = 8))
        emptyInner.addView(emptyDescTv, lpMatchWrap(bottomDp = 18))
        emptyInner.addView(emptyBrowseBtn, lpMatchWrap(bottomDp = 10))
        emptyInner.addView(emptyImportBtn, lpMatchWrap())
        emptyCard.addView(emptyInner, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        contentColumn.addView(emptyCard, lpMatchWrap(bottomDp = 14))

        // ==================== 5. QUICK TIPS ACCORDION ====================
        helpAccordion = GlassAccordion(context).apply {
            variant = GlassAccordionVariant.TILES
            expandedIndex = -1
            items = listOf(
                GlassAccordionItem(
                    title = "局域网好友怎么加入我的服务器？",
                    body = "确保所有手机/电脑连在同一个 Wi-Fi，或由你的手机开启个人热点供好友连接。启动服务端后，在顶部状态卡片一键复制局域网 IP:端口，好友在 Minecraft「多人游戏 -> 添加服务器」填入即可直连（离线账号请在配置中关闭正版验证）。",
                ),
                GlassAccordionItem(
                    title = "Java 17 与 Java 21 版本怎么选？",
                    body = "CraftGlass 会根据服务端 MC 版本自动匹配：MC 1.20.4 及以下使用 Java 17，MC 1.20.5 / 1.21.x 及以上使用 Java 21。启动时若缺失会自动弹出国内镜像一键下载。",
                ),
            )
        }
        contentColumn.addView(helpAccordion, lpMatchWrap(topDp = 6))

        applyTheme(isDark)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        uiScope = scope

        scope.launch {
            app.serverRepo.instances.collectLatest { list ->
                currentInstances = list
                rebuildInstanceCards()
                updateHeroCard()
            }
        }
        scope.launch {
            app.serverEngine.runtimeState.collectLatest { state ->
                currentRuntime = state
                updateHeroCard()
                syncInstanceActiveStates()
                syncUptimeTicker(state)
            }
        }
        scope.launch {
            app.jreManager.runtimes.collectLatest { map ->
                currentRuntimes = map
                updateJreHeaderPill()
                syncInstanceJreBadges()
            }
        }
        scope.launch {
            app.tunnelManager.runtimeState.collectLatest { tunnelState ->
                currentTunnelState = tunnelState
                updateHeroPublicAccessViews()
            }
        }
        refreshPublicIpv6Async()
    }

    private fun refreshPublicIpv6Async() {
        uiScope?.launch {
            val ipv6 = withContext(Dispatchers.IO) {
                NetworkUtils.getActivePublicIpv6Address()
            }
            cachedPublicIpv6 = ipv6
            updateHeroPublicAccessViews()
        }
    }

    override fun onDetachedFromWindow() {
        uptimeTickerJob?.cancel()
        uptimeTickerJob = null
        uiScope?.cancel()
        uiScope = null
        super.onDetachedFromWindow()
    }

    /**
     * In-place theme update: zero view removal or tree reconstruction!
     */
    override fun applyTheme(isDark: Boolean) {
        this.isDark = isDark

        // Hero card colors
        heroTitleTv.setTextColor(CraftThemeColors.textPrimary(isDark))
        heroSubtitleTv.setTextColor(CraftThemeColors.textSecondary(isDark))
        heroPlayersLabelTv.setTextColor(CraftThemeColors.textMuted(isDark))
        heroUptimeValueTv.setTextColor(CraftThemeColors.textPrimary(isDark))
        heroUptimeLabelTv.setTextColor(CraftThemeColors.textMuted(isDark))
        heroEndpointValueTv.setTextColor(CraftThemeColors.emerald(isDark))
        heroEndpointHintTv.setTextColor(CraftThemeColors.textMuted(isDark))
        heroErrorTv.setTextColor(CraftThemeColors.red(isDark))
        heroDivider.setBackgroundColor(CraftThemeColors.divider(isDark))

        val epBg = (heroEndpointBox.background as? GradientDrawable) ?: GradientDrawable().also {
            it.cornerRadius = 14f.dpF(context)
            heroEndpointBox.background = it
        }
        epBg.setColor(CraftThemeColors.chipSurface(isDark))
        epBg.setStroke(1.dp(context), withAlpha(CraftThemeColors.emerald(isDark), if (isDark) 0.35f else 0.28f))

        updateHeroPublicAccessTheme(isDark)

        heroConsoleBtn.tintColor = CraftThemeColors.cyan(isDark)
        heroStopBtn.tintColor = CraftThemeColors.amber(isDark)
        heroKillBtn.tintColor = CraftThemeColors.red(isDark)
        heroStatusBadge.tintColor = CraftThemeColors.statusColor(currentRuntime.status, isDark)

        // Section header
        sectionTitleTv.setTextColor(CraftThemeColors.textPrimary(isDark))
        updatePillTag(instanceCountPill, CraftThemeColors.cyan(isDark), isDark)
        updateJreHeaderPill()
        addServerBtn.tintColor = CraftThemeColors.emerald(isDark)

        // Empty state card
        val iconGrad = GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            intArrayOf(CraftThemeColors.emerald(isDark), CraftThemeColors.cyan(isDark)),
        ).apply {
            cornerRadius = 18f.dpF(context)
        }
        emptyIconBadge.background = iconGrad
        emptyTitleTv.setTextColor(CraftThemeColors.textPrimary(isDark))
        emptyDescTv.setTextColor(CraftThemeColors.textSecondary(isDark))
        emptyBrowseBtn.tintColor = CraftThemeColors.emerald(isDark)

        // Existing instance cards updated IN PLACE
        instanceHolders.forEach { it.applyTheme(isDark, currentRuntime, currentRuntimes) }
    }

    private fun updateJreHeaderPill() {
        val j17 = currentRuntimes[JreVersion.JAVA_17]?.installed == true
        val j21 = currentRuntimes[JreVersion.JAVA_21]?.installed == true
        val (label, color) = when {
            j17 && j21 -> "JRE 17/21 ✓" to CraftThemeColors.emerald(isDark)
            j21 -> "JRE 21 ✓" to CraftThemeColors.emerald(isDark)
            j17 -> "JRE 17 ✓" to CraftThemeColors.emerald(isDark)
            else -> "未装 JRE" to CraftThemeColors.amber(isDark)
        }
        jreStatusPill.text = label
        updatePillTag(jreStatusPill, color, isDark)
    }

    private fun updateHeroCard() {
        val state = currentRuntime
        val showHero = state.status.isActive || (state.status == ServerStatus.ERROR && state.instanceId != null)
        heroCard.visibility = if (showHero) View.VISIBLE else View.GONE
        if (!showHero) return

        val inst = state.instanceId?.let { id -> currentInstances.firstOrNull { it.id == id } }
        heroTitleTv.text = inst?.name ?: "Minecraft 服务端"
        heroSubtitleTv.text = buildString {
            if (inst != null) {
                append("${inst.loader.displayName} ${inst.mcVersion} · 内存 ${formatRamMb(inst.maxRamMb)}")
            } else {
                append("端口 ${state.port}")
            }
            state.tpsHint?.let { tps -> append(String.format(" · TPS %.1f", tps)) }
        }

        val statusColor = CraftThemeColors.statusColor(state.status, isDark)
        heroStatusBadge.text = CraftThemeColors.statusLabel(state.status)
        heroStatusBadge.tintColor = statusColor

        heroPlayersCounter.suffix = "/ ${state.maxPlayers} 人"
        heroPlayersCounter.setValue(state.onlinePlayers.size.toDouble(), animate = true)

        val endpoint = NetworkUtils.formatLanEndpoint(state.lanAddress, state.port)
        heroEndpointValueTv.text = endpoint
        heroEndpointHintTv.text = if (state.lanAddress != null) {
            "局域网联机地址 · 点击一键复制给同 Wi-Fi / 热点好友"
        } else {
            "未检测到局域网 Wi-Fi，当前仅限本机 127.0.0.1 访问 · 点击复制"
        }

        heroUptimeValueTv.text = if (state.startedAtMs != null && state.status == ServerStatus.RUNNING) {
            formatUptime(state.startedAtMs)
        } else if (state.status == ServerStatus.STARTING) {
            "启动中…"
        } else if (state.status == ServerStatus.STOPPING) {
            "保存中…"
        } else {
            "--:--"
        }

        if (!state.errorMessage.isNullOrBlank()) {
            heroErrorTv.visibility = View.VISIBLE
            heroErrorTv.text = "错误：${state.errorMessage}"
        } else {
            heroErrorTv.visibility = View.GONE
        }

        heroStopBtn.visibility = if (state.status == ServerStatus.RUNNING || state.status == ServerStatus.STARTING) {
            View.VISIBLE
        } else {
            View.GONE
        }
        heroKillBtn.visibility = if (state.status.isActive) View.VISIBLE else View.GONE
        updateHeroPublicAccessViews()
    }

    private fun updateHeroPublicAccessTheme(dark: Boolean) {
        updatePillTag(heroIpv6Pill, CraftThemeColors.cyan(dark), dark)
        updatePillTag(heroConfigPublicPill, CraftThemeColors.purple(dark), dark)

        val tunnelColor = CraftThemeColors.tunnelStatusColor(currentTunnelState.status, dark)
        heroTunnelValueTv.setTextColor(tunnelColor)
        heroTunnelHintTv.setTextColor(CraftThemeColors.textMuted(dark))
        updatePillTag(heroTunnelStatusPill, tunnelColor, dark)

        val tunnelBg = (heroTunnelBox.background as? GradientDrawable) ?: GradientDrawable().also {
            it.cornerRadius = 14f.dpF(context)
            heroTunnelBox.background = it
        }
        tunnelBg.setColor(withAlpha(tunnelColor, if (dark) 0.14f else 0.10f))
        tunnelBg.setStroke(1.dp(context), withAlpha(tunnelColor, if (dark) 0.42f else 0.32f))
    }

    private fun updateHeroPublicAccessViews() {
        val ipv6 = cachedPublicIpv6
        if (!ipv6.isNullOrBlank()) {
            heroIpv6Pill.visibility = View.VISIBLE
            heroIpv6Pill.text = "公网 IPv6 直连 · ${NetworkUtils.formatHostPort(ipv6, currentRuntime.port)} · 复制"
        } else {
            heroIpv6Pill.visibility = View.GONE
        }

        val t = currentTunnelState
        if (t.status == TunnelStatus.CONNECTED || t.status == TunnelStatus.STARTING) {
            heroTunnelBox.visibility = View.VISIBLE
            heroConfigPublicPill.visibility = View.GONE
            val addrText = t.publicAddress.trim()
            heroTunnelValueTv.text = if (addrText.isNotEmpty()) {
                "${t.profileName.ifBlank { "公网穿透" }} · $addrText"
            } else {
                "${t.profileName.ifBlank { "公网穿透" }}（端口 ${t.localPort}）"
            }
            heroTunnelHintTv.text = if (addrText.isNotEmpty()) {
                "公网穿透已开启 · 点击一键复制给外网好友"
            } else {
                "点击查看穿透客户端实时日志"
            }
            heroTunnelStatusPill.text = CraftThemeColors.tunnelStatusLabel(t.status)
            updateHeroPublicAccessTheme(isDark)
        } else {
            heroTunnelBox.visibility = View.GONE
            heroConfigPublicPill.visibility = View.VISIBLE
        }
    }

    private fun syncUptimeTicker(state: ServerRuntimeState) {
        uptimeTickerJob?.cancel()
        if (state.status == ServerStatus.RUNNING && state.startedAtMs != null) {
            val startedAt = state.startedAtMs
            uptimeTickerJob = uiScope?.launch {
                while (isActive) {
                    heroUptimeValueTv.text = formatUptime(startedAt)
                    delay(1000L)
                }
            }
        }
    }

    private fun rebuildInstanceCards() {
        instanceCountPill.text = currentInstances.size.toString()
        emptyCard.visibility = if (currentInstances.isEmpty()) View.VISIBLE else View.GONE
        instancesContainer.visibility = if (currentInstances.isEmpty()) View.GONE else View.VISIBLE

        instancesContainer.removeAllViews()
        instanceHolders.clear()

        val useMirror = app.settingsStore.current.useChinaMirror
        currentInstances.forEach { instance ->
            val holder = InstanceCardHolder(instance, useMirror)
            instanceHolders.add(holder)
            instancesContainer.addView(holder.card, lpMatchWrap(bottomDp = 12))
        }
    }

    private fun syncInstanceActiveStates() {
        instanceHolders.forEach { it.syncActiveState(currentRuntime, isDark) }
    }

    private fun syncInstanceJreBadges() {
        instanceHolders.forEach { it.syncJrePill(currentRuntimes, isDark) }
    }

    private inner class InstanceCardHolder(
        val instance: ServerInstance,
        useMirror: Boolean,
    ) {
        val card: GlassCard
        private val iconFrame: FrameLayout
        private val iconFallbackTv: TextView
        private val iconIv: ImageView
        private val titleTv: TextView
        private val subtitleTv: TextView
        private val primaryBtn: GlassButton
        private val loaderPill: TextView
        private val mcPill: TextView
        private val javaPill: TextView
        private val ramPill: TextView
        private val portPill: TextView
        private val modCountPill: TextView?
        private val divider: View
        private val configBtn: GlassButton
        private val modsBtn: GlassButton
        private val backupBtn: GlassButton
        private val deleteBtn: GlassButton

        init {
            card = GlassCard(context).apply {
                clearExplicitSurface()
                cornerRadiusDp = 26f
                val hPad = 22.dp(context)
                val vPad = 20.dp(context)
                setPadding(hPad, vPad, hPad, vPad)
            }

            val root = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }

            // Top Row: Icon + Name/Desc + Start/Stop Button
            val topRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }

            iconFrame = FrameLayout(context).apply {
                clipToOutline = true
            }
            iconFallbackTv = TextView(context).apply {
                text = instance.name.trim().take(2).uppercase().ifBlank { "MC" }
                gravity = Gravity.CENTER
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
                setTextColor(Color.WHITE)
            }
            iconIv = ImageView(context).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
            }
            iconFrame.addView(iconFallbackTv, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
            iconFrame.addView(iconIv, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
            if (!instance.iconUrl.isNullOrBlank()) {
                app.iconCache.loadInto(iconIv, instance.iconUrl, useMirror = useMirror, targetSizePx = 128)
            }

            val titleCol = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
            titleTv = makeGlassLabel(context, instance.name, sizeSp = 16f, bold = true, maxLines = 1)
            val subText = instance.modpackTitle?.takeIf { it.isNotBlank() && it != instance.name }
                ?: instance.description.takeIf { it.isNotBlank() }
                ?: "${instance.loader.displayName} ${instance.mcVersion} 服务端"
            subtitleTv = makeGlassLabel(context, subText, sizeSp = 12.5f, maxLines = 1)
            titleCol.addView(titleTv)
            titleCol.addView(subtitleTv, lpWrap(topDp = 3))

            primaryBtn = GlassButton(context).apply {
                text = "启动"
                icon = GlassIconType.PLAY
                buttonSize = GlassButtonSize.SM
                pull = false
                onClick = {
                    val active = currentRuntime
                    if (active.instanceId == instance.id && active.status.isActive) {
                        host.showToast("正在停止", "向「${instance.name}」发送 stop 指令…")
                        app.appScope.launch { app.serverEngine.stopServer() }
                    } else {
                        host.openServerStartFlow(instance)
                    }
                }
            }

            topRow.addView(
                iconFrame,
                LinearLayout.LayoutParams(48.dp(context), 48.dp(context)).apply {
                    rightMargin = 12.dp(context)
                },
            )
            topRow.addView(
                titleCol,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    rightMargin = 8.dp(context)
                },
            )
            topRow.addView(primaryBtn)
            root.addView(topRow, lpMatchWrap())

            // Pills Row 1: Loader + MC + Java
            val pillsRow1 = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            loaderPill = makePillTag(context, instance.loader.displayName, CraftThemeColors.loaderColor(instance.loader, isDark), isDark)
            mcPill = makePillTag(context, "MC ${instance.mcVersion}", CraftThemeColors.cyan(isDark), isDark)
            javaPill = makePillTag(context, "Java ${instance.requiredJavaVersion}", CraftThemeColors.emerald(isDark), isDark)
            pillsRow1.addView(loaderPill, lpWrap(rightDp = 6))
            pillsRow1.addView(mcPill, lpWrap(rightDp = 6))
            pillsRow1.addView(javaPill)
            root.addView(pillsRow1, lpMatchWrap(topDp = 12))

            // Pills Row 2: RAM + Port + Mod Count
            val pillsRow2 = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            ramPill = makePillTag(context, "内存 ${formatRamMb(instance.maxRamMb)}", CraftThemeColors.textSecondary(isDark), isDark)
            portPill = makePillTag(context, "端口 ${instance.port}", CraftThemeColors.textSecondary(isDark), isDark)
            pillsRow2.addView(ramPill, lpWrap(rightDp = 6))
            pillsRow2.addView(portPill, lpWrap(rightDp = 6))

            modCountPill = if (instance.loader.supportsMods || instance.loader.supportsPlugins || instance.installedModCount > 0) {
                val unit = if (instance.loader.supportsPlugins && !instance.loader.supportsMods) "插件" else "模组"
                makePillTag(context, "${instance.installedModCount} $unit", CraftThemeColors.purple(isDark), isDark).also {
                    pillsRow2.addView(it)
                }
            } else {
                null
            }
            root.addView(pillsRow2, lpMatchWrap(topDp = 6))

            // Divider
            divider = View(context)
            root.addView(
                divider,
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 1.dp(context)).apply {
                    topMargin = 12.dp(context)
                    bottomMargin = 10.dp(context)
                },
            )

            // Action Bar: Config, Mods/Plugins, Backup, Delete (compact inset so all 4 fit cleanly on 385dp screens)
            val actionsRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            configBtn = GlassButton(context).apply {
                text = "配置"
                buttonSize = GlassButtonSize.XS
                shadowInsetDp = 4f
                pull = false
                onClick = {
                    ServerDialogs.showServerPropertiesDialog(host.requireActivity(), instance, host)
                }
            }
            val modsLabel = if (instance.loader.supportsPlugins && !instance.loader.supportsMods) "插件" else "模组"
            modsBtn = GlassButton(context).apply {
                text = modsLabel
                buttonSize = GlassButtonSize.XS
                shadowInsetDp = 4f
                pull = false
                onClick = {
                    ServerDialogs.showModsManagerDialog(host.requireActivity(), instance, host)
                }
            }
            backupBtn = GlassButton(context).apply {
                text = "备份"
                buttonSize = GlassButtonSize.XS
                shadowInsetDp = 4f
                pull = false
                onClick = {
                    ServerDialogs.showBackupDialog(host.requireActivity(), instance, host)
                }
            }
            deleteBtn = GlassButton(context).apply {
                text = "删除"
                buttonSize = GlassButtonSize.XS
                shadowInsetDp = 4f
                pull = false
                onClick = {
                    ServerDialogs.showDeleteServerDialog(host.requireActivity(), instance, host)
                }
            }

            actionsRow.addView(configBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = 4.dp(context) })
            actionsRow.addView(modsBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = 4.dp(context) })
            actionsRow.addView(backupBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = 4.dp(context) })
            actionsRow.addView(deleteBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            root.addView(actionsRow, lpMatchWrap())

            card.addView(root, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
            applyTheme(isDark, currentRuntime, currentRuntimes)
        }

        fun applyTheme(dark: Boolean, runtime: ServerRuntimeState, jreMap: Map<JreVersion, JreRuntimeInfo>) {
            val loaderCol = CraftThemeColors.loaderColor(instance.loader, dark)
            iconFrame.background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(loaderCol, CraftThemeColors.cyan(dark)),
            ).apply {
                cornerRadius = 14f.dpF(context)
            }
            titleTv.setTextColor(CraftThemeColors.textPrimary(dark))
            subtitleTv.setTextColor(CraftThemeColors.textSecondary(dark))
            divider.setBackgroundColor(CraftThemeColors.divider(dark))

            updatePillTag(loaderPill, loaderCol, dark)
            updatePillTag(mcPill, CraftThemeColors.cyan(dark), dark)
            updatePillTag(ramPill, CraftThemeColors.textSecondary(dark), dark)
            updatePillTag(portPill, CraftThemeColors.textSecondary(dark), dark)
            modCountPill?.let { updatePillTag(it, CraftThemeColors.purple(dark), dark) }
            deleteBtn.customTextColor = CraftThemeColors.red(dark)

            syncJrePill(jreMap, dark)
            syncActiveState(runtime, dark)
        }

        fun syncJrePill(jreMap: Map<JreVersion, JreRuntimeInfo>, dark: Boolean) {
            val required = instance.requiredJreVersion()
            val installed = jreMap[required]?.installed == true
            javaPill.text = if (installed) "Java ${required.major} ✓" else "需 Java ${required.major}"
            updatePillTag(
                javaPill,
                if (installed) CraftThemeColors.emerald(dark) else CraftThemeColors.amber(dark),
                dark,
            )
        }

        fun syncActiveState(runtime: ServerRuntimeState, dark: Boolean) {
            val isThisActive = runtime.instanceId == instance.id && runtime.status.isActive
            if (isThisActive) {
                primaryBtn.text = if (runtime.status == ServerStatus.STOPPING) "停止中" else "停止"
                primaryBtn.icon = GlassIconType.CLOSE
                primaryBtn.material = GlassMaterial.TINTED
                primaryBtn.tintColor = CraftThemeColors.red(dark)
                primaryBtn.tintMix = 0.72f
            } else {
                primaryBtn.text = "启动"
                primaryBtn.icon = GlassIconType.PLAY
                primaryBtn.material = GlassMaterial.TINTED
                primaryBtn.tintColor = CraftThemeColors.emerald(dark)
                primaryBtn.tintMix = 0.68f
            }
        }
    }

    private fun lpMatchWrap(topDp: Int = 0, bottomDp: Int = 0): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = topDp.dp(context)
            bottomMargin = bottomDp.dp(context)
        }

    private fun lpWrap(
        leftDp: Int = 0,
        topDp: Int = 0,
        rightDp: Int = 0,
        bottomDp: Int = 0,
    ): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            leftMargin = leftDp.dp(context)
            topMargin = topDp.dp(context)
            rightMargin = rightDp.dp(context)
            bottomMargin = bottomDp.dp(context)
        }
}
