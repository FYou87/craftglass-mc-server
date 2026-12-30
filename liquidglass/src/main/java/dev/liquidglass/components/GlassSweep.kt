package dev.liquidglass.components

import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.os.Build
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import androidx.core.view.WindowCompat
import dev.liquidglass.core.GlassBackdropLayout
import dev.liquidglass.core.GlassChoreographerTicker
import dev.liquidglass.core.GlassConfig
import dev.liquidglass.core.GlassShaders
import dev.liquidglass.core.GlassSurface
import dev.liquidglass.core.withAlpha
import java.lang.ref.WeakReference
import java.util.WeakHashMap
import kotlin.math.hypot
import kotlin.math.sin

enum class GlassSweepDirection(val code: Float) {
    TOP_TO_BOTTOM(0f),
    BOTTOM_TO_TOP(1f),
    LEFT_TO_RIGHT(2f),
    RIGHT_TO_LEFT(3f),
    RADIAL(4f)
}

/**
 * `GlassSweep` (`sweepPage`) — zero-jank refractive wave transition for Light/Dark theme & style flips.
 *
 * Why this is completely stutter-free on both API 33+ (AGSL) and API 26–32 (Canvas fallback):
 * 1. Captures the "before" frame fast via hardware `PixelCopy` (with scaled software fallback).
 * 2. Mounts an opaque cover overlay showing the frozen "before" frame at `progress = 0`.
 * 3. Executes [onSwapPage] + 1 layout pass + single `GlassBackdropLayout.prewarmBackdrops()` pass
 *    **behind** the opaque cover, BEFORE the wave animation clock starts — eliminating the mid-animation
 *    main-thread freeze (view re-theming, measure/layout, software backdrop capture & CPU blur).
 * 4. Freezes redundant `GlassBackdropLayout` recaptures while the Choreographer-paced wave sweeps
 *    across the screen, progressively revealing the already-warm live new theme behind the crest.
 */
object GlassSweep {

    val DEFAULT_COLORS: IntArray = intArrayOf(
        Color.parseColor("#18C8FF"),
        Color.parseColor("#2F6BFF"),
        Color.parseColor("#5B3DFF"),
        Color.parseColor("#19E0C4")
    )

    private val activeOverlays = WeakHashMap<Activity, WeakReference<SweepWaveOverlay>>()
    private val captureGenerations = WeakHashMap<Activity, Int>()

    /** Returns `true` if a sweep transition is currently running on [activity]. */
    fun isSweeping(activity: Activity): Boolean {
        val ov = activeOverlays[activity]?.get()
        return ov != null && ov.isAttachedToWindow
    }

    /**
     * Backward-compatible page sweep entry point.
     */
    fun sweepPage(
        activity: Activity,
        direction: GlassSweepDirection = GlassSweepDirection.TOP_TO_BOTTOM,
        colors: IntArray = DEFAULT_COLORS,
        durationMs: Long = 680L,
        onSwapPage: () -> Unit
    ) {
        sweepPageInternal(
            activity = activity,
            direction = direction,
            originX = Float.NaN,
            originY = Float.NaN,
            colors = colors,
            durationMs = durationMs,
            onSwapPage = onSwapPage
        )
    }

    /**
     * Sweeps with an explicit origin point (ideal for [GlassSweepDirection.RADIAL]).
     */
    fun sweepPage(
        activity: Activity,
        direction: GlassSweepDirection,
        originX: Float,
        originY: Float,
        colors: IntArray = DEFAULT_COLORS,
        durationMs: Long = 680L,
        onSwapPage: () -> Unit
    ) {
        sweepPageInternal(
            activity = activity,
            direction = direction,
            originX = originX,
            originY = originY,
            colors = colors,
            durationMs = durationMs,
            onSwapPage = onSwapPage
        )
    }

