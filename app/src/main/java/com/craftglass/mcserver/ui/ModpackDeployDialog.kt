package com.craftglass.mcserver.ui

import android.app.Activity
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import com.craftglass.mcserver.CraftGlassApp
import com.craftglass.mcserver.model.InstallProgress
import com.craftglass.mcserver.model.InstallStage
import com.craftglass.mcserver.model.JreDownloadProgress
import com.craftglass.mcserver.model.JreDownloadStage
import com.craftglass.mcserver.model.JreVersion
import com.craftglass.mcserver.model.ModpackSummary
import com.craftglass.mcserver.model.ModpackVersion
import com.craftglass.mcserver.model.ServerCoreOption
import com.craftglass.mcserver.model.ServerInstance
import com.craftglass.mcserver.model.ServerLoader
import com.craftglass.mcserver.modpack.McVersionUtils
import dev.liquidglass.components.GlassButton
import dev.liquidglass.components.GlassButtonSize
import dev.liquidglass.components.GlassInput
import dev.liquidglass.components.GlassSelect
import dev.liquidglass.components.GlassSlider
import dev.liquidglass.components.GlassSwitch
import dev.liquidglass.core.GlassBackdropLayout
import dev.liquidglass.core.GlassConfig
import dev.liquidglass.core.GlassCounter
import dev.liquidglass.core.GlassDrawParams
import dev.liquidglass.core.GlassIconType
import dev.liquidglass.core.GlassMaterial
import dev.liquidglass.core.GlassOptics
import dev.liquidglass.core.GlassRenderer
import dev.liquidglass.core.GlassSurface
import dev.liquidglass.core.SpringParams
import dev.liquidglass.core.SpringState
import dev.liquidglass.core.dp
import dev.liquidglass.core.dpPx
import dev.liquidglass.core.glassHapticClick
import dev.liquidglass.core.withAlpha
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.lang.ref.WeakReference
import java.util.Locale

enum class LocalImportKind(val label: String, val badgeText: String) {
    MRPACK("Modrinth 整合包 (.mrpack)", ".mrpack"),
    ZIP("服务端压缩包 (.zip)", ".zip"),
    JAR("独立核心 (.jar)", ".jar"),
}

sealed class DeployTarget {
    data class ModrinthModpack(
        val modpack: ModpackSummary,
        val initialMcVersion: String? = null,
        val initialLoader: ServerLoader? = null,
    ) : DeployTarget()

    data class ServerCore(
        val core: ServerCoreOption,
    ) : DeployTarget()

    data class LocalPackage(
        val uri: Uri,
        val fileName: String,
        val kind: LocalImportKind,
    ) : DeployTarget()
}

/**
 * Interactive Liquid Glass deployment modal for:
 * 1. Modrinth `.mrpack` modpacks (with live version fetching + auto JRE installation)
 * 2. Official / mirrored server cores (Paper / Purpur / Fabric / Forge / NeoForge / Vanilla)
 * 3. Local `.mrpack` / `.zip` / `.jar` imports
 *
 * Displays real-time multi-stage [InstallProgress] + [JreDownloadProgress] inside the modal
 * and offers one-tap "立即启动" or "查看列表" upon completion.
 */
object ModpackDeployDialog {

