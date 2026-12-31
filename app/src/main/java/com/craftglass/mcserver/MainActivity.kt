package com.craftglass.mcserver

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.OpenableColumns
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.craftglass.mcserver.model.AppUpdateInfo
import com.craftglass.mcserver.model.BackdropStyle
import com.craftglass.mcserver.model.GlassStyle
import com.craftglass.mcserver.model.ServerInstance
import com.craftglass.mcserver.model.ServerRuntimeState
import com.craftglass.mcserver.model.ServerStatus
import com.craftglass.mcserver.model.TunnelProfile
import com.craftglass.mcserver.model.UpdateCheckState
import com.craftglass.mcserver.runtime.AppUpdateManager
import com.craftglass.mcserver.runtime.ServerForegroundService
import com.craftglass.mcserver.runtime.ServerServiceBridge
import com.craftglass.mcserver.ui.BackdropAtmosphereView
import com.craftglass.mcserver.ui.ConsoleTabView
import com.craftglass.mcserver.ui.CraftThemeColors
import com.craftglass.mcserver.ui.HostCallbacks
import com.craftglass.mcserver.ui.ModpacksTabView
import com.craftglass.mcserver.ui.ServerDialogs
import com.craftglass.mcserver.ui.ServersTabView
import com.craftglass.mcserver.ui.SettingsTabView
import com.craftglass.mcserver.ui.ThemeableTab
import com.craftglass.mcserver.ui.TunnelDialogs
import com.craftglass.mcserver.ui.UpdateDialog
import com.craftglass.mcserver.ui.dp
import com.craftglass.mcserver.ui.makeGlassLabel
import com.craftglass.mcserver.ui.makePillTag
import com.craftglass.mcserver.ui.toLiquidSurface
import com.craftglass.mcserver.ui.updatePillTag
import dev.liquidglass.components.GlassButton
import dev.liquidglass.components.GlassButtonSize
import dev.liquidglass.components.GlassCard
import dev.liquidglass.components.GlassTabBar
import dev.liquidglass.components.GlassTabItem
import dev.liquidglass.components.GlassThemeTransitionController
import dev.liquidglass.components.GlassToaster
import dev.liquidglass.core.GlassBackdropLayout
import dev.liquidglass.core.GlassConfig
import dev.liquidglass.core.GlassIconType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Root shell Activity hosting the edge-to-edge Liquid Glass architecture:
 *
 * `GlassBackdropLayout` (root):
 *  - Child 0: [BackdropAtmosphereView] (static zero-alloc Aurora / Grid layer for AGSL refraction)
 *  - Child 1: `pagesContainer` (keeps all 4 tabs attached and toggles `VISIBLE`/`GONE` with zero rebuilds)
 *  - Child 2: Floating Glass Top Bar (title + live server status pill + Sun/Moon radial sweep toggle)
 *  - Child 3: Floating Bottom [GlassTabBar] (direct child of `GlassBackdropLayout` for bottom-band capture)
 */
class MainActivity : AppCompatActivity(), HostCallbacks {

    private val app: CraftGlassApp
        get() = CraftGlassApp.instance

    private lateinit var backdropLayout: GlassBackdropLayout
    private lateinit var backdropAtmosphere: BackdropAtmosphereView
    private lateinit var pagesContainer: FrameLayout
    private lateinit var topBarCard: GlassCard
    private lateinit var topTitleTv: TextView
    private lateinit var topSubtitleTv: TextView
    private lateinit var topStatusPill: TextView
    private lateinit var themeToggleBtn: GlassButton
    private lateinit var tabBar: GlassTabBar
    private lateinit var themeTransition: GlassThemeTransitionController

    private lateinit var serversTab: ServersTabView
    private lateinit var modpacksTab: ModpacksTabView
    private lateinit var consoleTab: ConsoleTabView
    private lateinit var settingsTab: SettingsTabView
    private lateinit var tabViews: List<View>
    private lateinit var themeableTabs: List<ThemeableTab>

    private var currentTabIndex: Int = 0
    private var lastRuntimeState: ServerRuntimeState = ServerRuntimeState.IDLE
    private var wasServiceActive: Boolean = false
    private var pendingDocumentCallback: ((Uri, String) -> Unit)? = null
    private var pendingInstallApk: File? = null