    /**
     * Sweeps a radial liquid glass wave expanding right out of [anchorView] (e.g. a Light/Dark toggle button).
     */
    fun sweepFromView(
        activity: Activity,
        anchorView: View,
        colors: IntArray = DEFAULT_COLORS,
        durationMs: Long = 640L,
        onSwapPage: () -> Unit
    ) {
        val root = activity.findViewById<ViewGroup>(android.R.id.content)
        if (root != null && anchorView.isAttachedToWindow && root.isAttachedToWindow) {
            val rootLoc = IntArray(2)
            val anchorLoc = IntArray(2)
            root.getLocationInWindow(rootLoc)
            anchorView.getLocationInWindow(anchorLoc)
            val ox = (anchorLoc[0] - rootLoc[0]) + anchorView.width * 0.5f
            val oy = (anchorLoc[1] - rootLoc[1]) + anchorView.height * 0.5f
            sweepPageInternal(
                activity = activity,
                direction = GlassSweepDirection.RADIAL,
                originX = ox,
                originY = oy,
                colors = colors,
                durationMs = durationMs,
                onSwapPage = onSwapPage
            )
        } else {
            sweepPageInternal(
                activity = activity,
                direction = GlassSweepDirection.TOP_TO_BOTTOM,
                originX = Float.NaN,
                originY = Float.NaN,
                colors = colors,
                durationMs = durationMs,
                onSwapPage = onSwapPage
            )
        }
    }

    private fun sweepPageInternal(
        activity: Activity,
        direction: GlassSweepDirection,
        originX: Float,
        originY: Float,
        colors: IntArray,
        durationMs: Long,
        onSwapPage: () -> Unit
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        if (GlassConfig.isReducedMotion()) {
            onSwapPage()
            return
        }
        val root = activity.findViewById<ViewGroup>(android.R.id.content) ?: run {
            onSwapPage()
            return
        }
        if (root.width <= 0 || root.height <= 0) {
            onSwapPage()
            return
        }

        // Cancel any previous in-flight sweep cleanly so rapid theme toggles never stack overlays.
        val nextGen = (captureGenerations[activity] ?: 0) + 1
        captureGenerations[activity] = nextGen
        activeOverlays.remove(activity)?.get()?.cancelImmediately()

        val backdrop = findBackdrop(root)
        val safeColors = if (colors.isEmpty()) DEFAULT_COLORS else colors.copyOf()
        val safeDuration = durationMs.coerceIn(180L, 2400L)

        // Capture the live "before" frame (fast GPU PixelCopy on API 26+, software fallback otherwise).
        GlassBackdropLayout.captureViewSnapshotAsync(
            activity = activity,
            targetView = root,
            scaleFactor = 0.5f,
            backdrop = backdrop
        ) { snapshot ->
            if (activity.isFinishing || activity.isDestroyed) return@captureViewSnapshotAsync
            if (captureGenerations[activity] != nextGen) return@captureViewSnapshotAsync

            val overlay = SweepWaveOverlay(
                context = activity,
                snapshot = snapshot,
                backdrop = backdrop,
                direction = direction,
                originX = originX,
                originY = originY,
                colors = safeColors,
                durationMs = safeDuration,
                onFinished = {
                    if (activeOverlays[activity]?.get() === it) {
                        activeOverlays.remove(activity)
                    }
                }
            )
            activeOverlays[activity] = WeakReference(overlay)
            root.addView(
                overlay,
                ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            )
            // Freeze intermediate captures while onSwapPage mutates the theme, then prewarm ONCE before ticking!
            overlay.beginWithPreSwap(root, onSwapPage)
        }
    }

    internal fun findBackdrop(vg: ViewGroup): GlassBackdropLayout? {
        if (vg is GlassBackdropLayout) return vg
        for (i in 0 until vg.childCount) {
            val c = vg.getChildAt(i)
            if (c is GlassBackdropLayout) return c
            if (c is ViewGroup) {
                val f = findBackdrop(c)
                if (f != null) return f
            }
        }
        return null
    }
}

/**
 * Reusable zero-jank Light/Dark & surface transition coordinator for Activities using `:liquidglass`.
 *
 * Usage in `MainActivity`:
 * ```kotlin
 * private lateinit var themeTransition: GlassThemeTransitionController
 * // in onCreate:
 * themeTransition = GlassThemeTransitionController(this, backdropLayout)
 * // when user taps Dark/Light toggle button:
 * themeTransition.toggleDarkTheme(anchorView = toggleButton) { isDark ->
 *     updateThemeColorsInPlace(isDark) // update existing TextViews/scrims without rebuilding view tree!
 * }
 * ```
 */
