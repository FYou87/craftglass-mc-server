package dev.liquidglass.core

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.util.AttributeSet
import android.view.MotionEvent
import android.widget.FrameLayout
import kotlin.math.hypot

/**
 * Base glass container view (analogous to `GlassLayer` in Liquid Glass UI).
 * Draws the refractive / frosted glass slab behind its children, tracks touch springs
 * and pinned pointer light, preserves explicit per-view surfaces across attach/theme switches,
 * and stops animating completely when settled.
 */
open class GlassSurfaceView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : FrameLayout(context, attrs, defStyleAttr) {

    private var explicitSurface: GlassSurface? = null

    var glassSurface: GlassSurface
        get() = explicitSurface ?: GlassConfig.defaultSurface
        set(value) {
            explicitSurface = value
            optics = GlassOptics.forSurface(value)
            invalidate()
        }

    /** Clears an explicit surface override so this view follows [GlassConfig.defaultSurface]. */
    fun clearExplicitSurface() {
        explicitSurface = null
        optics = GlassOptics.forSurface(glassSurface)
        invalidate()
    }

    var glassMaterial: GlassMaterial = GlassMaterial.CLEAR
        set(value) {
            field = value
            invalidate()
        }

    var glassTintColor: Int = Color.TRANSPARENT
        set(value) {
            field = value
            invalidate()
        }

    var glassTintMix: Float = 0f
        set(value) {
            field = value
            invalidate()
        }

    var cornerRadiusDp: Float = 24f
        set(value) {
            field = value
            invalidate()
        }

    var optics: GlassOptics = GlassOptics.forSurface(glassSurface)
        set(value) {
            field = value
            invalidate()
        }

    var interactive: Boolean = false
    var liveBackdrop: Boolean = false

    var shadowOffsetDp: Float = 8f
        set(value) { field = value; invalidate() }

    var shadowSoftDp: Float = 12f
        set(value) { field = value; invalidate() }

    var shadowOpacity: Float = 0.06f
        set(value) { field = value; invalidate() }

    var shadowInsetDp: Float = 6f
        set(value) { field = value; invalidate() }

    var squircleCorners: Boolean = true
        set(value) { field = value; invalidate() }

    protected val renderer = GlassRenderer()
    private val drawParams = MutableGlassDrawParams()
    private val pressSpring = SpringState(0f, 0f)
    private val lightSpring = SpringState(0f, 0f)
    private var pressTarget = 0f
    private var lightTarget = 0f
    // Pinned press origin for radial LIGHT (`engine.ts:552` — stays where press landed)
    private var pressOriginX = 0f
    private var pressOriginY = 0f
    // Live pointer position for directional rim highlight lean (`uLightDir`)
    private var pointerX = 0f
    private var pointerY = 0f

    private val ticker = GlassChoreographerTicker { dt, _ ->
        val rm = GlassConfig.isReducedMotion()
        val movingA = pressSpring.step(pressTarget, GlassSprings.PRESS, dt, rm)
        val movingB = lightSpring.step(
            lightTarget,
            if (lightTarget > 0.001f) GlassSprings.LIGHT_RISE else GlassSprings.LIGHT_FADE,
            dt,
            rm
        )
        invalidate()
        movingA || movingB
    }

    private val themeListener: () -> Unit = {
        if (explicitSurface == null) {
            optics = GlassOptics.forSurface(glassSurface)
        }
        invalidate()
    }

    init {
        setWillNotDraw(false)
        clipChildren = false
        clipToPadding = false
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        GlassConfig.addThemeListener(themeListener)
        if (explicitSurface == null) {
            optics = GlassOptics.forSurface(glassSurface)
        }
    }

    override fun onDetachedFromWindow() {
        GlassConfig.removeThemeListener(themeListener)
        ticker.stop()
        super.onDetachedFromWindow()
    }

