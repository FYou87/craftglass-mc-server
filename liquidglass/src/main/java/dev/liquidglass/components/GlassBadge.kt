package dev.liquidglass.components

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.Shader
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.View
import dev.liquidglass.core.GlassBackdropLayout
import dev.liquidglass.core.GlassConfig
import dev.liquidglass.core.GlassMaterial
import dev.liquidglass.core.GlassOptics
import dev.liquidglass.core.GlassRenderer
import dev.liquidglass.core.GlassSurface
import dev.liquidglass.core.MutableGlassDrawParams
import dev.liquidglass.core.dp
import dev.liquidglass.core.glassSp
import dev.liquidglass.core.withAlpha

/**
 * `GlassBadge` (Flow) — matches `glass-badge.tsx`:
 * A compact (`68×24dp` capsule) tinted liquid glass drop (`tintMix = 0.82f`, default `#3291FF`)
 * with crisp white text and a `4×4` square separator dot flowing beneath the glass so the curved
 * rims bend every passing letter, while the blurred backdrop behind the badge shows softly through.
 */
class GlassBadge @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    var text: String = "New"
        set(value) {
            field = value
            cachedWordW = textPaint.measureText(value)
            requestLayout()
            invalidate()
        }

    /** Loops per second at rest (`0.4` in `glass-badge.tsx`), or dp/sec if > 4. */
    var speedDpPerSec: Float = 26f

    private var surfaceOverride: GlassSurface? = null
    var surface: GlassSurface
        get() = surfaceOverride ?: GlassConfig.defaultSurface
        set(value) {
            surfaceOverride = value
            invalidate()
        }

    var tintColor: Int = Color.parseColor("#3291FF")
        set(value) {
            field = value
            invalidate()
        }

    var tintMix: Float = 0.82f
        set(value) {
            field = value
            invalidate()
        }

    var marquee: Boolean = true
        set(value) {
            field = value
            if (value) startLoop() else running = false
        }

    private val renderer = GlassRenderer()
    private val drawParams = MutableGlassDrawParams()
    private val backdropPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val tintFillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        textSize = context.glassSp(11.5f)
    }
    private val fallbackClip = Path()
    private val visRect = Rect()
    private val locTmp = IntArray(2)
    private var cachedWordW: Float = textPaint.measureText(text)

    private var baseBmp: Bitmap? = null
    private var baseCanvas: Canvas? = null
    private var baseW = 0
    private var baseH = 0
    private var baseDark = false
    private var baseTintColor = 0
    private var baseTintMix = -1f
    private var baseGen = Long.MIN_VALUE
    private var baseLocX = Int.MIN_VALUE
    private var baseLocY = Int.MIN_VALUE

    private var flowBitmaps: Array<Bitmap>? = null
    private var flowCanvases: Array<Canvas>? = null
    private var flowPairs: Array<GlassBackdropLayout.BackdropPair>? = null
    private var flowSlot = 0
    private var scrollX = 0f
    private var running = false
    private var lastFrameNs = 0L

    private val themeListener: () -> Unit = {
        invalidate()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        GlassConfig.addThemeListener(themeListener)
        if (marquee && !GlassConfig.isReducedMotion()) startLoop()
    }

    override fun onDetachedFromWindow() {
        GlassConfig.removeThemeListener(themeListener)
        removeCallbacks(tick)
        running = false
        baseBmp = null
        baseCanvas = null
        baseGen = Long.MIN_VALUE
        flowBitmaps = null
        flowCanvases = null
        flowPairs = null
        super.onDetachedFromWindow()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility == VISIBLE && isAttachedToWindow && marquee && !GlassConfig.isReducedMotion()) {
            startLoop()
        }
    }

    private fun startLoop() {
        if (!running && isAttachedToWindow && marquee && !GlassConfig.isReducedMotion()) {
            running = true
            lastFrameNs = 0L
            postOnAnimation(tick)
        }
    }

    private val tick = object : Runnable {
        override fun run() {
            if (!running || !marquee || GlassConfig.isReducedMotion()) {
                running = false
                return
            }
            if (!isShown || !getLocalVisibleRect(visRect)) {
                if (isAttachedToWindow && marquee) {
                    postDelayed(this, 250L)
                } else {
                    running = false
                }
                return
            }
            val now = System.nanoTime()
            val dt = if (lastFrameNs == 0L) 1f / 60f else ((now - lastFrameNs) / 1e9f).coerceIn(0f, 1f / 30f)
            lastFrameNs = now
            scrollX += dp(speedDpPerSec) * dt
            invalidate()
            postOnAnimation(this)
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        // Compact 68x24dp capsule + 5dp shadow inset on each side (78x34dp total box)
        val inset = dp(5f) * 2f
        val minContentW = dp(68f)
        val measuredLabelW = textPaint.measureText(text) + dp(26f)
        val pillW = maxOf(minContentW, measuredLabelW.coerceAtMost(dp(92f)))
        val pillH = dp(24f)
        setMeasuredDimension(
            resolveSize((pillW + inset).toInt(), widthMeasureSpec),
            resolveSize((pillH + inset).toInt(), heightMeasureSpec)
        )
    }

    override fun onDraw(canvas: Canvas) {
        if (width <= 0 || height <= 0) return
        val p = GlassConfig.palette
        val d = resources.displayMetrics.density
        val inset = dp(5f)
        val hw = ((width - inset * 2f) * 0.5f).coerceAtLeast(1f)
        val hh = ((height - inset * 2f) * 0.5f).coerceAtLeast(1f)

        val mix = tintMix.coerceIn(0f, 1f)
        val fg = if (mix >= 0.45f) {
            val lum = (0.299 * Color.red(tintColor) + 0.587 * Color.green(tintColor) + 0.114 * Color.blue(tintColor)) / 255.0
            if (lum > 0.66) DARK_INK else Color.WHITE
        } else {
            p.text
        }
        textPaint.color = fg
        dotPaint.color = withAlpha(fg, 0.88f)
        val fm = textPaint.fontMetrics
        val baseY = height * 0.5f - (fm.ascent + fm.descent) * 0.5f
        val wordW = cachedWordW
        val stepW = (wordW + dp(14f)).coerceAtLeast(dp(24f))
        val dotSz = dp(3.2f)
        val cy = height * 0.5f

        val useAgsl = renderer.isUsingAgsl && canvas.isHardwareAccelerated
        var activeFlowPair: GlassBackdropLayout.BackdropPair? = null

        if (useAgsl) {
            val existing = flowBitmaps
            if (existing == null || existing[0].width != width || existing[0].height != height) {
                val b0 = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                val b1 = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                val s0 = BitmapShader(b0, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
                val s1 = BitmapShader(b1, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
                flowBitmaps = arrayOf(b0, b1)
                flowCanvases = arrayOf(Canvas(b0), Canvas(b1))
                flowPairs = arrayOf(
                    GlassBackdropLayout.BackdropPair(s0, s0, isFullScreen = false),
                    GlassBackdropLayout.BackdropPair(s1, s1, isFullScreen = false)
                )
                flowSlot = 0
            }
            flowSlot = (flowSlot + 1) and 1
            val activeFlowBmp = flowBitmaps?.get(flowSlot) ?: return
            val fc = flowCanvases?.get(flowSlot) ?: return
            activeFlowPair = flowPairs?.get(flowSlot)
            activeFlowBmp.eraseColor(p.surface)

            // 1-2. Cache static blurred backdrop + tint overlay; blit on marquee frames instead of re-rasterizing BitmapShader!
            val pair = GlassBackdropLayout.findNearest(this)?.getBackdropPairFor(this)
            val gen = pair?.generation ?: -1L
            getLocationInWindow(locTmp)
            val lx = locTmp[0]
            val ly = locTmp[1]
            if (baseBmp == null || baseW != width || baseH != height ||
                baseDark != p.isDark || baseTintColor != tintColor ||
                baseTintMix != mix || baseGen != gen ||
                baseLocX != lx || baseLocY != ly
            ) {
                if (baseBmp == null || baseW != width || baseH != height) {
                    val b = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                    baseBmp = b
                    baseCanvas = Canvas(b)
                }
                val bc = baseCanvas ?: return
                baseBmp?.eraseColor(p.surface)
                if (pair != null) {
                    backdropPaint.shader = pair.frost
                    bc.drawRect(0f, 0f, width.toFloat(), height.toFloat(), backdropPaint)
                    backdropPaint.shader = null
                }
                if (mix > 0.01f && tintColor != Color.TRANSPARENT) {
                    tintFillPaint.color = withAlpha(tintColor, mix)
                    bc.drawRect(0f, 0f, width.toFloat(), height.toFloat(), tintFillPaint)
                }
                baseW = width
                baseH = height
                baseDark = p.isDark
                baseTintColor = tintColor
                baseTintMix = mix
                baseGen = gen
                baseLocX = lx
                baseLocY = ly
            }
            baseBmp?.let { fc.drawBitmap(it, 0f, 0f, null) }
            drawMarqueeText(fc, baseY, wordW, stepW, dotSz, cy)
        }

        // 4. Refract through curved clear glass drop (`refract = 22 * OPTICS`, `magnify = 0.10`, `dispersion = 0.12`)
        drawParams.viewWidth = width.toFloat()
        drawParams.viewHeight = height.toFloat()
        drawParams.centerX = width * 0.5f
        drawParams.centerY = cy
        drawParams.halfW = hw
        drawParams.halfH = hh
        drawParams.stretchX = 1f
        drawParams.stretchY = 1f
        drawParams.cornerRadius = hh
        drawParams.density = d
        drawParams.surface = GlassSurface.CLEAR
        drawParams.material = GlassMaterial.CLEAR
        drawParams.tintColor = Color.TRANSPARENT
        drawParams.tintMix = 0f
        drawParams.setOptics(GlassOptics.CLEAR)
        drawParams.bevelDp = 7f
        drawParams.refractionDp = 4.2f
        drawParams.magnification = 0.06f
        drawParams.dispersion = 0.14f
        drawParams.frostAmount = 0f
        drawParams.palette = p
        drawParams.pointerStrength = 0f
        drawParams.lightMix = 0f
        drawParams.shadowOffset = 3f
        drawParams.shadowSoft = 5f
        drawParams.shadowOpacity = if (p.isDark) 0.16f else 0.08f
        drawParams.backFallbackColor = p.surface
        drawParams.frostCover = 0f
        drawParams.floating = false
        drawParams.squircle = false
        renderer.drawLens(canvas, drawParams, activeFlowPair)

        // API 26–32 fallback: clip crisp text directly inside tinted capsule (zero offscreen bitmaps!)
        if (!useAgsl) {
            fallbackClip.reset()
            fallbackClip.addRoundRect(inset, inset, width - inset, height - inset, hh, hh, Path.Direction.CW)
            canvas.save()
            canvas.clipPath(fallbackClip)
            if (mix > 0.01f && tintColor != Color.TRANSPARENT) {
                tintFillPaint.color = withAlpha(tintColor, mix)
                canvas.drawRect(inset, inset, width - inset, height - inset, tintFillPaint)
            }
            drawMarqueeText(canvas, baseY, wordW, stepW, dotSz, cy)
            canvas.restore()
        }
    }

    private fun drawMarqueeText(target: Canvas, baseY: Float, wordW: Float, stepW: Float, dotSz: Float, cy: Float) {
        if (marquee && !GlassConfig.isReducedMotion()) {
            val offset = scrollX % stepW
            var x = -offset - stepW
            val pad = dp(7f)
            while (x < width + stepW) {
                target.drawText(text, x + pad, baseY, textPaint)
                target.drawRect(x - dotSz * 0.5f, cy - dotSz * 0.5f, x + dotSz * 0.5f, cy + dotSz * 0.5f, dotPaint)
                x += stepW
            }
        } else {
            target.drawText(text, (width - wordW) * 0.5f, baseY, textPaint)
        }
    }

    companion object {
        private const val DARK_INK = 0xFF1D1D1F.toInt()
    }
}
