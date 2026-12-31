package com.craftglass.mcserver.ui

import android.app.Activity
import android.app.ActivityManager
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.TextView
import com.craftglass.mcserver.model.AppUpdateInfo
import com.craftglass.mcserver.model.BackdropStyle
import com.craftglass.mcserver.model.ConsoleLogLevel
import com.craftglass.mcserver.model.GlassStyle
import com.craftglass.mcserver.model.ServerInstance
import com.craftglass.mcserver.model.ServerLoader
import com.craftglass.mcserver.model.ServerStatus
import com.craftglass.mcserver.model.TunnelProfile
import com.craftglass.mcserver.model.TunnelStatus
import dev.liquidglass.core.GlassConfig
import dev.liquidglass.core.GlassSurface
import dev.liquidglass.core.withAlpha
import java.util.Locale

/**
 * Implemented by every top-level tab view so theme changes update colors IN PLACE
 * without destroying or rebuilding view trees (zero-jank radial sweep transitions).
 */
interface ThemeableTab {
    fun applyTheme(isDark: Boolean)
}

/**
 * Shared callback bridge provided by [com.craftglass.mcserver.MainActivity] to all 4 tabs.
 */
interface HostCallbacks {
    /** Switch bottom navigation tab (0=服务端, 1=整合包, 2=控制台, 3=设置). */
    fun switchTab(index: Int)

    /** Toggle Light/Dark theme with optional radial sweep anchored at [anchorView]. */
    fun toggleTheme(anchorView: View? = null)

    /** Explicitly set Light/Dark theme with optional radial sweep anchored at [anchorView]. */
    fun setTheme(dark: Boolean, anchorView: View? = null)

    /** Change global Liquid Glass surface finish (`HYBRID`, `LIQUID`, `CLEAR`, `FROSTED`). */
    fun setGlassStyle(style: GlassStyle, anchorView: View? = null)

    /** Change live atmospheric backdrop style (`AURORA` or `GRID`). */
    fun setBackdropStyle(style: BackdropStyle)

    /** Show a Liquid Glass floating toast notification. */
    fun showToast(title: String, message: String = "", isError: Boolean = false)

    /** Open Android SAF document picker and return `(uri, resolvedDisplayFileName)`. */
    fun launchOpenDocument(mimeTypes: Array<String>, onPicked: (Uri, String) -> Unit)

    /** Request Android battery optimization exemption to keep background Java server alive. */
    fun requestBatteryOptimizationExemption()

    /** Hint to `GlassBackdropLayout` that static background visuals changed (avoid calling per scroll tick). */
    fun notifyBackdropContentChanged()

    /** Copy [text] to Android clipboard and inform the user cleanly. */
    fun copyToClipboard(label: String, text: String)

    /**
     * Start [instance]: verifies its required JRE is installed (offering one-tap download or jump to
     * Settings if missing), launches `MinecraftServerEngine` + `ServerForegroundService`, and switches
     * to the Console tab.
     */
    fun openServerStartFlow(instance: ServerInstance)

    /** Returns the hosting Activity (useful for `GlassDialog.show(host.requireActivity(), ...)`). */
    fun requireActivity(): Activity

    /** Check GitHub Releases for a newer CraftGlass APK (`manual = true` bypasses 6h cache & shows feedback). */
    fun checkForAppUpdates(manual: Boolean)

    /** Open the Liquid Glass in-app update modal for [info]. */
    fun openUpdateDialog(info: AppUpdateInfo)

    /** Open an external http/https URL in the user's browser cleanly. */
    fun openUrlInBrowser(url: String)

    /** Open the Liquid Glass tunnel provider profile editor (create when [editProfile] is null). */
    fun openTunnelProfileDialog(editProfile: TunnelProfile? = null)

    /** Open the live monospace tunnel logs viewer dialog. */
    fun openTunnelLogsDialog()
}

/**
 * Adaptive Light/Dark palette tokens tuned for CraftGlass's Liquid Glass surfaces.
 */
object CraftThemeColors {

    fun textPrimary(isDark: Boolean): Int =
        if (isDark) Color.parseColor("#F5F7FA") else Color.parseColor("#141923")

    fun textSecondary(isDark: Boolean): Int =
        if (isDark) Color.parseColor("#B6C0D0") else Color.parseColor("#4B5568")

    fun textMuted(isDark: Boolean): Int =
        if (isDark) Color.parseColor("#8390A6") else Color.parseColor("#6E798E")

    fun emerald(isDark: Boolean): Int =
        if (isDark) Color.parseColor("#34D399") else Color.parseColor("#0F9D68")

    fun cyan(isDark: Boolean): Int =
        if (isDark) Color.parseColor("#38BDF8") else Color.parseColor("#0284C7")