    fun show(
        host: HostCallbacks,
        target: DeployTarget,
        onInstalled: ((ServerInstance) -> Unit)? = null,
    ): () -> Unit {
        val activity = host.requireActivity()
        val root = activity.findViewById<ViewGroup>(android.R.id.content)
        val overlay = DeployDialogOverlay(
            activity = activity,
            host = host,
            target = target,
            onInstalled = onInstalled,
        )
        root.addView(
            overlay,
            ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        overlay.open()
        return { overlay.dismiss() }
    }
}

private class DeployDialogOverlay(
    private val activity: Activity,
    private val host: HostCallbacks,
    private val target: DeployTarget,
    private val onInstalled: ((ServerInstance) -> Unit)?,
) : FrameLayout(activity) {

    private val app = CraftGlassApp.instance
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val renderer = GlassRenderer()
    private val scrimPaint = Paint()

    private val openSpring = SpringState(0f, 0f)
    private val openParams = SpringParams(omega = 16f, zeta = 0.65f)
    private val closeParams = SpringParams(omega = 26f, zeta = 1.0f)

    private var springTarget = 1f
    private var closing = false
    private var removed = false
    private var animating = false
    private var lastFrameNs = 0L
    private var previousFocusRef: WeakReference<View>? = null
    private var backCallback: Any? = null
    private var backRegistered = false

    private var installJob: Job? = null
    private var progressCollectorJob: Job? = null
    private var jreProgressCollectorJob: Job? = null
    private var isInstalling = false
    private var installedInstance: ServerInstance? = null

    private var modpackVersions: List<ModpackVersion> = emptyList()
    private var selectedVersionIndex: Int = -1
    private var selectedLocalMcVersion: String = "1.21.1"
    private var selectedMaxRamMb: Int = 1536
    private var selectedAutoEula: Boolean = true
    private var selectedEnableIpv6: Boolean = true

    private var lastSpeedTimeMs: Long = 0L
    private var lastSpeedBytes: Long = 0L
    private var smoothedSpeedBps: Double = 0.0
    private var lastInstallerLogLine: String = ""

    private val minRamMb = 512
    private val totalDeviceRamMb = getDeviceTotalRamMb(activity)
    private val recommendedRamMb = getRecommendedMaxRamMb(activity)
    private val maxRamSliderMb = (totalDeviceRamMb * 0.65f).toInt().coerceIn(2048, 8192).let {
        ((it / 256) * 256).coerceAtLeast(2048)
    }

    // UI references
    private val paneWrapper: FrameLayout
    private val paneScroll: ScrollView
    private val paneContent: LinearLayout
    private val configContainer: LinearLayout
    private val progressContainer: LinearLayout
    private val resultContainer: LinearLayout

    // Config views
    private lateinit var nameInput: GlassInput
    private lateinit var ramValueLabel: TextView
    private lateinit var ramSlider: GlassSlider
    private lateinit var eulaSwitch: GlassSwitch
    private lateinit var ipv6Switch: GlassSwitch
    private lateinit var jreHintLabel: TextView
    private lateinit var startInstallButton: GlassButton
    private var versionLoadingRow: LinearLayout? = null
    private var versionErrorRow: LinearLayout? = null
    private var versionErrorText: TextView? = null
    private var versionSelect: GlassSelect? = null
    private var versionMetaRow: LinearLayout? = null

    // Progress views
    private lateinit var stageBadge: TextView
    private lateinit var percentCounter: GlassCounter
    private lateinit var progressTrack: FrameLayout
    private lateinit var progressFill: View
    private lateinit var progressMessage: TextView
    private lateinit var progressCurrentItem: TextView
    private lateinit var progressStatsRow: LinearLayout
    private lateinit var progressCountLabel: TextView
    private lateinit var progressBytesLabel: TextView
    private lateinit var jreSubCard: LinearLayout
    private lateinit var jreSubTitle: TextView
    private lateinit var jreSubProgressFill: View
    private lateinit var jreSubDetail: TextView
    private lateinit var installerLogTailLabel: TextView
    private lateinit var cancelInstallButton: GlassButton

    // Result views
    private lateinit var resultBadge: TextView
    private lateinit var resultTitle: TextView
    private lateinit var resultDetails: TextView
    private lateinit var resultPrimaryBtn: GlassButton
    private lateinit var resultSecondaryBtn: GlassButton

    private val themeListener: () -> Unit = { invalidate() }

    init {
        setWillNotDraw(false)
        clipChildren = false
        isFocusable = true
        isFocusableInTouchMode = true
        descendantFocusability = FOCUS_AFTER_DESCENDANTS

        val isDark = GlassConfig.isDark
        val settings = app.settingsStore.current
        selectedAutoEula = settings.autoAcceptEula
        selectedMaxRamMb = settings.defaultMaxRamMb.coerceIn(minRamMb, maxRamSliderMb)

        paneWrapper = FrameLayout(context).apply {
            alpha = 0f
            clipChildren = false
            clipToPadding = false
        }

        paneScroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            clipToPadding = false
        }

        paneContent = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24.dp(context), 22.dp(context), 24.dp(context), 20.dp(context))
            clipChildren = false
            clipToPadding = false
        }

        paneContent.addView(buildHeaderView(isDark))
        paneContent.addView(buildDivider(isDark))

        configContainer = buildConfigSection(isDark)
        progressContainer = buildProgressSection(isDark).apply { visibility = View.GONE }
        resultContainer = buildResultSection(isDark).apply { visibility = View.GONE }

        paneContent.addView(configContainer)
        paneContent.addView(progressContainer)
        paneContent.addView(resultContainer)

        paneScroll.addView(
            paneContent,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT),
        )
        paneWrapper.addView(
            paneScroll,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT),
        )

        val dm = resources.displayMetrics
        val paneW = minOf(dm.widthPixels - 28.dp(context), 410.dp(context))
        val maxPaneH = (dm.heightPixels * 0.84f).toInt()
        addView(
            paneWrapper,
            LayoutParams(paneW, LayoutParams.WRAP_CONTENT, Gravity.CENTER).apply {
                topMargin = 20.dp(context)
                bottomMargin = 20.dp(context)
            },
        )
        paneWrapper.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            if (paneWrapper.height > maxPaneH) {
                val lp = paneWrapper.layoutParams
                if (lp.height != maxPaneH) {
                    lp.height = maxPaneH
                    paneWrapper.layoutParams = lp
                }
            }
        }

        if (target is DeployTarget.ModrinthModpack) {
            loadModpackVersions()
        } else {
            updateJreReadinessHint()
        }
    }

    private fun buildHeaderView(isDark: Boolean): View {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, 12.dp(context))
        }

        val iconSize = 48.dp(context)
        val iconFrame = FrameLayout(context).apply {
            background = GradientDrawable().apply {
                cornerRadius = 14f.dpF(context)
                val accent = when (target) {
                    is DeployTarget.ModrinthModpack -> CraftThemeColors.emerald(isDark)
                    is DeployTarget.ServerCore -> CraftThemeColors.loaderColor(target.core.loader, isDark)
                    is DeployTarget.LocalPackage -> CraftThemeColors.cyan(isDark)
                }
                setColor(withAlpha(accent, if (isDark) 0.22f else 0.14f))
                setStroke(1.dp(context), withAlpha(accent, 0.38f))
            }
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, 14f.dpF(context))
                }
            }
            clipToOutline = true
        }

        when (target) {
            is DeployTarget.ModrinthModpack -> {
                val fallbackLetter = makeGlassLabel(
                    context = context,
                    text = target.modpack.title.take(1).uppercase(Locale.US).ifEmpty { "M" },
                    sizeSp = 20f,
                    bold = true,
                    color = CraftThemeColors.emerald(isDark),
                ).apply { gravity = Gravity.CENTER }
                iconFrame.addView(fallbackLetter, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
                val iv = ImageView(context).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
                iconFrame.addView(iv, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
                app.iconCache.loadInto(
                    imageView = iv,
                    url = target.modpack.iconUrl,
                    useMirror = app.settingsStore.current.useChinaMirror,
                    targetSizePx = 128,
                )
            }

            is DeployTarget.ServerCore -> {
                val lbl = makeGlassLabel(
                    context = context,
                    text = target.core.loader.displayName.take(2).uppercase(Locale.US),
                    sizeSp = 16f,
                    bold = true,
                    color = CraftThemeColors.loaderColor(target.core.loader, isDark),
                ).apply { gravity = Gravity.CENTER }
                iconFrame.addView(lbl, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
            }

            is DeployTarget.LocalPackage -> {
                val lbl = makeGlassLabel(
                    context = context,
                    text = target.kind.badgeText.removePrefix(".").take(3).uppercase(Locale.US),
                    sizeSp = 12f,
                    bold = true,
                    color = CraftThemeColors.cyan(isDark),
                ).apply { gravity = Gravity.CENTER }
                iconFrame.addView(lbl, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
            }
        }

        row.addView(
            iconFrame,
            LinearLayout.LayoutParams(iconSize, iconSize).apply { rightMargin = 12.dp(context) },
        )

        val titleCol = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        val mainTitle = when (target) {
            is DeployTarget.ModrinthModpack -> target.modpack.title
            is DeployTarget.ServerCore -> target.core.displayName
            is DeployTarget.LocalPackage -> target.kind.label
        }
        val subtitle = when (target) {
            is DeployTarget.ModrinthModpack -> buildString {
                if (target.modpack.author.isNotBlank()) append("作者 ${target.modpack.author} · ")
                append("${formatDownloads(target.modpack.downloads)} 次下载")
            }
            is DeployTarget.ServerCore -> "MC ${target.core.mcVersion} · 构建 #${target.core.buildId} · Java ${target.core.requiredJavaVersion}"
            is DeployTarget.LocalPackage -> target.fileName
        }

        titleCol.addView(
            makeGlassLabel(
                context = context,
                text = mainTitle,
                sizeSp = 17f,
                bold = true,
                color = CraftThemeColors.textPrimary(isDark),
                maxLines = 2,
            ),
        )
        titleCol.addView(
            makeGlassLabel(
                context = context,
                text = subtitle,
                sizeSp = 12.5f,
                color = CraftThemeColors.textSecondary(isDark),
                maxLines = 1,
            ).apply { setPadding(0, 3.dp(context), 0, 0) },
        )
        row.addView(titleCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        val closeBtn = TextView(context).apply {
            text = "✕"
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(CraftThemeColors.textSecondary(isDark))
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(withAlpha(if (isDark) Color.WHITE else Color.BLACK, if (isDark) 0.10f else 0.06f))
            }
            setOnClickListener {
                glassHapticClick()
                handleRequestClose()
            }
        }
        row.addView(
            closeBtn,
            LinearLayout.LayoutParams(32.dp(context), 32.dp(context)).apply { leftMargin = 8.dp(context) },
        )
        return row
    }

    private fun buildDivider(isDark: Boolean): View = View(context).apply {
        setBackgroundColor(CraftThemeColors.divider(isDark))
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 1.dp(context)).apply {
            bottomMargin = 14.dp(context)
        }
    }

    private fun buildConfigSection(isDark: Boolean): LinearLayout {
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
        }

        // Target-specific section
        when (target) {
            is DeployTarget.ModrinthModpack -> {
                box.addView(sectionCaption("选择整合包版本", isDark))

                val loadingRow = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, 6.dp(context), 0, 10.dp(context))
                    addView(
                        ProgressBar(context).apply { isIndeterminate = true },
                        LinearLayout.LayoutParams(20.dp(context), 20.dp(context)).apply { rightMargin = 10.dp(context) },
                    )
                    addView(
                        makeGlassLabel(
                            context = context,
                            text = "正在拉取 Modrinth 可用版本列表…",
                            sizeSp = 13f,
                            color = CraftThemeColors.textSecondary(isDark),
                        ),
                    )
                }
                versionLoadingRow = loadingRow
                box.addView(loadingRow)

                val errRow = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    visibility = View.GONE
                    setPadding(0, 4.dp(context), 0, 8.dp(context))
                }
                val errText = makeGlassLabel(
                    context = context,
                    text = "版本加载失败",
                    sizeSp = 12.5f,
                    color = CraftThemeColors.red(isDark),
                    maxLines = 2,
                )
                versionErrorText = errText
                errRow.addView(errText, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                errRow.addView(
                    GlassButton(context).apply {
                        text = "重试"
                        buttonSize = GlassButtonSize.XS
                        shadowInsetDp = 4f
                        pull = false
                        onClick = { loadModpackVersions() }
                    },
                )
                versionErrorRow = errRow
                box.addView(errRow)

                val vSelect = GlassSelect(context).apply {
                    placeholder = "请选择整合包版本"
                    buttonSize = GlassButtonSize.MD
                    shadowInsetDp = 4f
                    visibility = View.GONE
                    onOptionSelected = { idx, _ ->
                        selectedVersionIndex = idx
                        refreshSelectedVersionMeta()
                        updateJreReadinessHint()
                    }
                }
                versionSelect = vSelect
                box.addView(
                    vSelect,
                    LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                        topMargin = 2.dp(context)
                        bottomMargin = 6.dp(context)
                    },
                )

                val metaRow = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    visibility = View.GONE
                    setPadding(0, 0, 0, 10.dp(context))
                }
                versionMetaRow = metaRow
                box.addView(metaRow)
            }

            is DeployTarget.ServerCore -> {
                val badgeRow = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, 0, 0, 12.dp(context))
                }
                badgeRow.addView(
                    makePillTag(context, target.core.loader.displayName, CraftThemeColors.loaderColor(target.core.loader, isDark), isDark)
                        .apply { layoutParams = LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { rightMargin = 6.dp(context) } },
                )
                badgeRow.addView(
                    makePillTag(context, "MC ${target.core.mcVersion}", CraftThemeColors.cyan(isDark), isDark)
                        .apply { layoutParams = LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { rightMargin = 6.dp(context) } },
                )
                badgeRow.addView(
                    makePillTag(
                        context,
                        "Java ${target.core.requiredJavaVersion}",
                        if (target.core.requiredJavaVersion <= 17) CraftThemeColors.amber(isDark) else CraftThemeColors.emerald(isDark),
                        isDark,
                    ),
                )
                box.addView(badgeRow)
            }

            is DeployTarget.LocalPackage -> {
                if (target.kind != LocalImportKind.MRPACK) {
                    val detectedMc = McVersionUtils.extractMcVersionFromFileName(target.fileName, "1.21.1")
                    val mcOptions = listOf("1.21.4", "1.21.1", "1.20.6", "1.20.4", "1.20.1", "1.19.2", "1.18.2", "1.16.5").let { base ->
                        if (detectedMc in base) base else listOf(detectedMc) + base
                    }
                    selectedLocalMcVersion = detectedMc

                    box.addView(sectionCaption("Minecraft 版本提示（用于自动匹配 Java 17 / 21）", isDark))
                    val mcSelect = GlassSelect(context).apply {
                        options = mcOptions
                        selectedIndex = mcOptions.indexOf(detectedMc).coerceAtLeast(0)
                        buttonSize = GlassButtonSize.SM
                        shadowInsetDp = 4f
                        onOptionSelected = { _, value ->
                            selectedLocalMcVersion = value
                            updateJreReadinessHint()
                        }
                    }
                    box.addView(
                        mcSelect,
                        LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                            topMargin = 2.dp(context)
                            bottomMargin = 10.dp(context)
                        },
                    )
                }
            }
        }

        // Server name input
        box.addView(sectionCaption("服务端名称", isDark))
        val defaultServerName = when (target) {
            is DeployTarget.ModrinthModpack -> target.modpack.title
            is DeployTarget.ServerCore -> "${target.core.loader.displayName} ${target.core.mcVersion}"
            is DeployTarget.LocalPackage -> target.fileName.substringBeforeLast('.').ifBlank { "导入服务端" }
        }
        nameInput = GlassInput(context).apply {
            hint = "输入服务端显示名称"
            text = defaultServerName
        }
        box.addView(
            nameInput,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = 8.dp(context)
            },
        )

        // RAM slider
        val ramHeader = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        ramHeader.addView(
            sectionCaption("最大内存 (-Xmx)", isDark),
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )
        ramValueLabel = makeGlassLabel(
            context = context,
            text = formatRamMb(selectedMaxRamMb),
            sizeSp = 13.5f,
            bold = true,
            color = CraftThemeColors.cyan(isDark),
        )
        ramHeader.addView(ramValueLabel)
        box.addView(ramHeader)

        box.addView(
            makeGlassLabel(
                context = context,
                text = "本机内存 ${formatRamMb(totalDeviceRamMb)} · 推荐上限 ${formatRamMb(recommendedRamMb)}",
                sizeSp = 11.5f,
                color = CraftThemeColors.textMuted(isDark),
            ).apply { setPadding(0, 2.dp(context), 0, 2.dp(context)) },
        )

        ramSlider = GlassSlider(context).apply {
            accentColor = CraftThemeColors.cyan(isDark)
            val norm = ((selectedMaxRamMb - minRamMb).toFloat() / (maxRamSliderMb - minRamMb).coerceAtLeast(256)).coerceIn(0f, 1f)
            value = norm
            onValueChanged = { f ->
                val raw = minRamMb + ((maxRamSliderMb - minRamMb) * f).toInt()
                val stepped = (((raw + 128) / 256) * 256).coerceIn(minRamMb, maxRamSliderMb)
                selectedMaxRamMb = stepped
                ramValueLabel.text = formatRamMb(stepped)
            }
        }
        box.addView(
            ramSlider,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT),
        )

        // Auto-accept EULA switch
        val eulaRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 4.dp(context), 0, 6.dp(context))
        }
        val eulaTextCol = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        eulaTextCol.addView(
            makeGlassLabel(
                context = context,
                text = "自动同意 Minecraft EULA",
                sizeSp = 14f,
                bold = true,
                color = CraftThemeColors.textPrimary(isDark),
            ),
        )
        eulaTextCol.addView(
            makeGlassLabel(
                context = context,
                text = "部署完成后自动写入 eula=true，开箱即启",
                sizeSp = 11.5f,
                color = CraftThemeColors.textMuted(isDark),
            ).apply { setPadding(0, 2.dp(context), 0, 0) },
        )
        eulaRow.addView(eulaTextCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        eulaSwitch = GlassSwitch(context).apply {
            activeColor = CraftThemeColors.emerald(isDark)
            setCheckedImmediate(selectedAutoEula)
            onCheckedChanged = { selectedAutoEula = it }
        }
        eulaRow.addView(eulaSwitch)
        box.addView(eulaRow)

        // IPv6 dual-stack switch
        val ipv6Row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 2.dp(context), 0, 6.dp(context))
        }
        val ipv6TextCol = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        ipv6TextCol.addView(
            makeGlassLabel(
                context = context,
                text = "启用 IPv6 双栈监听",
                sizeSp = 14f,
                bold = true,
                color = CraftThemeColors.textPrimary(isDark),
            ),
        )
        ipv6TextCol.addView(
            makeGlassLabel(
                context = context,
                text = "开启后同时支持 IPv6 公网直连与 IPv4 局域网联机",
                sizeSp = 11.5f,
                color = CraftThemeColors.textMuted(isDark),
            ).apply { setPadding(0, 2.dp(context), 0, 0) },
        )
        ipv6Row.addView(ipv6TextCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        ipv6Switch = GlassSwitch(context).apply {
            activeColor = CraftThemeColors.cyan(isDark)
            setCheckedImmediate(selectedEnableIpv6)
            onCheckedChanged = { selectedEnableIpv6 = it }
        }
        ipv6Row.addView(ipv6Switch)
        box.addView(ipv6Row)

        // JRE readiness hint
        jreHintLabel = makeGlassLabel(
            context = context,
            text = "",
            sizeSp = 12f,
            color = CraftThemeColors.amber(isDark),
        ).apply {
            setPadding(10.dp(context), 8.dp(context), 10.dp(context), 8.dp(context))
            background = GradientDrawable().apply {
                cornerRadius = 12f.dpF(context)
                setColor(withAlpha(CraftThemeColors.amber(isDark), if (isDark) 0.14f else 0.10f))
                setStroke(1.dp(context), withAlpha(CraftThemeColors.amber(isDark), 0.30f))
            }
            visibility = View.GONE
        }
        box.addView(
            jreHintLabel,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = 4.dp(context)
                bottomMargin = 10.dp(context)
            },
        )

        // Footer buttons
        val footer = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 8.dp(context), 0, 0)
        }
        val cancelBtn = GlassButton(context).apply {
            text = "取消"
            buttonSize = GlassButtonSize.MD
            shadowInsetDp = 4f
            pull = false
            onClick = { dismiss() }
        }
        startInstallButton = GlassButton(context).apply {
            text = if (target is DeployTarget.LocalPackage) "开始导入" else "下载并安装"
            buttonSize = GlassButtonSize.MD
            icon = GlassIconType.ARROW_RIGHT
            iconAtStart = false
            material = GlassMaterial.TINTED
            tintColor = CraftThemeColors.emerald(isDark)
            tintMix = 0.85f
            shadowInsetDp = 4f
            pull = false
            isEnabled = target !is DeployTarget.ModrinthModpack
            onClick = { beginInstallation() }
        }
        footer.addView(cancelBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.42f).apply {
            rightMargin = 6.dp(context)
        })
        footer.addView(startInstallButton, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.58f))
        box.addView(footer)

        return box
    }

    private fun buildProgressSection(isDark: Boolean): LinearLayout {
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
        }

        val topRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 4.dp(context), 0, 10.dp(context))
        }
        stageBadge = makePillTag(context, "准备中", CraftThemeColors.cyan(isDark), isDark)
        topRow.addView(stageBadge)
        topRow.addView(View(context), LinearLayout.LayoutParams(0, 1, 1f))
        percentCounter = GlassCounter(context).apply {
            textSizeSp = 24f
            suffix = "%"
            suffixScale = 0.55f
            textColor = CraftThemeColors.textPrimary(isDark)
            setValue(0.0, animate = false)
        }
        topRow.addView(percentCounter)
        box.addView(topRow)

        // Capsule progress bar
        progressTrack = FrameLayout(context).apply {
            background = GradientDrawable().apply {
                cornerRadius = 999f.dpF(context)
                setColor(withAlpha(if (isDark) Color.WHITE else Color.BLACK, if (isDark) 0.12f else 0.08f))
            }
        }
        progressFill = View(context).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(CraftThemeColors.cyan(isDark), CraftThemeColors.emerald(isDark)),
            ).apply {
                cornerRadius = 999f.dpF(context)
            }
        }
        progressTrack.addView(progressFill, LayoutParams(0, LayoutParams.MATCH_PARENT))
        box.addView(
            progressTrack,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 10.dp(context)).apply {
                bottomMargin = 12.dp(context)
            },
        )

        progressMessage = makeGlassLabel(
            context = context,
            text = "正在初始化部署流程…",
            sizeSp = 14f,
            bold = true,
            color = CraftThemeColors.textPrimary(isDark),
            maxLines = 2,
        )
        box.addView(progressMessage)

        progressCurrentItem = makeGlassLabel(
            context = context,
            text = "",
            sizeSp = 12f,
            color = CraftThemeColors.textSecondary(isDark),
            maxLines = 1,
        ).apply {
            setPadding(0, 4.dp(context), 0, 0)
            visibility = View.GONE
        }
        box.addView(progressCurrentItem)

        progressStatsRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 8.dp(context), 0, 4.dp(context))
        }
        progressCountLabel = makeGlassLabel(
            context = context,
            text = "",
            sizeSp = 12f,
            bold = true,
            color = CraftThemeColors.emerald(isDark),
        )
        progressBytesLabel = makeGlassLabel(
            context = context,
            text = "",
            sizeSp = 12f,
            color = CraftThemeColors.textMuted(isDark),
        ).apply { gravity = Gravity.END }
        progressStatsRow.addView(progressCountLabel, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        progressStatsRow.addView(progressBytesLabel, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        box.addView(progressStatsRow)

        // Sub-card shown automatically if Forge/NeoForge triggers missing JRE download
        jreSubCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(12.dp(context), 10.dp(context), 12.dp(context), 10.dp(context))
            background = GradientDrawable().apply {
                cornerRadius = 14f.dpF(context)
                setColor(withAlpha(CraftThemeColors.amber(isDark), if (isDark) 0.14f else 0.10f))
                setStroke(1.dp(context), withAlpha(CraftThemeColors.amber(isDark), 0.32f))
            }
            visibility = View.GONE
        }
        jreSubTitle = makeGlassLabel(
            context = context,
            text = "正在自动安装 Java 运行环境…",
            sizeSp = 12.5f,
            bold = true,
            color = CraftThemeColors.amber(isDark),
        )
        jreSubCard.addView(jreSubTitle)

        val jreTrack = FrameLayout(context).apply {
            background = GradientDrawable().apply {
                cornerRadius = 999f.dpF(context)
                setColor(withAlpha(if (isDark) Color.WHITE else Color.BLACK, 0.14f))
            }
        }
        jreSubProgressFill = View(context).apply {
            background = GradientDrawable().apply {
                cornerRadius = 999f.dpF(context)
                setColor(CraftThemeColors.amber(isDark))
            }
        }
        jreTrack.addView(jreSubProgressFill, LayoutParams(0, LayoutParams.MATCH_PARENT))
        jreSubCard.addView(
            jreTrack,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 6.dp(context)).apply {
                topMargin = 6.dp(context)
                bottomMargin = 6.dp(context)
            },
        )
        jreSubDetail = makeGlassLabel(
            context = context,
            text = "",
            sizeSp = 11.5f,
            color = CraftThemeColors.textSecondary(isDark),
            maxLines = 2,
        )
        jreSubCard.addView(jreSubDetail)
        box.addView(
            jreSubCard,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = 8.dp(context)
            },
        )

        installerLogTailLabel = makeGlassLabel(
            context = context,
            text = "",
            sizeSp = 11f,
            color = CraftThemeColors.textMuted(isDark),
            maxLines = 2,
        ).apply {
            typeface = Typeface.MONOSPACE
            setPadding(0, 6.dp(context), 0, 0)
            visibility = View.GONE
        }
        box.addView(installerLogTailLabel)

        cancelInstallButton = GlassButton(context).apply {
            text = "取消安装"
            buttonSize = GlassButtonSize.SM
            shadowInsetDp = 4f
            pull = false
            onClick = { cancelInstallation() }
        }
        box.addView(
            cancelInstallButton,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = 14.dp(context)
            },
        )

        return box
    }

    private fun buildResultSection(isDark: Boolean): LinearLayout {
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
        }

        resultBadge = makePillTag(context, "部署完成", CraftThemeColors.emerald(isDark), isDark)
        box.addView(
            resultBadge,
            LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = 10.dp(context)
            },
        )

        resultTitle = makeGlassLabel(
            context = context,
            text = "",
            sizeSp = 16.5f,
            bold = true,
            color = CraftThemeColors.textPrimary(isDark),
        )
        box.addView(resultTitle)

        resultDetails = makeGlassLabel(
            context = context,
            text = "",
            sizeSp = 13f,
            color = CraftThemeColors.textSecondary(isDark),
        ).apply {
            setLineSpacing(3f.dpF(context), 1f)
            setPadding(0, 8.dp(context), 0, 14.dp(context))
        }
        box.addView(resultDetails)

        val btnRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        resultSecondaryBtn = GlassButton(context).apply {
            text = "查看列表"
            buttonSize = GlassButtonSize.MD
            shadowInsetDp = 4f
            pull = false
        }
        resultPrimaryBtn = GlassButton(context).apply {
            text = "立即启动"
            buttonSize = GlassButtonSize.MD
            icon = GlassIconType.PLAY
            material = GlassMaterial.TINTED
            tintColor = CraftThemeColors.emerald(isDark)
            tintMix = 0.85f
            shadowInsetDp = 4f
            pull = false
        }
        btnRow.addView(
            resultSecondaryBtn,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.45f).apply {
                rightMargin = 6.dp(context)
            },
        )
        btnRow.addView(resultPrimaryBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.55f))
        box.addView(btnRow)
        return box
    }

    private fun sectionCaption(label: String, isDark: Boolean): TextView =
        makeGlassLabel(
            context = context,
            text = label,
            sizeSp = 12.5f,
            bold = true,
            color = CraftThemeColors.textSecondary(isDark),
        ).apply { setPadding(2.dp(context), 0, 0, 4.dp(context)) }

    private fun loadModpackVersions() {
        val packTarget = target as? DeployTarget.ModrinthModpack ?: return
        versionLoadingRow?.visibility = View.VISIBLE
        versionErrorRow?.visibility = View.GONE
        versionSelect?.visibility = View.GONE
        versionMetaRow?.visibility = View.GONE
        startInstallButton.isEnabled = false

        scope.launch {
            val useMirror = app.settingsStore.current.useChinaMirror
            val result = app.modrinthClient.getModpackVersions(
                projectId = packTarget.modpack.id,
                useMirror = useMirror,
            )
            versionLoadingRow?.visibility = View.GONE
            result.onSuccess { versions ->
                if (versions.isEmpty()) {
                    versionErrorText?.text = "未找到可下载的 .mrpack 服务端版本"
                    versionErrorRow?.visibility = View.VISIBLE
                    return@onSuccess
                }
                // Prioritize versions matching current filter + featured + latest, capped to 10 so GlassSelect stays on-screen
                val prioritized = versions.sortedWith(
                    compareByDescending<ModpackVersion> { v ->
                        val mcOk = packTarget.initialMcVersion.isNullOrBlank() ||
                            v.gameVersions.any { it.equals(packTarget.initialMcVersion, ignoreCase = true) }
                        val loaderOk = packTarget.initialLoader == null ||
                            v.loaders.any { it.equals(packTarget.initialLoader.id, ignoreCase = true) }
                        if (mcOk && loaderOk) 2 else if (mcOk || loaderOk) 1 else 0
                    }.thenByDescending { it.isFeatured }
                        .thenByDescending { it.datePublished },
                ).take(10)

                modpackVersions = prioritized
                selectedVersionIndex = 0
                val optionLabels = prioritized.map { v ->
                    val mc = v.gameVersions.firstOrNull() ?: "?"
                    val ldr = v.loaders.firstOrNull()?.replaceFirstChar { it.uppercase(Locale.US) } ?: "Modpack"
                    val size = if (v.fileSizeBytes > 0L) " · ${formatBytes(v.fileSizeBytes)}" else ""
                    "${v.versionNumber.ifBlank { v.name }} · MC $mc · $ldr$size"
                }
                versionSelect?.apply {
                    options = optionLabels
                    selectedIndex = 0
                    visibility = View.VISIBLE
                }
                refreshSelectedVersionMeta()
                updateJreReadinessHint()
                startInstallButton.isEnabled = true
            }.onFailure { err ->
                versionErrorText?.text = "版本加载失败：${err.message ?: "网络异常"}"
                versionErrorRow?.visibility = View.VISIBLE
            }
        }
    }

    private fun refreshSelectedVersionMeta() {
        val row = versionMetaRow ?: return
        val version = modpackVersions.getOrNull(selectedVersionIndex) ?: return
        val isDark = GlassConfig.isDark
        row.removeAllViews()
        val mc = version.gameVersions.firstOrNull().orEmpty()
        val loader = ServerLoader.fromId(version.loaders.firstOrNull())
        val reqJava = McVersionUtils.detectRequiredJavaVersion(mc)

        if (mc.isNotBlank()) {
            row.addView(
                makePillTag(context, "MC $mc", CraftThemeColors.cyan(isDark), isDark).apply {
                    layoutParams = LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                        rightMargin = 6.dp(context)
                    }
                },
            )
        }
        row.addView(
            makePillTag(context, loader.displayName, CraftThemeColors.loaderColor(loader, isDark), isDark).apply {
                layoutParams = LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                    rightMargin = 6.dp(context)
                }
            },
        )
        row.addView(
            makePillTag(
                context,
                "Java $reqJava",
                if (reqJava <= 17) CraftThemeColors.amber(isDark) else CraftThemeColors.emerald(isDark),
                isDark,
            ),
        )
        row.visibility = View.VISIBLE
    }

    private fun resolveExpectedJavaAndLoader(): Pair<JreVersion, Boolean> {
        return when (target) {
            is DeployTarget.ModrinthModpack -> {
                val version = modpackVersions.getOrNull(selectedVersionIndex)
                val mc = version?.gameVersions?.firstOrNull()
                    ?: target.modpack.gameVersions.firstOrNull()
                    ?: "1.21.1"
                val loaders = version?.loaders ?: target.modpack.loaders
                val needsInstaller = loaders.any {
                    it.equals("forge", ignoreCase = true) ||
                        it.equals("neoforge", ignoreCase = true) ||
                        it.equals("quilt", ignoreCase = true)
                }
                McVersionUtils.requiredJreVersion(mc) to needsInstaller
            }

            is DeployTarget.ServerCore -> {
                JreVersion.fromMajor(target.core.requiredJavaVersion) to target.core.isInstaller
            }

            is DeployTarget.LocalPackage -> {
                val mc = if (target.kind == LocalImportKind.MRPACK) "1.21.1" else selectedLocalMcVersion
                val lower = target.fileName.lowercase(Locale.US)
                val maybeInstaller = lower.contains("forge") || lower.contains("installer") || target.kind == LocalImportKind.MRPACK
                McVersionUtils.requiredJreVersion(mc) to maybeInstaller
            }
        }
    }

    private fun updateJreReadinessHint() {
        val (jreVersion, needsInstaller) = resolveExpectedJavaAndLoader()
        val installed = app.jreManager.runtimes.value[jreVersion]?.installed == true
        if (!installed) {
            jreHintLabel.text = if (needsInstaller) {
                "提示：当前尚未安装 ${jreVersion.displayName}，安装加载器前将自动下载并配置该 Java 运行环境。"
            } else {
                "提示：启动该服务端需要 ${jreVersion.displayName}（当前未安装），部署完成后可在启动或设置页一键安装。"
            }
            jreHintLabel.visibility = View.VISIBLE
        } else {
            jreHintLabel.visibility = View.GONE
        }
    }

    private fun beginInstallation() {
        if (isInstalling) return
        val serverName = nameInput.text.trim().ifBlank {
            when (target) {
                is DeployTarget.ModrinthModpack -> target.modpack.title
                is DeployTarget.ServerCore -> target.core.displayName
                is DeployTarget.LocalPackage -> target.fileName.substringBeforeLast('.')
            }
        }
        if (target is DeployTarget.ModrinthModpack && selectedVersionIndex !in modpackVersions.indices) {
            host.showToast("请先选择版本", "等待版本列表加载完成后再部署", isError = true)
            return
        }

        isInstalling = true
        lastSpeedTimeMs = System.currentTimeMillis()
        lastSpeedBytes = 0L
        smoothedSpeedBps = 0.0
        lastInstallerLogLine = ""

        configContainer.visibility = View.GONE
        resultContainer.visibility = View.GONE
        progressContainer.visibility = View.VISIBLE
        jreSubCard.visibility = View.GONE
        installerLogTailLabel.visibility = View.GONE

        app.modpackInstaller.resetProgress()
        startProgressObservers()

        val settings = app.settingsStore.current
        val minRam = settings.defaultMinRamMb.coerceAtMost(selectedMaxRamMb).coerceAtLeast(256)
        val useMirror = settings.useChinaMirror
        val installerHook = app.createInstallerHook(autoInstallMissingJre = true) { line ->
            scope.launch {
                val trimmed = line.trim()
                if (trimmed.isNotEmpty()) {
                    lastInstallerLogLine = trimmed
                    installerLogTailLabel.text = trimmed
                    installerLogTailLabel.visibility = View.VISIBLE
                }
            }
        }

        installJob = scope.launch {
            val result: Result<ServerInstance> = try {
                when (target) {
                    is DeployTarget.ModrinthModpack -> {
                        val version = modpackVersions[selectedVersionIndex]
                        app.modpackInstaller.installModpack(
                            modpack = target.modpack,
                            version = version,
                            serverName = serverName,
                            maxRamMb = selectedMaxRamMb,
                            autoAcceptEula = selectedAutoEula,
                            useMirror = useMirror,
                            runInstallerHook = installerHook,
                            minRamMb = minRam,
                        )
                    }

                    is DeployTarget.ServerCore -> {
                        app.modpackInstaller.installServerCore(
                            core = target.core,
                            serverName = serverName,
                            maxRamMb = selectedMaxRamMb,
                            autoAcceptEula = selectedAutoEula,
                            useMirror = useMirror,
                            runInstallerHook = installerHook,
                            minRamMb = minRam,
                        )
                    }

                    is DeployTarget.LocalPackage -> {
                        withContext(Dispatchers.IO) {
                            val stream = context.contentResolver.openInputStream(target.uri)
                                ?: return@withContext Result.failure<ServerInstance>(
                                    IOException("无法读取所选本地文件：${target.fileName}"),
                                )
                            stream.use { input ->
                                app.modpackInstaller.importLocalPackage(
                                    inputStream = input,
                                    fileName = target.fileName,
                                    serverName = serverName,
                                    mcVersionHint = selectedLocalMcVersion,
                                    maxRamMb = selectedMaxRamMb,
                                    autoAcceptEula = selectedAutoEula,
                                    useMirror = useMirror,
                                    runInstallerHook = installerHook,
                                    minRamMb = minRam,
                                )
                            }
                        }
                    }
                }
            } catch (ce: CancellationException) {
                Result.failure(ce)
            }

            stopProgressObservers()
            isInstalling = false

            if (result.isSuccess) {
                val created = result.getOrThrow().copy(enableIpv6 = selectedEnableIpv6)
                val saved = app.serverRepo.saveInstance(created)
                installedInstance = saved
                onInstalled?.invoke(saved)
                showSuccessState(saved)
            } else {
                val err = result.exceptionOrNull()
                if (err is CancellationException) {
                    showFailureState("已取消本次部署任务")
                } else {
                    showFailureState(err?.message ?: "未知部署错误")
                }
            }
        }
    }

    private fun startProgressObservers() {
        stopProgressObservers()
        progressCollectorJob = scope.launch {
            app.modpackInstaller.progress.collect { p ->
                renderInstallProgress(p)
            }
        }
        jreProgressCollectorJob = scope.launch {
            app.jreManager.downloadProgress.collect { jp ->
                renderJreSubProgress(jp)
            }
        }
    }

    private fun stopProgressObservers() {
        progressCollectorJob?.cancel()
        progressCollectorJob = null
        jreProgressCollectorJob?.cancel()
        jreProgressCollectorJob = null
    }

    private fun renderInstallProgress(p: InstallProgress) {
        val isDark = GlassConfig.isDark
        val (stageText, stageColor) = when (p.stage) {
            InstallStage.IDLE -> "准备中" to CraftThemeColors.textMuted(isDark)
            InstallStage.PREPARING -> "准备目录" to CraftThemeColors.cyan(isDark)
            InstallStage.DOWNLOADING_PACK -> "下载包体" to CraftThemeColors.cyan(isDark)
            InstallStage.RESOLVING_LOADER -> "解析依赖" to CraftThemeColors.purple(isDark)
            InstallStage.INSTALLING_LOADER -> "安装加载器" to CraftThemeColors.amber(isDark)
            InstallStage.DOWNLOADING_MODS -> "下载模组" to CraftThemeColors.cyan(isDark)
            InstallStage.EXTRACTING_OVERRIDES -> "解压覆盖文件" to CraftThemeColors.purple(isDark)
            InstallStage.CONFIGURING -> "生成配置" to CraftThemeColors.emerald(isDark)
            InstallStage.COMPLETED -> "安装完成" to CraftThemeColors.emerald(isDark)
            InstallStage.FAILED -> "安装失败" to CraftThemeColors.red(isDark)
        }

        stageBadge.text = stageText
        updatePillTag(stageBadge, stageColor, isDark)

        if (p.stage != InstallStage.INSTALLING_LOADER && p.stage != InstallStage.RESOLVING_LOADER) {
            jreSubCard.visibility = View.GONE
        }

        val pct = (p.overallProgress.coerceIn(0f, 1f) * 100f).toDouble()
        percentCounter.setValue(pct, animate = true)
        updateBarWidth(progressTrack, progressFill, p.overallProgress.coerceIn(0f, 1f))

        if (p.message.isNotBlank()) {
            progressMessage.text = p.message
        }

        if (!p.currentItem.isNullOrBlank()) {
            progressCurrentItem.text = "当前：${p.currentItem}"
            progressCurrentItem.visibility = View.VISIBLE
        } else {
            progressCurrentItem.visibility = View.GONE
        }

        progressCountLabel.text = if (p.totalCount > 0) {
            "进度 ${p.completedCount} / ${p.totalCount}"
        } else {
            ""
        }

        // Compute download speed smoothly
        val now = System.currentTimeMillis()
        if (p.bytesDownloaded < lastSpeedBytes) {
            lastSpeedBytes = p.bytesDownloaded
            lastSpeedTimeMs = now
            smoothedSpeedBps = 0.0
        } else {
            val dtMs = now - lastSpeedTimeMs
            if (dtMs >= 350L) {
                val delta = p.bytesDownloaded - lastSpeedBytes
                val instantBps = (delta * 1000.0) / dtMs
                smoothedSpeedBps = if (smoothedSpeedBps <= 0.0) instantBps else (smoothedSpeedBps * 0.6 + instantBps * 0.4)
                lastSpeedBytes = p.bytesDownloaded
                lastSpeedTimeMs = now
            }
        }

        progressBytesLabel.text = buildString {
            if (p.bytesDownloaded > 0L || p.totalBytes > 0L) {
                append(formatBytes(p.bytesDownloaded))
                if (p.totalBytes > 0L) {
                    append(" / ")
                    append(formatBytes(p.totalBytes))
                }
                if (smoothedSpeedBps > 1024.0 &&
                    (p.stage == InstallStage.DOWNLOADING_PACK || p.stage == InstallStage.DOWNLOADING_MODS)
                ) {
                    append(" · ")
                    append(formatBytes(smoothedSpeedBps.toLong()))
                    append("/s")
                }
            }
        }
    }

    private fun renderJreSubProgress(jp: JreDownloadProgress?) {
        if (!isInstalling || jp == null) {
            jreSubCard.visibility = View.GONE
            return
        }
        val active = jp.stage == JreDownloadStage.RESOLVING ||
            jp.stage == JreDownloadStage.DOWNLOADING ||
            jp.stage == JreDownloadStage.EXTRACTING ||
            jp.stage == JreDownloadStage.VERIFYING
        if (!active) {
            if (jp.stage == JreDownloadStage.READY) {
                jreSubTitle.text = "${jp.version.displayName} 已自动安装就绪"
                jreSubDetail.text = "正在继续执行加载器服务端安装…"
                updateBarWidth(jreSubProgressFill.parent as View, jreSubProgressFill, 1f)
            } else {
                jreSubCard.visibility = View.GONE
            }
            return
        }

        jreSubCard.visibility = View.VISIBLE
        val pct = (jp.progress.coerceIn(0f, 1f) * 100).toInt()
        jreSubTitle.text = "自动安装 ${jp.version.displayName} 运行环境 ($pct%)"
        jreSubDetail.text = jp.message.ifBlank {
            if (jp.totalBytes > 0L) "${formatBytes(jp.bytesDownloaded)} / ${formatBytes(jp.totalBytes)}" else "准备下载…"
        }
        val parentTrack = jreSubProgressFill.parent as? View
        if (parentTrack != null) {
            updateBarWidth(parentTrack, jreSubProgressFill, jp.progress.coerceIn(0f, 1f))
        }
    }

    private fun updateBarWidth(track: View, fill: View, ratio: Float) {
        val applyWidth = {
            val w = track.width
            if (w > 0) {
                val targetW = (w * ratio.coerceIn(0f, 1f)).toInt().coerceAtLeast(if (ratio > 0.01f) 8.dp(context) else 0)
                val lp = fill.layoutParams
                if (lp.width != targetW) {
                    lp.width = targetW
                    fill.layoutParams = lp
                }
            }
        }
        if (track.width > 0) applyWidth() else track.post { applyWidth() }
    }

    private fun showSuccessState(instance: ServerInstance) {
        val isDark = GlassConfig.isDark
        progressContainer.visibility = View.GONE
        configContainer.visibility = View.GONE
        resultContainer.visibility = View.VISIBLE

        resultBadge.text = "部署成功"
        updatePillTag(resultBadge, CraftThemeColors.emerald(isDark), isDark)
        resultTitle.text = "${instance.name} 已准备就绪！"
        resultDetails.text = buildString {
            appendLine("核心版本：${instance.loader.displayName} · MC ${instance.mcVersion}")
            appendLine("运行环境：Java ${instance.requiredJavaVersion} · 内存 ${formatRamMb(instance.minRamMb)} ~ ${formatRamMb(instance.maxRamMb)}")
            if (instance.installedModCount > 0) {
                appendLine("模组/插件：已安装 ${instance.installedModCount} 个服务端组件")
            }
            append("连接端口：${instance.port} · EULA ${if (selectedAutoEula) "已自动同意" else "需手动同意"}")
        }

        resultPrimaryBtn.text = "立即启动"
        resultPrimaryBtn.icon = GlassIconType.PLAY
        resultPrimaryBtn.tintColor = CraftThemeColors.emerald(isDark)
        resultPrimaryBtn.onClick = {
            dismiss()
            host.openServerStartFlow(instance)
        }

        resultSecondaryBtn.text = "查看列表"
        resultSecondaryBtn.onClick = {
            dismiss()
            host.switchTab(0)
        }
        host.showToast("部署成功", "${instance.name} 已添加到服务端列表")
    }

    private fun showFailureState(reason: String) {
        val isDark = GlassConfig.isDark
        progressContainer.visibility = View.GONE
        configContainer.visibility = View.GONE
        resultContainer.visibility = View.VISIBLE

        resultBadge.text = "部署失败"
        updatePillTag(resultBadge, CraftThemeColors.red(isDark), isDark)
        resultTitle.text = "安装过程中遇到问题"
        resultDetails.text = buildString {
            append(reason)
            if (lastInstallerLogLine.isNotBlank() && !reason.contains(lastInstallerLogLine)) {
                append("\n\n最后日志：$lastInstallerLogLine")
            }
        }

        resultPrimaryBtn.text = "重试安装"
        resultPrimaryBtn.icon = GlassIconType.ARROW_RIGHT
        resultPrimaryBtn.tintColor = CraftThemeColors.cyan(isDark)
        resultPrimaryBtn.onClick = { beginInstallation() }

        resultSecondaryBtn.text = "返回修改"
        resultSecondaryBtn.onClick = {
            resultContainer.visibility = View.GONE
            configContainer.visibility = View.VISIBLE
            updateJreReadinessHint()
        }
    }

    private fun cancelInstallation() {
        installJob?.cancel()
        installJob = null
        stopProgressObservers()
        isInstalling = false
        showFailureState("用户已取消本次部署任务")
    }

    private fun handleRequestClose() {
        if (isInstalling) {
            host.showToast("正在部署中", "请等待安装完成或点击下方「取消安装」", isError = false)
            return
        }
        dismiss()
    }

    private var modalBackdropRef: WeakReference<GlassBackdropLayout>? = null
    private var modalFreezeActive = false

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        GlassConfig.addThemeListener(themeListener)
        val backdrop = GlassBackdropLayout.findNearest(this)
        if (backdrop != null && !modalFreezeActive) {
            backdrop.enterModalOverlay()
            modalBackdropRef = WeakReference(backdrop)
            modalFreezeActive = true
        }
    }

    override fun onDetachedFromWindow() {
        GlassConfig.removeThemeListener(themeListener)
        unregisterBackCallback()
        stopProgressObservers()
        installJob?.cancel()
        scope.cancel()
        animating = false
        if (modalFreezeActive) {
            modalFreezeActive = false
            modalBackdropRef?.get()?.exitModalOverlay()
            modalBackdropRef = null
        }
        super.onDetachedFromWindow()
    }

    fun open() {
        previousFocusRef = WeakReference(activity.currentFocus)
        registerBackCallback()
        requestFocus()
        springTarget = 1f
        closing = false
        scheduleTick()
    }

    fun dismiss() {
        if (closing || removed) return
        closing = true
        springTarget = 0f
        unregisterBackCallback()
        scheduleTick()
    }

    private fun registerBackCallback() {
        if (backRegistered) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val cb = OnBackInvokedCallback { handleRequestClose() }
            activity.onBackInvokedDispatcher.registerOnBackInvokedCallback(
                OnBackInvokedDispatcher.PRIORITY_OVERLAY,
                cb,
            )
            backCallback = cb
            backRegistered = true
        }
    }

    private fun unregisterBackCallback() {
        if (!backRegistered) return
        backRegistered = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val cb = backCallback as? OnBackInvokedCallback
            if (cb != null) {
                runCatching { activity.onBackInvokedDispatcher.unregisterOnBackInvokedCallback(cb) }
            }
        }
        backCallback = null
    }

    override fun dispatchKeyEventPreIme(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_BACK || event.keyCode == KeyEvent.KEYCODE_ESCAPE) {
            if (event.action == KeyEvent.ACTION_UP && !closing) {
                handleRequestClose()
            }
            return true
        }
        return super.dispatchKeyEventPreIme(event)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_BACK || event.keyCode == KeyEvent.KEYCODE_ESCAPE) {
            if (event.action == KeyEvent.ACTION_UP && !closing) {
                handleRequestClose()
            }
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    private fun scheduleTick() {
        if (!animating) {
            animating = true
            lastFrameNs = 0L
            postOnAnimation(tick)
        }
    }

    private val tick = object : Runnable {
        override fun run() {
            val now = System.nanoTime()
            val dt = if (lastFrameNs == 0L) 1f / 60f else ((now - lastFrameNs) / 1e9f).coerceIn(0f, 1f / 30f)
            lastFrameNs = now
            val moving = openSpring.step(
                springTarget,
                if (closing) closeParams else openParams,
                dt,
                GlassConfig.isReducedMotion(),
            )
            val t = openSpring.x
            val scale = if (closing) (0.96f + 0.04f * t.coerceIn(0f, 1f)) else (0.92f + 0.08f * t)
            paneWrapper.scaleX = scale
            paneWrapper.scaleY = scale
            paneWrapper.alpha = if (closing) t.coerceIn(0f, 1f) else (t / 0.45f).coerceIn(0f, 1f)
            invalidate()
            if (moving) {
                postOnAnimation(this)
            } else {
                animating = false
                if (closing && !removed) {
                    removed = true
                    (parent as? ViewGroup)?.removeView(this@DeployDialogOverlay)
                    previousFocusRef?.get()?.takeIf { it.isAttachedToWindow }?.requestFocus()
                }
            }
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            val x = event.x
            val y = event.y
            if (x < paneWrapper.left || x > paneWrapper.right || y < paneWrapper.top || y > paneWrapper.bottom) {
                handleRequestClose()
            }
        }
        return true
    }

    override fun onDraw(canvas: Canvas) {
        val t = openSpring.x.coerceIn(0f, 1.12f)
        val tc = t.coerceIn(0f, 1f)
        val p = GlassConfig.palette
        val d = resources.displayMetrics.density

        scrimPaint.color = Color.argb((92f * tc).toInt().coerceIn(0, 140), 0, 0, 0)
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), scrimPaint)

        if (paneWrapper.width > 0 && paneWrapper.height > 0 && tc > 0.02f) {
            val scale = if (closing) (0.96f + 0.04f * tc) else (0.92f + 0.08f * t)
            val cx = (paneWrapper.left + paneWrapper.right) * 0.5f
            val cy = (paneWrapper.top + paneWrapper.bottom) * 0.5f
            val pair = GlassBackdropLayout.findNearest(this)?.getBackdropPairFor(this)

            renderer.drawLens(
                canvas,
                GlassDrawParams(
                    viewWidth = width.toFloat(),
                    viewHeight = height.toFloat(),
                    centerX = cx,
                    centerY = cy,
                    halfW = paneWrapper.width * 0.5f,
                    halfH = paneWrapper.height * 0.5f,
                    stretchX = scale,
                    stretchY = scale,
                    cornerRadius = dp(34f),
                    density = d,
                    surface = GlassSurface.FROSTED,
                    optics = GlassOptics.FROSTED.copy(
                        bevelDp = 16f,
                        refractionDp = 6f,
                        frostAmount = 0.95f,
                    ),
                    palette = p,
                    shadowOffset = 14f,
                    shadowSoft = 26f,
                    shadowOpacity = (if (p.isDark) 0.28f else 0.18f) * tc,
                ),
                pair,
            )
        }
    }
}
