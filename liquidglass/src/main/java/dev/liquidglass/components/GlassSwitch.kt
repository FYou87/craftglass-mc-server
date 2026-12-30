package dev.liquidglass.components

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import dev.liquidglass.core.GlassBackdropLayout
import dev.liquidglass.core.GlassChoreographerTicker
import dev.liquidglass.core.GlassConfig
import dev.liquidglass.core.GlassMaterial
import dev.liquidglass.core.GlassOptics
import dev.liquidglass.core.GlassRenderer
import dev.liquidglass.core.GlassSprings
import dev.liquidglass.core.GlassSurface
import dev.liquidglass.core.MutableGlassDrawParams
import dev.liquidglass.core.SpringParams
import dev.liquidglass.core.SpringState
import dev.liquidglass.core.blendColor
import dev.liquidglass.core.dp
import dev.liquidglass.core.glassHapticTick
import dev.liquidglass.core.withAlpha
import kotlin.math.abs
import kotlin.math.hypot

/**
 * `GlassSwitch` (Flip) — matches `controls/Switch.tsx`:
 * - Clean 137:60 capsule track (`68×30dp`, zero inner glyphs) with a wide 81:51 white pill knob (`40×25.2dp`).
 * - Pressing, dragging, or flicking (`>= 0.11 px/ms` over 80ms) swells the knob (`lensScale = 1.48×`)
 *   into a clear refractive liquid lens while crossing the track, then settles back into a crisp white pill!
 */