    fun amber(isDark: Boolean): Int =
        if (isDark) Color.parseColor("#FBBF24") else Color.parseColor("#D97706")

    fun red(isDark: Boolean): Int =
        if (isDark) Color.parseColor("#FB7185") else Color.parseColor("#E11D48")

    fun purple(isDark: Boolean): Int =
        if (isDark) Color.parseColor("#A78BFA") else Color.parseColor("#7C3AED")

    fun divider(isDark: Boolean): Int =
        if (isDark) Color.argb(34, 255, 255, 255) else Color.argb(26, 15, 23, 42)

    fun glassPanelTint(isDark: Boolean): Int =
        if (isDark) Color.parseColor("#162033") else Color.parseColor("#FFFFFF")

    fun chipSurface(isDark: Boolean): Int =
        if (isDark) Color.argb(34, 255, 255, 255) else Color.argb(20, 15, 23, 42)

    fun chipStroke(isDark: Boolean): Int =
        if (isDark) Color.argb(42, 255, 255, 255) else Color.argb(30, 15, 23, 42)

    fun consoleSurface(isDark: Boolean): Int =
        if (isDark) Color.argb(185, 8, 12, 20) else Color.argb(205, 245, 248, 253)

    fun statusColor(status: ServerStatus, isDark: Boolean): Int = when (status) {
        ServerStatus.RUNNING -> emerald(isDark)
        ServerStatus.STARTING, ServerStatus.STOPPING, ServerStatus.INSTALLING -> amber(isDark)
        ServerStatus.ERROR -> red(isDark)
        ServerStatus.STOPPED -> textMuted(isDark)
    }

    fun statusLabel(status: ServerStatus): String = when (status) {
        ServerStatus.STOPPED -> "已停止"
        ServerStatus.STARTING -> "启动中"
        ServerStatus.RUNNING -> "运行中"
        ServerStatus.STOPPING -> "停止中"
        ServerStatus.INSTALLING -> "安装中"
        ServerStatus.ERROR -> "异常"
    }

    fun loaderColor(loader: ServerLoader, isDark: Boolean): Int = when (loader) {
        ServerLoader.PAPER -> cyan(isDark)
        ServerLoader.PURPUR -> purple(isDark)
        ServerLoader.FABRIC -> emerald(isDark)
        ServerLoader.FORGE -> amber(isDark)
        ServerLoader.NEOFORGE -> Color.parseColor(if (isDark) "#FB923C" else "#EA580C")
        ServerLoader.QUILT -> purple(isDark)
        ServerLoader.VANILLA -> emerald(isDark)
        ServerLoader.CUSTOM -> textSecondary(isDark)
    }

    fun consoleTextColor(level: ConsoleLogLevel, isDark: Boolean): Int = when (level) {
        ConsoleLogLevel.INFO -> if (isDark) Color.parseColor("#E2E8F0") else Color.parseColor("#1E293B")
        ConsoleLogLevel.WARN -> amber(isDark)
        ConsoleLogLevel.ERROR -> red(isDark)
        ConsoleLogLevel.COMMAND -> cyan(isDark)
        ConsoleLogLevel.SYSTEM -> emerald(isDark)
    }

    fun tunnelStatusColor(status: TunnelStatus, isDark: Boolean): Int = when (status) {
        TunnelStatus.CONNECTED -> emerald(isDark)
        TunnelStatus.STARTING, TunnelStatus.STOPPING -> amber(isDark)
        TunnelStatus.ERROR -> red(isDark)
        TunnelStatus.STOPPED -> textMuted(isDark)
    }

    fun tunnelStatusLabel(status: TunnelStatus): String = when (status) {
        TunnelStatus.STOPPED -> "未连接"
        TunnelStatus.STARTING -> "连接中"
        TunnelStatus.CONNECTED -> "已穿透"
        TunnelStatus.STOPPING -> "停止中"
        TunnelStatus.ERROR -> "异常"
    }
}

fun Int.dp(context: Context): Int =
    (this * context.resources.displayMetrics.density + 0.5f).toInt()

fun Float.dpF(context: Context): Float =
    this * context.resources.displayMetrics.density

fun Context.findActivity(): Activity? {
    var current: Context? = this
    while (current is ContextWrapper) {
        if (current is Activity) return current
        current = current.baseContext
    }
    return null
}

fun formatDownloads(count: Long): String {
    val safe = count.coerceAtLeast(0L)
    return when {
        safe >= 100_000_000L -> String.format(Locale.US, "%.2f亿", safe / 100_000_000.0)
        safe >= 10_000L -> String.format(Locale.US, "%.1f万", safe / 10_000.0)
        safe >= 1_000L -> String.format(Locale.US, "%,d", safe)
        else -> safe.toString()
    }
}

