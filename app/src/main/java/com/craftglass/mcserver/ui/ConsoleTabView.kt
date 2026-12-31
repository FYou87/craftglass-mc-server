package com.craftglass.mcserver.ui

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.craftglass.mcserver.CraftGlassApp
import com.craftglass.mcserver.model.ConsoleLine
import com.craftglass.mcserver.model.ConsoleLogLevel
import com.craftglass.mcserver.model.ServerInstance
import com.craftglass.mcserver.model.ServerRuntimeState
import com.craftglass.mcserver.model.ServerStatus
import com.craftglass.mcserver.model.TunnelRuntimeState
import com.craftglass.mcserver.model.TunnelStatus
import com.craftglass.mcserver.runtime.NetworkUtils
import dev.liquidglass.components.GlassBadge
import dev.liquidglass.components.GlassButton
import dev.liquidglass.components.GlassButtonSize
import dev.liquidglass.components.GlassCard
import dev.liquidglass.components.GlassDialog
import dev.liquidglass.components.GlassInput
import dev.liquidglass.components.GlassSelect
import dev.liquidglass.core.GlassConfig
import dev.liquidglass.core.GlassIconType
import dev.liquidglass.core.GlassMaterial
import dev.liquidglass.core.glassHapticClick
import dev.liquidglass.core.withAlpha
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private enum class ConsoleFilter(val label: String) {
    ALL("全部"),
    WARN_ERROR("警告与错误"),
    COMMANDS("指令"),
}

private data class QuickCommandItem(
    val label: String,
    val command: String,
    val autoSend: Boolean,
)

/**
 * Tab 2 — 实时控制台与交互式指令终端.
 *
 * Features:
 * - Compact active server status [GlassCard] with status badge, tap-to-copy LAN address, online
 *   player count & uptime, Start/Stop/Force-Kill actions, and idle server picker.
 * - Log filter pills (`全部` / `警告与错误` / `指令`), auto-scroll pin toggle, Copy & Clear buttons.
 * - High-performance monospace [RecyclerView] bound live to [com.craftglass.mcserver.runtime.MinecraftServerEngine.consoleLines].
 * - Horizontal quick command bar + [GlassInput] & Send button.
 */