    private val openDocumentLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        val callback = pendingDocumentCallback
        pendingDocumentCallback = null
        if (uri != null && callback != null) {
            runCatching {
                contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION,
                )
            }
            val fileName = resolveDisplayFileName(uri)
            callback(uri, fileName)
        }
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (!granted) {
            showToast(
                title = "建议开启通知权限",
                message = "开启后可在状态栏实时查看服务端状态与在线人数",
            )
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Edge-to-edge transparent system bars
        WindowCompat.setDecorFitsSystemWindows(window, false)
        @Suppress("DEPRECATION")
        run {
            window.statusBarColor = Color.TRANSPARENT
            window.navigationBarColor = Color.TRANSPARENT
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isNavigationBarContrastEnforced = false
        }

        val initialSettings = app.settingsStore.current
        GlassConfig.setTheme(
            dark = initialSettings.darkTheme,
            surface = initialSettings.glassStyle.toLiquidSurface(),
        )

        buildRootShell(initialSettings.darkTheme, initialSettings.backdropStyle)
        GlassToaster.of(this).topOffsetDp = 88f

        themeTransition = GlassThemeTransitionController(this, backdropLayout)
        themeTransition.syncSystemBarAppearance(initialSettings.darkTheme)

        setupWindowInsets()
        setupBackNavigation()
        observeServerRuntimeState()

        if (savedInstanceState != null) {
            val savedTab = savedInstanceState.getInt(KEY_CURRENT_TAB, 0)
            selectTab(savedTab, syncTabBar = true)
        } else {
            selectTab(0, syncTabBar = true)
        }

        requestNotificationPermissionIfNeeded(silent = true)

        if (savedInstanceState == null && initialSettings.autoCheckUpdates) {
            lifecycleScope.launch {
                delay(2500L)
                if (!isFinishing && !isDestroyed && app.settingsStore.current.autoCheckUpdates) {
                    checkForAppUpdates(manual = false)
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        val pendingApk = pendingInstallApk
        if (pendingApk != null) {
            if (!pendingApk.isFile) {
                pendingInstallApk = null
            } else if (AppUpdateManager.canRequestPackageInstalls(this)) {
                pendingInstallApk = null
                launchApkInstaller(pendingApk)
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(KEY_CURRENT_TAB, currentTabIndex)
    }

    private fun buildRootShell(initialDark: Boolean, initialBackdrop: BackdropStyle) {
        backdropLayout = GlassBackdropLayout(this).apply {
            clipChildren = false
            clipToPadding = false
        }

        // Child 0: Static atmospheric Aurora / Grid backdrop (zero per-frame allocs)
        backdropAtmosphere = BackdropAtmosphereView(this).apply {
            configure(initialDark, initialBackdrop)
        }
        backdropLayout.addView(
            backdropAtmosphere,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )

        // Child 1: Pages container keeping all 4 tabs attached (switch via VISIBLE/GONE only!)
        pagesContainer = FrameLayout(this).apply {
            clipChildren = false
            clipToPadding = false
        }
        serversTab = ServersTabView(this, this)
        modpacksTab = ModpacksTabView(this, this)
        consoleTab = ConsoleTabView(this, this)
        settingsTab = SettingsTabView(this, this)

        tabViews = listOf(serversTab, modpacksTab, consoleTab, settingsTab)
        themeableTabs = listOf(serversTab, modpacksTab, consoleTab, settingsTab)

        tabViews.forEachIndexed { idx, view ->
            view.visibility = if (idx == 0) View.VISIBLE else View.GONE
            pagesContainer.addView(
                view,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                ),
            )
        }
        backdropLayout.addView(
            pagesContainer,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )

        // Child 2: Floating Glass Top Bar (direct child of GlassBackdropLayout)
        topBarCard = buildFloatingTopBar(initialDark)
        backdropLayout.addView(
            topBarCard,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP,
            ).apply {
                leftMargin = 14.dp(this@MainActivity)
                rightMargin = 14.dp(this@MainActivity)
                topMargin = 10.dp(this@MainActivity)
            },
        )

        // Child 3: Floating Bottom GlassTabBar (direct child of GlassBackdropLayout for band capture!)
        tabBar = GlassTabBar(this).apply {
            items = listOf(
                GlassTabItem(getString(R.string.nav_servers), GlassIconType.HOME),
                GlassTabItem(getString(R.string.nav_modpacks), GlassIconType.LAYERS),
                GlassTabItem(getString(R.string.nav_console), GlassIconType.PLAY),
                GlassTabItem(getString(R.string.nav_settings), GlassIconType.SLIDERS),
            )
            onTabSelected = { idx ->
                selectTab(idx, syncTabBar = false)
            }
        }
        backdropLayout.addView(
            tabBar,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                96.dp(this),
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL,
            ).apply {
                leftMargin = 8.dp(this@MainActivity)
                rightMargin = 8.dp(this@MainActivity)
                bottomMargin = 2.dp(this@MainActivity)
            },
        )

        setContentView(backdropLayout)
        applyTopBarTheme(initialDark)
    }

    private fun buildFloatingTopBar(initialDark: Boolean): GlassCard {
        val card = GlassCard(this).apply {
            clearExplicitSurface()
            cornerRadiusDp = 24f
            shadowOffsetDp = 6f
            shadowSoftDp = 12f
            shadowOpacity = 0.08f
            setPadding(22.dp(this@MainActivity), 16.dp(this@MainActivity), 18.dp(this@MainActivity), 16.dp(this@MainActivity))
        }

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val brandCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        topTitleTv = makeGlassLabel(
            this,
            text = "CraftGlass",
            sizeSp = 17.5f,
            bold = true,
            maxLines = 1,
        )
        topSubtitleTv = makeGlassLabel(
            this,
            text = "服务端控制台",
            sizeSp = 11.5f,
            maxLines = 1,
        )
        brandCol.addView(topTitleTv)
        brandCol.addView(topSubtitleTv)

        topStatusPill = makePillTag(
            this,
            text = "● 未运行",
            accentColor = CraftThemeColors.textMuted(initialDark),
            isDark = initialDark,
        ).apply {
            isClickable = true
            isFocusable = true
            setOnClickListener { switchTab(2) }
        }

        themeToggleBtn = GlassButton(this).apply {
            text = ""
            icon = if (initialDark) GlassIconType.SUN else GlassIconType.MOON
            buttonSize = GlassButtonSize.XS
            shadowInsetDp = 4f
            pull = false
            onClick = { toggleTheme(anchorView = this) }
        }

        row.addView(
            brandCol,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = 8.dp(this@MainActivity)
            },
        )
        row.addView(
            topStatusPill,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                rightMargin = 8.dp(this@MainActivity)
            },
        )
        row.addView(
            themeToggleBtn,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )

        card.addView(
            row,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        return card
    }

    private fun setupWindowInsets() {
        var lastSysTop = 0
        topBarCard.addOnLayoutChangeListener { _, _, _, _, bottom, _, _, _, oldBottom ->
            if (bottom > 0 && bottom != oldBottom) {
                val targetTopPad = maxOf(lastSysTop + 92.dp(this), bottom + 4.dp(this))
                if (pagesContainer.paddingTop != targetTopPad) {
                    pagesContainer.setPadding(
                        pagesContainer.paddingLeft,
                        targetTopPad,
                        pagesContainer.paddingRight,
                        pagesContainer.paddingBottom,
                    )
                }
                val topBarHeightDp = topBarCard.height / resources.displayMetrics.density
                if (topBarHeightDp > 0f) {
                    GlassToaster.of(this).topOffsetDp = topBarHeightDp + 12f
                }
            }
        }

        ViewCompat.setOnApplyWindowInsetsListener(backdropLayout) { _, insets ->
            val sysBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            val imeVisible = insets.isVisible(WindowInsetsCompat.Type.ime())
            lastSysTop = sysBars.top

            (topBarCard.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
                val targetTop = sysBars.top + 8.dp(this)
                if (lp.topMargin != targetTop) {
                    lp.topMargin = targetTop
                    topBarCard.layoutParams = lp
                }
            }

            // Content starts neatly below the floating top bar, and lifts above IME when keyboard opens
            val measuredTopBarBottom = if (topBarCard.bottom > 0) topBarCard.bottom + 4.dp(this) else 0
            val topContentPad = maxOf(sysBars.top + 92.dp(this), measuredTopBarBottom)
            val bottomContentPad = if (imeVisible) ime.bottom else sysBars.bottom
            if (pagesContainer.paddingTop != topContentPad || pagesContainer.paddingBottom != bottomContentPad) {
                pagesContainer.setPadding(0, topContentPad, 0, bottomContentPad)
            }

            // Hide floating bottom GlassTabBar while soft keyboard is visible (e.g. Console input / Search)
            tabBar.visibility = if (imeVisible) View.GONE else View.VISIBLE
            (tabBar.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
                val targetBottom = sysBars.bottom + 2.dp(this)
                if (lp.bottomMargin != targetBottom) {
                    lp.bottomMargin = targetBottom
                    tabBar.layoutParams = lp
                }
            }

            insets
        }
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (currentTabIndex != 0) {
                    switchTab(0)
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })
    }

    private fun observeServerRuntimeState() {
        lifecycleScope.launch {
            app.serverEngine.runtimeState.collectLatest { state ->
                lastRuntimeState = state
                updateTopBarStatusPill(state, GlassConfig.isDark)
                syncForegroundService(state)
            }
        }
    }

    private fun syncForegroundService(state: ServerRuntimeState) {
        if (state.status.isActive) {
            wasServiceActive = true
            val name = state.instanceId?.let { app.serverRepo.getById(it)?.name } ?: "Minecraft 服务端"
            ServerForegroundService.startOrUpdate(
                this,
                ServerServiceBridge.NotificationSnapshot(
                    serverName = name,
                    status = state.status,
                    onlinePlayers = state.onlinePlayers.size,
                    maxPlayers = state.maxPlayers,
                    lanAddress = state.lanAddress,
                    port = state.port,
                ),
            )
        } else if (wasServiceActive) {
            wasServiceActive = false
            ServerForegroundService.stop(this)
        }
    }

    private fun selectTab(index: Int, syncTabBar: Boolean) {
        val clamped = index.coerceIn(0, tabViews.lastIndex)
        currentTabIndex = clamped
        tabViews.forEachIndexed { idx, view ->
            view.visibility = if (idx == clamped) View.VISIBLE else View.GONE
        }
        topSubtitleTv.text = when (clamped) {
            0 -> "我的服务端 · 本地开服"
            1 -> "整合包市场 · 核心部署"
            2 -> "实时控制台 · 指令终端"
            else -> "运行环境 · 液态玻璃设置"
        }
        if (syncTabBar) {
            tabBar.setSelectedIndex(clamped, animate = true, notify = false)
        }
        pagesContainer.post {
            backdropLayout.refreshFloatingBackdrops()
        }
    }

    private fun applyThemeInPlace(isDark: Boolean) {
        backdropAtmosphere.setDarkTheme(isDark)
        applyTopBarTheme(isDark)
        themeableTabs.forEach { it.applyTheme(isDark) }
    }

    private fun applyTopBarTheme(isDark: Boolean) {
        topTitleTv.setTextColor(CraftThemeColors.textPrimary(isDark))
        topSubtitleTv.setTextColor(CraftThemeColors.textSecondary(isDark))
        themeToggleBtn.icon = if (isDark) GlassIconType.SUN else GlassIconType.MOON
        themeToggleBtn.customTextColor = if (isDark) CraftThemeColors.amber(isDark) else CraftThemeColors.cyan(isDark)
        updateTopBarStatusPill(lastRuntimeState, isDark)
    }

    private fun updateTopBarStatusPill(state: ServerRuntimeState, isDark: Boolean) {
        val (label, color) = when (state.status) {
            ServerStatus.RUNNING -> "● 运行中 · ${state.onlinePlayers.size}人" to CraftThemeColors.emerald(isDark)
            ServerStatus.STARTING -> "● 启动中…" to CraftThemeColors.amber(isDark)
            ServerStatus.STOPPING -> "● 停止中…" to CraftThemeColors.amber(isDark)
            ServerStatus.INSTALLING -> "● 安装中…" to CraftThemeColors.cyan(isDark)
            ServerStatus.ERROR -> "● 异常" to CraftThemeColors.red(isDark)
            ServerStatus.STOPPED -> "● 未运行" to CraftThemeColors.textMuted(isDark)
        }
        topStatusPill.text = label
        updatePillTag(topStatusPill, color, isDark)
    }

    private fun resolveDisplayFileName(uri: Uri): String {
        val queried = runCatching {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val col = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (col >= 0) cursor.getString(col) else null
                } else {
                    null
                }
            }
        }.getOrNull()
        return queried?.takeIf { it.isNotBlank() }
            ?: uri.lastPathSegment?.substringAfterLast('/')?.substringAfterLast(':')
            ?: "imported_file"
    }

    private fun requestNotificationPermissionIfNeeded(silent: Boolean) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                if (!silent || !shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS)) {
                    notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                }
            }
        }
    }

    private fun launchServerNow(instance: ServerInstance) {
        requestNotificationPermissionIfNeeded(silent = false)
        switchTab(2)

        // Immediately promote foreground service before JVM startup begins
        ServerForegroundService.startOrUpdate(
            this,
            ServerServiceBridge.NotificationSnapshot(
                serverName = instance.name,
                status = ServerStatus.STARTING,
                onlinePlayers = 0,
                maxPlayers = 20,
                lanAddress = null,
                port = instance.port,
            ),
        )
        wasServiceActive = true

        val autoAcceptEula = app.settingsStore.current.autoAcceptEula
        showToast("正在启动服务端", "${instance.name} (${instance.loader.displayName} ${instance.mcVersion})")

        app.appScope.launch {
            val result = app.serverEngine.startServer(instance, autoAcceptEula = autoAcceptEula)
            if (result.isFailure) {
                withContext(Dispatchers.Main) {
                    showToast(
                        title = "启动失败",
                        message = result.exceptionOrNull()?.message ?: "请查看控制台日志排查原因",
                        isError = true,
                    )
                }
            }
        }
    }

    // ========================== HostCallbacks ==========================

    override fun switchTab(index: Int) {
        runOnUiThread {
            selectTab(index, syncTabBar = true)
        }
    }

    override fun toggleTheme(anchorView: View?) {
        setTheme(!app.settingsStore.current.darkTheme, anchorView)
    }

    override fun setTheme(dark: Boolean, anchorView: View?) {
        app.settingsStore.setDarkTheme(dark)
        applyConfiguredThemeAndSurface(anchorView)
    }

    override fun setGlassStyle(style: GlassStyle, anchorView: View?) {
        app.settingsStore.setGlassStyle(style)
        applyConfiguredThemeAndSurface(anchorView)
    }

    private fun applyConfiguredThemeAndSurface(anchorView: View?) {
        val currentSettings = app.settingsStore.current
        val targetDark = currentSettings.darkTheme
        val targetSurface = currentSettings.glassStyle.toLiquidSurface()
        if (GlassConfig.isDark == targetDark && GlassConfig.defaultSurface == targetSurface) {
            applyThemeInPlace(targetDark)
            return
        }
        themeTransition.switchTheme(
            dark = targetDark,
            surface = targetSurface,
            anchorView = anchorView,
        ) { appliedDark, _ ->
            applyThemeInPlace(appliedDark)
        }
    }

    override fun setBackdropStyle(style: BackdropStyle) {
        app.settingsStore.setBackdropStyle(style)
        backdropAtmosphere.setBackdropStyle(style)
        backdropLayout.markBackdropDirty()
        backdropLayout.invalidate()
    }

    override fun showToast(title: String, message: String, isError: Boolean) {
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            GlassToaster.of(this).show(
                title = title,
                description = message,
                icon = if (isError) GlassIconType.INFO else GlassIconType.BELL,
                durationMs = if (isError) 5200L else 3600L,
            )
        }
    }

    override fun launchOpenDocument(mimeTypes: Array<String>, onPicked: (Uri, String) -> Unit) {
        pendingDocumentCallback = onPicked
        val effectiveMimes = if (mimeTypes.isEmpty()) arrayOf("*/*") else mimeTypes
        runCatching {
            openDocumentLauncher.launch(effectiveMimes)
        }.onFailure { err ->
            pendingDocumentCallback = null
            showToast("无法打开文件选择器", err.message ?: "请检查系统文件管理组件", isError = true)
        }
    }

    @SuppressLint("BatteryLife")
    override fun requestBatteryOptimizationExemption() {
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
        if (pm?.isIgnoringBatteryOptimizations(packageName) == true) {
            showToast("后台保活已开启", "系统已忽略 CraftGlass 的电池优化限制")
            return
        }
        val directIntent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            data = Uri.parse("package:$packageName")
        }
        val opened = runCatching { startActivity(directIntent) }.isSuccess
        if (!opened) {
            runCatching {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            }.onFailure {
                showToast("无法跳转电池设置", "请在系统设置 -> 电池优化中手动允许本应用后台运行", isError = true)
            }
        }
    }

    override fun notifyBackdropContentChanged() {
        pagesContainer.post {
            backdropLayout.refreshFloatingBackdrops()
        }
    }

    override fun copyToClipboard(label: String, text: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        cm?.setPrimaryClip(ClipData.newPlainText(label, text))
        showToast("已复制$label", text)
    }

    override fun openServerStartFlow(instance: ServerInstance) {
        val requiredJre = instance.requiredJreVersion()
        val isInstalled = app.jreManager.runtimes.value[requiredJre]?.installed == true
        if (!isInstalled) {
            ServerDialogs.showMissingJreDialog(
                activity = this,
                instance = instance,
                requiredJre = requiredJre,
                host = this,
            ) {
                launchServerNow(instance)
            }
        } else {
            launchServerNow(instance)
        }
    }

    override fun requireActivity(): Activity = this

    override fun checkForAppUpdates(manual: Boolean) {
        lifecycleScope.launch {
            val s = app.settingsStore.current
            if (manual) {
                showToast("正在检查更新", "正在连接 GitHub Releases…")
            }
            val state = app.updateManager.checkForUpdates(
                manual = manual,
                useMirror = s.useChinaMirror,
                customMirrorUrl = s.customMirrorUrl,
            )
            if (isFinishing || isDestroyed) return@launch
            when (state) {
                is UpdateCheckState.UpdateAvailable -> {
                    if (manual || (!app.updateManager.isVersionIgnored(state.info.tagName) && !UpdateDialog.isShowing())) {
                        openUpdateDialog(state.info)
                    }
                }

                is UpdateCheckState.UpToDate -> {
                    if (manual) {
                        showToast("已是最新版本 (v${BuildConfig.VERSION_NAME})", "当前版本已是最新发布版")
                    }
                }

                is UpdateCheckState.Error -> {
                    if (manual) {
                        showToast("检查更新失败", state.message, isError = true)
                    }
                }

                else -> Unit
            }
        }
    }

    override fun openUpdateDialog(info: AppUpdateInfo) {
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            UpdateDialog.show(
                activity = this,
                info = info,
                host = this,
                onRequestInstallApk = { apkFile -> requestInstallApk(apkFile) },
            )
        }
    }

    override fun openUrlInBrowser(url: String) {
        val cleaned = url.trim()
        if (cleaned.isEmpty()) return
        runCatching {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(cleaned)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
        }.onFailure { err ->
            showToast("无法打开浏览器", err.message ?: cleaned, isError = true)
        }
    }

    override fun openTunnelProfileDialog(editProfile: TunnelProfile?) {
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            TunnelDialogs.showTunnelProfileDialog(
                activity = this,
                editProfile = editProfile,
                host = this,
            )
        }
    }

    override fun openTunnelLogsDialog() {
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            TunnelDialogs.showTunnelLogsDialog(
                activity = this,
                host = this,
            )
        }
    }

    private fun requestInstallApk(apkFile: File) {
        if (!apkFile.isFile) {
            showToast("安装包不存在", "请重新下载更新包", isError = true)
            return
        }
        if (!AppUpdateManager.canRequestPackageInstalls(this)) {
            pendingInstallApk = apkFile
            showToast("需要安装权限", "请开启「允许来自此来源的应用」，返回后将自动安装")
            runCatching {
                startActivity(AppUpdateManager.buildUnknownSourcesSettingsIntent(this))
            }.onFailure { err ->
                pendingInstallApk = null
                showToast("无法打开系统权限设置", err.message ?: "请手动授予安装未知应用权限", isError = true)
            }
            return
        }
        pendingInstallApk = null
        launchApkInstaller(apkFile)
    }

    private fun launchApkInstaller(apkFile: File) {
        runCatching {
            val intent = AppUpdateManager.buildInstallApkIntent(this, apkFile)
            startActivity(intent)
        }.onFailure { err ->
            showToast("调起系统安装器失败", err.message ?: apkFile.name, isError = true)
        }
    }

    companion object {
        private const val KEY_CURRENT_TAB = "craftglass_current_tab"
    }
}