class GlassThemeTransitionController(
    private val activity: Activity,
    private val backdropLayout: GlassBackdropLayout? = null
) {
    val isTransitioning: Boolean
        get() = GlassSweep.isSweeping(activity)

    /**
     * Toggles [GlassConfig.isDark] with a silky-smooth liquid glass wave transition,
     * syncing status/navigation bar icon appearance and pre-warming backdrops automatically.
     */
    fun toggleDarkTheme(
        anchorView: View? = null,
        direction: GlassSweepDirection = if (anchorView != null) GlassSweepDirection.RADIAL else GlassSweepDirection.TOP_TO_BOTTOM,
        durationMs: Long = 620L,
        colors: IntArray = GlassSweep.DEFAULT_COLORS,
        syncSystemBars: Boolean = true,
        onThemeApplied: (isDark: Boolean) -> Unit = {}
    ) {
        switchTheme(
            dark = !GlassConfig.isDark,
            surface = GlassConfig.defaultSurface,
            anchorView = anchorView,
            direction = direction,
            durationMs = durationMs,
            colors = colors,
            syncSystemBars = syncSystemBars
        ) { isDark, _ ->
            onThemeApplied(isDark)
        }
    }

    /**
     * Switches to an explicit [dark] + [surface] theme behind a liquid glass wave transition.
     */
    fun switchTheme(
        dark: Boolean,
        surface: GlassSurface = GlassConfig.defaultSurface,
        anchorView: View? = null,
        direction: GlassSweepDirection = if (anchorView != null) GlassSweepDirection.RADIAL else GlassSweepDirection.TOP_TO_BOTTOM,
        durationMs: Long = 620L,
        colors: IntArray = GlassSweep.DEFAULT_COLORS,
        syncSystemBars: Boolean = true,
        onThemeApplied: (isDark: Boolean, surface: GlassSurface) -> Unit = { _, _ -> }
    ) {
        val applyBlock: () -> Unit = {
            GlassConfig.setTheme(dark, surface)
            if (syncSystemBars) {
                syncSystemBarAppearance(dark)
            }
            onThemeApplied(dark, surface)
            val bd = backdropLayout ?: activity.findViewById<ViewGroup>(android.R.id.content)?.let { GlassSweep.findBackdrop(it) }
            bd?.markBackdropDirty()
        }

        if (anchorView != null && direction == GlassSweepDirection.RADIAL) {
            GlassSweep.sweepFromView(
                activity = activity,
                anchorView = anchorView,
                colors = colors,
                durationMs = durationMs,
                onSwapPage = applyBlock
            )
        } else {
            GlassSweep.sweepPage(
                activity = activity,
                direction = direction,
                colors = colors,
                durationMs = durationMs,
                onSwapPage = applyBlock
            )
        }
    }

    fun syncSystemBarAppearance(isDark: Boolean) {
        val win = activity.window ?: return
        try {
            val controller = WindowCompat.getInsetsController(win, win.decorView)
            controller.isAppearanceLightStatusBars = !isDark
            controller.isAppearanceLightNavigationBars = !isDark
        } catch (_: Throwable) {
        }
    }
}