    protected fun scheduleTick() {
        ticker.start()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!interactive || !isEnabled) return super.onTouchEvent(event)
        val cx = width * 0.5f
        val cy = height * 0.5f
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val lx = event.x - cx
                val ly = event.y - cy
                pressOriginX = lx
                pressOriginY = ly
                pointerX = lx
                pointerY = ly
                pressTarget = 1f
                lightTarget = if (GlassConfig.palette.isDark) GlassLightSpec.STRENGTH_DARK else GlassLightSpec.STRENGTH_LIGHT
                scheduleTick()
                glassHapticClick()
            }
            MotionEvent.ACTION_MOVE -> {
                pointerX = event.x - cx
                pointerY = event.y - cy
                invalidate()
            }
            MotionEvent.ACTION_UP -> {
                pressTarget = 0f
                lightTarget = 0f
                scheduleTick()
                if (event.x >= 0f && event.x <= width && event.y >= 0f && event.y <= height) {
                    performClick()
                }
            }
            MotionEvent.ACTION_CANCEL -> {
                pressTarget = 0f
                lightTarget = 0f
                scheduleTick()
            }
        }
        return true
    }

    override fun performClick(): Boolean {
        return super.performClick()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val d = resources.displayMetrics.density
        val pad = dp(shadowInsetDp)
        val halfW = (w * 0.5f - pad).coerceAtLeast(1f)
        val halfH = (h * 0.5f - pad).coerceAtLeast(1f)
        val scale = 1f + pressSpring.x * 0.045f
        val lightLen = hypot(pointerX.toDouble(), pointerY.toDouble()).toFloat()
        val ldX = if (lightSpring.x > 0.01f && lightLen > 4f) pointerX / lightLen else 0.55f
        val ldY = if (lightSpring.x > 0.01f && lightLen > 4f) pointerY / lightLen else -0.83f
        val pair = if (renderer.isUsingAgsl && canvas.isHardwareAccelerated) {
            GlassBackdropLayout.findNearest(this)?.getBackdropPairFor(this, forceRefresh = liveBackdrop)
        } else {
            null
        }
        val maxSide = maxOf(halfW, halfH) * 2f
        val radiusPx = (maxSide * GlassLightSpec.SIZE_RATIO).coerceIn(GlassLightSpec.SIZE_MIN_DP * d, GlassLightSpec.SIZE_MAX_DP * d)
        val p = GlassConfig.palette
        val effectiveShadowOp = if (shadowOpacity <= 0f) {
            0f
        } else if (p.isDark) {
            (shadowOpacity * 2.2f).coerceAtMost(0.24f)
        } else {
            shadowOpacity
        }

        drawParams.viewWidth = w
        drawParams.viewHeight = h
        drawParams.centerX = w * 0.5f
        drawParams.centerY = h * 0.5f
        drawParams.halfW = halfW
        drawParams.halfH = halfH
        drawParams.stretchX = scale
        drawParams.stretchY = scale
        drawParams.cornerRadius = cornerRadiusDp * d
        drawParams.density = d
        drawParams.surface = glassSurface
        drawParams.material = glassMaterial
        drawParams.tintColor = glassTintColor
        drawParams.tintMix = glassTintMix
        drawParams.setOptics(optics)
        drawParams.palette = p
        drawParams.lightDirX = ldX
        drawParams.lightDirY = ldY
        drawParams.lightMix = if (lightSpring.x > 0.01f) 0.72f else 0.0f
        drawParams.pointerX = pressOriginX
        drawParams.pointerY = pressOriginY
        drawParams.pointerRadius = radiusPx
        drawParams.pointerStrength = lightSpring.x.coerceIn(0f, 1f)
        drawParams.shadowOffset = shadowOffsetDp
        drawParams.shadowSoft = shadowSoftDp
        drawParams.shadowOpacity = effectiveShadowOp
        drawParams.backFallbackColor = null
        drawParams.frostCover = 0f
        drawParams.floating = false
        drawParams.squircle = squircleCorners

        renderer.drawLens(canvas, drawParams, pair)
    }

    /** Ensure glass background updates cleanly if parent scrolls (`liveBackdrop = true`). */
    fun refreshBackdrop() {
        GlassBackdropLayout.findNearest(this)?.markBackdropDirty()
        invalidate()
    }

    protected fun currentPressAmount(): Float = pressSpring.x
}
