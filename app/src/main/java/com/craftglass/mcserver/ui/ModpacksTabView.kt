package com.craftglass.mcserver.ui

import android.content.Context
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.EditorInfo
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.craftglass.mcserver.CraftGlassApp
import com.craftglass.mcserver.model.ModpackSearchQuery
import com.craftglass.mcserver.model.ModpackSortBy
import com.craftglass.mcserver.model.ModpackSummary
import com.craftglass.mcserver.model.ServerCoreOption
import com.craftglass.mcserver.model.ServerLoader
import com.craftglass.mcserver.modpack.CuratedModpackPreset
import dev.liquidglass.components.GlassAccordion
import dev.liquidglass.components.GlassAccordionItem
import dev.liquidglass.components.GlassAccordionVariant
import dev.liquidglass.components.GlassButton
import dev.liquidglass.components.GlassButtonSize
import dev.liquidglass.components.GlassCard
import dev.liquidglass.components.GlassSearch
import dev.liquidglass.components.GlassSelect
import dev.liquidglass.components.GlassTabs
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
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * Tab 1 — 整合包市场、服务端核心目录与本地导入中心.
 *
 * Uses a zero-relayout collapsible header overlay (`paddingTop` + hardware `translationY`) with
 * Quick-Return and a floating "置顶" pill so scrolling down collapses the top controls cleanly
 * at 120fps and expands visible list area to ~78% of screen height.
 *
 * Sub-modes switched via top [GlassTabs]:
 * - 0: Modrinth 整合包市场 (live search with 350ms debounce, Chinese curated presets, filters, pagination)
 * - 1: 服务端核心 (Paper / Purpur / Fabric / Forge / NeoForge / Vanilla live catalog)
 * - 2: 本地导入 (.mrpack / .zip / .jar via Android SAF picker)
 */
