package com.craftglass.mcserver.ui

import android.app.Activity
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.SystemClock
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.craftglass.mcserver.BuildConfig
import com.craftglass.mcserver.CraftGlassApp
import com.craftglass.mcserver.model.AppUpdateInfo
import com.craftglass.mcserver.model.UpdateDownloadState
import com.craftglass.mcserver.runtime.AppUpdateManager
import dev.liquidglass.components.GlassButton
import dev.liquidglass.components.GlassButtonSize
import dev.liquidglass.core.GlassBackdropLayout
import dev.liquidglass.core.GlassChoreographerTicker
import dev.liquidglass.core.GlassConfig
import dev.liquidglass.core.GlassCounter
import dev.liquidglass.core.GlassIconType
import dev.liquidglass.core.GlassMaterial
import dev.liquidglass.core.GlassOptics
import dev.liquidglass.core.GlassRenderer
import dev.liquidglass.core.GlassSurface
import dev.liquidglass.core.MutableGlassDrawParams
import dev.liquidglass.core.SpringParams
import dev.liquidglass.core.SpringState
import dev.liquidglass.core.dp
import dev.liquidglass.core.dpPx
import dev.liquidglass.core.withAlpha
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import java.io.File
import java.lang.ref.WeakReference
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Polished Chinese Liquid Glass modal for CraftGlass in-app GitHub Releases updates.
 *
 * - Safe WindowInsets bounds (never overlaps status bar, navigation bar, or IME).
 * - Bounded scrollable release notes with pinned header and footer actions.
 * - Live [AppUpdateManager.downloadState] progress bar, rolling [GlassCounter] %, transfer speed,
 *   China mirror indicator, and automatic Android APK install + unknown-sources permission flow.
 */
object UpdateDialog {

    private var activeOverlayRef: WeakReference<UpdateDialogOverlay>? = null

    fun isShowing(): Boolean = activeOverlayRef?.get()?.isAttachedToWindow == true

