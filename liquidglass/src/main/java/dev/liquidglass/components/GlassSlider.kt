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
import dev.liquidglass.core.dp
import dev.liquidglass.core.glassHapticTick
import dev.liquidglass.core.withAlpha
import kotlin.math.abs
import kotlin.math.hypot

/**
 * `GlassSlider` (Slide) — matches `controls/RangeSlider.tsx` + `controls/glass/physics.ts`:
 * - Resting state (`open = 0`): solid creamy white pill (`49.5×25.5dp` on a clean `12dp` track,
 *   zero track dots, `#FFFFFF`→`#E9EBEF` in both light & dark themes).
 * - Held / dragged (`open -> 1` on `PRESS: ω=16, ζ=0.6`): opens into a wide clear refractive lens
 *   (`88×43dp`) with `PRESS_LEAD` offset and velocity-driven squash & stretch, physically bending
 *   the accent/track boundary underneath!
 */
class GlassSlider @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    var value: Float = 0.4f
        set(v) {
            val next = v.coerceIn(0f, 1f)
            if (field != next) {
                field = next
                if (!isAttachedToWindow || GlassConfig.isReducedMotion()) {
                    valSpring.snap(next)
                    invalidate()
                } else {
                    scheduleTick()
                }
                onValueChanged?.invoke(next)
            }
        }

    var accentColor: Int = Color.parseColor("#3291FF")
        set(value) {
            field = value
            invalidate()
        }

    var onValueChanged: ((Float) -> Unit)? = null

    private val renderer = GlassRenderer()
    private val lensDrawParams = MutableGlassDrawParams()
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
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

    private val scrubParams = SpringParams(omega = 30f, zeta = 1.0f)
    private val valSpring = SpringState(0.4f, 0f)
    private val openSpring = SpringState(0f, 0f) // 0 resting white pill, 1 wide clear refractive lens
    private var smoothStretch = 0f

    private val touchSlop: Float = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private var pressed = false
    private var pendingTouch = false
    private var isDragging = false
    private var hitThumbOnDown = false
    private var downX = 0f
    private var downY = 0f
    private var downTime = 0L
    private var dragStartX = 0f
    private var dragStartVal = 0.4f
    private var lastStepBucket = -1

    private val ticker = GlassChoreographerTicker { dt, _ ->
        val rm = GlassConfig.isReducedMotion()
        val m1 = valSpring.step(value, scrubParams, dt, rm)
        val m2 = openSpring.step(if (pressed) 1f else 0f, GlassSprings.PRESS, dt, rm)

        // Smoothed velocity squash & stretch (`RangeSlider.tsx:124-126`)
        val targetStretch = (valSpring.v * 0.045f).coerceIn(-0.07f, 0.07f)
        smoothStretch += (targetStretch - smoothStretch) * (dt * 18f).coerceIn(0f, 1f)
        if (abs(smoothStretch) < 1e-4f && !m1) smoothStretch = 0f

        invalidate()
        m1 || m2 || abs(smoothStretch) > 1e-4f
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

    private fun scheduleTick() {
        ticker.start()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val padH = dp(26f)
        val trackW = (width - padH * 2f).coerceAtLeast(1f)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val curKnobX = padH + trackW * valSpring.x.coerceIn(0f, 1f)
                downX = event.x
                downY = event.y
                downTime = event.eventTime
                hitThumbOnDown = abs(event.x - curKnobX) <= dp(34f)
                pendingTouch = true
                isDragging = false
                pressed = false
                // Do NOT call requestDisallowInterceptTouchEvent(true) and do NOT jump value yet:
                // allow parent ScrollView / RecyclerView to intercept vertical scroll gestures cleanly!
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (!pendingTouch && !isDragging) return false
                val dx = event.x - downX
                val dy = event.y - downY
                if (!isDragging) {
                    val absDx = abs(dx)
                    val absDy = abs(dy)
                    if (absDy > touchSlop && absDy > absDx) {
                        // Vertical scroll intent: yield immediately to parent without changing value!
                        pendingTouch = false
                        pressed = false
                        parent?.requestDisallowInterceptTouchEvent(false)
                        return false
                    }
                    if (absDx > touchSlop && absDx >= absDy * 1.15f) {
                        // Intentional horizontal scrub: lock parent scroll and engage liquid lens!
                        isDragging = true
                        pendingTouch = false
                        pressed = true
                        parent?.requestDisallowInterceptTouchEvent(true)
                        dragStartX = downX
                        dragStartVal = if (hitThumbOnDown) {
                            value
                        } else {
                            ((downX - padH) / trackW).coerceIn(0f, 1f)
                        }
                        val next = (dragStartVal + dx / trackW).coerceIn(0f, 1f)
                        value = next
                        lastStepBucket = (next * 20).toInt()
                        glassHapticTick()
                        scheduleTick()
                        return true
                    }
                    return true
                }
                val next = (dragStartVal + (event.x - dragStartX) / trackW).coerceIn(0f, 1f)
                value = next
                val bucket = (next * 20).toInt()
                if (bucket != lastStepBucket) {
                    glassHapticTick()
                    lastStepBucket = bucket
                }
                scheduleTick()
                return true
            }
            MotionEvent.ACTION_UP -> {
                val dx = event.x - downX
                val dy = event.y - downY
                val wasStationaryTap = pendingTouch && !isDragging &&
                    hypot(dx.toDouble(), dy.toDouble()) <= touchSlop &&
                    (event.eventTime - downTime) < 350L
                pendingTouch = false
                isDragging = false
                pressed = false
                lastStepBucket = -1
                parent?.requestDisallowInterceptTouchEvent(false)
                if (wasStationaryTap) {
                    val jumped = ((event.x - padH) / trackW).coerceIn(0f, 1f)
                    value = jumped
                    glassHapticTick()
                }
                scheduleTick()
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                pendingTouch = false
                isDragging = false
                pressed = false
                lastStepBucket = -1
                parent?.requestDisallowInterceptTouchEvent(false)
                scheduleTick()
                return true
            }
        }
        return true
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = dp(280f).toInt()
        val h = dp(58f).toInt()
        setMeasuredDimension(
            resolveSize(w, widthMeasureSpec),
            resolveSize(h, heightMeasureSpec)
        )
    }

    override fun onDraw(canvas: Canvas) {
        if (width <= 0 || height <= 0) return
        val d = resources.displayMetrics.density
        val p = GlassConfig.palette
        val padH = dp(26f)
        val trackW = (width - padH * 2f).coerceAtLeast(1f)
        val cy = height * 0.5f
        val cur = valSpring.x.coerceIn(0f, 1f)
        val open = openSpring.x.coerceIn(-0.12f, 1.15f)
        val pc = open.coerceIn(0f, 1f)
        val trackH = dp(11f) // Matches `RangeSlider.tsx` `md` (12px) clean capsule track

        // Design units (`RangeSlider.tsx:52-55`): REST = 49.5x25.5dp, LENS = 88x43dp, PRESS_LEAD = 7.5dp
        val restHw = dp(23.5f)
        val restHh = dp(12.5f)
        val heldHw = dp(43f)
        val heldHh = dp(21f)
        val thumbHw = restHw + (heldHw - restHw) * open
        val thumbHh = restHh + (heldHh - restHh) * open

        val inset = thumbHw * (1f - 0.44f * pc)
        val rawX = padH + trackW * cur - dp(7.5f) * pc
        val knobX = rawX.coerceIn((padH * 0.35f + inset).coerceAtMost(width * 0.5f), (width - padH * 0.35f - inset).coerceAtLeast(width * 0.5f))
        val fillEnd = (padH + trackW * cur).coerceIn(padH + trackH, width - padH)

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

        // 1. Clean inactive track (`tokens.track`: `#C6C5C9` light / `#34353B` dark — zero dots!)
        rect.set(padH, cy - trackH * 0.5f, width - padH, cy + trackH * 0.5f)
        trackPaint.color = p.track
        sc.drawRoundRect(rect, trackH * 0.5f, trackH * 0.5f, trackPaint)

        // 2. Active accent track
        if (cur > 0.004f) {
            rect.set(padH, cy - trackH * 0.5f, fillEnd, cy + trackH * 0.5f)
            fillPaint.color = accentColor
            sc.drawRoundRect(rect, trackH * 0.5f, trackH * 0.5f, fillPaint)
        }

        val stretchX = 1f + abs(smoothStretch)
        val stretchY = 1f - abs(smoothStretch) * 0.45f
        val effHw = thumbHw * stretchX
        val effHh = thumbHh * stretchY

        // 3. When pressed/opening (`lensActive`), blit scene & render the wide clear refractive AGSL lens!
        if (lensActive) {
            if (useOffscreen) {
                activeBmp?.let { canvas.drawBitmap(it, 0f, 0f, null) }
            }
            lensDrawParams.viewWidth = width.toFloat()
            lensDrawParams.viewHeight = height.toFloat()
            lensDrawParams.centerX = knobX
            lensDrawParams.centerY = cy
            lensDrawParams.halfW = thumbHw
            lensDrawParams.halfH = thumbHh
            lensDrawParams.stretchX = stretchX
            lensDrawParams.stretchY = stretchY
            lensDrawParams.cornerRadius = thumbHh
            lensDrawParams.density = d
            lensDrawParams.surface = GlassSurface.CLEAR
            lensDrawParams.material = GlassMaterial.CLEAR
            lensDrawParams.tintColor = Color.TRANSPARENT
            lensDrawParams.tintMix = 0f
            lensDrawParams.setOptics(GlassOptics.LENS_CAPSULE)
            lensDrawParams.bevelDp = 11f + 10f * pc
            lensDrawParams.refractionDp = (6f + 22f * pc) * pc
            lensDrawParams.magnification = 0.03f * pc
            lensDrawParams.dispersion = 0.24f * pc
            lensDrawParams.frostAmount = 0f
            lensDrawParams.palette = p
            lensDrawParams.pointerStrength = 0f
            lensDrawParams.lightMix = 0f
            lensDrawParams.shadowOffset = (3f + 4f * pc) * pc
            lensDrawParams.shadowSoft = 6f + 8f * pc
            lensDrawParams.shadowOpacity = (if (p.isDark) 0.20f else 0.12f) * pc
            lensDrawParams.backFallbackColor = if (p.isDark) LENS_FALLBACK_DARK else LENS_FALLBACK_LIGHT
            lensDrawParams.frostCover = 0f
            lensDrawParams.floating = false
            lensDrawParams.squircle = false
            renderer.drawLens(canvas, lensDrawParams, activePair)
        }

        // 4. Resting creamy white pill (`frostCenter=#FFFFFF`, `frostEdge=#E9EBEF` in both themes!)
        // Cross-fades smoothly out as `pc` approaches 1 (`RangeSlider.tsx:144-147`, `physics.ts:135`).
        val frostCover = (1f - pc) * (1f - pc * 0.75f)
        if (frostCover > 0.01f) {
            val a = frostCover.coerceIn(0f, 1f)
            rect.set(knobX - effHw, cy - effHh, knobX + effHw, cy + effHh)

            // Soft elevation shadow beneath the white resting pill
            shadowPaint.color = withAlpha(Color.BLACK, (if (p.isDark) 0.26f else 0.11f) * a)
            canvas.drawRoundRect(
                rect.left + dp(0.5f),
                rect.top + dp(2.2f),
                rect.right - dp(0.5f),
                rect.bottom + dp(2.6f),
                effHh,
                effHh,
                shadowPaint
            )

            pillMatrix.setScale(1f, effHh.coerceAtLeast(1f))
            pillMatrix.postTranslate(0f, cy)
            pillGradient.setLocalMatrix(pillMatrix)
            pillPaint.shader = pillGradient
            pillPaint.alpha = (a * 255f).toInt()
            canvas.drawRoundRect(rect, effHh, effHh, pillPaint)
            pillPaint.shader = null
            pillPaint.alpha = 255

            pillBorderPaint.strokeWidth = dp(0.85f)
            pillBorderPaint.color = withAlpha(Color.BLACK, 0.09f * a)
            canvas.drawRoundRect(rect, effHh, effHh, pillBorderPaint)
        }
    }

    companion object {
        private const val LENS_FALLBACK_DARK = 0xFF23252A.toInt()
        private const val LENS_FALLBACK_LIGHT = 0xFFF5F6F9.toInt()
    }
}