class ModpacksTabView(
    context: Context,
    private val host: HostCallbacks,
) : FrameLayout(context), ThemeableTab {

    private val app = CraftGlassApp.instance
    private var viewScope: CoroutineScope? = null
    private var currentDark = GlassConfig.isDark
    private var currentMode = 0
    private var suppressModeCallback = false

    // Modpacks state
    private val orderedPresets = listOf(
        CuratedModpackPreset.POPULAR,
        CuratedModpackPreset.OPTIMIZATION,
        CuratedModpackPreset.ADVENTURE,
        CuratedModpackPreset.TECHNOLOGY,
        CuratedModpackPreset.LIGHTWEIGHT,
        CuratedModpackPreset.MAGIC,
        CuratedModpackPreset.MULTIPLAYER,
    )
    private var selectedPreset: CuratedModpackPreset? = CuratedModpackPreset.POPULAR
    private var searchQueryText: String = ""
    private var selectedMcVersion: String? = null
    private var selectedLoader: ServerLoader? = null
    private var selectedSortBy: ModpackSortBy = ModpackSortBy.DOWNLOADS
    private var filtersExpanded = true

    private val modpackItems = mutableListOf<ModpackSummary>()
    private var modpackTotalHits = 0
    private var modpackOffset = 0
    private var isLoadingModpacks = false
    private var isLoadingMoreModpacks = false
    private var modpackSearchJob: Job? = null
    private var modpackDebounceJob: Job? = null
    private var hasInitialModpacksLoaded = false

    // Cores state
    private val coreLoaders = listOf(
        ServerLoader.PAPER,
        ServerLoader.PURPUR,
        ServerLoader.FABRIC,
        ServerLoader.FORGE,
        ServerLoader.NEOFORGE,
        ServerLoader.VANILLA,
    )
    private var selectedCoreLoader: ServerLoader = ServerLoader.PAPER
    private val coreCache = HashMap<ServerLoader, List<ServerCoreOption>>()
    private var coreFetchJob: Job? = null

    // Collapsible header + quick-return + scroll-to-top state
    private val headerOverlay: LinearLayout
    private val headerScrimDrawable: GradientDrawable
    private val modpacksControlsBox: LinearLayout
    private val coresControlsBox: LinearLayout
    private val scrollToTopBtn: GlassButton
    private var measuredHeaderHeight: Int = 0
    private var headerTranslationY: Float = 0f
    private var lastScrimAlphaByte: Int = 0
    private var scrollToTopVisible: Boolean = false
    private var lastImportScrollY: Int = 0
    private val snapInterpolator = DecelerateInterpolator(1.6f)

    // Shared header views for in-place theming
    private val headerTitle: TextView
    private val headerSubtitle: TextView
    private val modeTabs: GlassTabs

    // Mode 0 views (Modpacks)
    private val modpacksListHost: FrameLayout
    private lateinit var searchBar: GlassSearch
    private val presetChips = LinkedHashMap<CuratedModpackPreset, TextView>()
    private lateinit var filterBarContainer: LinearLayout
    private lateinit var mcVersionSelect: GlassSelect
    private lateinit var loaderSelect: GlassSelect
    private lateinit var sortSelect: GlassSelect
    private lateinit var modpackRecycler: RecyclerView
    private lateinit var modpackAdapter: ModpackListAdapter
    private lateinit var modpackStateCard: GlassCard
    private lateinit var modpackStateSpinner: ProgressBar
    private lateinit var modpackStateTitle: TextView
    private lateinit var modpackStateMessage: TextView
    private lateinit var modpackStateActionBtn: GlassButton

    // Mode 1 views (Cores)
    private val coresListHost: FrameLayout
    private val coreLoaderChips = LinkedHashMap<ServerLoader, TextView>()
    private lateinit var coreBannerCard: GlassCard
    private lateinit var coreBannerTitle: TextView
    private lateinit var coreBannerDesc: TextView
    private lateinit var coreRefreshBtn: GlassButton
    private lateinit var coreRecycler: RecyclerView
    private lateinit var coreAdapter: CoreListAdapter
    private lateinit var coreStateCard: GlassCard
    private lateinit var coreStateSpinner: ProgressBar
    private lateinit var coreStateTitle: TextView
    private lateinit var coreStateMessage: TextView
    private lateinit var coreStateRetryBtn: GlassButton

    // Mode 2 views (Local Import)
    private val importContainer: ScrollView
    private val importPrimaryLabels = mutableListOf<TextView>()
    private val importSecondaryLabels = mutableListOf<TextView>()
    private val importPills = mutableListOf<Pair<TextView, (Boolean) -> Int>>()
    private val importButtons = mutableListOf<Pair<GlassButton, (Boolean) -> Int>>()

    private val mcFilterOptions = listOf("全部版本", "1.21.4", "1.21.1", "1.20.1", "1.19.2", "1.18.2")
    private val loaderFilterOptions = listOf("全部核心", "Fabric", "Forge", "NeoForge")
    private val sortFilterOptions = listOf("热门下载", "最近更新", "相关度")

    init {
        // Strictly clip content at y = 0 right below MainActivity's floating topBarCard
        clipChildren = true
        clipToPadding = true

        // 1. Full-height content stack (starts at y = 0; top padding synced to measuredHeaderHeight)
        val contentHost = FrameLayout(context).apply {
            clipChildren = true
            clipToPadding = true
        }
        modpacksListHost = buildModpacksListHost()
        coresListHost = buildCoresListHost().apply { visibility = View.GONE }
        importContainer = buildImportMode().apply { visibility = View.GONE }

        contentHost.addView(modpacksListHost, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        contentHost.addView(coresListHost, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        contentHost.addView(importContainer, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(contentHost, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        // 2. Single collapsible header overlay (hardware translationY only — ZERO relayout during scroll!)
        headerScrimDrawable = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            buildHeaderScrimColors(currentDark),
        ).apply {
            alpha = 0
        }

        headerOverlay = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = headerScrimDrawable
            clipChildren = false
            clipToPadding = false
            setPadding(0, 0, 0, 4.dp(context))
        }

        // Top Header + Mode Tabs (aligned to unified 20dp visual grid)
        val headerBox = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(12.dp(context), 10.dp(context), 12.dp(context), 2.dp(context))
            clipChildren = false
            clipToPadding = false
        }
        headerTitle = makeGlassLabel(
            context = context,
            text = "整合包与核心",
            sizeSp = 23f,
            bold = true,
            color = CraftThemeColors.textPrimary(currentDark),
        ).apply { setPadding(8.dp(context), 0, 8.dp(context), 0) }
        headerSubtitle = makeGlassLabel(
            context = context,
            text = "Modrinth 整合包市场 · 官方服务端核心 · 本地一键导入",
            sizeSp = 12.5f,
            color = CraftThemeColors.textSecondary(currentDark),
        ).apply { setPadding(8.dp(context), 3.dp(context), 8.dp(context), 6.dp(context)) }
        headerBox.addView(headerTitle)
        headerBox.addView(headerSubtitle)

        modeTabs = GlassTabs(context).apply {
            options = listOf("整合包", "服务端核心", "本地导入")
            onSelectionChanged = { idx, _ ->
                if (!suppressModeCallback) {
                    switchSubMode(idx)
                }
            }
        }
        headerBox.addView(
            modeTabs,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT),
        )
        headerOverlay.addView(headerBox)

        // Sub-mode collapsible control panels
        modpacksControlsBox = buildModpacksControlsBox()
        coresControlsBox = buildCoresControlsBox().apply { visibility = View.GONE }
        headerOverlay.addView(modpacksControlsBox)
        headerOverlay.addView(coresControlsBox)

        addView(headerOverlay, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.TOP))

        // Sync top padding dynamically via post() whenever header height changes (never mutating layout synchronously)
        headerOverlay.addOnLayoutChangeListener { _, _, top, _, bottom, _, _, _, _ ->
            val newH = (bottom - top).coerceAtLeast(0)
            if (newH > 0) {
                val oldH = measuredHeaderHeight
                if (newH != oldH) {
                    measuredHeaderHeight = newH
                    headerOverlay.post {
                        syncScrollableTopPaddings(oldHeight = oldH, newHeight = newH)
                        applyHeaderTranslation(headerTranslationY)
                        updateHeaderScrimAndScrollToTop()
                    }
                } else {
                    applyHeaderTranslation(headerTranslationY)
                }
            }
        }

        // 3. Floating "置顶" Glass Pill anchored above bottom GlassTabBar
        scrollToTopBtn = GlassButton(context).apply {
            text = "置顶"
            icon = GlassIconType.CHEVRON_UP
            iconAtStart = true
            buttonSize = GlassButtonSize.XS
            material = GlassMaterial.TINTED
            tintColor = CraftThemeColors.emerald(currentDark)
            tintMix = 0.84f
            shadowInsetDp = 4f
            pull = false
            alpha = 0f
            scaleX = 0.86f
            scaleY = 0.86f
            visibility = View.GONE
            onClick = { handleScrollToTopClick() }
        }
        addView(
            scrollToTopBtn,
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.END).apply {
                rightMargin = 16.dp(context)
                bottomMargin = 104.dp(context)
            },
        )

        attachCollapsibleScrollListeners()
    }

    private fun buildHeaderScrimColors(isDark: Boolean): IntArray {
        val base = if (isDark) Color.parseColor("#0A1424") else Color.parseColor("#EAF3FF")
        return intArrayOf(
            withAlpha(base, 0.96f),
            withAlpha(base, 0.94f),
            withAlpha(base, 0.88f),
            Color.TRANSPARENT,
        )
    }

    private fun buildModpacksControlsBox(): LinearLayout {
        val col = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
        }

        // Search input
        searchBar = GlassSearch(context).apply {
            editText.hint = "搜索整合包（如 ATM、Cobblemon）"
            editText.imeOptions = EditorInfo.IME_ACTION_SEARCH
            editText.setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEARCH || actionId == EditorInfo.IME_ACTION_DONE) {
                    modpackDebounceJob?.cancel()
                    searchQueryText = editText.text?.toString().orEmpty().trim()
                    if (searchQueryText.isNotEmpty()) {
                        selectedPreset = null
                        updatePresetChipStyles()
                    }
                    expandHeader(animate = true)
                    loadModpacks(reset = true)
                    true
                } else {
                    false
                }
            }
            onQueryChanged = { query ->
                val trimmed = query.trim()
                if (trimmed != searchQueryText) {
                    searchQueryText = trimmed
                    if (trimmed.isNotEmpty() && selectedPreset != null) {
                        selectedPreset = null
                        updatePresetChipStyles()
                    } else if (trimmed.isEmpty() && selectedPreset == null) {
                        selectedPreset = CuratedModpackPreset.POPULAR
                        updatePresetChipStyles()
                    }
                    expandHeader(animate = true)
                    scheduleDebouncedSearch()
                }
            }
            onActionDropletClicked = { idx ->
                when (idx) {
                    0 -> {
                        // Sparkle -> Popular curated reset + expand header + jump to top
                        modpackDebounceJob?.cancel()
                        if (searchBar.editText.text?.isNotEmpty() == true) {
                            searchQueryText = ""
                            searchBar.editText.setText("")
                        }
                        selectedPreset = CuratedModpackPreset.POPULAR
                        selectedMcVersion = null
                        selectedLoader = null
                        selectedSortBy = ModpackSortBy.DOWNLOADS
                        mcVersionSelect.selectedIndex = 0
                        loaderSelect.selectedIndex = 0
                        sortSelect.selectedIndex = 0
                        updatePresetChipStyles()
                        expandHeader(animate = true)
                        modpackRecycler.scrollToPosition(0)
                        loadModpacks(reset = true)
                        host.showToast("已切换到热门整合包")
                    }
                    1 -> {
                        // Sliders -> Toggle filter bar smoothly + expand header + brief feedback
                        filtersExpanded = !filtersExpanded
                        filterBarContainer.visibility = if (filtersExpanded) View.VISIBLE else View.GONE
                        expandHeader(animate = true)
                        host.showToast(if (filtersExpanded) "已展开筛选栏" else "已收起筛选栏")
                    }
                }
            }
        }
        col.addView(
            searchBar,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                leftMargin = 12.dp(context)
                rightMargin = 12.dp(context)
            },
        )

        // Curated Chinese preset chips
        val presetScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            clipToPadding = false
            setPadding(20.dp(context), 2.dp(context), 20.dp(context), 6.dp(context))
        }
        val presetRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        orderedPresets.forEach { preset ->
            val chip = createSelectableChip(preset.displayName) {
                glassHapticClick()
                selectedPreset = preset
                if (searchBar.editText.text?.isNotEmpty() == true) {
                    searchQueryText = ""
                    searchBar.editText.setText("")
                }
                updatePresetChipStyles()
                expandHeader(animate = true)
                loadModpacks(reset = true)
            }
            presetChips[preset] = chip
            presetRow.addView(
                chip,
                LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, 34.dp(context)).apply {
                    rightMargin = 8.dp(context)
                },
            )
        }
        presetScroll.addView(presetRow)
        col.addView(presetScroll)
        updatePresetChipStyles()

        // Compact 3-column filter bar (17dp + 3dp shadowInset = 20dp aligned with cards)
        filterBarContainer = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(17.dp(context), 0, 17.dp(context), 6.dp(context))
            clipChildren = false
            clipToPadding = false
        }
        mcVersionSelect = GlassSelect(context).apply {
            options = mcFilterOptions
            selectedIndex = 0
            buttonSize = GlassButtonSize.XS
            shadowInsetDp = 3f
            pull = false
            wrapExpandOnOpen(this)
            onOptionSelected = { idx, value ->
                selectedMcVersion = if (idx == 0) null else value
                expandHeader(animate = true)
                loadModpacks(reset = true)
            }
        }
        loaderSelect = GlassSelect(context).apply {
            options = loaderFilterOptions
            selectedIndex = 0
            buttonSize = GlassButtonSize.XS
            shadowInsetDp = 3f
            pull = false
            wrapExpandOnOpen(this)
            onOptionSelected = { idx, _ ->
                selectedLoader = when (idx) {
                    1 -> ServerLoader.FABRIC
                    2 -> ServerLoader.FORGE
                    3 -> ServerLoader.NEOFORGE
                    else -> null
                }
                expandHeader(animate = true)
                loadModpacks(reset = true)
            }
        }
        sortSelect = GlassSelect(context).apply {
            options = sortFilterOptions
            selectedIndex = 0
            buttonSize = GlassButtonSize.XS
            shadowInsetDp = 3f
            pull = false
            wrapExpandOnOpen(this)
            onOptionSelected = { idx, _ ->
                selectedSortBy = when (idx) {
                    1 -> ModpackSortBy.UPDATED
                    2 -> ModpackSortBy.RELEVANCE
                    else -> ModpackSortBy.DOWNLOADS
                }
                expandHeader(animate = true)
                loadModpacks(reset = true)
            }
        }
        filterBarContainer.addView(mcVersionSelect, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            rightMargin = 4.dp(context)
        })
        filterBarContainer.addView(loaderSelect, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            rightMargin = 4.dp(context)
        })
        filterBarContainer.addView(sortSelect, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        col.addView(filterBarContainer)
        return col
    }

    private fun wrapExpandOnOpen(select: GlassSelect) {
        val originalClick = select.onClick
        select.onClick = {
            if (headerTranslationY < -1f) {
                expandHeader(animate = false)
            }
            originalClick?.invoke()
        }
    }

    private fun buildModpacksListHost(): FrameLayout {
        val listHost = FrameLayout(context).apply {
            clipChildren = true
            clipToPadding = true
        }

        modpackAdapter = ModpackListAdapter(
            isDarkInitial = currentDark,
            onDeployClick = { summary ->
                ModpackDeployDialog.show(
                    host = host,
                    target = DeployTarget.ModrinthModpack(
                        modpack = summary,
                        initialMcVersion = selectedMcVersion,
                        initialLoader = selectedLoader,
                    ),
                )
            },
            onLoadMoreClick = { loadModpacks(reset = false) },
        )
        modpackRecycler = RecyclerView(context).apply {
            layoutManager = LinearLayoutManager(context)
            adapter = modpackAdapter
            clipToPadding = false
            clipChildren = true
            setItemViewCacheSize(6)
            setPadding(14.dp(context), 6.dp(context), 14.dp(context), 112.dp(context))
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        listHost.addView(modpackRecycler, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        // State card (loading / error / empty)
        modpackStateCard = GlassCard(context).apply {
            clearExplicitSurface()
            cornerRadiusDp = 26f
            setPadding(24.dp(context), 22.dp(context), 24.dp(context), 22.dp(context))
            visibility = View.GONE
        }
        val stateInner = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(8.dp(context), 12.dp(context), 8.dp(context), 12.dp(context))
        }
        modpackStateSpinner = ProgressBar(context).apply { isIndeterminate = true }
        modpackStateTitle = makeGlassLabel(
            context = context,
            text = "正在加载整合包…",
            sizeSp = 15.5f,
            bold = true,
            color = CraftThemeColors.textPrimary(currentDark),
        ).apply {
            gravity = Gravity.CENTER
            setPadding(0, 10.dp(context), 0, 4.dp(context))
        }
        modpackStateMessage = makeGlassLabel(
            context = context,
            text = "已自动启用镜像与官方源回退机制",
            sizeSp = 12.5f,
            color = CraftThemeColors.textSecondary(currentDark),
        ).apply { gravity = Gravity.CENTER }
        modpackStateActionBtn = GlassButton(context).apply {
            text = "重新加载"
            buttonSize = GlassButtonSize.SM
            shadowInsetDp = 4f
            pull = false
            visibility = View.GONE
            onClick = { loadModpacks(reset = true) }
        }
        stateInner.addView(modpackStateSpinner, LinearLayout.LayoutParams(34.dp(context), 34.dp(context)))
        stateInner.addView(modpackStateTitle)
        stateInner.addView(modpackStateMessage)
        stateInner.addView(
            modpackStateActionBtn,
            LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = 12.dp(context)
            },
        )
        modpackStateCard.addView(stateInner)
        listHost.addView(
            modpackStateCard,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.TOP).apply {
                topMargin = 20.dp(context)
                leftMargin = 16.dp(context)
                rightMargin = 16.dp(context)
            },
        )
        return listHost
    }

    private fun buildCoresControlsBox(): LinearLayout {
        val col = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
        }

        // Core loader selector chips
        val chipScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            clipToPadding = false
            setPadding(20.dp(context), 4.dp(context), 20.dp(context), 8.dp(context))
        }
        val chipRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        coreLoaders.forEach { loader ->
            val chip = createSelectableChip(loader.displayName) {
                glassHapticClick()
                selectedCoreLoader = loader
                updateCoreLoaderChipStyles()
                updateCoreBannerText()
                expandHeader(animate = true)
                loadCoreOptions(forceRefresh = false)
            }
            coreLoaderChips[loader] = chip
            chipRow.addView(
                chip,
                LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, 36.dp(context)).apply {
                    rightMargin = 8.dp(context)
                },
            )
        }
        chipScroll.addView(chipRow)
        col.addView(chipScroll)

        // Banner describing selected core + refresh button
        coreBannerCard = GlassCard(context).apply {
            clearExplicitSurface()
            cornerRadiusDp = 24f
            setPadding(22.dp(context), 18.dp(context), 22.dp(context), 18.dp(context))
        }
        val bannerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val bannerCol = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        coreBannerTitle = makeGlassLabel(
            context = context,
            text = "",
            sizeSp = 14.5f,
            bold = true,
            color = CraftThemeColors.textPrimary(currentDark),
        )
        coreBannerDesc = makeGlassLabel(
            context = context,
            text = "",
            sizeSp = 12f,
            color = CraftThemeColors.textSecondary(currentDark),
            maxLines = 2,
        ).apply { setPadding(0, 3.dp(context), 0, 0) }
        bannerCol.addView(coreBannerTitle)
        bannerCol.addView(coreBannerDesc)
        bannerRow.addView(bannerCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            rightMargin = 8.dp(context)
        })
        coreRefreshBtn = GlassButton(context).apply {
            text = "刷新"
            buttonSize = GlassButtonSize.XS
            shadowInsetDp = 3f
            pull = false
            onClick = { loadCoreOptions(forceRefresh = true) }
        }
        bannerRow.addView(coreRefreshBtn)
        coreBannerCard.addView(bannerRow)
        col.addView(
            coreBannerCard,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                leftMargin = 14.dp(context)
                rightMargin = 14.dp(context)
                bottomMargin = 6.dp(context)
            },
        )
        updateCoreLoaderChipStyles()
        updateCoreBannerText()
        return col
    }

    private fun buildCoresListHost(): FrameLayout {
        val listHost = FrameLayout(context).apply {
            clipChildren = true
            clipToPadding = true
        }
        coreAdapter = CoreListAdapter(
            isDarkInitial = currentDark,
            onDeployClick = { option ->
                ModpackDeployDialog.show(
                    host = host,
                    target = DeployTarget.ServerCore(option),
                )
            },
        )
        coreRecycler = RecyclerView(context).apply {
            layoutManager = LinearLayoutManager(context)
            adapter = coreAdapter
            clipToPadding = false
            clipChildren = true
            setItemViewCacheSize(6)
            setPadding(14.dp(context), 6.dp(context), 14.dp(context), 112.dp(context))
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        listHost.addView(coreRecycler, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        coreStateCard = GlassCard(context).apply {
            clearExplicitSurface()
            cornerRadiusDp = 26f
            setPadding(24.dp(context), 22.dp(context), 24.dp(context), 22.dp(context))
            visibility = View.GONE
        }
        val stateInner = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(8.dp(context), 12.dp(context), 8.dp(context), 12.dp(context))
        }
        coreStateSpinner = ProgressBar(context).apply { isIndeterminate = true }
        coreStateTitle = makeGlassLabel(
            context = context,
            text = "正在拉取官方核心版本…",
            sizeSp = 15f,
            bold = true,
            color = CraftThemeColors.textPrimary(currentDark),
        ).apply {
            gravity = Gravity.CENTER
            setPadding(0, 10.dp(context), 0, 4.dp(context))
        }
        coreStateMessage = makeGlassLabel(
            context = context,
            text = "连接核心元数据 API 获取最新构建号",
            sizeSp = 12.5f,
            color = CraftThemeColors.textSecondary(currentDark),
        ).apply { gravity = Gravity.CENTER }
        coreStateRetryBtn = GlassButton(context).apply {
            text = "重试"
            buttonSize = GlassButtonSize.SM
            shadowInsetDp = 4f
            pull = false
            visibility = View.GONE
            onClick = { loadCoreOptions(forceRefresh = true) }
        }
        stateInner.addView(coreStateSpinner, LinearLayout.LayoutParams(34.dp(context), 34.dp(context)))
        stateInner.addView(coreStateTitle)
        stateInner.addView(coreStateMessage)
        stateInner.addView(
            coreStateRetryBtn,
            LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = 12.dp(context)
            },
        )
        coreStateCard.addView(stateInner)
        listHost.addView(
            coreStateCard,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.TOP).apply {
                topMargin = 18.dp(context)
                leftMargin = 16.dp(context)
                rightMargin = 16.dp(context)
            },
        )
        return listHost
    }

    private fun buildImportMode(): ScrollView {
        val scroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            clipToPadding = false
            clipChildren = true
            setPadding(14.dp(context), 6.dp(context), 14.dp(context), 112.dp(context))
        }
        val col = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
        }

        // Option 1: .mrpack
        col.addView(
            buildImportOptionCard(
                badgeText = ".mrpack",
                badgeColorProvider = { CraftThemeColors.emerald(it) },
                title = "导入 .mrpack 整合包",
                subtitle = "支持 Modrinth / PCL2 / HMCL 导出的标准整合包格式。自动解析模组清单、跳过纯客户端模组并并行下载服务端依赖。",
                buttonText = "选择 .mrpack 文件",
                mimeTypes = arrayOf(
                    "application/x-modrinth-modpack+zip",
                    "application/zip",
                    "application/octet-stream",
                    "*/*",
                ),
                kind = LocalImportKind.MRPACK,
            ),
        )

        // Option 2: .zip server pack
        col.addView(
            buildImportOptionCard(
                badgeText = ".zip",
                badgeColorProvider = { CraftThemeColors.cyan(it) },
                title = "导入服务端 .zip 整合包",
                subtitle = "适配 CurseForge / 网盘 / B站常见服务端打包。支持单层文件夹自动解包，并自动识别服务端核心 JAR 或 Forge/NeoForge unix_args.txt。",
                buttonText = "选择 .zip 压缩包",
                mimeTypes = arrayOf(
                    "application/zip",
                    "application/x-zip-compressed",
                    "application/octet-stream",
                    "*/*",
                ),
                kind = LocalImportKind.ZIP,
            ),
        )

        // Option 3: standalone .jar core
        col.addView(
            buildImportOptionCard(
                badgeText = ".jar",
                badgeColorProvider = { CraftThemeColors.amber(it) },
                title = "导入独立 .jar 服务端核心",
                subtitle = "直接导入本地 Paper / Spigot / Fabric / 自定义服务端 JAR，也支持 Forge / NeoForge 官方 installer.jar 自动执行安装。",
                buttonText = "选择 .jar 核心",
                mimeTypes = arrayOf(
                    "application/java-archive",
                    "application/x-java-archive",
                    "application/octet-stream",
                    "*/*",
                ),
                kind = LocalImportKind.JAR,
            ),
        )

        // Helpful FAQ Accordion
        val tipHeader = makeGlassLabel(
            context = context,
            text = "本地导入小贴士",
            sizeSp = 13.5f,
            bold = true,
            color = CraftThemeColors.textSecondary(currentDark),
        ).apply { setPadding(8.dp(context), 10.dp(context), 8.dp(context), 4.dp(context)) }
        importSecondaryLabels.add(tipHeader)
        col.addView(tipHeader)

        val accordion = GlassAccordion(context).apply {
            variant = GlassAccordionVariant.TILES
            items = listOf(
                GlassAccordionItem(
                    "为什么推荐优先使用 .mrpack？",
                    ".mrpack 文件体积小且自带准确的依赖清单，CraftGlass 会自动过滤纯客户端画质/光影模组，大幅提升手机端开服成功率并节省内存。",
                ),
                GlassAccordionItem(
                    "Forge / NeoForge 安装器需要准备什么？",
                    "执行 --installServer 需要对应版本的 Android Bionic Java 运行环境（MC ≤ 1.20.4 使用 Java 17，MC ≥ 1.20.5 使用 Java 21）。未安装时部署弹窗会自动帮您下载安装。",
                ),
                GlassAccordionItem(
                    "导入失败或缺少核心 JAR 怎么办？",
                    "部分客户端整合包 .zip 不包含服务端核心，建议改用「服务端核心」先部署对应版本的 Fabric / Forge，再在服务端管理页的「模组/插件」中批量导入模组。",
                ),
            )
            expandedIndex = -1
        }
        col.addView(
            accordion,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT),
        )

        scroll.addView(col, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        return scroll
    }

    private fun buildImportOptionCard(
        badgeText: String,
        badgeColorProvider: (Boolean) -> Int,
        title: String,
        subtitle: String,
        buttonText: String,
        mimeTypes: Array<String>,
        kind: LocalImportKind,
    ): GlassCard {
        val card = GlassCard(context).apply {
            clearExplicitSurface()
            cornerRadiusDp = 24f
            setPadding(22.dp(context), 20.dp(context), 22.dp(context), 20.dp(context))
        }

        val inner = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        val topRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val pill = makePillTag(context, badgeText, badgeColorProvider(currentDark), currentDark)
        importPills.add(pill to badgeColorProvider)
        topRow.addView(
            pill,
            LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                rightMargin = 10.dp(context)
            },
        )

        val titleView = makeGlassLabel(
            context = context,
            text = title,
            sizeSp = 15.5f,
            bold = true,
            color = CraftThemeColors.textPrimary(currentDark),
        )
        importPrimaryLabels.add(titleView)
        topRow.addView(titleView, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        inner.addView(topRow)

        val descView = makeGlassLabel(
            context = context,
            text = subtitle,
            sizeSp = 12.5f,
            color = CraftThemeColors.textSecondary(currentDark),
        ).apply {
            setLineSpacing(2.5f.dpF(context), 1f)
            setPadding(0, 8.dp(context), 0, 12.dp(context))
        }
        importSecondaryLabels.add(descView)
        inner.addView(descView)

        val pickBtn = GlassButton(context).apply {
            text = buttonText
            buttonSize = GlassButtonSize.SM
            icon = GlassIconType.PLUS
            material = GlassMaterial.TINTED
            tintColor = badgeColorProvider(currentDark)
            tintMix = 0.78f
            shadowInsetDp = 4f
            pull = false
            onClick = {
                host.launchOpenDocument(mimeTypes) { uri, fileName ->
                    val trimmed = fileName.trim()
                    val lower = trimmed.lowercase(Locale.US)
                    val hasSupportedExt = lower.endsWith(".mrpack") || lower.endsWith(".zip") || lower.endsWith(".jar")
                    val safeName = when {
                        trimmed.isEmpty() -> "local${kind.badgeText}"
                        !hasSupportedExt -> "$trimmed${kind.badgeText}"
                        else -> trimmed
                    }
                    ModpackDeployDialog.show(
                        host = host,
                        target = DeployTarget.LocalPackage(
                            uri = uri,
                            fileName = safeName,
                            kind = kind,
                        ),
                    )
                }
            }
        }
        inner.addView(pickBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        importButtons.add(pickBtn to badgeColorProvider)

        card.addView(inner)
        card.layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { bottomMargin = 12.dp(context) }
        return card
    }

    // -------------------------------------------------------------------------
    // Collapsible Header + Quick-Return + Floating Scroll-to-Top Coordination
    // -------------------------------------------------------------------------

    private fun attachCollapsibleScrollListeners() {
        val recyclerListener = object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                if ((currentMode == 0 && recyclerView !== modpackRecycler) ||
                    (currentMode == 1 && recyclerView !== coreRecycler) ||
                    currentMode == 2
                ) {
                    return
                }
                val h = measuredHeaderHeight.toFloat()
                if (h <= 0f) return

                val offset = recyclerView.computeVerticalScrollOffset()
                if (dy != 0) {
                    headerOverlay.animate().cancel()
                    val nextY = if (offset <= 0) {
                        0f
                    } else {
                        (headerTranslationY - dy).coerceIn(-h, 0f)
                    }
                    applyHeaderTranslation(nextY)
                } else if (offset <= 0 && headerTranslationY != 0f) {
                    applyHeaderTranslation(0f)
                }
                updateHeaderScrimAndScrollToTop(offset)
            }

            override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                if ((currentMode == 0 && recyclerView !== modpackRecycler) ||
                    (currentMode == 1 && recyclerView !== coreRecycler) ||
                    currentMode == 2
                ) {
                    return
                }
                if (newState == RecyclerView.SCROLL_STATE_IDLE) {
                    snapHeaderAfterScroll(recyclerView.computeVerticalScrollOffset())
                }
            }
        }

        modpackRecycler.addOnScrollListener(recyclerListener)
        coreRecycler.addOnScrollListener(recyclerListener)

        importContainer.setOnScrollChangeListener { _, _, scrollY, _, _ ->
            if (currentMode != 2) return@setOnScrollChangeListener
            val dy = scrollY - lastImportScrollY
            lastImportScrollY = scrollY
            val h = measuredHeaderHeight.toFloat()
            if (h <= 0f) return@setOnScrollChangeListener

            headerOverlay.animate().cancel()
            val nextY = if (scrollY <= 0) {
                0f
            } else {
                (headerTranslationY - dy).coerceIn(-h, 0f)
            }
            applyHeaderTranslation(nextY)
            updateHeaderScrimAndScrollToTop(scrollY)
        }
    }

    private fun syncScrollableTopPaddings(oldHeight: Int, newHeight: Int) {
        val targetPadTop = newHeight + 6.dp(context)
        val delta = if (oldHeight > 0) newHeight - oldHeight else 0

        if (currentMode == 0) {
            val wasAtTop = modpackRecycler.computeVerticalScrollOffset() <= 8.dp(context)
            updateTopPadding(modpackRecycler, targetPadTop)
            updateStateCardTopMargin(modpackStateCard, newHeight + 16.dp(context))
            if (wasAtTop && modpackAdapter.itemCount > 0) {
                (modpackRecycler.layoutManager as? LinearLayoutManager)?.scrollToPositionWithOffset(0, 0)
            } else if (delta != 0 && !wasAtTop) {
                // Keep current cards visually anchored when filter bar expands/collapses mid-list
                modpackRecycler.scrollBy(0, delta)
            }
        } else if (currentMode == 1) {
            val wasAtTop = coreRecycler.computeVerticalScrollOffset() <= 8.dp(context)
            updateTopPadding(coreRecycler, targetPadTop)
            updateStateCardTopMargin(coreStateCard, newHeight + 16.dp(context))
            if (wasAtTop && coreAdapter.itemCount > 0) {
                (coreRecycler.layoutManager as? LinearLayoutManager)?.scrollToPositionWithOffset(0, 0)
            }
        } else {
            updateTopPadding(importContainer, targetPadTop)
        }
    }

    private fun updateTopPadding(view: View, topPaddingPx: Int) {
        if (view.paddingTop != topPaddingPx) {
            view.setPadding(view.paddingLeft, topPaddingPx, view.paddingRight, view.paddingBottom)
        }
    }

    private fun updateStateCardTopMargin(card: View, topMarginPx: Int) {
        val lp = card.layoutParams as? LayoutParams ?: return
        if (lp.topMargin != topMarginPx) {
            lp.topMargin = topMarginPx
            card.layoutParams = lp
        }
    }

    private fun applyHeaderTranslation(y: Float) {
        if (measuredHeaderHeight <= 0) {
            headerTranslationY = 0f
            headerOverlay.translationY = 0f
            if (headerOverlay.visibility != View.VISIBLE) {
                headerOverlay.visibility = View.VISIBLE
            }
            return
        }
        val h = measuredHeaderHeight.toFloat()
        val clamped = y.coerceIn(-h, 0f)
        headerTranslationY = clamped
        headerOverlay.translationY = clamped

        // Once completely off-screen, mark INVISIBLE so taps at top of screen pass straight to the top card
        val fullyHidden = h > 4f && clamped <= -h + 2f
        val desiredVis = if (fullyHidden) View.INVISIBLE else View.VISIBLE
        if (headerOverlay.visibility != desiredVis) {
            headerOverlay.visibility = desiredVis
        }
    }

    private fun expandHeader(animate: Boolean) {
        headerOverlay.animate().cancel()
        if (headerOverlay.visibility != View.VISIBLE) {
            headerOverlay.visibility = View.VISIBLE
        }
        if (!animate || kotlin.math.abs(headerTranslationY) < 1f) {
            applyHeaderTranslation(0f)
            updateHeaderScrimAndScrollToTop()
            return
        }
        headerOverlay.animate()
            .translationY(0f)
            .setDuration(200L)
            .setInterpolator(snapInterpolator)
            .setUpdateListener {
                headerTranslationY = headerOverlay.translationY
            }
            .withEndAction {
                applyHeaderTranslation(0f)
                updateHeaderScrimAndScrollToTop()
            }
            .start()
    }

    private fun snapHeaderAfterScroll(scrollOffset: Int) {
        val h = measuredHeaderHeight.toFloat()
        if (h <= 0f) return
        val visibleRatio = (h + headerTranslationY) / h
        val shouldOpen = scrollOffset < h || visibleRatio > 0.45f
        val targetY = if (shouldOpen) 0f else -h
        if (kotlin.math.abs(headerTranslationY - targetY) < 1.5f) {
            applyHeaderTranslation(targetY)
            return
        }
        if (shouldOpen && headerOverlay.visibility != View.VISIBLE) {
            headerOverlay.visibility = View.VISIBLE
        }
        headerOverlay.animate().cancel()
        headerOverlay.animate()
            .translationY(targetY)
            .setDuration(190L)
            .setInterpolator(snapInterpolator)
            .setUpdateListener {
                headerTranslationY = headerOverlay.translationY
            }
            .withEndAction {
                applyHeaderTranslation(targetY)
                updateHeaderScrimAndScrollToTop()
            }
            .start()
    }

    private fun currentActiveScrollOffset(): Int = when (currentMode) {
        0 -> modpackRecycler.computeVerticalScrollOffset()
        1 -> coreRecycler.computeVerticalScrollOffset()
        else -> importContainer.scrollY
    }

    private fun updateHeaderScrimAndScrollToTop(explicitOffset: Int = currentActiveScrollOffset()) {
        val threshold = 8.dp(context).toFloat()
        val scrimAlpha = when {
            explicitOffset <= threshold -> 0f
            explicitOffset >= threshold * 4f -> 1f
            else -> ((explicitOffset - threshold) / (threshold * 3f)).coerceIn(0f, 1f)
        }
        val alphaByte = (scrimAlpha * 255f).toInt().coerceIn(0, 255)
        if (kotlin.math.abs(lastScrimAlphaByte - alphaByte) >= 3 || (alphaByte == 0 && lastScrimAlphaByte != 0) || (alphaByte == 255 && lastScrimAlphaByte != 255)) {
            lastScrimAlphaByte = alphaByte
            headerScrimDrawable.alpha = alphaByte
            headerOverlay.invalidate()
        }

        val showThreshold = measuredHeaderHeight.coerceAtLeast(180.dp(context))
        val shouldShowTop = (currentMode == 0 || currentMode == 1) && explicitOffset > showThreshold
        setScrollToTopVisible(shouldShowTop)
    }

    private fun setScrollToTopVisible(show: Boolean) {
        if (scrollToTopVisible == show) return
        scrollToTopVisible = show
        scrollToTopBtn.animate().cancel()
        if (show) {
            if (scrollToTopBtn.visibility != View.VISIBLE) {
                scrollToTopBtn.visibility = View.VISIBLE
            }
            scrollToTopBtn.animate()
                .alpha(1f)
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(180L)
                .setInterpolator(snapInterpolator)
                .start()
        } else {
            scrollToTopBtn.animate()
                .alpha(0f)
                .scaleX(0.86f)
                .scaleY(0.86f)
                .setDuration(150L)
                .setInterpolator(snapInterpolator)
                .withEndAction {
                    if (!scrollToTopVisible) {
                        scrollToTopBtn.visibility = View.GONE
                    }
                }
                .start()
        }
    }

    private fun handleScrollToTopClick() {
        expandHeader(animate = true)
        setScrollToTopVisible(false)
        when (currentMode) {
            0 -> {
                if (modpackAdapter.itemCount > 0) {
                    val lm = modpackRecycler.layoutManager as? LinearLayoutManager
                    val firstVis = lm?.findFirstVisibleItemPosition() ?: 0
                    if (firstVis > 12) {
                        modpackRecycler.scrollToPosition(8)
                    }
                    modpackRecycler.smoothScrollToPosition(0)
                }
            }
            1 -> {
                if (coreAdapter.itemCount > 0) {
                    coreRecycler.smoothScrollToPosition(0)
                }
            }
            2 -> importContainer.smoothScrollTo(0, 0)
        }
    }

    private fun createSelectableChip(label: String, onTap: () -> Unit): TextView = TextView(context).apply {
        text = label
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        gravity = Gravity.CENTER
        setSingleLine(true)
        includeFontPadding = false
        setPadding(14.dp(context), 0, 14.dp(context), 0)
        isClickable = true
        isFocusable = true
        setOnClickListener { onTap() }
    }

    private fun styleChip(chip: TextView, selected: Boolean, accentColor: Int) {
        val bg = (chip.background as? GradientDrawable) ?: GradientDrawable().also {
            it.cornerRadius = 999f.dpF(context)
            chip.background = it
        }
        if (selected) {
            bg.setColor(withAlpha(accentColor, if (currentDark) 0.28f else 0.18f))
            bg.setStroke(1.2f.dpF(context).toInt().coerceAtLeast(1), withAlpha(accentColor, 0.72f))
            chip.setTextColor(accentColor)
        } else {
            bg.setColor(CraftThemeColors.chipSurface(currentDark))
            bg.setStroke(1.dp(context), CraftThemeColors.chipStroke(currentDark))
            chip.setTextColor(CraftThemeColors.textSecondary(currentDark))
        }
    }

    private fun updatePresetChipStyles() {
        val accent = CraftThemeColors.emerald(currentDark)
        presetChips.forEach { (preset, chip) ->
            styleChip(chip, preset == selectedPreset, accent)
        }
    }

    private fun updateCoreLoaderChipStyles() {
        coreLoaderChips.forEach { (loader, chip) ->
            styleChip(chip, loader == selectedCoreLoader, CraftThemeColors.loaderColor(loader, currentDark))
        }
    }

    private fun updateCoreBannerText() {
        val (title, desc) = when (selectedCoreLoader) {
            ServerLoader.PAPER -> "Paper · 高性能插件核心" to "目前最受欢迎的高性能 Bukkit/Spigot 插件服务端，手机端低内存表现优秀。"
            ServerLoader.PURPUR -> "Purpur · 高度可定制插件核心" to "基于 Paper 扩展，提供丰富趣味玩法配置与额外性能优化。"
            ServerLoader.FABRIC -> "Fabric · 轻量现代化模组核心" to "启动飞快、内存占用低，官方直接提供可运行服务端 JAR，适合手机端模组服。"
            ServerLoader.FORGE -> "Forge · 经典大型模组核心" to "海量老牌模组生态支持；首次部署将自动运行 --installServer 安装依赖库。"
            ServerLoader.NEOFORGE -> "NeoForge · 新一代模组核心" to "MC 1.20.4+ / 1.21.x 主流模组加载器；部署时自动执行安装器并配置 unix_args。"
            ServerLoader.VANILLA -> "Vanilla · Mojang 官方纯净核心" to "100% 原版机制体验，支持通过 BMCLAPI 国内镜像快速下载。"
            else -> "${selectedCoreLoader.displayName} 服务端核心" to "官方服务端核心下载。"
        }
        coreBannerTitle.text = title
        coreBannerDesc.text = desc
    }

    private fun switchSubMode(index: Int) {
        currentMode = index.coerceIn(0, 2)
        modpacksControlsBox.visibility = if (currentMode == 0) View.VISIBLE else View.GONE
        coresControlsBox.visibility = if (currentMode == 1) View.VISIBLE else View.GONE

        modpacksListHost.visibility = if (currentMode == 0) View.VISIBLE else View.GONE
        coresListHost.visibility = if (currentMode == 1) View.VISIBLE else View.GONE
        importContainer.visibility = if (currentMode == 2) View.VISIBLE else View.GONE

        expandHeader(animate = false)
        lastImportScrollY = importContainer.scrollY
        // Force header re-sync after controls visibility switches
        headerOverlay.post {
            val h = headerOverlay.height
            if (h > 0) {
                measuredHeaderHeight = h
                syncScrollableTopPaddings(oldHeight = 0, newHeight = h)
                updateHeaderScrimAndScrollToTop()
            }
            host.notifyBackdropContentChanged()
        }

        if (currentMode == 0 && !hasInitialModpacksLoaded && !isLoadingModpacks) {
            loadModpacks(reset = true)
        } else if (currentMode == 1 && coreCache[selectedCoreLoader] == null) {
            loadCoreOptions(forceRefresh = false)
        }
    }

    private fun scheduleDebouncedSearch() {
        modpackDebounceJob?.cancel()
        modpackDebounceJob = viewScope?.launch {
            delay(350L)
            loadModpacks(reset = true)
        }
    }

    private fun loadModpacks(reset: Boolean) {
        val scope = viewScope ?: return
        if (!reset && (isLoadingMoreModpacks || isLoadingModpacks || modpackItems.size >= modpackTotalHits)) {
            return
        }

        if (reset) {
            modpackSearchJob?.cancel()
            isLoadingModpacks = true
            isLoadingMoreModpacks = false
            modpackOffset = 0
            if (modpackItems.isEmpty()) {
                showModpackState(
                    loading = true,
                    title = "正在加载整合包市场…",
                    message = "正在从 Modrinth ${if (app.settingsStore.current.useChinaMirror) "(MCIM 国内镜像优先)" else "(官方源)"} 拉取服务端兼容整合包",
                    actionLabel = null,
                )
            }
        } else {
            isLoadingMoreModpacks = true
            modpackAdapter.setFooterState(hasMore = true, loadingMore = true, totalCount = modpackTotalHits)
        }

        val targetOffset = if (reset) 0 else modpackItems.size
        val queryStr = searchQueryText
        val preset = selectedPreset
        val mcVer = selectedMcVersion
        val loader = selectedLoader
        val sort = selectedSortBy
        val useMirror = app.settingsStore.current.useChinaMirror

        modpackSearchJob = scope.launch {
            val result = if (queryStr.isBlank() && preset != null && sort == preset.sortBy) {
                app.modrinthClient.getCuratedRecommendedModpacks(
                    preset = preset,
                    mcVersion = mcVer,
                    loader = loader,
                    limit = PAGE_SIZE,
                    offset = targetOffset,
                    useMirror = useMirror,
                )
            } else {
                app.modrinthClient.searchModpacks(
                    query = ModpackSearchQuery(
                        query = queryStr,
                        mcVersion = mcVer,
                        loader = loader,
                        category = if (queryStr.isBlank()) preset?.category else null,
                        sortBy = sort,
                        offset = targetOffset,
                        limit = PAGE_SIZE,
                    ),
                    useMirror = useMirror,
                )
            }

            isLoadingModpacks = false
            isLoadingMoreModpacks = false
            hasInitialModpacksLoaded = true

            result.onSuccess { page ->
                if (reset) {
                    modpackItems.clear()
                }
                val existingIds = modpackItems.mapTo(HashSet()) { it.id }
                val fresh = page.hits.filter { existingIds.add(it.id) }
                modpackItems.addAll(fresh)
                modpackTotalHits = page.totalHits
                modpackOffset = modpackItems.size

                if (modpackItems.isEmpty()) {
                    modpackAdapter.submitData(emptyList(), hasMore = false, loadingMore = false, totalCount = 0)
                    showModpackState(
                        loading = false,
                        title = "未找到匹配的整合包",
                        message = "尝试更换关键词，或放宽 MC 版本与加载器筛选条件。",
                        actionLabel = "重置筛选",
                    ) {
                        searchQueryText = ""
                        searchBar.editText.setText("")
                        selectedPreset = CuratedModpackPreset.POPULAR
                        selectedMcVersion = null
                        selectedLoader = null
                        selectedSortBy = ModpackSortBy.DOWNLOADS
                        mcVersionSelect.selectedIndex = 0
                        loaderSelect.selectedIndex = 0
                        sortSelect.selectedIndex = 0
                        updatePresetChipStyles()
                        loadModpacks(reset = true)
                    }
                } else {
                    modpackStateCard.visibility = View.GONE
                    val hasMore = modpackItems.size < modpackTotalHits && page.hits.isNotEmpty()
                    modpackAdapter.submitData(
                        items = modpackItems.toList(),
                        hasMore = hasMore,
                        loadingMore = false,
                        totalCount = modpackTotalHits,
                    )
                    if (reset) {
                        (modpackRecycler.layoutManager as? LinearLayoutManager)?.scrollToPositionWithOffset(0, 0)
                        expandHeader(animate = false)
                        updateHeaderScrimAndScrollToTop(0)
                    }
                }
            }.onFailure { err ->
                if (modpackItems.isEmpty()) {
                    showModpackState(
                        loading = false,
                        title = "整合包列表加载失败",
                        message = "${err.message ?: "请检查网络连接"}（可在设置页切换国内镜像开关）",
                        actionLabel = "重试",
                    ) { loadModpacks(reset = true) }
                } else {
                    modpackAdapter.setFooterState(
                        hasMore = modpackItems.size < modpackTotalHits,
                        loadingMore = false,
                        totalCount = modpackTotalHits,
                    )
                    host.showToast("加载更多失败", err.message ?: "网络请求异常", isError = true)
                }
            }
        }
    }

    private fun showModpackState(
        loading: Boolean,
        title: String,
        message: String,
        actionLabel: String?,
        onAction: (() -> Unit)? = null,
    ) {
        modpackStateCard.visibility = View.VISIBLE
        modpackStateSpinner.visibility = if (loading) View.VISIBLE else View.GONE
        modpackStateTitle.text = title
        modpackStateMessage.text = message
        if (actionLabel != null && onAction != null) {
            modpackStateActionBtn.text = actionLabel
            modpackStateActionBtn.onClick = onAction
            modpackStateActionBtn.visibility = View.VISIBLE
        } else {
            modpackStateActionBtn.visibility = View.GONE
        }
    }

    private fun loadCoreOptions(forceRefresh: Boolean) {
        val loader = selectedCoreLoader
        val cached = coreCache[loader]
        if (!forceRefresh && cached != null) {
            coreStateCard.visibility = View.GONE
            coreAdapter.submitList(cached)
            (coreRecycler.layoutManager as? LinearLayoutManager)?.scrollToPositionWithOffset(0, 0)
            expandHeader(animate = false)
            updateHeaderScrimAndScrollToTop(0)
            return
        }

        val scope = viewScope ?: return
        coreFetchJob?.cancel()
        coreAdapter.submitList(emptyList())
        coreStateCard.visibility = View.VISIBLE
        coreStateSpinner.visibility = View.VISIBLE
        coreStateTitle.text = "正在获取 ${loader.displayName} 版本列表…"
        coreStateMessage.text = "正在实时查询最新可用 MC 版本与构建号"
        coreStateRetryBtn.visibility = View.GONE

        val useMirror = app.settingsStore.current.useChinaMirror
        coreFetchJob = scope.launch {
            val res = app.serverCoreCatalog.fetchCoreOptions(
                loader = loader,
                useMirror = useMirror,
                maxVersions = 14,
            )
            res.onSuccess { list ->
                if (list.isEmpty()) {
                    coreStateSpinner.visibility = View.GONE
                    coreStateTitle.text = "暂无可用的 ${loader.displayName} 版本"
                    coreStateMessage.text = "请点击下方按钮重试或切换其他服务端核心。"
                    coreStateRetryBtn.visibility = View.VISIBLE
                } else {
                    coreCache[loader] = list
                    coreStateCard.visibility = View.GONE
                    coreAdapter.submitList(list)
                    (coreRecycler.layoutManager as? LinearLayoutManager)?.scrollToPositionWithOffset(0, 0)
                    expandHeader(animate = false)
                    updateHeaderScrimAndScrollToTop(0)
                }
            }.onFailure { err ->
                coreStateSpinner.visibility = View.GONE
                coreStateTitle.text = "${loader.displayName} 目录加载失败"
                coreStateMessage.text = err.message ?: "请检查网络或切换国内镜像设置"
                coreStateRetryBtn.visibility = View.VISIBLE
            }
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        viewScope?.cancel()
        viewScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

        // Observe JRE installs so Core cards update "JRE 已就绪" badges live
        viewScope?.launch {
            app.jreManager.runtimes.collect {
                if (currentMode == 1 && coreAdapter.itemCount > 0) {
                    coreAdapter.notifyItemRangeChanged(0, coreAdapter.itemCount, PAYLOAD_THEME)
                }
            }
        }

        if (!hasInitialModpacksLoaded && !isLoadingModpacks) {
            loadModpacks(reset = true)
        }
    }

    override fun onDetachedFromWindow() {
        headerOverlay.animate().cancel()
        scrollToTopBtn.animate().cancel()
        modpackDebounceJob?.cancel()
        modpackSearchJob?.cancel()
        coreFetchJob?.cancel()
        viewScope?.cancel()
        viewScope = null
        super.onDetachedFromWindow()
    }

    override fun applyTheme(isDark: Boolean) {
        currentDark = isDark

        // Collapsible header backdrop scrim + floating scroll-to-top button (in-place!)
        headerScrimDrawable.colors = buildHeaderScrimColors(isDark)
        headerScrimDrawable.alpha = lastScrimAlphaByte
        headerOverlay.invalidate()
        scrollToTopBtn.tintColor = CraftThemeColors.emerald(isDark)

        headerTitle.setTextColor(CraftThemeColors.textPrimary(isDark))
        headerSubtitle.setTextColor(CraftThemeColors.textSecondary(isDark))

        // Modpacks mode
        updatePresetChipStyles()
        modpackStateTitle.setTextColor(CraftThemeColors.textPrimary(isDark))
        modpackStateMessage.setTextColor(CraftThemeColors.textSecondary(isDark))
        modpackAdapter.updateTheme(isDark)

        // Cores mode
        updateCoreLoaderChipStyles()
        coreBannerTitle.setTextColor(CraftThemeColors.textPrimary(isDark))
        coreBannerDesc.setTextColor(CraftThemeColors.textSecondary(isDark))
        coreStateTitle.setTextColor(CraftThemeColors.textPrimary(isDark))
        coreStateMessage.setTextColor(CraftThemeColors.textSecondary(isDark))
        coreAdapter.updateTheme(isDark)

        // Local import mode
        importPrimaryLabels.forEach { it.setTextColor(CraftThemeColors.textPrimary(isDark)) }
        importSecondaryLabels.forEach { it.setTextColor(CraftThemeColors.textSecondary(isDark)) }
        importPills.forEach { (pill, colorProvider) ->
            updatePillTag(pill, colorProvider(isDark), isDark)
        }
        importButtons.forEach { (btn, colorProvider) ->
            btn.tintColor = colorProvider(isDark)
        }
    }

    // -------------------------------------------------------------------------
    // Modpacks RecyclerView Adapter (in-place theme updates, pagination footer)
    // -------------------------------------------------------------------------
    private inner class ModpackListAdapter(
        isDarkInitial: Boolean,
        private val onDeployClick: (ModpackSummary) -> Unit,
        private val onLoadMoreClick: () -> Unit,
    ) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

        private var items: List<ModpackSummary> = emptyList()
        private var hasMore: Boolean = false
        private var loadingMore: Boolean = false
        private var totalCount: Int = 0
        private var isDark: Boolean = isDarkInitial

        fun submitData(
            items: List<ModpackSummary>,
            hasMore: Boolean,
            loadingMore: Boolean,
            totalCount: Int,
        ) {
            this.items = items
            this.hasMore = hasMore
            this.loadingMore = loadingMore
            this.totalCount = totalCount
            notifyDataSetChanged()
        }

        fun setFooterState(hasMore: Boolean, loadingMore: Boolean, totalCount: Int) {
            this.hasMore = hasMore
            this.loadingMore = loadingMore
            this.totalCount = totalCount
            if (items.isNotEmpty()) {
                notifyItemChanged(items.size)
            }
        }

        fun updateTheme(dark: Boolean) {
            isDark = dark
            if (itemCount > 0) {
                notifyItemRangeChanged(0, itemCount, PAYLOAD_THEME)
            }
        }

        override fun getItemCount(): Int = if (items.isEmpty()) 0 else items.size + 1

        override fun getItemViewType(position: Int): Int =
            if (position < items.size) TYPE_ITEM else TYPE_FOOTER

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            return if (viewType == TYPE_ITEM) {
                ModpackItemHolder(parent.context)
            } else {
                FooterHolder(parent.context)
            }
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            if (holder is ModpackItemHolder) {
                holder.bind(items[position], isDark)
            } else if (holder is FooterHolder) {
                holder.bind(hasMore, loadingMore, items.size, totalCount, isDark)
            }
        }

        override fun onBindViewHolder(
            holder: RecyclerView.ViewHolder,
            position: Int,
            payloads: MutableList<Any>,
        ) {
            if (payloads.contains(PAYLOAD_THEME)) {
                if (holder is ModpackItemHolder) {
                    holder.applyThemeColors(items[position], isDark)
                } else if (holder is FooterHolder) {
                    holder.applyThemeColors(isDark)
                }
            } else {
                onBindViewHolder(holder, position)
            }
        }

        private inner class ModpackItemHolder(ctx: Context) : RecyclerView.ViewHolder(
            GlassCard(ctx).apply {
                clearExplicitSurface()
                cornerRadiusDp = 24f
                setPadding(22.dp(ctx), 20.dp(ctx), 22.dp(ctx), 19.dp(ctx))
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = 12.dp(ctx) }
            },
        ) {
            val iconFrame: FrameLayout
            val iconBg: GradientDrawable
            val fallbackLetter: TextView
            val iconView: ImageView
            val titleView: TextView
            val authorView: TextView
            val downloadsPill: TextView
            val descView: TextView
            val tagsRow: LinearLayout
            val tagPool: List<TextView>
            val serverSideHint: TextView
            val deployBtn: GlassButton
            private var currentItem: ModpackSummary? = null

            init {
                val card = itemView as GlassCard
                val container = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    clipChildren = false
                    clipToPadding = false
                }

                // Top row: icon + title/author + downloads
                val topRow = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }

                iconBg = GradientDrawable().apply {
                    cornerRadius = 14f.dpF(ctx)
                }
                iconFrame = FrameLayout(ctx).apply {
                    background = iconBg
                    outlineProvider = object : ViewOutlineProvider() {
                        override fun getOutline(view: View, outline: Outline) {
                            outline.setRoundRect(0, 0, view.width, view.height, 14f.dpF(ctx))
                        }
                    }
                    clipToOutline = true
                }
                fallbackLetter = makeGlassLabel(ctx, "M", 18f, bold = true).apply { gravity = Gravity.CENTER }
                iconView = ImageView(ctx).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
                iconFrame.addView(fallbackLetter, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
                iconFrame.addView(iconView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
                topRow.addView(
                    iconFrame,
                    LinearLayout.LayoutParams(54.dp(ctx), 54.dp(ctx)).apply { rightMargin = 12.dp(ctx) },
                )

                val metaCol = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
                titleView = makeGlassLabel(ctx, "", 15.5f, bold = true, maxLines = 1)
                authorView = makeGlassLabel(ctx, "", 12f, maxLines = 1).apply {
                    setPadding(0, 4.dp(ctx), 0, 0)
                }
                metaCol.addView(titleView)
                metaCol.addView(authorView)
                topRow.addView(metaCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    rightMargin = 8.dp(ctx)
                })

                downloadsPill = makePillTag(ctx, "", CraftThemeColors.cyan(isDark), isDark)
                topRow.addView(downloadsPill)
                container.addView(topRow)

                // Description
                descView = makeGlassLabel(ctx, "", 12.5f, maxLines = 2).apply {
                    setLineSpacing(2.5f.dpF(ctx), 1f)
                    setPadding(0, 10.dp(ctx), 0, 10.dp(ctx))
                }
                container.addView(descView)

                // Reusable pool of 4 tag pills (zero allocations or view hierarchy mutations during scroll!)
                tagsRow = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, 0, 0, 10.dp(ctx))
                }
                val pool = ArrayList<TextView>(MAX_TAG_PILLS)
                repeat(MAX_TAG_PILLS) {
                    val tag = makePillTag(ctx, "", CraftThemeColors.cyan(isDark), isDark).apply {
                        visibility = View.GONE
                    }
                    tagsRow.addView(
                        tag,
                        LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                            rightMargin = 6.dp(ctx)
                        },
                    )
                    pool.add(tag)
                }
                tagPool = pool
                container.addView(tagsRow)

                // Bottom row: server compat hint + One-click deploy button
                val bottomRow = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                serverSideHint = makeGlassLabel(ctx, "", 11.5f, maxLines = 1)
                bottomRow.addView(serverSideHint, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                deployBtn = GlassButton(ctx).apply {
                    text = "一键部署"
                    buttonSize = GlassButtonSize.SM
                    icon = GlassIconType.ARROW_RIGHT
                    iconAtStart = false
                    material = GlassMaterial.TINTED
                    tintMix = 0.82f
                    shadowInsetDp = 4f
                    pull = false
                    onClick = { currentItem?.let(onDeployClick) }
                }
                bottomRow.addView(deployBtn)
                container.addView(bottomRow)

                card.addView(container)
            }

            fun bind(item: ModpackSummary, dark: Boolean) {
                currentItem = item
                titleView.text = item.title
                authorView.text = if (item.author.isNotBlank()) "作者：${item.author}" else "Modrinth 整合包"
                downloadsPill.text = "↓ ${formatDownloads(item.downloads)}"
                descView.text = item.description.ifBlank { "支持一键下载服务端核心、模组与配置文件。" }
                fallbackLetter.text = item.title.take(1).uppercase(Locale.US).ifEmpty { "M" }
                serverSideHint.text = if (item.serverSide.equals("required", ignoreCase = true)) {
                    "● 服务端完整支持"
                } else {
                    "● 服务端可选兼容"
                }

                app.iconCache.loadInto(
                    imageView = iconView,
                    url = item.iconUrl,
                    useMirror = app.settingsStore.current.useChinaMirror,
                    targetSizePx = 128,
                )

                applyThemeColors(item, dark)
            }

            private fun bindPooledTags(item: ModpackSummary, dark: Boolean) {
                var idx = 0
                val loaders = item.loaders
                val maxLoaders = minOf(loaders.size, 2)
                for (i in 0 until maxLoaders) {
                    if (idx >= tagPool.size) break
                    val loader = ServerLoader.fromId(loaders[i])
                    val tag = tagPool[idx++]
                    tag.text = loader.displayName
                    updatePillTag(tag, CraftThemeColors.loaderColor(loader, dark), dark)
                    tag.visibility = View.VISIBLE
                }

                val versions = item.gameVersions
                var mcAdded = 0
                for (i in versions.lastIndex downTo 0) {
                    if (mcAdded >= 2 || idx >= tagPool.size) break
                    val ver = versions[i]
                    if (ver.firstOrNull()?.isDigit() == true && !ver.contains('-')) {
                        val tag = tagPool[idx++]
                        tag.text = "MC $ver"
                        updatePillTag(tag, CraftThemeColors.cyan(dark), dark)
                        tag.visibility = View.VISIBLE
                        mcAdded++
                    }
                }
                if (mcAdded == 0 && versions.isNotEmpty() && idx < tagPool.size) {
                    val tag = tagPool[idx++]
                    tag.text = "MC ${versions.last()}"
                    updatePillTag(tag, CraftThemeColors.cyan(dark), dark)
                    tag.visibility = View.VISIBLE
                }

                while (idx < tagPool.size) {
                    val unused = tagPool[idx++]
                    if (unused.visibility != View.GONE) unused.visibility = View.GONE
                }
            }

            fun applyThemeColors(item: ModpackSummary, dark: Boolean) {
                val emerald = CraftThemeColors.emerald(dark)
                iconBg.setColor(withAlpha(emerald, if (dark) 0.20f else 0.12f))
                fallbackLetter.setTextColor(emerald)
                titleView.setTextColor(CraftThemeColors.textPrimary(dark))
                authorView.setTextColor(CraftThemeColors.textMuted(dark))
                descView.setTextColor(CraftThemeColors.textSecondary(dark))
                serverSideHint.setTextColor(emerald)
                updatePillTag(downloadsPill, CraftThemeColors.cyan(dark), dark)
                deployBtn.tintColor = emerald
                bindPooledTags(item, dark)
            }
        }

        private inner class FooterHolder(ctx: Context) : RecyclerView.ViewHolder(
            LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(0, 8.dp(ctx), 0, 12.dp(ctx))
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                )
            },
        ) {
            val spinner = ProgressBar(ctx).apply { isIndeterminate = true }
            val loadMoreBtn = GlassButton(ctx).apply {
                text = "加载更多整合包"
                buttonSize = GlassButtonSize.SM
                shadowInsetDp = 4f
                pull = false
                onClick = { onLoadMoreClick() }
            }
            val summaryText = makeGlassLabel(ctx, "", 12f).apply {
                gravity = Gravity.CENTER
                setPadding(0, 6.dp(ctx), 0, 0)
            }

            init {
                val root = itemView as LinearLayout
                root.addView(spinner, LinearLayout.LayoutParams(28.dp(ctx), 28.dp(ctx)))
                root.addView(loadMoreBtn)
                root.addView(summaryText)
            }

            fun bind(hasMore: Boolean, loadingMore: Boolean, loaded: Int, total: Int, dark: Boolean) {
                spinner.visibility = if (loadingMore) View.VISIBLE else View.GONE
                loadMoreBtn.visibility = if (hasMore && !loadingMore) View.VISIBLE else View.GONE
                summaryText.text = when {
                    loadingMore -> "正在加载更多整合包…"
                    hasMore -> "已显示 $loaded / $total 个服务端整合包"
                    else -> "已全部加载（共 $loaded 个服务端整合包）"
                }
                applyThemeColors(dark)
            }

            fun applyThemeColors(dark: Boolean) {
                summaryText.setTextColor(CraftThemeColors.textMuted(dark))
            }
        }
    }

    // -------------------------------------------------------------------------
    // Server Cores RecyclerView Adapter
    // -------------------------------------------------------------------------
    private inner class CoreListAdapter(
        isDarkInitial: Boolean,
        private val onDeployClick: (ServerCoreOption) -> Unit,
    ) : RecyclerView.Adapter<CoreListAdapter.CoreHolder>() {

        private var items: List<ServerCoreOption> = emptyList()
        private var isDark: Boolean = isDarkInitial

        fun submitList(list: List<ServerCoreOption>) {
            items = list
            notifyDataSetChanged()
        }

        fun updateTheme(dark: Boolean) {
            isDark = dark
            if (itemCount > 0) {
                notifyItemRangeChanged(0, itemCount, PAYLOAD_THEME)
            }
        }

        override fun getItemCount(): Int = items.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): CoreHolder =
            CoreHolder(parent.context)

        override fun onBindViewHolder(holder: CoreHolder, position: Int) {
            holder.bind(items[position], isDark)
        }

        override fun onBindViewHolder(
            holder: CoreHolder,
            position: Int,
            payloads: MutableList<Any>,
        ) {
            if (payloads.contains(PAYLOAD_THEME)) {
                holder.applyThemeColors(items[position], isDark)
            } else {
                onBindViewHolder(holder, position)
            }
        }

        inner class CoreHolder(ctx: Context) : RecyclerView.ViewHolder(
            GlassCard(ctx).apply {
                clearExplicitSurface()
                cornerRadiusDp = 24f
                setPadding(22.dp(ctx), 20.dp(ctx), 22.dp(ctx), 20.dp(ctx))
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = 12.dp(ctx) }
            },
        ) {
            val versionTitle: TextView
            val buildSubtitle: TextView
            val javaTag: TextView
            val installerTag: TextView
            val jreReadyHint: TextView
            val deployBtn: GlassButton
            private var currentOption: ServerCoreOption? = null

            init {
                val card = itemView as GlassCard
                val row = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }

                val leftCol = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
                versionTitle = makeGlassLabel(ctx, "", 15.5f, bold = true, maxLines = 1)
                buildSubtitle = makeGlassLabel(ctx, "", 12f, maxLines = 1).apply {
                    setPadding(0, 2.dp(ctx), 0, 6.dp(ctx))
                }
                val tagsRow = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                javaTag = makePillTag(ctx, "Java 21", CraftThemeColors.cyan(isDark), isDark)
                installerTag = makePillTag(ctx, "安装器", CraftThemeColors.purple(isDark), isDark).apply {
                    visibility = View.GONE
                }
                jreReadyHint = makeGlassLabel(ctx, "", 11f, maxLines = 1).apply {
                    setPadding(6.dp(ctx), 0, 0, 0)
                }
                tagsRow.addView(
                    javaTag,
                    LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                        rightMargin = 6.dp(ctx)
                    },
                )
                tagsRow.addView(installerTag)
                tagsRow.addView(jreReadyHint)

                leftCol.addView(versionTitle)
                leftCol.addView(buildSubtitle)
                leftCol.addView(tagsRow)
                row.addView(leftCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    rightMargin = 8.dp(ctx)
                })

                deployBtn = GlassButton(ctx).apply {
                    text = "部署核心"
                    buttonSize = GlassButtonSize.SM
                    material = GlassMaterial.TINTED
                    tintMix = 0.80f
                    shadowInsetDp = 4f
                    pull = false
                    onClick = { currentOption?.let(onDeployClick) }
                }
                row.addView(deployBtn)
                card.addView(row)
            }

            fun bind(option: ServerCoreOption, dark: Boolean) {
                currentOption = option
                versionTitle.text = "${option.loader.displayName}  MC ${option.mcVersion}"
                buildSubtitle.text = "构建版本：${option.buildId}"
                javaTag.text = "Java ${option.requiredJavaVersion}"
                installerTag.visibility = if (option.isInstaller) View.VISIBLE else View.GONE
                applyThemeColors(option, dark)
            }

            fun applyThemeColors(option: ServerCoreOption, dark: Boolean) {
                val loaderCol = CraftThemeColors.loaderColor(option.loader, dark)
                val javaCol = if (option.requiredJavaVersion <= 17) {
                    CraftThemeColors.amber(dark)
                } else {
                    CraftThemeColors.cyan(dark)
                }
                val jreVersion = com.craftglass.mcserver.model.JreVersion.fromMajor(option.requiredJavaVersion)
                val jreInstalled = app.jreManager.runtimes.value[jreVersion]?.installed == true
                versionTitle.setTextColor(CraftThemeColors.textPrimary(dark))
                buildSubtitle.setTextColor(CraftThemeColors.textSecondary(dark))
                updatePillTag(javaTag, javaCol, dark)
                updatePillTag(installerTag, CraftThemeColors.purple(dark), dark)
                jreReadyHint.text = if (jreInstalled) "✓ JRE就绪" else "需JRE"
                jreReadyHint.setTextColor(
                    if (jreInstalled) CraftThemeColors.emerald(dark) else CraftThemeColors.textMuted(dark),
                )
                deployBtn.tintColor = loaderCol
            }
        }
    }

    companion object {
        private const val PAGE_SIZE = 20
        private const val MAX_TAG_PILLS = 4
        private const val TYPE_ITEM = 0
        private const val TYPE_FOOTER = 1
        private const val PAYLOAD_THEME = "theme"
    }
}