    fun show(
        activity: Activity,
        info: AppUpdateInfo,
        host: HostCallbacks,
        onRequestInstallApk: (File) -> Unit,
    ): () -> Unit {
        activeOverlayRef?.get()?.dismissImmediate()
        val root = activity.findViewById<ViewGroup>(android.R.id.content)
        val overlay = UpdateDialogOverlay(
            activity = activity,
            info = info,
            host = host,
            onRequestInstallApk = onRequestInstallApk,
            onClosed = { closed ->
                if (activeOverlayRef?.get() === closed) {
                    activeOverlayRef = null
                }
            },
        )
        activeOverlayRef = WeakReference(overlay)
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

private class UpdateDialogOverlay(
    private val activity: Activity,
    private val info: AppUpdateInfo,
    private val host: HostCallbacks,
    private val onRequestInstallApk: (File) -> Unit,
    private val onClosed: (UpdateDialogOverlay) -> Unit,
) : FrameLayout(activity) {

    private val app = CraftGlassApp.instance
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val renderer = GlassRenderer()
    private val drawParams = MutableGlassDrawParams()
    private val scrimPaint = Paint()

    private val openSpring = SpringState(0f, 0f)
    private val openParams = SpringParams(omega = 16f, zeta = 0.65f)
    private val closeParams = SpringParams(omega = 26f, zeta = 1.0f)

    private var springTarget = 1f
    private var closing = false
    private var removed = false
    private var previousFocusRef: WeakReference<View>? = null
    private var backCallback: Any? = null
    private var backRegistered = false

    private var downloadJob: Job? = null
    private var stateCollectorJob: Job? = null
    private var autoTriggeredInstallPath: String? = null
    private var readyApkFile: File? = null

    private var lastSpeedMs = 0L
    private var lastSpeedBytes = 0L
    private var smoothedSpeedBps = 0.0

    private lateinit var paneContainer: BoundedUpdatePane
    private val notesScroll: ScrollView
    private val progressSection: LinearLayout
    private val progressStageTv: TextView
    private val progressPercentCounter: GlassCounter
    private val progressFillLp: LinearLayout.LayoutParams
    private val progressRemainLp: LinearLayout.LayoutParams
    private val progressTrack: LinearLayout
    private val progressDetailTv: TextView
    private val mirrorHintPill: TextView
    private val errorBannerTv: TextView
    private val permissionNoticeBox: LinearLayout
    private val permissionNoticeTv: TextView
    private val footerContainer: LinearLayout

    // Footer action groups toggled by download state
    private val idleActionsGroup: LinearLayout
    private val downloadBtn: GlassButton
    private val browserBtn: GlassButton
    private val ignoreBtn: GlassButton
    private val laterBtn: GlassButton

    private val downloadingActionsGroup: LinearLayout
    private val cancelDownloadBtn: GlassButton

    private val readyActionsGroup: LinearLayout
    private val installOrPermBtn: GlassButton
    private val readyCloseBtn: GlassButton

    private val ticker = GlassChoreographerTicker { dt, _ ->
        val moving = openSpring.step(
            springTarget,
            if (closing) closeParams else openParams,
            dt,
            GlassConfig.isReducedMotion(),
        )
        val t = openSpring.x
        val scale = if (closing) (0.97f + 0.03f * t.coerceIn(0f, 1f)) else (0.92f + 0.08f * t)
        if (::paneContainer.isInitialized) {
            paneContainer.scaleX = scale
            paneContainer.scaleY = scale
            paneContainer.alpha = if (closing) t.coerceIn(0f, 1f) else (t / 0.45f).coerceIn(0f, 1f)
        }
        invalidate()
        if (!moving && closing && !removed) {
            finishRemoval()
        }
        moving
    }

    init {
        setWillNotDraw(false)
        clipChildren = false
        isFocusable = true
        isFocusableInTouchMode = true
        descendantFocusability = FOCUS_AFTER_DESCENDANTS

        val isDark = GlassConfig.isDark
        val textPrimary = CraftThemeColors.textPrimary(isDark)
        val textSecondary = CraftThemeColors.textSecondary(isDark)
        val textMuted = CraftThemeColors.textMuted(isDark)
        val emerald = CraftThemeColors.emerald(isDark)
        val cyan = CraftThemeColors.cyan(isDark)
        val amber = CraftThemeColors.amber(isDark)
        val red = CraftThemeColors.red(isDark)

        // ==================== HEADER ====================
        val headerCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        val titleRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleTv = makeGlassLabel(
            context,
            text = "发现新版本",
            sizeSp = 19f,
            bold = true,
            color = textPrimary,
        )
        val versionPill = makePillTag(
            context,
            text = "v${BuildConfig.VERSION_NAME} → ${info.tagName}",
            accentColor = emerald,
            isDark = isDark,
        )
        titleRow.addView(
            titleTv,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = 8.dp(context)
            },
        )
        titleRow.addView(versionPill)
        headerCol.addView(titleRow, lpMatchWrap())

        val metaParts = buildList {
            if (info.releaseTitle.isNotBlank() && info.releaseTitle != info.tagName) {
                add(info.releaseTitle)
            }
            if (info.apkSizeBytes > 0L) {
                add("安装包 ${formatBytes(info.apkSizeBytes)}")
            }
            val dateText = formatPublishedDate(info.publishedAt)
            if (dateText.isNotEmpty()) {
                add("发布于 $dateText")
            }
            if (info.isPrerelease) {
                add("预发布版")
            }
        }
        val metaTv = makeGlassLabel(
            context,
            text = metaParts.joinToString(" · ").ifBlank { info.apkFileName },
            sizeSp = 12.5f,
            color = textSecondary,
            maxLines = 2,
        )
        headerCol.addView(metaTv, lpMatchWrap(topDp = 6))

        // ==================== SCROLLABLE RELEASE NOTES ====================
        val notesCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(14.dp(context), 12.dp(context), 14.dp(context), 12.dp(context))
            background = GradientDrawable().apply {
                cornerRadius = 16f.dpF(context)
                setColor(CraftThemeColors.chipSurface(isDark))
                setStroke(1.dp(context), CraftThemeColors.chipStroke(isDark))
            }
        }
        val notesCaption = makeGlassLabel(
            context,
            text = "更新内容",
            sizeSp = 12f,
            bold = true,
            color = textMuted,
        )
        val notesBodyTv = makeGlassLabel(
            context,
            text = info.releaseNotes.trim().ifBlank { "本次更新包含性能优化与问题修复。" },
            sizeSp = 13.5f,
            color = textPrimary,
        ).apply {
            setLineSpacing(3.5f.dpF(context), 1f)
            setTextIsSelectable(true)
        }
        notesCard.addView(notesCaption, lpMatchWrap(bottomDp = 6))
        notesCard.addView(notesBodyTv, lpMatchWrap())

        notesScroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = true
            isNestedScrollingEnabled = true
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            addView(notesCard, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        }

        // ==================== LIVE PROGRESS + STATUS SECTION ====================
        progressSection = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(14.dp(context), 12.dp(context), 14.dp(context), 12.dp(context))
            background = GradientDrawable().apply {
                cornerRadius = 16f.dpF(context)
                setColor(CraftThemeColors.chipSurface(isDark))
                setStroke(1.dp(context), withAlpha(emerald, if (isDark) 0.35f else 0.25f))
            }
            visibility = View.GONE
        }
        val progTopRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        progressStageTv = makeGlassLabel(
            context,
            text = "正在准备下载…",
            sizeSp = 13.5f,
            bold = true,
            color = textPrimary,
            maxLines = 1,
        )
        progressPercentCounter = GlassCounter(context).apply {
            textSizeSp = 18f
            suffix = "%"
            suffixScale = 0.65f
            textColor = emerald
            setValue(0.0, animate = false)
        }
        progTopRow.addView(
            progressStageTv,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = 8.dp(context)
            },
        )
        progTopRow.addView(progressPercentCounter)
        progressSection.addView(progTopRow, lpMatchWrap())

        progressTrack = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(2.dp(context), 2.dp(context), 2.dp(context), 2.dp(context))
            background = GradientDrawable().apply {
                cornerRadius = 999f.dpF(context)
                setColor(withAlpha(if (isDark) Color.WHITE else Color.BLACK, if (isDark) 0.12f else 0.08f))
            }
        }
        val fillView = View(context).apply {
            background = GradientDrawable().apply {
                cornerRadius = 999f.dpF(context)
                setColor(emerald)
            }
        }
        progressFillLp = LinearLayout.LayoutParams(0, 8.dp(context), 0.02f)
        progressRemainLp = LinearLayout.LayoutParams(0, 8.dp(context), 0.98f)
        progressTrack.addView(fillView, progressFillLp)
        progressTrack.addView(View(context), progressRemainLp)
        progressSection.addView(progressTrack, lpMatchWrap(topDp = 10, bottomDp = 8))

        val progMetaRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        progressDetailTv = makeGlassLabel(
            context,
            text = "",
            sizeSp = 12f,
            color = textSecondary,
            maxLines = 2,
        )
        val useMirror = app.settingsStore.current.useChinaMirror
        mirrorHintPill = makePillTag(
            context,
            text = if (useMirror) "国内镜像加速" else "GitHub 直连",
            accentColor = if (useMirror) cyan else textMuted,
            isDark = isDark,
        )
        progMetaRow.addView(
            progressDetailTv,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = 8.dp(context)
            },
        )
        progMetaRow.addView(mirrorHintPill)
        progressSection.addView(progMetaRow, lpMatchWrap())

        errorBannerTv = makeGlassLabel(
            context,
            text = "",
            sizeSp = 12.5f,
            color = red,
            maxLines = 4,
        ).apply {
            setPadding(12.dp(context), 10.dp(context), 12.dp(context), 10.dp(context))
            background = GradientDrawable().apply {
                cornerRadius = 12f.dpF(context)
                setColor(withAlpha(red, if (isDark) 0.18f else 0.10f))
                setStroke(1.dp(context), withAlpha(red, 0.35f))
            }
            visibility = View.GONE
        }

        permissionNoticeBox = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(12.dp(context), 10.dp(context), 12.dp(context), 10.dp(context))
            background = GradientDrawable().apply {
                cornerRadius = 12f.dpF(context)
                setColor(withAlpha(amber, if (isDark) 0.18f else 0.11f))
                setStroke(1.dp(context), withAlpha(amber, 0.38f))
            }
            visibility = View.GONE
        }
        permissionNoticeTv = makeGlassLabel(
            context,
            text = "安装包已下载并校验完成。请先在系统设置中允许 CraftGlass「安装未知应用」，返回后将自动调起安装。",
            sizeSp = 12.5f,
            color = amber,
        )
        permissionNoticeBox.addView(permissionNoticeTv, lpMatchWrap())

        // ==================== FOOTER ACTION GROUPS ====================
        footerContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }

        // 1. Idle / Failed Actions
        idleActionsGroup = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        downloadBtn = GlassButton(context).apply {
            text = "立即下载更新"
            icon = GlassIconType.ARROW_RIGHT
            iconAtStart = false
            buttonSize = GlassButtonSize.MD
            material = GlassMaterial.TINTED
            tintColor = emerald
            tintMix = 0.78f
            shadowInsetDp = 4f
            pull = false
            onClick = { startDownload() }
        }
        idleActionsGroup.addView(downloadBtn, lpMatchWrap(bottomDp = 6))

        val secondaryRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        browserBtn = GlassButton(context).apply {
            text = "浏览器下载"
            buttonSize = GlassButtonSize.XS
            shadowInsetDp = 4f
            pull = false
            onClick = {
                host.openUrlInBrowser(info.htmlUrl.ifBlank { info.apkDownloadUrl })
            }
        }
        ignoreBtn = GlassButton(context).apply {
            text = "忽略此版本"
            buttonSize = GlassButtonSize.XS
            shadowInsetDp = 4f
            pull = false
            onClick = {
                app.updateManager.ignoreVersion(info.tagName)
                app.updateManager.resetDownloadState()
                host.showToast("已忽略 ${info.tagName}", "可在「设置 -> 检查更新」随时手动查看")
                dismiss()
            }
        }
        laterBtn = GlassButton(context).apply {
            text = "稍后再说"
            buttonSize = GlassButtonSize.XS
            shadowInsetDp = 4f
            pull = false
            onClick = { dismiss() }
        }
        secondaryRow.addView(
            browserBtn,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = 4.dp(context)
            },
        )
        secondaryRow.addView(
            ignoreBtn,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = 4.dp(context)
            },
        )
        secondaryRow.addView(
            laterBtn,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.9f),
        )
        idleActionsGroup.addView(secondaryRow, lpMatchWrap())

        // 2. Downloading Actions
        downloadingActionsGroup = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
        }
        cancelDownloadBtn = GlassButton(context).apply {
            text = "取消下载"
            icon = GlassIconType.CLOSE
            buttonSize = GlassButtonSize.MD
            tintColor = red
            tintMix = 0.28f
            shadowInsetDp = 4f
            pull = false
            onClick = {
                downloadJob?.cancel()
                app.updateManager.cancelDownload()
                host.showToast("已取消更新下载")
            }
        }
        downloadingActionsGroup.addView(
            cancelDownloadBtn,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT),
        )

        // 3. ReadyToInstall Actions
        readyActionsGroup = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        installOrPermBtn = GlassButton(context).apply {
            text = "立即安装更新"
            icon = GlassIconType.CHECK
            buttonSize = GlassButtonSize.MD
            material = GlassMaterial.TINTED
            tintColor = emerald
            tintMix = 0.78f
            shadowInsetDp = 4f
            pull = false
            onClick = {
                val apk = readyApkFile
                if (apk != null && apk.isFile) {
                    onRequestInstallApk(apk)
                } else {
                    startDownload()
                }
            }
        }
        readyCloseBtn = GlassButton(context).apply {
            text = "稍后安装"
            buttonSize = GlassButtonSize.SM
            shadowInsetDp = 4f
            pull = false
            onClick = { dismiss() }
        }
        readyActionsGroup.addView(installOrPermBtn, lpMatchWrap(bottomDp = 6))
        readyActionsGroup.addView(readyCloseBtn, lpMatchWrap())

        footerContainer.addView(idleActionsGroup, lpMatchWrap())
        footerContainer.addView(downloadingActionsGroup, lpMatchWrap())
        footerContainer.addView(readyActionsGroup, lpMatchWrap())

        // ==================== BOUNDED DIALOG PANE ====================
        paneContainer = BoundedUpdatePane(context, scrollableContent = notesScroll).apply {
            setPadding(22.dp(context), 22.dp(context), 22.dp(context), 18.dp(context))
            alpha = 0f
            addView(headerCol, lpMatchWrap(bottomDp = 12))
            addView(notesScroll, lpMatchWrap(bottomDp = 12))
            addView(progressSection, lpMatchWrap(bottomDp = 10))
            addView(errorBannerTv, lpMatchWrap(bottomDp = 10))
            addView(permissionNoticeBox, lpMatchWrap(bottomDp = 10))
            addView(footerContainer, lpMatchWrap())
        }

        val paneW = minOf(resources.displayMetrics.widthPixels - 32.dp(context), 380.dp(context))
        addView(paneContainer, LayoutParams(paneW, LayoutParams.WRAP_CONTENT, Gravity.CENTER))

        ViewCompat.setOnApplyWindowInsetsListener(this) { _, insets ->
            applySafeInsets(insets)
            insets
        }

        startObservingDownloadState()
    }

    private fun startObservingDownloadState() {
        stateCollectorJob = scope.launch {
            app.updateManager.downloadState.collectLatest { state ->
                renderDownloadState(state)
            }
        }
    }

    private fun startDownload() {
        if (downloadJob?.isActive == true) return
        autoTriggeredInstallPath = null
        lastSpeedMs = SystemClock.elapsedRealtime()
        lastSpeedBytes = 0L
        smoothedSpeedBps = 0.0
        errorBannerTv.visibility = View.GONE
        permissionNoticeBox.visibility = View.GONE

        val settings = app.settingsStore.current
        val useMirror = settings.useChinaMirror
        mirrorHintPill.text = if (useMirror) "国内镜像加速" else "GitHub 直连"
        updatePillTag(
            mirrorHintPill,
            if (useMirror) CraftThemeColors.cyan(GlassConfig.isDark) else CraftThemeColors.textMuted(GlassConfig.isDark),
            GlassConfig.isDark,
        )

        downloadJob = scope.launch {
            app.updateManager.downloadUpdate(
                info = info,
                useMirror = useMirror,
                customMirrorUrl = settings.customMirrorUrl,
            )
        }
    }

    private fun renderDownloadState(state: UpdateDownloadState) {
        val isDark = GlassConfig.isDark
        when (state) {
            is UpdateDownloadState.Idle -> {
                readyApkFile = null
                progressSection.visibility = View.GONE
                errorBannerTv.visibility = View.GONE
                permissionNoticeBox.visibility = View.GONE
                idleActionsGroup.visibility = View.VISIBLE
                downloadingActionsGroup.visibility = View.GONE
                readyActionsGroup.visibility = View.GONE
                downloadBtn.text = "立即下载更新"
            }

            is UpdateDownloadState.Downloading -> {
                progressSection.visibility = View.VISIBLE
                errorBannerTv.visibility = View.GONE
                permissionNoticeBox.visibility = View.GONE
                idleActionsGroup.visibility = View.GONE
                downloadingActionsGroup.visibility = View.VISIBLE
                readyActionsGroup.visibility = View.GONE

                val clamped = state.progress.coerceIn(0f, 1f)
                val pct = (clamped * 100f).roundToInt()
                progressStageTv.text = "正在下载安装包…"
                progressPercentCounter.setValue(pct.toDouble(), animate = true)
                progressFillLp.weight = clamped.coerceAtLeast(0.02f)
                progressRemainLp.weight = (1f - progressFillLp.weight).coerceAtLeast(0.001f)
                progressTrack.requestLayout()

                val speedStr = computeSpeedText(state.bytesDownloaded)
                val total = if (state.totalBytes > 0L) state.totalBytes else info.apkSizeBytes
                progressDetailTv.text = buildString {
                    if (total > 0L) {
                        append("${formatBytes(state.bytesDownloaded)} / ${formatBytes(total)}")
                    } else if (state.bytesDownloaded > 0L) {
                        append(formatBytes(state.bytesDownloaded))
                    } else {
                        append(state.message.ifBlank { "连接下载节点中…" })
                    }
                    if (speedStr.isNotEmpty()) {
                        append(" · $speedStr")
                    }
                }
            }

            is UpdateDownloadState.Verifying -> {
                progressSection.visibility = View.VISIBLE
                errorBannerTv.visibility = View.GONE
                permissionNoticeBox.visibility = View.GONE
                idleActionsGroup.visibility = View.GONE
                downloadingActionsGroup.visibility = View.VISIBLE
                readyActionsGroup.visibility = View.GONE

                progressStageTv.text = "正在校验安装包完整性…"
                progressPercentCounter.setValue(99.0, animate = true)
                progressFillLp.weight = 0.99f
                progressRemainLp.weight = 0.01f
                progressTrack.requestLayout()
                progressDetailTv.text = state.message.ifBlank { "SHA-256 安全校验中…" }
            }

            is UpdateDownloadState.ReadyToInstall -> {
                if (state.info.tagName != info.tagName) {
                    renderDownloadState(UpdateDownloadState.Idle)
                    return
                }
                val apkFile = File(state.apkPath)
                readyApkFile = apkFile

                progressSection.visibility = View.VISIBLE
                errorBannerTv.visibility = View.GONE
                idleActionsGroup.visibility = View.GONE
                downloadingActionsGroup.visibility = View.GONE
                readyActionsGroup.visibility = View.VISIBLE

                progressStageTv.text = "安装包已准备就绪"
                progressPercentCounter.setValue(100.0, animate = true)
                progressFillLp.weight = 1f
                progressRemainLp.weight = 0.001f
                progressTrack.requestLayout()
                progressDetailTv.text = "${apkFile.name} (${formatBytes(apkFile.length())})"

                val canInstall = AppUpdateManager.canRequestPackageInstalls(activity)
                if (canInstall) {
                    permissionNoticeBox.visibility = View.GONE
                    installOrPermBtn.text = "立即安装更新"
                    installOrPermBtn.tintColor = CraftThemeColors.emerald(isDark)
                    if (autoTriggeredInstallPath != state.apkPath && apkFile.isFile) {
                        autoTriggeredInstallPath = state.apkPath
                        onRequestInstallApk(apkFile)
                    }
                } else {
                    permissionNoticeBox.visibility = View.VISIBLE
                    installOrPermBtn.text = "授权安装应用"
                    installOrPermBtn.tintColor = CraftThemeColors.amber(isDark)
                }
            }

            is UpdateDownloadState.Failed -> {
                readyApkFile = null
                progressSection.visibility = View.GONE
                permissionNoticeBox.visibility = View.GONE
                errorBannerTv.visibility = View.VISIBLE
                errorBannerTv.text = "下载失败：${state.message}"
                idleActionsGroup.visibility = View.VISIBLE
                downloadingActionsGroup.visibility = View.GONE
                readyActionsGroup.visibility = View.GONE
                downloadBtn.text = "重新下载更新"
            }
        }
    }

    private fun computeSpeedText(currentBytes: Long): String {
        val now = SystemClock.elapsedRealtime()
        if (lastSpeedMs <= 0L) {
            lastSpeedMs = now
            lastSpeedBytes = currentBytes
            return ""
        }
        val dtMs = now - lastSpeedMs
        if (dtMs >= 450L && currentBytes >= lastSpeedBytes) {
            val instantBps = ((currentBytes - lastSpeedBytes) * 1000.0) / dtMs.toDouble()
            smoothedSpeedBps = if (smoothedSpeedBps <= 1.0) instantBps else smoothedSpeedBps * 0.65 + instantBps * 0.35
            lastSpeedMs = now
            lastSpeedBytes = currentBytes
        }
        val bps = smoothedSpeedBps
        return when {
            bps >= 1024.0 * 1024.0 -> String.format(Locale.US, "%.2f MB/s", bps / (1024.0 * 1024.0))
            bps >= 1024.0 -> String.format(Locale.US, "%.0f KB/s", bps / 1024.0)
            else -> ""
        }
    }

    private fun applySafeInsets(insets: WindowInsetsCompat?) {
        val sys = insets?.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
        val padTop = maxOf(sys?.top ?: 0, 18.dp(context)) + 16.dp(context)
        val padBottom = maxOf(sys?.bottom ?: 0, 18.dp(context)) + 16.dp(context)
        if (paddingTop != padTop || paddingBottom != padBottom) {
            setPadding(0, padTop, 0, padBottom)
        }
        val totalH = if (height > 0) height else resources.displayMetrics.heightPixels
        val safeAvail = (totalH - padTop - padBottom).coerceAtLeast(240.dp(context))
        paneContainer.maxPaneHeightPx = minOf(safeAvail, (safeAvail * 0.90f).toInt())
    }

    private var modalBackdropRef: WeakReference<GlassBackdropLayout>? = null
    private var modalFreezeActive = false

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        val backdrop = GlassBackdropLayout.findNearest(this)
        if (backdrop != null && !modalFreezeActive) {
            backdrop.enterModalOverlay()
            modalBackdropRef = WeakReference(backdrop)
            modalFreezeActive = true
        }
        applySafeInsets(ViewCompat.getRootWindowInsets(this))
        ViewCompat.requestApplyInsets(this)
    }

    override fun onDetachedFromWindow() {
        unregisterBackCallback()
        ticker.stop()
        stateCollectorJob?.cancel()
        scope.cancel()
        if (modalFreezeActive) {
            modalFreezeActive = false
            modalBackdropRef?.get()?.exitModalOverlay()
            modalBackdropRef = null
        }
        super.onDetachedFromWindow()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        applySafeInsets(ViewCompat.getRootWindowInsets(this))
    }

    fun open() {
        previousFocusRef = WeakReference(activity.currentFocus)
        registerBackCallback()
        requestFocus()
        springTarget = 1f
        closing = false
        ticker.start()
    }

    fun dismiss() {
        if (closing || removed) return
        // Do not accidentally cancel an active download unless user tapped "取消下载"
        closing = true
        springTarget = 0f
        unregisterBackCallback()
        ticker.start()
    }

    fun dismissImmediate() {
        if (removed) return
        closing = true
        unregisterBackCallback()
        ticker.stop()
        finishRemoval()
    }

    private fun finishRemoval() {
        if (removed) return
        removed = true
        (parent as? ViewGroup)?.removeView(this)
        previousFocusRef?.get()?.takeIf { it.isAttachedToWindow }?.requestFocus()
        onClosed(this)
    }

    private fun registerBackCallback() {
        if (backRegistered) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val cb = OnBackInvokedCallback { handleBackDismiss() }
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

    private fun handleBackDismiss() {
        val state = app.updateManager.downloadState.value
        if (state is UpdateDownloadState.Downloading || state is UpdateDownloadState.Verifying) {
            host.showToast("更新仍在后台下载", "可随时点击「取消下载」中止")
        }
        dismiss()
    }

    override fun dispatchKeyEventPreIme(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_BACK || event.keyCode == KeyEvent.KEYCODE_ESCAPE) {
            if (event.action == KeyEvent.ACTION_UP && !closing) {
                handleBackDismiss()
            }
            return true
        }
        return super.dispatchKeyEventPreIme(event)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_BACK || event.keyCode == KeyEvent.KEYCODE_ESCAPE) {
            if (event.action == KeyEvent.ACTION_UP && !closing) {
                handleBackDismiss()
            }
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            val x = event.x
            val y = event.y
            if (x < paneContainer.left || x > paneContainer.right || y < paneContainer.top || y > paneContainer.bottom) {
                handleBackDismiss()
            }
        }
        return true
    }

    override fun onDraw(canvas: Canvas) {
        val t = openSpring.x.coerceIn(0f, 1.12f)
        val tc = t.coerceIn(0f, 1f)
        val p = GlassConfig.palette
        val d = resources.displayMetrics.density

        scrimPaint.color = Color.argb((84f * tc).toInt().coerceIn(0, 128), 0, 0, 0)
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), scrimPaint)

        if (paneContainer.width > 0 && paneContainer.height > 0 && tc > 0.02f) {
            val scale = if (closing) (0.97f + 0.03f * tc) else (0.92f + 0.08f * t)
            val cx = (paneContainer.left + paneContainer.right) * 0.5f
            val cy = (paneContainer.top + paneContainer.bottom) * 0.5f
            val pair = GlassBackdropLayout.findNearest(this)?.getBackdropPairFor(this)

            drawParams.viewWidth = width.toFloat()
            drawParams.viewHeight = height.toFloat()
            drawParams.centerX = cx
            drawParams.centerY = cy
            drawParams.halfW = paneContainer.width * 0.5f
            drawParams.halfH = paneContainer.height * 0.5f
            drawParams.stretchX = scale
            drawParams.stretchY = scale
            drawParams.cornerRadius = dp(34f)
            drawParams.density = d
            drawParams.surface = GlassSurface.FROSTED
            drawParams.material = GlassMaterial.CLEAR
            drawParams.tintColor = Color.TRANSPARENT
            drawParams.tintMix = 0f
            drawParams.setOptics(GlassOptics.FROSTED)
            drawParams.bevelDp = 16f
            drawParams.refractionDp = 6f
            drawParams.frostAmount = 0.94f
            drawParams.palette = p
            drawParams.pointerStrength = 0f
            drawParams.lightMix = 0f
            drawParams.shadowOffset = 14f
            drawParams.shadowSoft = 24f
            drawParams.shadowOpacity = (if (p.isDark) 0.26f else 0.16f) * tc
            drawParams.backFallbackColor = null
            drawParams.frostCover = 0f
            drawParams.floating = false
            drawParams.squircle = false

            renderer.drawLens(canvas, drawParams, pair)
        }
    }

    private fun formatPublishedDate(raw: String): String {
        val cleaned = raw.trim()
        if (cleaned.length >= 10 && cleaned[4] == '-' && cleaned[7] == '-') {
            return cleaned.substring(0, 10)
        }
        return cleaned
    }

    private fun lpMatchWrap(topDp: Int = 0, bottomDp: Int = 0): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply {
            topMargin = topDp.dp(context)
            bottomMargin = bottomDp.dp(context)
        }
}

