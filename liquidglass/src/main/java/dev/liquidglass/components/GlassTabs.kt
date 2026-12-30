package dev.liquidglass.components

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import dev.liquidglass.core.GlassBackdropLayout
import dev.liquidglass.core.GlassChoreographerTicker
import dev.liquidglass.core.GlassConfig
import dev.liquidglass.core.GlassMaterial
import dev.liquidglass.core.GlassOptics
import dev.liquidglass.core.GlassRenderer
import dev.liquidglass.core.GlassSprings
import dev.liquidglass.core.GlassSurface
import dev.liquidglass.core.MutableGlassDrawParams
import dev.liquidglass.core.SpringState
import dev.liquidglass.core.dp
import dev.liquidglass.core.glassHapticTick
import dev.liquidglass.core.glassSp
import dev.liquidglass.core.withAlpha
import kotlin.math.abs

/**
 * `GlassTabs` (Travel) — matches `glass-tabs.tsx` + `glass-lens.tsx`:
 * - Resting state: clean flat highlight pill (`bg-black/[0.075]` / `dark:bg-black/[0.34]` on frosted/hybrid,
 *   `bg-white` / `dark:bg-neutral-700` on liquid) with sharp active text.
 * - Traveling / held / dragged: swells into an overhanging clear refractive glass lens (`+12% W, +35% H`)
 *   that physically bends & magnifies the tab labels underneath with zero unrefracted double-text ghosting.
 */