fun formatBytes(bytes: Long): String {
    val safe = bytes.coerceAtLeast(0L)
    return when {
        safe < 1024L -> "$safe B"
        safe < 1024L * 1024L -> String.format(Locale.US, "%.1f KB", safe / 1024.0)
        safe < 1024L * 1024L * 1024L -> String.format(Locale.US, "%.1f MB", safe / (1024.0 * 1024.0))
        else -> String.format(Locale.US, "%.2f GB", safe / (1024.0 * 1024.0 * 1024.0))
    }
}

fun formatUptime(startedAtMs: Long, nowMs: Long = System.currentTimeMillis()): String {
    if (startedAtMs <= 0L) return "00:00"
    val totalSeconds = ((nowMs - startedAtMs) / 1000L).coerceAtLeast(0L)
    val hours = totalSeconds / 3600L
    val minutes = (totalSeconds % 3600L) / 60L
    val seconds = totalSeconds % 60L
    return if (hours > 0L) {
        String.format(Locale.US, "%02d:%02d:%02d", hours, minutes, seconds)
    } else {
        String.format(Locale.US, "%02d:%02d", minutes, seconds)
    }
}

fun formatRamMb(ramMb: Int): String {
    return if (ramMb >= 1024 && ramMb % 256 == 0) {
        val gb = ramMb / 1024.0
        if (ramMb % 1024 == 0) "${ramMb / 1024} GB" else String.format(Locale.US, "%.2f", gb).trimEnd('0').trimEnd('.') + " GB"
    } else {
        "$ramMb MB"
    }
}

fun getDeviceTotalRamMb(context: Context): Int {
    return runCatching {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val info = ActivityManager.MemoryInfo()
        am?.getMemoryInfo(info)
        val mb = (info.totalMem / (1024L * 1024L)).toInt()
        if (mb > 512) mb else 4096
    }.getOrDefault(4096)
}

fun getRecommendedMaxRamMb(context: Context): Int {
    val totalMb = getDeviceTotalRamMb(context)
    val target = when {
        totalMb >= 11_000 -> 4096
        totalMb >= 7_200 -> 3072
        totalMb >= 5_400 -> 2048
        totalMb >= 3_500 -> 1536
        else -> 1024
    }
    return target.coerceIn(768, (totalMb * 0.45f).toInt().coerceAtLeast(1024))
}

fun makeGlassLabel(
    context: Context,
    text: String = "",
    sizeSp: Float = 14f,
    bold: Boolean = false,
    color: Int = CraftThemeColors.textPrimary(GlassConfig.isDark),
    maxLines: Int = Int.MAX_VALUE,
): TextView = TextView(context).apply {
    this.text = text
    setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
    typeface = if (bold) Typeface.create(Typeface.DEFAULT, Typeface.BOLD) else Typeface.DEFAULT
    setTextColor(color)
    includeFontPadding = false
    if (maxLines < Int.MAX_VALUE) {
        this.maxLines = maxLines
        ellipsize = TextUtils.TruncateAt.END
    }
}

fun makePillTag(
    context: Context,
    text: String,
    accentColor: Int,
    isDark: Boolean = GlassConfig.isDark,
): TextView = TextView(context).apply {
    this.text = text
    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
    typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    gravity = Gravity.CENTER
    includeFontPadding = false
    setSingleLine(true)
    setPadding(10.dp(context), 4.dp(context), 10.dp(context), 4.dp(context))
    updatePillTag(this, accentColor, isDark)
}

fun updatePillTag(tag: TextView, accentColor: Int, isDark: Boolean) {
    tag.setTextColor(accentColor)
    val bg = (tag.background as? GradientDrawable) ?: GradientDrawable().also {
        it.cornerRadius = 999f.dpF(tag.context)
        tag.background = it
    }
    bg.setColor(withAlpha(accentColor, if (isDark) 0.18f else 0.13f))
    bg.setStroke(1.dp(tag.context), withAlpha(accentColor, if (isDark) 0.36f else 0.28f))
}

fun GlassStyle.toLiquidSurface(): GlassSurface = when (this) {
    GlassStyle.HYBRID -> GlassSurface.HYBRID
    GlassStyle.LIQUID -> GlassSurface.LIQUID
    GlassStyle.CLEAR -> GlassSurface.CLEAR
    GlassStyle.FROSTED -> GlassSurface.FROSTED
}

fun GlassStyle.displayNameCn(): String = when (this) {
    GlassStyle.HYBRID -> "混合"
    GlassStyle.LIQUID -> "液态"
    GlassStyle.CLEAR -> "通透"
    GlassStyle.FROSTED -> "磨砂"
}

fun BackdropStyle.displayNameCn(): String = when (this) {
    BackdropStyle.AURORA -> "极光 Aurora"
    BackdropStyle.GRID -> "方块网格 Grid"
}