class GlassSwitch @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    var checked: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                if (!isAttachedToWindow || GlassConfig.isReducedMotion()) {
                    posSpring.snap(if (value) 1f else 0f)
                    lensSpring.snap(0f)
                    invalidate()
                } else {
                    scheduleTick()
                }
                onCheckedChanged?.invoke(value)
            }
        }

    var activeColor: Int = Color.parseColor("#34C759")
        set(value) {
            field = value
            invalidate()
        }

    var onCheckedChanged: ((Boolean) -> Unit)? = null

    private val renderer = GlassRenderer()
    private val lensDrawParams = MutableGlassDrawParams()
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val pillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val pillBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()
    private val pillGradient = LinearGradient(
        0f, -1f, 0f, 1f,
        Color.WHITE,
        Color.parseColor("#ECEEF2"),
        Shader.TileMode.CLAMP
    )
    private val pillMatrix = Matrix()
    private var sceneBmps: Array<Bitmap>? = null
    private var sceneCanvases: Array<Canvas>? = null
    private var scenePairs: Array<GlassBackdropLayout.BackdropPair>? = null
    private var sceneSlot = 0

    // Exact springs from `Switch.tsx:93-95`: drag (40, 1), settle (15, 1 - 0.30 = 0.70), press (16, 0.60)
    private val settleParams = SpringParams(omega = 15f, zeta = 0.70f)
    private val posSpring = SpringState(0f, 0f)
    private val lensSpring = SpringState(0f, 0f) // 0 resting white pill, 1 clear refractive lens

    private val touchSlop: Float = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private var pressed = false
    private var dragging = false
    private var startPos = 0f
    private var dragPos = 0f
    private var downX = 0f
    private var downY = 0f
    private val touchTrail = ArrayDeque<Pair<Float, Long>>(12)

    private val ticker = GlassChoreographerTicker { dt, _ ->
        val rm = GlassConfig.isReducedMotion()
        val target = if (dragging) dragPos else if (checked) 1f else 0f
        val m1 = posSpring.step(target, if (dragging) GlassSprings.DRAG else settleParams, dt, rm)
        val travelling = !dragging && abs(posSpring.x - target) > 0.08f
        val m2 = lensSpring.step(if (pressed || dragging || travelling) 1f else 0f, GlassSprings.PRESS, dt, rm)
        invalidate()
        m1 || m2 || travelling
    }

    private val themeListener: () -> Unit = {
        invalidate()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        GlassConfig.addThemeListener(themeListener)
    }

    override fun onDetachedFromWindow() {
        GlassConfig.removeThemeListener(themeListener)
        ticker.stop()
        sceneBmps = null
        sceneCanvases = null
        scenePairs = null
        super.onDetachedFromWindow()
    }

    fun setCheckedImmediate(value: Boolean) {
        checked = value
        posSpring.snap(if (value) 1f else 0f)
        lensSpring.snap(0f)
        invalidate()
    }

    private fun scheduleTick() {
        ticker.start()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val trackW = dp(68f)
        val knobW = dp(40f)
        val knobPad = dp(2.4f)
        val travel = (trackW - knobW - knobPad * 2f).coerceAtLeast(1f)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                pressed = true
                dragging = false
                downX = event.x
                downY = event.y
                startPos = if (checked) 1f else 0f
                dragPos = posSpring.x.coerceIn(0f, 1f)
                touchTrail.clear()
                touchTrail.addLast(event.x to event.eventTime)
                // Do NOT disallow parent ScrollView interception on ACTION_DOWN so vertical scrolling stays smooth!
                scheduleTick()
            }
            MotionEvent.ACTION_MOVE -> {
                if (!pressed) return false
                touchTrail.addLast(event.x to event.eventTime)
                while (touchTrail.size > 2 && event.eventTime - touchTrail.first().second > 80L) {
                    touchTrail.removeFirst()
                }
                val dx = event.x - downX
                val dy = event.y - downY
                if (!dragging) {
                    val absDx = abs(dx)
                    val absDy = abs(dy)
                    if (absDy > touchSlop && absDy > absDx) {
                        // Vertical scroll intent: yield cleanly to parent without toggling!
                        pressed = false
                        dragging = false
                        parent?.requestDisallowInterceptTouchEvent(false)
                        scheduleTick()
                        return false
                    }
                    if (absDx > touchSlop && absDx >= absDy * 1.15f) {
                        dragging = true
                        parent?.requestDisallowInterceptTouchEvent(true)
                    }
                }
                if (dragging) {
                    dragPos = (startPos + dx / travel).coerceIn(0f, 1f)
                    scheduleTick()
                }
            }
            MotionEvent.ACTION_UP -> {
                if (!pressed) return false
                var speedPxMs = 0f
                if (touchTrail.size >= 2) {
                    val first = touchTrail.first()
                    val last = touchTrail.last()
                    val span = last.second - first.second
                    if (span in 1L..160L) {
                        speedPxMs = (last.first - first.first) / span.toFloat()
                    }
                }
                val wasDragging = dragging
                val moveDist = hypot((event.x - downX).toDouble(), (event.y - downY).toDouble())
                pressed = false
                dragging = false
                parent?.requestDisallowInterceptTouchEvent(false)
                // Exact flick rule from `Switch.tsx:149` (`FLICK.speed = 0.11` px/ms); ignore stray drags
                if (wasDragging || moveDist <= touchSlop) {
                    val next = when {
                        !wasDragging -> !checked
                        abs(speedPxMs) >= 0.11f * resources.displayMetrics.density -> speedPxMs > 0f
                        else -> dragPos > 0.5f
                    }
                    checked = next
                    glassHapticTick()
                }
                scheduleTick()
            }
            MotionEvent.ACTION_CANCEL -> {
                pressed = false
                dragging = false
                parent?.requestDisallowInterceptTouchEvent(false)
                scheduleTick()
            }
        }
        return true
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        // 68x30dp track centered inside 88x50dp view so 1.48x lens swell never clips!
        val w = dp(88f).toInt()
        val h = dp(50f).toInt()
        setMeasuredDimension(resolveSize(w, widthMeasureSpec), resolveSize(h, heightMeasureSpec))
    }

    override fun onDraw(canvas: Canvas) {
        if (width <= 0 || height <= 0) return
        val d = resources.displayMetrics.density
        val p = GlassConfig.palette
        val trackW = dp(68f)
        val trackH = dp(30f)
        val trackLeft = (width - trackW) * 0.5f
        val cy = height * 0.5f
        val t = posSpring.x.coerceIn(-0.08f, 1.08f)
        val tc = t.coerceIn(0f, 1f)
        val lens = lensSpring.x.coerceIn(-0.10f, 1.18f)
        val pc = lens.coerceIn(0f, 1f)

        val lensActive = pc > 0.01f
        val useOffscreen = lensActive && renderer.isUsingAgsl && canvas.isHardwareAccelerated
        val sc: Canvas
        var activeBmp: Bitmap? = null
        var activePair: GlassBackdropLayout.BackdropPair? = null
        if (useOffscreen) {
            val existing = sceneBmps
            if (existing == null || existing[0].width != width || existing[0].height != height) {
                val b0 = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                val b1 = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                val s0 = BitmapShader(b0, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
                val s1 = BitmapShader(b1, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
                sceneBmps = arrayOf(b0, b1)
                sceneCanvases = arrayOf(Canvas(b0), Canvas(b1))
                scenePairs = arrayOf(
                    GlassBackdropLayout.BackdropPair(s0, s0, isFullScreen = false),
                    GlassBackdropLayout.BackdropPair(s1, s1, isFullScreen = false)
                )
                sceneSlot = 0
            }
            sceneSlot = (sceneSlot + 1) and 1
            activeBmp = sceneBmps?.get(sceneSlot)
            activePair = scenePairs?.get(sceneSlot)
            sc = sceneCanvases?.get(sceneSlot) ?: return
            activeBmp?.eraseColor(Color.TRANSPARENT)
        } else {
            sc = canvas
        }

        // Clean capsule track (`Switch.tsx:99-107`: zero inner glyphs!)
        trackPaint.color = blendColor(p.track, activeColor, tc)
        rect.set(trackLeft, cy - trackH * 0.5f, trackLeft + trackW, cy + trackH * 0.5f)
        sc.drawRoundRect(rect, trackH * 0.5f, trackH * 0.5f, trackPaint)

        // Wide pill knob (`KNOB = 81:51` -> `40x25.2dp` at rest, swelling `1.48x` when pressed/crossing)
        val knobPad = dp(2.4f)
        val restHw = dp(20f)
        val restHh = dp(12.6f)
        val lensScale = 1.48f
        val knobHw = restHw * (1f + (lensScale - 1f) * lens)
        val knobHh = restHh * (1f + (lensScale - 1f) * lens)
        val travel = (trackW - knobPad * 2f - restHw * 2f).coerceAtLeast(1f)
        val knobCx = trackLeft + knobPad + restHw + travel * t

        if (lensActive) {
            if (useOffscreen) {
                activeBmp?.let { canvas.drawBitmap(it, 0f, 0f, null) }
            }
            lensDrawParams.viewWidth = width.toFloat()
            lensDrawParams.viewHeight = height.toFloat()
            lensDrawParams.centerX = knobCx
            lensDrawParams.centerY = cy
            lensDrawParams.halfW = knobHw
            lensDrawParams.halfH = knobHh
            lensDrawParams.stretchX = 1f
            lensDrawParams.stretchY = 1f
            lensDrawParams.cornerRadius = knobHh
            lensDrawParams.density = d
            lensDrawParams.surface = GlassSurface.CLEAR
            lensDrawParams.material = GlassMaterial.CLEAR
            lensDrawParams.tintColor = Color.TRANSPARENT
            lensDrawParams.tintMix = 0f
            lensDrawParams.setOptics(GlassOptics.LENS_CAPSULE)
            lensDrawParams.bevelDp = 11f + 6f * pc
            lensDrawParams.refractionDp = (6f + 16f * pc) * pc
            lensDrawParams.magnification = 0.05f * pc
            lensDrawParams.dispersion = 0.24f * pc
            lensDrawParams.frostAmount = 0f
            lensDrawParams.palette = p
            lensDrawParams.pointerStrength = 0f
            lensDrawParams.lightMix = 0f
            lensDrawParams.shadowOffset = 3.5f * pc
            lensDrawParams.shadowSoft = 7f
            lensDrawParams.shadowOpacity = (if (p.isDark) 0.20f else 0.11f) * pc
            lensDrawParams.backFallbackColor = if (p.isDark) LENS_FALLBACK_DARK else LENS_FALLBACK_LIGHT
            lensDrawParams.frostCover = 0f
            lensDrawParams.floating = false
            lensDrawParams.squircle = false
            renderer.drawLens(canvas, lensDrawParams, activePair)
        }

        // Resting creamy white pill (`frostCenter=#FFFFFF`, `frostEdge=#E9EBEF` in both themes)
        val frostCover = (1f - pc) * (1f - pc * 0.72f)
        if (frostCover > 0.01f) {
            val a = frostCover.coerceIn(0f, 1f)
            rect.set(knobCx - knobHw, cy - knobHh, knobCx + knobHw, cy + knobHh)
            shadowPaint.color = withAlpha(Color.BLACK, (if (p.isDark) 0.24f else 0.11f) * a)
            canvas.drawRoundRect(
                rect.left + dp(0.5f),
                rect.top + dp(1.8f),
                rect.right - dp(0.5f),
                rect.bottom + dp(2.2f),
                knobHh,
                knobHh,
                shadowPaint
            )

            pillMatrix.setScale(1f, knobHh.coerceAtLeast(1f))
            pillMatrix.postTranslate(0f, cy)
            pillGradient.setLocalMatrix(pillMatrix)
            pillPaint.shader = pillGradient
            pillPaint.alpha = (a * 255f).toInt()
            canvas.drawRoundRect(rect, knobHh, knobHh, pillPaint)
            pillPaint.shader = null
            pillPaint.alpha = 255

            pillBorderPaint.strokeWidth = dp(0.8f)
            pillBorderPaint.color = withAlpha(Color.BLACK, 0.08f * a)
            canvas.drawRoundRect(rect, knobHh, knobHh, pillBorderPaint)
        }
    }

    companion object {
        private const val LENS_FALLBACK_DARK = 0xFF23252A.toInt()
        private const val LENS_FALLBACK_LIGHT = 0xFFF5F6F9.toInt()
    }
}