class GlassTabs @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    var options: List<String> = listOf("Day", "Week", "Month", "Year")
        set(value) {
            field = value.ifEmpty { listOf("Tab") }
            val clamped = selectedIndexField.coerceIn(0, field.lastIndex)
            selectedIndexField = clamped
            posSpring.snap(clamped.toFloat())
            requestLayout()
            invalidate()
        }

    private var selectedIndexField: Int = 0

    var selectedIndex: Int
        get() = selectedIndexField
        set(value) {
            select(value, notify = true)
        }

    private var surfaceOverride: GlassSurface? = null
    var surface: GlassSurface
        get() = surfaceOverride ?: GlassConfig.defaultSurface
        set(value) {
            surfaceOverride = value
            invalidate()
        }

    var onSelectionChanged: ((index: Int, label: String) -> Unit)? = null

    private val renderer = GlassRenderer()
    private val lensDrawParams = MutableGlassDrawParams()
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val pillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        textAlign = Paint.Align.CENTER
        textSize = context.glassSp(13.5f)
    }
    private val trackRect = RectF()
    private val pillRect = RectF()
    // Ping-pong 2-slot scene buffers (API 33+ only) so HWUI RenderThread never stalls mid-frame
    private var sceneBmps: Array<Bitmap>? = null
    private var sceneCanvases: Array<Canvas>? = null
    private var scenePairs: Array<GlassBackdropLayout.BackdropPair>? = null
    private var sceneSlot = 0

    private val posSpring = SpringState(0f, 0f)
    private val liftSpring = SpringState(0f, 0f) // 0 = resting pill, 1 = lifted clear refractive lens
    private var pressed = false
    private var dragging = false
    private var holdOpened = false
    private var downX = 0f
    private var downIdx = 0
    private var dragTarget = 0f
    private var lastHapticIdx = -1

    private val ticker = GlassChoreographerTicker { dt, _ ->
        val rm = GlassConfig.isReducedMotion()
        val targetPos = if (dragging) dragTarget else selectedIndex.toFloat()
        val m1 = posSpring.step(targetPos, if (dragging) GlassSprings.DRAG else GlassSprings.SLIDE, dt, rm)
        val traveling = !dragging && abs(posSpring.x - targetPos) > 0.06f
        val liftGoal = if (dragging || traveling || (pressed && downIdx == selectedIndex)) 1f else 0f
        val m2 = liftSpring.step(liftGoal, GlassSprings.PRESS, dt, rm)
        invalidate()
        m1 || m2 || traveling
    }

    private val holdRunnable = Runnable {
        if (pressed && !dragging) {
            holdOpened = true
            dragging = true
            dragTarget = downIdx.toFloat()
            scheduleTick()
        }
    }

    private val themeListener: () -> Unit = {
        invalidate()
    }

    init {
        isClickable = true
        isFocusable = true
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        GlassConfig.addThemeListener(themeListener)
    }

    override fun onDetachedFromWindow() {
        GlassConfig.removeThemeListener(themeListener)
        removeCallbacks(holdRunnable)
        ticker.stop()
        sceneBmps = null
        sceneCanvases = null
        scenePairs = null
        super.onDetachedFromWindow()
    }

    fun select(index: Int, notify: Boolean = true) {
        val next = index.coerceIn(0, maxOf(0, options.lastIndex))
        val changed = selectedIndexField != next
        selectedIndexField = next
        if (!isAttachedToWindow || GlassConfig.isReducedMotion()) {
            posSpring.snap(next.toFloat())
            liftSpring.snap(0f)
            invalidate()
        } else if (changed) {
            scheduleTick()
        }
        if (changed && notify) {
            onSelectionChanged?.invoke(next, options[next])
        }
    }

    private fun scheduleTick() {
        ticker.start()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val padX = dp(8f)
        val innerW = (width - padX * 2f).coerceAtLeast(1f)
        val segW = innerW / options.size.coerceAtLeast(1)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                pressed = true
                dragging = false
                holdOpened = false
                downX = event.x
                val raw = ((event.x - padX - segW * 0.5f) / segW).coerceIn(0f, options.lastIndex.toFloat())
                downIdx = Math.round(raw).coerceIn(0, options.lastIndex)
                dragTarget = raw
                lastHapticIdx = downIdx
                glassHapticTick()
                if (downIdx != selectedIndex) {
                    postDelayed(holdRunnable, 100L)
                }
                parent?.requestDisallowInterceptTouchEvent(true)
                scheduleTick()
            }
            MotionEvent.ACTION_MOVE -> {
                if (!dragging && abs(event.x - downX) > dp(4f)) {
                    removeCallbacks(holdRunnable)
                    dragging = true
                }
                if (dragging) {
                    val raw = ((event.x - padX - segW * 0.5f) / segW).coerceIn(-0.14f, options.lastIndex + 0.14f)
                    dragTarget = raw
                    val idx = Math.round(raw).coerceIn(0, options.lastIndex)
                    if (idx != lastHapticIdx) {
                        glassHapticTick()
                        lastHapticIdx = idx
                    }
                    scheduleTick()
                }
            }
            MotionEvent.ACTION_UP -> {
                removeCallbacks(holdRunnable)
                val targetIdx = if (dragging || holdOpened) {
                    Math.round(dragTarget).coerceIn(0, options.lastIndex)
                } else {
                    downIdx
                }
                pressed = false
                dragging = false
                holdOpened = false
                selectedIndex = targetIdx
                lastHapticIdx = -1
                parent?.requestDisallowInterceptTouchEvent(false)
                scheduleTick()
            }
            MotionEvent.ACTION_CANCEL -> {
                removeCallbacks(holdRunnable)
                pressed = false
                dragging = false
                holdOpened = false
                lastHapticIdx = -1
                parent?.requestDisallowInterceptTouchEvent(false)
                scheduleTick()
            }
        }
        return true
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        // 42dp track centered inside 62dp view so +35% vertical travel swell never clips!
        val h = dp(62f).toInt()
        val desiredW = maxOf(dp(260f).toInt(), options.size * dp(74f).toInt())
        setMeasuredDimension(
            resolveSize(desiredW, widthMeasureSpec),
            resolveSize(h, heightMeasureSpec)
        )
    }

    override fun onDraw(canvas: Canvas) {
        if (width <= 0 || height <= 0) return
        val p = GlassConfig.palette
        val d = resources.displayMetrics.density
        val padX = dp(8f)
        val trackH = dp(42f)
        val trackTop = (height - trackH) * 0.5f
        val trackBottom = trackTop + trackH
        val innerPad = dp(4f)
        val innerW = width - padX * 2f
        val segW = innerW / options.size.coerceAtLeast(1)
        val lensPos = posSpring.x.coerceIn(-0.16f, options.lastIndex + 0.16f)
        val lift = liftSpring.x
        val pc = lift.coerceIn(0f, 1f)
        val effectiveSurface = surface
        val isLiquid = effectiveSurface == GlassSurface.LIQUID

        val lensCx = padX + segW * (lensPos + 0.5f)
        val lensCy = height * 0.5f
        val baseHw = (segW - innerPad * 2f) * 0.5f
        val baseHh = (trackH - innerPad * 2f) * 0.5f
        // Exact TRAVEL_W = +12%, TRAVEL_H = +35% from `glass-lens.tsx`
        val swellW = 1f + 0.12f * lift.coerceIn(-0.1f, 1.15f)
        val swellH = 1f + 0.35f * lift.coerceIn(-0.1f, 1.15f)
        val vel = abs(posSpring.v).coerceAtMost(3f)
        val stretchX = 1f + vel * 0.035f
        val stretchY = 1f - vel * 0.015f
        val lensHw = baseHw * swellW
        val lensHh = baseHh * swellH

        val lensActive = pc > 0.015f
        val useAgsl = renderer.isUsingAgsl && canvas.isHardwareAccelerated
        val useOffscreen = lensActive && useAgsl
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

        // 1. Track fill + subtle hairline border
        trackRect.set(padX, trackTop, width - padX, trackBottom)
        trackPaint.color = if (isLiquid) {
            if (p.isDark) withAlpha(Color.WHITE, 0.08f) else withAlpha(Color.BLACK, 0.055f)
        } else {
            if (p.isDark) Color.argb(175, 36, 38, 43) else Color.argb(185, 244, 245, 248)
        }
        sc.drawRoundRect(trackRect, trackH * 0.5f, trackH * 0.5f, trackPaint)
        borderPaint.strokeWidth = dp(0.85f)
        borderPaint.color = withAlpha(if (p.isDark) Color.WHITE else Color.BLACK, if (p.isDark) 0.13f else 0.08f)
        sc.drawRoundRect(trackRect, trackH * 0.5f, trackH * 0.5f, borderPaint)

        // 2. Resting highlight pill (`data-glass-highlight`) fades out as clear lens opens (`1 - pc`)
        val pillAlpha = (1f - pc).coerceIn(0f, 1f)
        if (pillAlpha > 0.01f) {
            pillRect.set(lensCx - baseHw, lensCy - baseHh, lensCx + baseHw, lensCy + baseHh)
            if (isLiquid) {
                pillPaint.color = withAlpha(if (p.isDark) LIQUID_DARK_PILL else Color.WHITE, pillAlpha)
            } else {
                pillPaint.color = withAlpha(Color.BLACK, (if (p.isDark) 0.34f else 0.075f) * pillAlpha)
            }
            sc.drawRoundRect(pillRect, baseHh, baseHh, pillPaint)
        }

        // 3. Labels painted into `sc`: muted outside the lens, sharp selected color inside lens bounds!
        val fm = textPaint.fontMetrics
        val baseY = lensCy - (fm.ascent + fm.descent) * 0.5f
        textPaint.color = p.textMuted
        for (i in options.indices) {
            val cx = padX + segW * (i + 0.5f)
            sc.drawText(options[i], cx, baseY, textPaint)
        }
        if (useOffscreen || !lensActive) {
            sc.save()
            sc.clipRect(
                lensCx - lensHw * stretchX,
                lensCy - lensHh * stretchY,
                lensCx + lensHw * stretchX,
                lensCy + lensHh * stretchY
            )
            textPaint.color = p.text
            for (i in options.indices) {
                val cx = padX + segW * (i + 0.5f)
                sc.drawText(options[i], cx, baseY, textPaint)
            }
            sc.restore()
        }

        // 4. When lifted/traveling, blit scene & render the overhanging magnifying refractive lens
        if (lensActive) {
            if (useOffscreen) {
                activeBmp?.let { canvas.drawBitmap(it, 0f, 0f, null) }
            }
            lensDrawParams.viewWidth = width.toFloat()
            lensDrawParams.viewHeight = height.toFloat()
            lensDrawParams.centerX = lensCx
            lensDrawParams.centerY = lensCy
            lensDrawParams.halfW = lensHw
            lensDrawParams.halfH = lensHh
            lensDrawParams.stretchX = stretchX
            lensDrawParams.stretchY = stretchY
            lensDrawParams.cornerRadius = lensHh
            lensDrawParams.density = d
            lensDrawParams.surface = GlassSurface.CLEAR
            lensDrawParams.material = GlassMaterial.CLEAR
            lensDrawParams.tintColor = Color.TRANSPARENT
            lensDrawParams.tintMix = 0f
            lensDrawParams.setOptics(GlassOptics.LENS_CAPSULE)
            lensDrawParams.bevelDp = 12f + 10f * pc
            lensDrawParams.refractionDp = (4f + 18f * pc) * pc
            lensDrawParams.magnification = 0.12f * pc
            lensDrawParams.dispersion = 0.24f * pc
            lensDrawParams.frostAmount = 0f
            lensDrawParams.rimIntensity = 0.85f * pc
            lensDrawParams.palette = p
            lensDrawParams.pointerX = 0f
            lensDrawParams.pointerY = 0f
            lensDrawParams.pointerStrength = pc * 0.10f
            lensDrawParams.pointerRadius = lensHw * 1.4f
            lensDrawParams.lightMix = 0f
            lensDrawParams.shadowOffset = 4f * pc
            lensDrawParams.shadowSoft = 8f * pc
            lensDrawParams.shadowOpacity = (if (p.isDark) 0.16f else 0.08f) * pc
            lensDrawParams.backFallbackColor = if (p.isDark) LENS_FALLBACK_DARK else LENS_FALLBACK_LIGHT
            lensDrawParams.frostCover = 0f
            lensDrawParams.floating = false
            lensDrawParams.squircle = false
            renderer.drawLens(canvas, lensDrawParams, activePair)

            // On API 26-32 fallback, draw crisp magnified active label cleanly above translucent lens
            if (!useOffscreen) {
                canvas.save()
                canvas.clipRect(
                    lensCx - lensHw * stretchX,
                    lensCy - lensHh * stretchY,
                    lensCx + lensHw * stretchX,
                    lensCy + lensHh * stretchY
                )
                val mag = 1f + 0.08f * pc
                canvas.scale(mag, mag, lensCx, lensCy)
                textPaint.color = p.text
                for (i in options.indices) {
                    val cx = padX + segW * (i + 0.5f)
                    canvas.drawText(options[i], cx, baseY, textPaint)
                }
                canvas.restore()
            }
        }
    }

    companion object {
        private const val LIQUID_DARK_PILL = 0xFF3E4047.toInt()
        private const val LENS_FALLBACK_DARK = 0xFF22242A.toInt()
        private const val LENS_FALLBACK_LIGHT = 0xFFF3F4F7.toInt()
    }
}