class ConsoleTabView(
    context: Context,
    private val host: HostCallbacks,
) : FrameLayout(context), ThemeableTab {

    private val app = CraftGlassApp.instance
    private var viewScope: CoroutineScope? = null
    private var uptimeTickerJob: Job? = null
    private var currentDark = GlassConfig.isDark

    private var latestRuntimeState: ServerRuntimeState = ServerRuntimeState.IDLE
    private var latestTunnelState: TunnelRuntimeState = TunnelRuntimeState.IDLE
    private var cachedLanIp: String? = null
    private var cachedPublicIpv6: String? = null
    private var installedInstances: List<ServerInstance> = emptyList()
    private var selectedIdleInstanceId: String? = null
    private var rawConsoleLines: List<ConsoleLine> = emptyList()
    private var filteredConsoleLines: List<ConsoleLine> = emptyList()
    private var activeFilter: ConsoleFilter = ConsoleFilter.ALL
    private var autoScrollEnabled: Boolean = true
    private var lastLineId: Long = -1L

    private val quickCommands = listOf(
        QuickCommandItem("list", "list", autoSend = true),
        QuickCommandItem("save-all", "save-all", autoSend = true),
        QuickCommandItem("say Hello", "say Hello", autoSend = true),
        QuickCommandItem("gamemode creative", "gamemode creative ", autoSend = false),
        QuickCommandItem("op", "op ", autoSend = false),
        QuickCommandItem("whitelist list", "whitelist list", autoSend = true),
        QuickCommandItem("stop", "stop", autoSend = true),
    )

    // Root container (bottom padding adapts smoothly for TabBar vs IME keyboard)
    private val rootLayout: LinearLayout

    // Status card views
    private val statusCard: GlassCard
    private lateinit var serverNameText: TextView
    private lateinit var serverMetaText: TextView
    private lateinit var statusBadge: GlassBadge
    private lateinit var lanPill: TextView
    private lateinit var publicEndpointPill: TextView
    private lateinit var playersPill: TextView
    private lateinit var uptimePill: TextView
    private lateinit var errorBannerText: TextView
    private lateinit var activeActionsRow: LinearLayout
    private lateinit var stopServerBtn: GlassButton
    private lateinit var killServerBtn: GlassButton
    private lateinit var idleActionsContainer: LinearLayout
    private lateinit var idleServerSelect: GlassSelect
    private lateinit var startIdleServerBtn: GlassButton
    private lateinit var openServersListBtn: GlassButton
    private lateinit var noServerHintRow: LinearLayout
    private lateinit var noServerHintText: TextView
    private lateinit var goDeployBtn: GlassButton

    // Filter & utility bar views
    private val filterPills = LinkedHashMap<ConsoleFilter, TextView>()
    private lateinit var autoScrollPill: TextView
    private lateinit var copyLogPill: TextView
    private lateinit var clearLogPill: TextView

    // Console RecyclerView views
    private val consoleSurfaceFrame: FrameLayout
    private lateinit var consoleRecycler: RecyclerView
    private lateinit var consoleLayoutManager: LinearLayoutManager
    private lateinit var consoleAdapter: ConsoleLineAdapter
    private lateinit var emptyConsoleText: TextView
    private lateinit var jumpToBottomPill: TextView

    // Quick commands & input views
    private val quickCommandChips = mutableListOf<TextView>()
    private lateinit var commandInput: GlassInput
    private lateinit var sendCommandBtn: GlassButton

    init {
        clipChildren = false
        clipToPadding = false

        rootLayout = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(14.dp(context), 10.dp(context), 14.dp(context), 100.dp(context))
            clipChildren = false
            clipToPadding = false
        }

        // Adapt bottom padding cleanly when soft keyboard (IME) opens
        // (MainActivity already lifts pagesContainer by ime.bottom and hides GlassTabBar while IME is open)
        ViewCompat.setOnApplyWindowInsetsListener(this) { _, insets ->
            val imeVisible = insets.isVisible(WindowInsetsCompat.Type.ime())
            val targetBottom = if (imeVisible) 6.dp(context) else 100.dp(context)
            if (rootLayout.paddingBottom != targetBottom) {
                rootLayout.setPadding(
                    rootLayout.paddingLeft,
                    rootLayout.paddingTop,
                    rootLayout.paddingRight,
                    targetBottom,
                )
            }
            insets
        }

        // 1. Active server status card
        statusCard = buildStatusCard()
        rootLayout.addView(
            statusCard,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = 10.dp(context)
            },
        )

        // 2. Log filter + tools bar (aligned to 20dp visual card edge)
        rootLayout.addView(
            buildFilterToolbar(),
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                leftMargin = 6.dp(context)
                rightMargin = 6.dp(context)
                bottomMargin = 8.dp(context)
            },
        )

        // 3. Monospace console surface + RecyclerView (aligned to 20dp visual card edge)
        consoleSurfaceFrame = buildConsoleSurface()
        rootLayout.addView(
            consoleSurfaceFrame,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f).apply {
                leftMargin = 6.dp(context)
                rightMargin = 6.dp(context)
                bottomMargin = 8.dp(context)
            },
        )

        // 4. Quick commands horizontal strip
        rootLayout.addView(
            buildQuickCommandBar(),
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                leftMargin = 6.dp(context)
                rightMargin = 6.dp(context)
                bottomMargin = 2.dp(context)
            },
        )

        // 5. Command input + send button
        rootLayout.addView(
            buildCommandInputRow(),
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT),
        )

        addView(rootLayout, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        applyTheme(currentDark)
    }

    private fun buildStatusCard(): GlassCard {
        val card = GlassCard(context).apply {
            clearExplicitSurface()
            cornerRadiusDp = 24f
            setPadding(22.dp(context), 20.dp(context), 22.dp(context), 19.dp(context))
        }

        val col = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
        }

        // Title + Status Badge row
        val headerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val nameCol = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        serverNameText = makeGlassLabel(
            context = context,
            text = "未启动服务端",
            sizeSp = 16f,
            bold = true,
            color = CraftThemeColors.textPrimary(currentDark),
            maxLines = 1,
        )
        serverMetaText = makeGlassLabel(
            context = context,
            text = "选择已安装的服务端即可一键开启局域网联机",
            sizeSp = 11.5f,
            color = CraftThemeColors.textSecondary(currentDark),
            maxLines = 1,
        ).apply { setPadding(0, 2.dp(context), 0, 0) }
        nameCol.addView(serverNameText)
        nameCol.addView(serverMetaText)
        headerRow.addView(nameCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            rightMargin = 8.dp(context)
        })

        statusBadge = GlassBadge(context).apply {
            text = "已停止"
            marquee = false
            tintColor = CraftThemeColors.statusColor(ServerStatus.STOPPED, currentDark)
            tintMix = 0.85f
        }
        headerRow.addView(statusBadge)
        col.addView(headerRow)

        // Metrics pills row (LAN IP tap-to-copy, Players, Uptime)
        val metricsScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            setPadding(0, 8.dp(context), 0, 6.dp(context))
        }
        val metricsRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        lanPill = makePillTag(context, "局域网 --", CraftThemeColors.cyan(currentDark), currentDark).apply {
            isClickable = true
            isFocusable = true
            setOnClickListener {
                glassHapticClick()
                val activeInst = installedInstances.firstOrNull { it.id == latestRuntimeState.instanceId }
                val displayInst = if (latestRuntimeState.status.isActive) activeInst else (activeInst ?: resolveSelectedIdleInstance())
                val port = displayInst?.port ?: latestRuntimeState.port
                val knownIp = latestRuntimeState.lanAddress ?: cachedLanIp
                if (knownIp != null) {
                    host.copyToClipboard("局域网联机地址", NetworkUtils.formatLanEndpoint(knownIp, port))
                } else {
                    viewScope?.launch {
                        val ip = withContext(Dispatchers.IO) { NetworkUtils.getActiveLanIpv4Address() }
                        cachedLanIp = ip
                        refreshStatusCard()
                        host.copyToClipboard("局域网联机地址", NetworkUtils.formatLanEndpoint(ip, port))
                    } ?: host.copyToClipboard("局域网联机地址", NetworkUtils.formatLanEndpoint(null, port))
                }
            }
        }
        publicEndpointPill = makePillTag(context, "", CraftThemeColors.emerald(currentDark), currentDark).apply {
            isClickable = true
            isFocusable = true
            visibility = View.GONE
            setOnClickListener {
                glassHapticClick()
                val tunnel = latestTunnelState
                if (tunnel.status == TunnelStatus.CONNECTED && tunnel.publicAddress.isNotBlank()) {
                    host.copyToClipboard("公网穿透联机地址", tunnel.publicAddress)
                } else {
                    val ip6 = cachedPublicIpv6
                    if (!ip6.isNullOrBlank()) {
                        val activeInst = installedInstances.firstOrNull { it.id == latestRuntimeState.instanceId }
                        val displayInst = if (latestRuntimeState.status.isActive) activeInst else (activeInst ?: resolveSelectedIdleInstance())
                        val port = displayInst?.port ?: latestRuntimeState.port
                        host.copyToClipboard("公网 IPv6 直连地址", NetworkUtils.formatHostPort(ip6, port))
                    }
                }
            }
        }
        playersPill = makePillTag(context, "在线 0/20", CraftThemeColors.emerald(currentDark), currentDark).apply {
            isClickable = true
            isFocusable = true
            setOnClickListener {
                val players = latestRuntimeState.onlinePlayers
                if (players.isEmpty()) {
                    host.showToast("当前暂无在线玩家")
                } else {
                    host.showToast("在线玩家 (${players.size})", players.joinToString("、"))
                }
            }
        }
        uptimePill = makePillTag(context, "运行 00:00", CraftThemeColors.purple(currentDark), currentDark).apply {
            visibility = View.GONE
        }

        metricsRow.addView(
            lanPill,
            LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                rightMargin = 6.dp(context)
            },
        )
        metricsRow.addView(
            publicEndpointPill,
            LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                rightMargin = 6.dp(context)
            },
        )
        metricsRow.addView(
            playersPill,
            LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                rightMargin = 6.dp(context)
            },
        )
        metricsRow.addView(uptimePill)
        metricsScroll.addView(metricsRow)
        col.addView(metricsScroll)

        // Error banner (hidden unless runtimeState.errorMessage != null)
        errorBannerText = makeGlassLabel(
            context = context,
            text = "",
            sizeSp = 12f,
            color = CraftThemeColors.red(currentDark),
            maxLines = 2,
        ).apply {
            setPadding(10.dp(context), 6.dp(context), 10.dp(context), 6.dp(context))
            visibility = View.GONE
        }
        col.addView(
            errorBannerText,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = 6.dp(context)
            },
        )

        // Active server controls (Stop + Force Kill)
        activeActionsRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
        }
        stopServerBtn = GlassButton(context).apply {
            text = "安全停止"
            buttonSize = GlassButtonSize.SM
            material = GlassMaterial.TINTED
            tintColor = CraftThemeColors.amber(currentDark)
            tintMix = 0.80f
            shadowInsetDp = 4f
            pull = false
            onClick = {
                app.appScope.launch { app.serverEngine.stopServer() }
                host.showToast("正在安全停止服务端", "正在保存世界并关闭进程…")
            }
        }
        killServerBtn = GlassButton(context).apply {
            text = "强制结束"
            buttonSize = GlassButtonSize.SM
            material = GlassMaterial.TINTED
            tintColor = CraftThemeColors.red(currentDark)
            tintMix = 0.80f
            shadowInsetDp = 4f
            pull = false
            onClick = {
                GlassDialog.show(
                    activity = host.requireActivity(),
                    title = "强制结束服务端？",
                    description = "强制终止进程不会执行存档保存，仅建议在服务端无响应卡死时使用。",
                    confirmText = "强制结束",
                    cancelText = "取消",
                    onConfirm = {
                        app.appScope.launch { app.serverEngine.killServer() }
                    },
                )
            }
        }
        activeActionsRow.addView(stopServerBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            rightMargin = 6.dp(context)
        })
        activeActionsRow.addView(killServerBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        col.addView(activeActionsRow)

        // Idle server quick-start controls (picker + start + jump to Servers tab)
        idleActionsContainer = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
        }
        idleServerSelect = GlassSelect(context).apply {
            placeholder = "选择服务端"
            buttonSize = GlassButtonSize.SM
            shadowInsetDp = 4f
            pull = false
            onOptionSelected = { idx, _ ->
                selectedIdleInstanceId = installedInstances.getOrNull(idx)?.id
                refreshStatusCard()
            }
        }
        startIdleServerBtn = GlassButton(context).apply {
            text = "启动"
            buttonSize = GlassButtonSize.SM
            icon = GlassIconType.PLAY
            material = GlassMaterial.TINTED
            tintColor = CraftThemeColors.emerald(currentDark)
            tintMix = 0.84f
            shadowInsetDp = 4f
            pull = false
            onClick = {
                val target = resolveSelectedIdleInstance()
                if (target != null) {
                    host.openServerStartFlow(target)
                } else {
                    host.switchTab(0)
                }
            }
        }
        openServersListBtn = GlassButton(context).apply {
            text = "列表"
            buttonSize = GlassButtonSize.SM
            shadowInsetDp = 4f
            pull = false
            onClick = { host.switchTab(0) }
        }
        idleActionsContainer.addView(idleServerSelect, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            rightMargin = 4.dp(context)
        })
        idleActionsContainer.addView(startIdleServerBtn, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            rightMargin = 4.dp(context)
        })
        idleActionsContainer.addView(openServersListBtn, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        col.addView(idleActionsContainer)

        // Empty-servers prompt
        noServerHintRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
        }
        noServerHintText = makeGlassLabel(
            context = context,
            text = "还没有已安装的服务端实例",
            sizeSp = 12.5f,
            color = CraftThemeColors.textSecondary(currentDark),
        )
        goDeployBtn = GlassButton(context).apply {
            text = "去部署整合包"
            buttonSize = GlassButtonSize.XS
            material = GlassMaterial.TINTED
            tintColor = CraftThemeColors.emerald(currentDark)
            tintMix = 0.82f
            shadowInsetDp = 4f
            pull = false
            onClick = { host.switchTab(1) }
        }
        noServerHintRow.addView(noServerHintText, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        noServerHintRow.addView(goDeployBtn)
        col.addView(noServerHintRow)

        card.addView(col)
        return card
    }

    private fun buildFilterToolbar(): View {
        val scroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            clipToPadding = false
        }
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(2.dp(context), 0, 2.dp(context), 0)
        }

        ConsoleFilter.entries.forEach { filter ->
            val pill = makeCompactPill(filter.label) {
                glassHapticClick()
                if (activeFilter != filter) {
                    activeFilter = filter
                    updateFilterToolbarStyles()
                    applyFilterAndUpdateAdapter(forceScrollToBottom = autoScrollEnabled)
                }
            }
            filterPills[filter] = pill
            row.addView(
                pill,
                LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, 30.dp(context)).apply {
                    rightMargin = 6.dp(context)
                },
            )
        }

        autoScrollPill = makeCompactPill("自动滚动: 开") {
            glassHapticClick()
            autoScrollEnabled = !autoScrollEnabled
            updateFilterToolbarStyles()
            if (autoScrollEnabled) {
                scrollToConsoleBottom(smooth = true)
            }
        }
        row.addView(
            autoScrollPill,
            LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, 30.dp(context)).apply {
                rightMargin = 6.dp(context)
            },
        )

        copyLogPill = makeCompactPill("复制日志") {
            glassHapticClick()
            if (filteredConsoleLines.isEmpty()) {
                host.showToast("当前没有可复制的日志")
            } else {
                val text = filteredConsoleLines.joinToString("\n") { line ->
                    "[${formatTimestamp(line.timestampMs)}] [${line.level.name}] ${line.rawText}"
                }
                host.copyToClipboard("Minecraft 服务端控制台日志", text)
            }
        }
        row.addView(
            copyLogPill,
            LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, 30.dp(context)).apply {
                rightMargin = 6.dp(context)
            },
        )

        clearLogPill = makeCompactPill("清空") {
            glassHapticClick()
            if (rawConsoleLines.isNotEmpty()) {
                app.serverEngine.clearConsole()
                host.showToast("已清空控制台日志")
            }
        }
        row.addView(
            clearLogPill,
            LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, 30.dp(context)),
        )

        scroll.addView(row)
        return scroll
    }

    private fun buildConsoleSurface(): FrameLayout {
        val frame = FrameLayout(context)

        consoleLayoutManager = LinearLayoutManager(context).apply {
            stackFromEnd = false
        }
        consoleAdapter = ConsoleLineAdapter(
            isDarkInitial = currentDark,
            onLineLongClick = { line ->
                host.copyToClipboard("控制台日志行", line.rawText)
            },
        )
        consoleRecycler = RecyclerView(context).apply {
            layoutManager = consoleLayoutManager
            adapter = consoleAdapter
            itemAnimator = null
            setItemViewCacheSize(12)
            clipToPadding = false
            clipChildren = true
            setPadding(12.dp(context), 10.dp(context), 12.dp(context), 28.dp(context))
            overScrollMode = View.OVER_SCROLL_NEVER
            addOnScrollListener(object : RecyclerView.OnScrollListener() {
                override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                    if (newState == RecyclerView.SCROLL_STATE_DRAGGING) {
                        val atBottom = !recyclerView.canScrollVertically(1)
                        if (!atBottom && autoScrollEnabled) {
                            autoScrollEnabled = false
                            updateFilterToolbarStyles()
                        }
                    }
                }

                override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                    val canScrollDown = recyclerView.canScrollVertically(1)
                    jumpToBottomPill.visibility = if (canScrollDown && filteredConsoleLines.size > 10) {
                        View.VISIBLE
                    } else {
                        View.GONE
                    }
                    if (!canScrollDown && !autoScrollEnabled && dy > 0) {
                        autoScrollEnabled = true
                        updateFilterToolbarStyles()
                    }
                }
            })
        }
        frame.addView(consoleRecycler, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        emptyConsoleText = makeGlassLabel(
            context = context,
            text = "控制台就绪\n启动 Minecraft 服务端后，实时 stdout / stderr 输出将显示在此处。",
            sizeSp = 12.5f,
            color = CraftThemeColors.textMuted(currentDark),
        ).apply {
            gravity = Gravity.CENTER
            typeface = Typeface.MONOSPACE
            setLineSpacing(4f.dpF(context), 1f)
            setPadding(24.dp(context), 24.dp(context), 24.dp(context), 24.dp(context))
        }
        frame.addView(emptyConsoleText, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER))

        jumpToBottomPill = makeCompactPill("↓ 回到底部") {
            glassHapticClick()
            autoScrollEnabled = true
            updateFilterToolbarStyles()
            scrollToConsoleBottom(smooth = true)
        }.apply {
            visibility = View.GONE
        }
        frame.addView(
            jumpToBottomPill,
            LayoutParams(LayoutParams.WRAP_CONTENT, 30.dp(context), Gravity.BOTTOM or Gravity.END).apply {
                rightMargin = 10.dp(context)
                bottomMargin = 10.dp(context)
            },
        )

        return frame
    }

    private fun buildQuickCommandBar(): View {
        val scroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            clipToPadding = false
        }
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(2.dp(context), 2.dp(context), 2.dp(context), 2.dp(context))
        }

        quickCommands.forEach { qc ->
            val chip = makeCompactPill(qc.label) {
                glassHapticClick()
                handleQuickCommandTap(qc)
            }.apply {
                typeface = Typeface.MONOSPACE
            }
            quickCommandChips.add(chip)
            row.addView(
                chip,
                LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, 30.dp(context)).apply {
                    rightMargin = 6.dp(context)
                },
            )
        }
        scroll.addView(row)
        return scroll
    }

    private fun buildCommandInputRow(): LinearLayout {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
            clipToPadding = false
        }

        commandInput = GlassInput(context).apply {
            hint = "输入指令（如 list、op 玩家）"
            editText.imeOptions = EditorInfo.IME_ACTION_SEND
            editText.setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEND || actionId == EditorInfo.IME_ACTION_DONE) {
                    submitInputCommand()
                    true
                } else {
                    false
                }
            }
        }
        sendCommandBtn = GlassButton(context).apply {
            text = "发送"
            buttonSize = GlassButtonSize.MD
            material = GlassMaterial.TINTED
            tintColor = CraftThemeColors.cyan(currentDark)
            tintMix = 0.84f
            shadowInsetDp = 4f
            pull = false
            onClick = { submitInputCommand() }
        }

        row.addView(commandInput, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            rightMargin = 4.dp(context)
        })
        row.addView(sendCommandBtn, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        return row
    }

    private fun makeCompactPill(label: String, onTap: () -> Unit): TextView = TextView(context).apply {
        text = label
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        gravity = Gravity.CENTER
        setSingleLine(true)
        includeFontPadding = false
        setPadding(11.dp(context), 0, 11.dp(context), 0)
        isClickable = true
        isFocusable = true
        setOnClickListener { onTap() }
    }

    private fun handleQuickCommandTap(item: QuickCommandItem) {
        if (!latestRuntimeState.status.isActive) {
            host.showToast("服务端未运行", "请先启动服务端后再发送指令", isError = true)
            return
        }
        if (!item.autoSend) {
            commandInput.text = item.command
            commandInput.editText.requestFocus()
            commandInput.editText.setSelection(commandInput.text.length)
            return
        }
        if (item.command == "stop") {
            app.appScope.launch { app.serverEngine.stopServer() }
            host.showToast("已发送 stop 指令", "正在安全关闭服务端…")
        } else {
            executeConsoleCommand(item.command)
        }
    }

    private fun submitInputCommand() {
        val cmd = commandInput.text.trim().removePrefix("/")
        if (cmd.isEmpty()) return
        if (!latestRuntimeState.status.isActive) {
            host.showToast("服务端未运行", "请先启动服务端后再发送指令", isError = true)
            return
        }
        commandInput.text = ""
        if (cmd.equals("stop", ignoreCase = true)) {
            app.appScope.launch { app.serverEngine.stopServer() }
        } else {
            executeConsoleCommand(cmd)
        }
    }

    private fun executeConsoleCommand(cmd: String) {
        viewScope?.launch {
            val res = app.serverEngine.sendCommand(cmd)
            res.onFailure { err ->
                host.showToast("发送指令失败", err.message ?: "无法写入进程输入流", isError = true)
            }
        }
    }

    private fun resolveSelectedIdleInstance(): ServerInstance? {
        if (installedInstances.isEmpty()) return null
        return installedInstances.firstOrNull { it.id == selectedIdleInstanceId }
            ?: installedInstances.firstOrNull { it.id == latestRuntimeState.instanceId }
            ?: installedInstances.first()
    }

    private fun refreshStatusCard() {
        val state = latestRuntimeState
        val isActive = state.status.isActive
        val activeInst = installedInstances.firstOrNull { it.id == state.instanceId }
        val idleInst = resolveSelectedIdleInstance()
        val displayInst = if (isActive) activeInst else (activeInst ?: idleInst)

        serverNameText.text = displayInst?.name ?: "未启动服务端"
        serverMetaText.text = if (displayInst != null) {
            "${displayInst.loader.displayName} ${displayInst.mcVersion} · Java ${displayInst.requiredJavaVersion} · ${formatRamMb(displayInst.maxRamMb)}"
        } else {
            "请先部署整合包或服务端核心"
        }

        statusBadge.text = CraftThemeColors.statusLabel(state.status)
        statusBadge.tintColor = CraftThemeColors.statusColor(state.status, currentDark)

        val lanIp = state.lanAddress ?: cachedLanIp
        val port = displayInst?.port ?: state.port
        lanPill.text = "⧉ ${NetworkUtils.formatLanEndpoint(lanIp, port)}"
        refreshPublicEndpointPill(port)
        playersPill.text = "在线 ${state.onlinePlayers.size}/${state.maxPlayers}"

        val startedAt = state.startedAtMs
        if (isActive && startedAt != null) {
            val tpsPart = state.tpsHint?.let { String.format(Locale.US, " · TPS %.1f", it) }.orEmpty()
            uptimePill.text = "运行 ${formatUptime(startedAt)}$tpsPart"
            uptimePill.visibility = View.VISIBLE
        } else {
            uptimePill.visibility = View.GONE
        }

        if (!state.errorMessage.isNullOrBlank()) {
            errorBannerText.text = "⚠ ${state.errorMessage}"
            errorBannerText.visibility = View.VISIBLE
        } else {
            errorBannerText.visibility = View.GONE
        }

        if (isActive) {
            activeActionsRow.visibility = View.VISIBLE
            idleActionsContainer.visibility = View.GONE
            noServerHintRow.visibility = View.GONE
            stopServerBtn.isEnabled = state.status != ServerStatus.STOPPING
            stopServerBtn.text = if (state.status == ServerStatus.STOPPING) "正在停止…" else "安全停止"
        } else if (installedInstances.isNotEmpty()) {
            activeActionsRow.visibility = View.GONE
            idleActionsContainer.visibility = View.VISIBLE
            noServerHintRow.visibility = View.GONE

            val visibleList = installedInstances.take(10)
            val labels = visibleList.map { "${it.name} (${it.mcVersion})" }
            val idx = visibleList.indexOfFirst { it.id == idleInst?.id }.coerceAtLeast(0)
            selectedIdleInstanceId = visibleList[idx].id
            if (idleServerSelect.options != labels) {
                idleServerSelect.options = labels
            }
            if (idleServerSelect.selectedIndex != idx) {
                idleServerSelect.selectedIndex = idx
            }
        } else {
            activeActionsRow.visibility = View.GONE
            idleActionsContainer.visibility = View.GONE
            noServerHintRow.visibility = View.VISIBLE
        }

        sendCommandBtn.isEnabled = isActive
        syncUptimeTicker()
    }

    private fun refreshPublicEndpointPill(port: Int) {
        val tunnel = latestTunnelState
        val ip6 = cachedPublicIpv6
        when {
            tunnel.status == TunnelStatus.CONNECTED && tunnel.publicAddress.isNotBlank() -> {
                publicEndpointPill.text = "⧉ 公网：${tunnel.publicAddress}"
                updatePillTag(publicEndpointPill, CraftThemeColors.emerald(currentDark), currentDark)
                publicEndpointPill.visibility = View.VISIBLE
            }
            !ip6.isNullOrBlank() -> {
                publicEndpointPill.text = "⧉ IPv6：${NetworkUtils.formatHostPort(ip6, port)}"
                updatePillTag(publicEndpointPill, CraftThemeColors.purple(currentDark), currentDark)
                publicEndpointPill.visibility = View.VISIBLE
            }
            else -> {
                publicEndpointPill.visibility = View.GONE
            }
        }
    }

    private fun syncUptimeTicker() {
        val shouldTick = latestRuntimeState.status.isActive && latestRuntimeState.startedAtMs != null && isAttachedToWindow
        if (shouldTick) {
            if (uptimeTickerJob?.isActive != true) {
                uptimeTickerJob = viewScope?.launch {
                    while (isActive) {
                        val started = latestRuntimeState.startedAtMs
                        if (started != null && latestRuntimeState.status.isActive) {
                            val tpsPart = latestRuntimeState.tpsHint
                                ?.let { String.format(Locale.US, " · TPS %.1f", it) }
                                .orEmpty()
                            uptimePill.text = "运行 ${formatUptime(started)}$tpsPart"
                        }
                        delay(1000L)
                    }
                }
            }
        } else {
            uptimeTickerJob?.cancel()
            uptimeTickerJob = null
        }
    }

    private fun applyFilterAndUpdateAdapter(forceScrollToBottom: Boolean) {
        filteredConsoleLines = when (activeFilter) {
            ConsoleFilter.ALL -> rawConsoleLines
            ConsoleFilter.WARN_ERROR -> rawConsoleLines.filter {
                it.level == ConsoleLogLevel.WARN || it.level == ConsoleLogLevel.ERROR
            }
            ConsoleFilter.COMMANDS -> rawConsoleLines.filter {
                it.level == ConsoleLogLevel.COMMAND || it.level == ConsoleLogLevel.SYSTEM
            }
        }

        val newLastId = filteredConsoleLines.lastOrNull()?.id ?: -1L
        val appendedCount = if (newLastId != lastLineId) {
            (newLastId - lastLineId).coerceAtLeast(0L)
        } else {
            0L
        }
        lastLineId = newLastId

        consoleAdapter.submitLines(filteredConsoleLines)
        emptyConsoleText.visibility = if (filteredConsoleLines.isEmpty()) View.VISIBLE else View.GONE
        if (filteredConsoleLines.isEmpty()) {
            emptyConsoleText.text = when (activeFilter) {
                ConsoleFilter.ALL -> "控制台就绪\n启动 Minecraft 服务端后，实时输出将显示在此处。"
                ConsoleFilter.WARN_ERROR -> "当前暂无警告或错误日志。"
                ConsoleFilter.COMMANDS -> "当前暂无已执行的指令记录。"
            }
            jumpToBottomPill.visibility = View.GONE
            return
        }

        if (forceScrollToBottom || (autoScrollEnabled && appendedCount > 0L)) {
            scrollToConsoleBottom(smooth = appendedCount in 1L..2L)
        }
    }

    private fun scrollToConsoleBottom(smooth: Boolean) {
        val lastIdx = consoleAdapter.itemCount - 1
        if (lastIdx < 0) return
        if (smooth) {
            consoleRecycler.smoothScrollToPosition(lastIdx)
        } else {
            consoleLayoutManager.scrollToPositionWithOffset(lastIdx, 0)
        }
        jumpToBottomPill.visibility = View.GONE
    }

    private fun updateFilterToolbarStyles() {
        val accentCyan = CraftThemeColors.cyan(currentDark)
        val accentEmerald = CraftThemeColors.emerald(currentDark)

        filterPills.forEach { (filter, pill) ->
            val selected = filter == activeFilter
            stylePillButton(pill, selected, accentCyan)
        }

        autoScrollPill.text = if (autoScrollEnabled) "自动滚动: 开" else "自动滚动: 关"
        stylePillButton(autoScrollPill, autoScrollEnabled, accentEmerald)
        stylePillButton(copyLogPill, false, accentCyan)
        stylePillButton(clearLogPill, false, CraftThemeColors.red(currentDark))
        stylePillButton(jumpToBottomPill, true, accentCyan)
    }

    private fun stylePillButton(pill: TextView, active: Boolean, accentColor: Int) {
        val bg = (pill.background as? GradientDrawable) ?: GradientDrawable().also {
            it.cornerRadius = 999f.dpF(context)
            pill.background = it
        }
        if (active) {
            bg.setColor(withAlpha(accentColor, if (currentDark) 0.28f else 0.18f))
            bg.setStroke(1.dp(context), withAlpha(accentColor, 0.70f))
            pill.setTextColor(accentColor)
        } else {
            bg.setColor(CraftThemeColors.chipSurface(currentDark))
            bg.setStroke(1.dp(context), CraftThemeColors.chipStroke(currentDark))
            pill.setTextColor(CraftThemeColors.textSecondary(currentDark))
        }
    }

    private fun formatTimestamp(ms: Long): String {
        val sdf = SimpleDateFormat("HH:mm:ss", Locale.US)
        return sdf.format(Date(ms))
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        viewScope?.cancel()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        viewScope = scope

        scope.launch {
            val (ip4, ip6) = withContext(Dispatchers.IO) {
                NetworkUtils.getActiveLanIpv4Address() to NetworkUtils.getActivePublicIpv6Address()
            }
            if (ip4 != cachedLanIp || ip6 != cachedPublicIpv6) {
                cachedLanIp = ip4
                cachedPublicIpv6 = ip6
                refreshStatusCard()
            }
        }
        scope.launch {
            app.tunnelManager.runtimeState.collect { tunnel ->
                latestTunnelState = tunnel
                refreshStatusCard()
            }
        }
        scope.launch {
            app.serverRepo.instances.collect { list ->
                installedInstances = list
                refreshStatusCard()
            }
        }
        scope.launch {
            app.serverEngine.runtimeState.collect { state ->
                latestRuntimeState = state
                refreshStatusCard()
            }
        }
        scope.launch {
            app.serverEngine.consoleLines.collect { lines ->
                rawConsoleLines = lines
                applyFilterAndUpdateAdapter(forceScrollToBottom = false)
            }
        }
    }

    override fun onDetachedFromWindow() {
        uptimeTickerJob?.cancel()
        uptimeTickerJob = null
        viewScope?.cancel()
        viewScope = null
        super.onDetachedFromWindow()
    }

    override fun applyTheme(isDark: Boolean) {
        currentDark = isDark

        serverNameText.setTextColor(CraftThemeColors.textPrimary(isDark))
        serverMetaText.setTextColor(CraftThemeColors.textSecondary(isDark))
        noServerHintText.setTextColor(CraftThemeColors.textSecondary(isDark))
        statusBadge.tintColor = CraftThemeColors.statusColor(latestRuntimeState.status, isDark)
        updatePillTag(lanPill, CraftThemeColors.cyan(isDark), isDark)
        val activeInst = installedInstances.firstOrNull { it.id == latestRuntimeState.instanceId }
        val displayInst = if (latestRuntimeState.status.isActive) activeInst else (activeInst ?: resolveSelectedIdleInstance())
        refreshPublicEndpointPill(displayInst?.port ?: latestRuntimeState.port)
        updatePillTag(playersPill, CraftThemeColors.emerald(isDark), isDark)
        updatePillTag(uptimePill, CraftThemeColors.purple(isDark), isDark)

        val errBg = (errorBannerText.background as? GradientDrawable) ?: GradientDrawable().also {
            it.cornerRadius = 10f.dpF(context)
            errorBannerText.background = it
        }
        errBg.setColor(withAlpha(CraftThemeColors.red(isDark), if (isDark) 0.16f else 0.10f))
        errBg.setStroke(1.dp(context), withAlpha(CraftThemeColors.red(isDark), 0.34f))
        errorBannerText.setTextColor(CraftThemeColors.red(isDark))

        stopServerBtn.tintColor = CraftThemeColors.amber(isDark)
        killServerBtn.tintColor = CraftThemeColors.red(isDark)
        startIdleServerBtn.tintColor = CraftThemeColors.emerald(isDark)
        goDeployBtn.tintColor = CraftThemeColors.emerald(isDark)
        sendCommandBtn.tintColor = CraftThemeColors.cyan(isDark)

        updateFilterToolbarStyles()

        val consoleBg = (consoleSurfaceFrame.background as? GradientDrawable) ?: GradientDrawable().also {
            it.cornerRadius = 20f.dpF(context)
            consoleSurfaceFrame.background = it
        }
        consoleBg.setColor(CraftThemeColors.consoleSurface(isDark))
        consoleBg.setStroke(1.dp(context), CraftThemeColors.divider(isDark))
        emptyConsoleText.setTextColor(CraftThemeColors.textMuted(isDark))

        quickCommandChips.forEach { chip ->
            stylePillButton(chip, false, CraftThemeColors.cyan(isDark))
        }

        consoleAdapter.updateTheme(isDark)
    }

    // -------------------------------------------------------------------------
    // High-Performance Monospace Console Line Adapter
    // -------------------------------------------------------------------------
    private class ConsoleLineAdapter(
        isDarkInitial: Boolean,
        private val onLineLongClick: (ConsoleLine) -> Unit,
    ) : RecyclerView.Adapter<ConsoleLineAdapter.LineHolder>() {

        private var lines: List<ConsoleLine> = emptyList()
        private var isDark: Boolean = isDarkInitial
        private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.US)

        init {
            setHasStableIds(true)
        }

        fun submitLines(newLines: List<ConsoleLine>) {
            val prevSize = lines.size
            val prevFirstId = lines.firstOrNull()?.id
            val prevLastId = lines.lastOrNull()?.id
            val newFirstId = newLines.firstOrNull()?.id
            val newLastId = newLines.lastOrNull()?.id

            if (prevSize == newLines.size && prevFirstId == newFirstId && prevLastId == newLastId) {
                return
            }

            lines = newLines

            // Fast-path incremental insert when lines were only appended to the tail
            if (prevSize > 0 && newLines.size > prevSize && prevFirstId == newFirstId) {
                notifyItemRangeInserted(prevSize, newLines.size - prevSize)
            } else {
                notifyDataSetChanged()
            }
        }

        fun updateTheme(dark: Boolean) {
            isDark = dark
            if (itemCount > 0) {
                notifyItemRangeChanged(0, itemCount, PAYLOAD_THEME)
            }
        }

        override fun getItemId(position: Int): Long = lines[position].id

        override fun getItemCount(): Int = lines.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): LineHolder {
            val ctx = parent.context
            val tv = TextView(ctx).apply {
                typeface = Typeface.MONOSPACE
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                setLineSpacing(2f.dpF(ctx), 1f)
                includeFontPadding = false
                setPadding(2.dp(ctx), 2.dp(ctx), 2.dp(ctx), 2.dp(ctx))
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                )
            }
            return LineHolder(tv)
        }

        override fun onBindViewHolder(holder: LineHolder, position: Int) {
            holder.bind(lines[position], isDark)
        }

        override fun onBindViewHolder(
            holder: LineHolder,
            position: Int,
            payloads: MutableList<Any>,
        ) {
            holder.bind(lines[position], isDark)
        }

        inner class LineHolder(private val textView: TextView) : RecyclerView.ViewHolder(textView) {
            private var currentLine: ConsoleLine? = null

            init {
                textView.setOnLongClickListener {
                    currentLine?.let(onLineLongClick)
                    true
                }
            }

            fun bind(line: ConsoleLine, dark: Boolean) {
                currentLine = line
                val timeStr = timeFormat.format(Date(line.timestampMs))
                val prefix = when (line.level) {
                    ConsoleLogLevel.COMMAND -> "$timeStr > "
                    ConsoleLogLevel.SYSTEM -> "$timeStr [系统] "
                    else -> "$timeStr "
                }
                val ssb = SpannableStringBuilder()
                ssb.append(prefix)
                ssb.setSpan(
                    ForegroundColorSpan(CraftThemeColors.textMuted(dark)),
                    0,
                    timeStr.length,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                )
                val bodyColor = CraftThemeColors.consoleTextColor(line.level, dark)
                if (prefix.length > timeStr.length) {
                    ssb.setSpan(
                        ForegroundColorSpan(bodyColor),
                        timeStr.length,
                        prefix.length,
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                    )
                }
                val bodyStart = ssb.length
                ssb.append(line.rawText)
                ssb.setSpan(
                    ForegroundColorSpan(bodyColor),
                    bodyStart,
                    ssb.length,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                )
                textView.text = ssb
            }
        }
    }

    companion object {
        private const val PAYLOAD_THEME = "theme"
    }
}