/**
 * Vertically bounded dialog pane keeping header, progress card, and footer pinned while clamping
 * [scrollableContent] cleanly to the remaining viewport height.
 */
private class BoundedUpdatePane(
    context: Context,
    private val scrollableContent: View,
) : LinearLayout(context) {

    var maxPaneHeightPx: Int = Int.MAX_VALUE
        set(value) {
            val safe = value.coerceAtLeast(dpPx(220f))
            if (field != safe) {
                field = safe
                requestLayout()
            }
        }

    init {
        orientation = VERTICAL
        clipChildren = true
        clipToPadding = true
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val parentHMode = MeasureSpec.getMode(heightMeasureSpec)
        val parentHSize = MeasureSpec.getSize(heightMeasureSpec)
        val availH = when (parentHMode) {
            MeasureSpec.EXACTLY, MeasureSpec.AT_MOST -> minOf(parentHSize, maxPaneHeightPx)
            else -> maxPaneHeightPx
        }.coerceAtLeast(dpPx(220f))

        val wMode = MeasureSpec.getMode(widthMeasureSpec)
        val wSize = MeasureSpec.getSize(widthMeasureSpec)
        var fixedUsedH = paddingTop + paddingBottom

        for (i in 0 until childCount) {
            val child = getChildAt(i)
            if (child === scrollableContent || child.visibility == GONE) continue
            val lp = child.layoutParams as MarginLayoutParams
            val childWSpec = getChildMeasureSpec(
                MeasureSpec.makeMeasureSpec(wSize, wMode),
                paddingLeft + paddingRight + lp.leftMargin + lp.rightMargin,
                lp.width,
            )
            val childHSpec = if (lp.height >= 0) {
                MeasureSpec.makeMeasureSpec(lp.height, MeasureSpec.EXACTLY)
            } else {
                MeasureSpec.makeMeasureSpec(availH, MeasureSpec.AT_MOST)
            }
            child.measure(childWSpec, childHSpec)
            fixedUsedH += child.measuredHeight + lp.topMargin + lp.bottomMargin
        }

        val sLp = scrollableContent.layoutParams as MarginLayoutParams
        val remainingH = (availH - fixedUsedH - sLp.topMargin - sLp.bottomMargin)
            .coerceAtLeast(dpPx(72f))
        val scrollWSpec = getChildMeasureSpec(
            MeasureSpec.makeMeasureSpec(wSize, wMode),
            paddingLeft + paddingRight + sLp.leftMargin + sLp.rightMargin,
            sLp.width,
        )
        val scrollHSpec = MeasureSpec.makeMeasureSpec(remainingH, MeasureSpec.AT_MOST)
        scrollableContent.measure(scrollWSpec, scrollHSpec)

        val totalH = (fixedUsedH + scrollableContent.measuredHeight + sLp.topMargin + sLp.bottomMargin)
            .coerceAtMost(availH)
        setMeasuredDimension(wSize, totalH)
    }
}