private class SweepWaveOverlay(
    context: Context,
    private var snapshot: Bitmap?,
    private val backdrop: GlassBackdropLayout?,
    private val direction: GlassSweepDirection,
    private val originX: Float,
    private val originY: Float,
    private val colors: IntArray,
    private val durationMs: Long,
    private val onFinished: (SweepWaveOverlay) -> Unit
) : View(context) {

    private var waveShader: RuntimeShader? = null
    private var backShader: BitmapShader? = null
    private val shaderMatrix = Matrix()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val bandPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val dstRect = RectF()
    private val radialClipPath = Path()
    private val bandMatrix = Matrix()

    private var cachedBandGrad: LinearGradient? = null
    private var cachedBandSideways: Boolean = false
    private var cachedBandValid: Boolean = false

    private var uniformsReadyW = 0f
    private var uniformsReadyH = 0f

    private var progress = 0f
    private var startNs = 0L
    private var backdropPaused = false
    private var finished = false
    private var preDrawListener: ViewTreeObserver.OnPreDrawListener? = null
    private var preDrawTarget: View? = null

    private val ticker = GlassChoreographerTicker { _, frameTimeNs ->
        if (finished) return@GlassChoreographerTicker false
        if (startNs == 0L) startNs = frameTimeNs
        val elapsedMs = (frameTimeNs - startNs) / 1e6f
        val raw = (elapsedMs / durationMs.toFloat()).coerceIn(0f, 1f)
        // Smooth cubic ease-in-out for organic wave acceleration and soft settle
        progress = raw * raw * (3f - 2f * raw)
        invalidate()
        if (raw < 1f) {
            true
        } else {
            finishAndDetach()
            false
        }
    }

    init {
        val snap = snapshot
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && snap != null) {
            waveShader = GlassShaders.obtainWaveSweepShader()
            backShader = BitmapShader(snap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        }
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    override fun onTouchEvent(event: MotionEvent?): Boolean {
        // Consume touches briefly during the sweep to prevent accidental clicks on half-revealed targets.
        return true
    }

    fun beginWithPreSwap(root: ViewGroup, onSwapPage: () -> Unit) {
        if (finished) return
        // 1) Pause backdrop recaptures while onSwapPage updates the theme so we never capture twice.
        pauseBackdropIfNeeded()

        // 2) Perform the entire theme swap NOW while progress == 0f (100% opaque `before` cover hides it!).
        try {
            onSwapPage()
        } catch (t: Throwable) {
            cancelImmediately()
            throw t
        }

        // 3) Wait for the single layout pass of the new theme, pre-warm backdrops ONCE, then start VSYNC wave!
        val listener = object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                detachPreDrawListener()
                if (!finished && isAttachedToWindow) {
                    // Capture & blur the new theme's backdrops ONCE while the opaque cover still hides the screen!
                    backdrop?.prewarmBackdrops()
                    // Keep backdrop frozen during the wave sweep so scrolling/focus never stalls the animation.
                    startNs = 0L
                    ticker.start()
                }
                return true
            }
        }
        preDrawListener = listener
        preDrawTarget = root
        root.viewTreeObserver.addOnPreDrawListener(listener)
        root.invalidate()
        invalidate()
    }

    private fun pauseBackdropIfNeeded() {
        if (!backdropPaused && backdrop != null) {
            backdrop.pauseCapture()
            backdropPaused = true
        }
    }

    private fun resumeBackdropIfNeeded() {
        if (backdropPaused && backdrop != null) {
            backdropPaused = false
            backdrop.resumeCapture(refreshIfDirty = backdrop.hasDirtyFloatingEntries())
        }
    }

    private fun detachPreDrawListener() {
        val l = preDrawListener
        val t = preDrawTarget
        preDrawListener = null
        preDrawTarget = null
        if (l != null && t != null && t.viewTreeObserver.isAlive) {
            t.viewTreeObserver.removeOnPreDrawListener(l)
        }
    }

    fun cancelImmediately() {
        if (finished) return
        finishAndDetach()
    }

    private fun finishAndDetach() {
        if (finished) return
        finished = true
        detachPreDrawListener()
        ticker.stop()
        resumeBackdropIfNeeded()
        releaseResources()
        (parent as? ViewGroup)?.removeView(this)
        onFinished(this)
    }

    override fun onDetachedFromWindow() {
        detachPreDrawListener()
        ticker.stop()
        resumeBackdropIfNeeded()
        releaseResources()
        finished = true
        super.onDetachedFromWindow()
    }

    private fun releaseResources() {
        // Clear shader references without calling `Bitmap.recycle()` so HWUI RenderThread never hits use-after-free!
        paint.shader = null
        bandPaint.shader = null
        waveShader = null
        backShader = null
        cachedBandGrad = null
        cachedBandValid = false
        snapshot = null
        uniformsReadyW = 0f
        uniformsReadyH = 0f
    }

    private fun ensureFallbackBandGradient(sideways: Boolean): LinearGradient {
        val existing = cachedBandGrad
        if (existing != null && cachedBandValid && cachedBandSideways == sideways) {
            return existing
        }
        val c0 = colors.getOrElse(0) { Color.CYAN }
        val c1 = colors.getOrElse(1) { Color.BLUE }
        val c2 = colors.getOrElse(2) { Color.MAGENTA }
        val grad = if (sideways) {
            LinearGradient(
                -1f, 0f, 1f, 0f,
                intArrayOf(Color.TRANSPARENT, c0, c1, c2, Color.TRANSPARENT),
                floatArrayOf(0f, 0.28f, 0.50f, 0.72f, 1f),
                Shader.TileMode.CLAMP
            )
        } else {
            LinearGradient(
                0f, -1f, 0f, 1f,
                intArrayOf(Color.TRANSPARENT, c0, c1, c2, Color.TRANSPARENT),
                floatArrayOf(0f, 0.28f, 0.50f, 0.72f, 1f),
                Shader.TileMode.CLAMP
            )
        }
        cachedBandGrad = grad
        cachedBandSideways = sideways
        cachedBandValid = true
        return grad
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 1f || h <= 1f) return
        val snap = snapshot
        val ox = if (originX.isNaN()) w * 0.5f else originX.coerceIn(0f, w)
        val oy = if (originY.isNaN()) h * 0.5f else originY.coerceIn(0f, h)

        val shader = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) waveShader else null
        val bg = backShader
        if (shader != null && bg != null && snap != null && canvas.isHardwareAccelerated && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            // Configure constant uniforms ONCE per layout size; only update `uProgress` per frame!
            if (uniformsReadyW != w || uniformsReadyH != h) {
                shaderMatrix.setScale(w / snap.width.toFloat(), h / snap.height.toFloat())
                bg.setLocalMatrix(shaderMatrix)
                val inv255 = 1f / 255f
                val col0 = colors.getOrElse(0) { Color.CYAN }
                val col1 = colors.getOrElse(1) { Color.BLUE }
                val col2 = colors.getOrElse(2) { Color.MAGENTA }
                val col3 = colors.getOrElse(3) { Color.GREEN }
                shader.setInputShader("uBack", bg)
                shader.setFloatUniform("uSize", w, h)
                shader.setFloatUniform("uOrigin", ox, oy)
                shader.setFloatUniform("uDir", direction.code)
                shader.setFloatUniform("uCol1", Color.red(col0) * inv255, Color.green(col0) * inv255, Color.blue(col0) * inv255)
                shader.setFloatUniform("uCol2", Color.red(col1) * inv255, Color.green(col1) * inv255, Color.blue(col1) * inv255)
                shader.setFloatUniform("uCol3", Color.red(col2) * inv255, Color.green(col2) * inv255, Color.blue(col2) * inv255)
                shader.setFloatUniform("uCol4", Color.red(col3) * inv255, Color.green(col3) * inv255, Color.blue(col3) * inv255)
                shader.setFloatUniform("uBandW", 0.19f)
                shader.setFloatUniform("uReveal", 1.0f)
                paint.shader = shader
                uniformsReadyW = w
                uniformsReadyH = h
            }
            shader.setFloatUniform("uProgress", progress)
            canvas.drawRect(0f, 0f, w, h, paint)
            return
        }

        // Zero-allocation progressive wave reveal fallback (API 26–32 or software canvas)
        val alphaFade = sin(progress * Math.PI).toFloat().coerceIn(0f, 1f)
        dstRect.set(0f, 0f, w, h)

        if (direction == GlassSweepDirection.RADIAL) {
            val maxR = maxOf(
                hypot(ox.toDouble(), oy.toDouble()),
                hypot((w - ox).toDouble(), oy.toDouble()),
                hypot(ox.toDouble(), (h - oy).toDouble()),
                hypot((w - ox).toDouble(), (h - oy).toDouble())
            ).toFloat() + 24f
            val curR = maxR * progress
            if (snap != null && curR < maxR) {
                canvas.save()
                if (curR > 1f) {
                    radialClipPath.reset()
                    radialClipPath.addCircle(ox, oy, curR, Path.Direction.CW)
                    canvas.clipOutPath(radialClipPath)
                }
                canvas.drawBitmap(snap, null, dstRect, bitmapPaint)
                canvas.restore()
            }
            if (alphaFade > 0.01f && curR > 2f) {
                val bandW = (minOf(w, h) * 0.12f).coerceAtLeast(24f)
                ringPaint.strokeWidth = bandW
                ringPaint.color = withAlpha(colors.getOrElse(0) { Color.CYAN }, alphaFade * 0.50f)
                canvas.drawCircle(ox, oy, curR, ringPaint)
                ringPaint.strokeWidth = bandW * 0.42f
                ringPaint.color = withAlpha(colors.getOrElse(2) { Color.MAGENTA }, alphaFade * 0.65f)
                canvas.drawCircle(ox, oy, curR + bandW * 0.12f, ringPaint)
                ringPaint.strokeWidth = bandW * 0.12f
                ringPaint.color = withAlpha(Color.WHITE, alphaFade * 0.48f)
                canvas.drawCircle(ox, oy, curR + bandW * 0.25f, ringPaint)
            }
            return
        }

        val sideways = direction == GlassSweepDirection.LEFT_TO_RIGHT || direction == GlassSweepDirection.RIGHT_TO_LEFT
        val reversed = direction == GlassSweepDirection.BOTTOM_TO_TOP || direction == GlassSweepDirection.RIGHT_TO_LEFT
        val axisSpan = if (sideways) w else h
        val halfBand = axisSpan * 0.16f
        val wavePos = if (reversed) {
            (axisSpan + halfBand) - (axisSpan + halfBand * 2f) * progress
        } else {
            -halfBand + (axisSpan + halfBand * 2f) * progress
        }

        // 1) Draw frozen old snapshot strictly on the unswept side -> live new theme appears cleanly behind the crest!
        if (snap != null) {
            canvas.save()
            when (direction) {
                GlassSweepDirection.TOP_TO_BOTTOM -> canvas.clipRect(0f, wavePos.coerceAtLeast(0f), w, h)
                GlassSweepDirection.BOTTOM_TO_TOP -> canvas.clipRect(0f, 0f, w, wavePos.coerceAtMost(h))
                GlassSweepDirection.LEFT_TO_RIGHT -> canvas.clipRect(wavePos.coerceAtLeast(0f), 0f, w, h)
                GlassSweepDirection.RIGHT_TO_LEFT -> canvas.clipRect(0f, 0f, wavePos.coerceAtMost(w), h)
                GlassSweepDirection.RADIAL -> Unit
            }
            canvas.drawBitmap(snap, null, dstRect, bitmapPaint)
            canvas.restore()
        }

        // 2) Draw cached luminous iridescent wave band centered on `wavePos` (zero allocations!)
        if (alphaFade > 0.01f) {
            val grad = ensureFallbackBandGradient(sideways)
            bandMatrix.reset()
            if (sideways) {
                bandMatrix.setScale(halfBand.coerceAtLeast(1f), 1f)
                bandMatrix.postTranslate(wavePos, 0f)
            } else {
                bandMatrix.setScale(1f, halfBand.coerceAtLeast(1f))
                bandMatrix.postTranslate(0f, wavePos)
            }
            grad.setLocalMatrix(bandMatrix)
            bandPaint.shader = grad
            bandPaint.alpha = (alphaFade * 215f).toInt().coerceIn(0, 255)
            if (sideways) {
                canvas.drawRect((wavePos - halfBand).coerceAtLeast(0f), 0f, (wavePos + halfBand).coerceAtMost(w), h, bandPaint)
            } else {
                canvas.drawRect(0f, (wavePos - halfBand).coerceAtLeast(0f), w, (wavePos + halfBand).coerceAtMost(h), bandPaint)
            }
        }
    }
}
