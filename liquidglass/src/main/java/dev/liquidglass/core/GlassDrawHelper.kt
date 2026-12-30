package dev.liquidglass.core

import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.os.Build
import kotlin.math.abs
import kotlin.math.hypot

data class GlassDrawParams(
    val viewWidth: Float,
    val viewHeight: Float,
    val centerX: Float,
    val centerY: Float,
    val halfW: Float,
    val halfH: Float,
    val stretchX: Float = 1f,
    val stretchY: Float = 1f,
    val cornerRadius: Float,
    val density: Float,
    val surface: GlassSurface = GlassConfig.defaultSurface,
    val material: GlassMaterial = GlassMaterial.CLEAR,
    val tintColor: Int = Color.TRANSPARENT,
    val tintMix: Float = 0f,
    val optics: GlassOptics = GlassOptics.forSurface(surface),
    val palette: GlassPalette = GlassConfig.palette,
    val lightDirX: Float = 0.55f,
    val lightDirY: Float = -0.83f,
    val lightMix: Float = 0.0f,
    val pointerX: Float = 0f,
    val pointerY: Float = 0f,
    val pointerRadius: Float = 120f,
    val pointerStrength: Float = 0f,
    val shadowOffset: Float = 7f,
    val shadowSoft: Float = 2.2f,
    val shadowOpacity: Float = 0.012f,
    val backFallbackColor: Int? = null,
    val frostCover: Float = 0f,
    val frostCenterColor: Int? = null,
    val frostEdgeColor: Int? = null,
    val useControlSurface: Boolean = false,
    val floating: Boolean = false,
    val squircle: Boolean = false
)

/**
 * Reusable mutable parameter holder eliminating per-frame [GlassDrawParams] and [GlassOptics]
 * allocations inside hot `onDraw()` animation loops (`GlassTabBar`, `GlassButton`, `GlassSurfaceView`).
 */
class MutableGlassDrawParams {
    var viewWidth: Float = 0f
    var viewHeight: Float = 0f
    var centerX: Float = 0f
    var centerY: Float = 0f
    var halfW: Float = 0f
    var halfH: Float = 0f
    var stretchX: Float = 1f
    var stretchY: Float = 1f
    var cornerRadius: Float = 0f
    var density: Float = 1f
    var surface: GlassSurface = GlassConfig.defaultSurface
    var material: GlassMaterial = GlassMaterial.CLEAR
    var tintColor: Int = Color.TRANSPARENT
    var tintMix: Float = 0f
    var bevelDp: Float = 16f
    var refractionDp: Float = 14f
    var magnification: Float = 0.08f
    var dispersion: Float = 0.22f
    var frostAmount: Float = 0.25f
    var rimIntensity: Float = 0.55f
    var innerShade: Float = 0.10f
    var topReflection: Float = 0.30f
    var caustic: Float = 0.08f
    var palette: GlassPalette = GlassConfig.palette
    var lightDirX: Float = 0.55f
    var lightDirY: Float = -0.83f
    var lightMix: Float = 0f
    var pointerX: Float = 0f
    var pointerY: Float = 0f
    var pointerRadius: Float = 120f
    var pointerStrength: Float = 0f
    var shadowOffset: Float = 7f
    var shadowSoft: Float = 2.2f
    var shadowOpacity: Float = 0.012f
    var backFallbackColor: Int? = null
    var frostCover: Float = 0f
    var frostCenterColor: Int? = null
    var frostEdgeColor: Int? = null
    var useControlSurface: Boolean = false
    var floating: Boolean = false
    var squircle: Boolean = false

    fun setOptics(o: GlassOptics) {
        bevelDp = o.bevelDp
        refractionDp = o.refractionDp
        magnification = o.magnification
        dispersion = o.dispersion
        frostAmount = o.frostAmount
        rimIntensity = o.rimIntensity
        innerShade = o.innerShade
        topReflection = o.topReflection
        caustic = o.caustic
    }

    fun copyFrom(src: GlassDrawParams) {
        viewWidth = src.viewWidth
        viewHeight = src.viewHeight
        centerX = src.centerX
        centerY = src.centerY
        halfW = src.halfW
        halfH = src.halfH
        stretchX = src.stretchX
        stretchY = src.stretchY
        cornerRadius = src.cornerRadius
        density = src.density
        surface = src.surface
        material = src.material
        tintColor = src.tintColor
        tintMix = src.tintMix
        setOptics(src.optics)
        palette = src.palette
        lightDirX = src.lightDirX
        lightDirY = src.lightDirY
        lightMix = src.lightMix
        pointerX = src.pointerX
        pointerY = src.pointerY
        pointerRadius = src.pointerRadius
        pointerStrength = src.pointerStrength
        shadowOffset = src.shadowOffset
        shadowSoft = src.shadowSoft
        shadowOpacity = src.shadowOpacity
        backFallbackColor = src.backFallbackColor
        frostCover = src.frostCover
        frostCenterColor = src.frostCenterColor
        frostEdgeColor = src.frostEdgeColor
        useControlSurface = src.useControlSurface
        floating = src.floating
        squircle = src.squircle
    }
}

private const val INV_255 = 1f / 255f
private val FALLBACK_DARK_BASE = Color.rgb(34, 36, 42)
private val FALLBACK_FILL_STOPS = floatArrayOf(0f, 1f)
private val FALLBACK_RIM_STOPS = floatArrayOf(0f, 0.48f, 1f)

class GlassRenderer {
    private val shaderPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val fallbackPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()
    private val fallbackRect = RectF()
    private val shadowRect = RectF()
    private val scratchParams = MutableGlassDrawParams()

    // Cached single-texture BackdropPair so self-contained controls never allocate per frame
    private var cachedSingleShader: BitmapShader? = null
    private var cachedSinglePair: GlassBackdropLayout.BackdropPair? = null

    // Zero-allocation unit-space gradient caches for API 26-32 fallback & software captures
    private var cachedFillGrad: LinearGradient? = null
    private var cachedFillKeyColor: Int = 0
    private var cachedFillKeyDark: Boolean = false
    private val fillGradMatrix = Matrix()

    private var cachedRimGrad: LinearGradient? = null
    private var cachedRimKeyDark: Boolean = false
    private var cachedRimValid: Boolean = false
    private val rimGradMatrix = Matrix()

    private var cachedPtrGrad: RadialGradient? = null
    private var cachedPtrAlpha: Int = -1
    private val ptrGradMatrix = Matrix()

    val isUsingAgsl: Boolean
        get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && GlassShaders.obtainLensShader() != null

    private fun obtainSinglePair(backdropShader: BitmapShader?): GlassBackdropLayout.BackdropPair? {
        if (backdropShader == null) return null
        if (backdropShader !== cachedSingleShader || cachedSinglePair == null) {
            cachedSingleShader = backdropShader
            cachedSinglePair = GlassBackdropLayout.BackdropPair(backdropShader, backdropShader, isFullScreen = false)
        }
        return cachedSinglePair
    }

    /** Single-texture convenience overload for self-contained controls (`GlassTabs`, `GlassSlider`, etc.). */
    fun drawLens(canvas: Canvas, params: GlassDrawParams, backdropShader: BitmapShader?) {
        scratchParams.copyFrom(params)
        drawLens(canvas, scratchParams, obtainSinglePair(backdropShader))
    }

    /** Single-texture zero-allocation overload for hot animated controls. */
    fun drawLens(canvas: Canvas, params: MutableGlassDrawParams, backdropShader: BitmapShader?) {
        drawLens(canvas, params, obtainSinglePair(backdropShader))
    }

    /** Dual-texture render using exact `glass-surface.tsx` / `engine.ts` `faceGlass` & kit lighting constants. */
    fun drawLens(canvas: Canvas, params: GlassDrawParams, pair: GlassBackdropLayout.BackdropPair?) {
        scratchParams.copyFrom(params)
        drawLens(canvas, scratchParams, pair)
    }

    /** Zero-allocation dual-texture render path. */
    fun drawLens(canvas: Canvas, params: MutableGlassDrawParams, pair: GlassBackdropLayout.BackdropPair?) {
        val w = params.viewWidth
        val h = params.viewHeight
        if (w <= 0f || h <= 0f || params.halfW <= 0f || params.halfH <= 0f) return

        if (GlassBackdropLayout.isFastBackdropCapture) {
            drawFastBackdropProxy(canvas, params)
            return
        }

        val shader = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) GlassShaders.obtainLensShader() else null
        if (shader != null && pair != null && canvas.isHardwareAccelerated && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val d = params.density.coerceAtLeast(1f)
            val p = params.palette
            val isDark = p.isDark
            val isClear = params.surface == GlassSurface.CLEAR
            val isHybrid = params.surface == GlassSurface.HYBRID
            val isLiquid = params.surface == GlassSurface.LIQUID
            val isSolidTint = params.material == GlassMaterial.TINTED && params.tintColor != Color.TRANSPARENT

            // Apply stretch directly to half-size (glass-layer.tsx:1068) so local coords stay 1:1
            val scaledHalfW = (params.halfW * params.stretchX).coerceAtLeast(1f)
            val scaledHalfH = (params.halfH * params.stretchY).coerceAtLeast(1f)
            val minStretch = minOf(params.stretchX, params.stretchY).coerceAtLeast(0.05f)
            val scaledRadius = (params.cornerRadius * minStretch).coerceAtMost(minOf(scaledHalfW, scaledHalfH))
            val shorterDp = maxOf(1f, minOf(scaledHalfW, scaledHalfH) * 2f / d)

            // Exact constants from `glass-surface.tsx`
            val lift = if (isClear || isLiquid) 0f else if (isDark) 30f / 255f else 128f / 255f
            val gain = when {
                isClear || isLiquid -> 1f
                isHybrid && isDark -> 0.62f
                isDark -> 0.83f
                else -> 0.55f
            }
            val curve = when {
                isClear || isLiquid -> 0f
                isHybrid && isDark -> 0.34f
                isDark -> 0.405f
                else -> 0.06f
            }
            val sat = if (isClear || isLiquid) 1f else if (isDark) 1.3f else 1.2f
            val baseShine = when {
                isClear -> if (isDark) 0.22f else 0.165f
                else -> if (isDark) 0.275f else 0.198f
            }
            val shine = if (isHybrid && !isDark) baseShine * 1.5f else baseShine
            val sheen = if (isDark) 0.0825f else 0.099f
            val hairA = when {
                isSolidTint || isLiquid || (isHybrid && isDark) -> 0.0f
                isClear -> 0.34f
                else -> if (isDark) 0.46f else 0.38f
            }
            val hairCap = if (isDark) 0.0f else 0.3f

            val lightMix = params.lightMix.coerceIn(0f, 1f)
            val follow = when {
                isSolidTint || isLiquid || (isHybrid && isDark) -> -1.0f - lightMix
                isHybrid && !isDark -> lightMix
                else -> 0.0f
            }

            val useFace = !isLiquid && !isSolidTint && pair.isFullScreen
            val faceBezelPx = if (useFace) minOf(20f, shorterDp * (if (isClear) 0.28f else 0.25f)) * d else 0f
            val facePullShare = if (useFace) minOf(if (isClear) 0.48f else 0.72f, 120f / shorterDp) else 0f
            val faceSplit = if (isClear) 0.20f else 0f
            val spillEnable = if (pair.isFullScreen) 1f else 0f

            val frostMix = when {
                isClear || isLiquid -> 0f
                isHybrid -> 1f
                else -> params.frostAmount.coerceIn(0f, 1f)
            }

            val fallbackColor = params.backFallbackColor ?: if (params.useControlSurface) p.controlSurface else p.surface
            val sr = Color.red(fallbackColor) * INV_255
            val sg = Color.green(fallbackColor) * INV_255
            val sb = Color.blue(fallbackColor) * INV_255
            val effectiveTintColor = if (params.tintColor != Color.TRANSPARENT) params.tintColor else p.accent
            val tr = Color.red(effectiveTintColor) * INV_255
            val tg = Color.green(effectiveTintColor) * INV_255
            val tb = Color.blue(effectiveTintColor) * INV_255
            val fcColor = params.frostCenterColor ?: p.frostCenter
            val fcr = Color.red(fcColor) * INV_255
            val fcg = Color.green(fcColor) * INV_255
            val fcb = Color.blue(fcColor) * INV_255
            val feColor = params.frostEdgeColor ?: p.frostEdge
            val fer = Color.red(feColor) * INV_255
            val feg = Color.green(feColor) * INV_255
            val feb = Color.blue(feColor) * INV_255

            val effectiveTintMix = if (isSolidTint) 0f else params.tintMix.coerceIn(0f, 1f)
            val lightLen = hypot(params.lightDirX.toDouble(), params.lightDirY.toDouble()).toFloat().coerceAtLeast(0.001f)

            val shOffDp = if (params.floating) 8f else params.shadowOffset
            val shSoftDp = if (params.floating) 22f else params.shadowSoft
            val shOp = if (params.floating) {
                if (isDark) 0.18f else 0.12f
            } else {
                params.shadowOpacity.coerceIn(0f, 0.35f)
            }

            // Fast fp16 path for FROSTED, HYBRID, and solid TINTED full-screen surfaces (all GlassCards,
            // top bar, GlassTabBar outer bar, GlassDialog, GlassToaster, GlassPopupOverlay, GlassButtons).
            val useFastFrosted = !params.squircle &&
                params.frostCover <= 0.001f &&
                (isSolidTint || (pair.isFullScreen && (isHybrid || params.surface == GlassSurface.FROSTED) && frostMix >= 0.85f))
            val fastShader = if (useFastFrosted) GlassShaders.obtainFrostedShader() else null
            if (fastShader != null) {
                fastShader.setInputShader("uFrostBack", pair.frost)
                fastShader.setFloatUniform("uSize", w, h)
                fastShader.setFloatUniform("uCenter", params.centerX, params.centerY)
                fastShader.setFloatUniform("uHalf", scaledHalfW, scaledHalfH)
                fastShader.setFloatUniform("uRadius", scaledRadius)
                fastShader.setFloatUniform("uUnit", d)
                fastShader.setFloatUniform("uBezelPx", if (faceBezelPx > 0.5f) faceBezelPx else (params.bevelDp * d).coerceAtLeast(4f))
                fastShader.setFloatUniform("uPullShare", facePullShare)
                fastShader.setFloatUniform("uSurface", sr, sg, sb)
                fastShader.setFloatUniform("uFaceTone", lift, gain, curve)
                fastShader.setFloatUniform("uSaturation", sat)
                fastShader.setFloatUniform("uFaceLight", shine, sheen)
                fastShader.setFloatUniform("uHairline", hairA, hairCap)
                fastShader.setFloatUniform("uFollow", follow)
                fastShader.setFloatUniform("uLightDir", params.lightDirX / lightLen, params.lightDirY / lightLen)
                fastShader.setFloatUniform("uTint", tr, tg, tb)
                fastShader.setFloatUniform("uTintMix", effectiveTintMix)
                fastShader.setFloatUniform("uSolidTint", if (isSolidTint) 1f else 0f)
                fastShader.setFloatUniform(
                    "uLight",
                    params.pointerX,
                    params.pointerY,
                    params.pointerRadius.coerceAtLeast(16f),
                    params.pointerStrength.coerceIn(0f, 1f)
                )
                fastShader.setFloatUniform("uShSoft", (shSoftDp * d).coerceAtLeast(1f))
                fastShader.setFloatUniform("uShOff", shOffDp * d)
                fastShader.setFloatUniform("uShOp", shOp)
                fastShader.setFloatUniform("uIsDark", if (isDark) 1f else 0f)

                shaderPaint.shader = fastShader
                val shOffPx = shOffDp * d
                val shSoftPx = (shSoftDp * d).coerceAtLeast(1f)
                val margin = if (shOp > 0.001f) (shSoftPx * 2.25f + abs(shOffPx) + 3f * d) else (3f * d)
                val dl = (params.centerX - scaledHalfW - margin).coerceAtLeast(0f)
                val dt = (params.centerY - scaledHalfH - margin).coerceAtLeast(0f)
                val dr = (params.centerX + scaledHalfW + margin).coerceAtMost(w)
                val db = (params.centerY + scaledHalfH + margin).coerceAtMost(h)
                if (dr > dl && db > dt) {
                    canvas.drawRect(dl, dt, dr, db, shaderPaint)
                }
                return
            }

            shader.setInputShader("uBack", pair.sharp)
            shader.setInputShader("uFrostBack", pair.frost)
            shader.setFloatUniform("uSize", w, h)
            shader.setFloatUniform("uCenter", params.centerX, params.centerY)
            shader.setFloatUniform("uHalf", scaledHalfW, scaledHalfH)
            shader.setFloatUniform("uRadius", scaledRadius)
            shader.setFloatUniform("uUnit", d)
            shader.setFloatUniform("uBevel", (params.bevelDp * d).coerceAtLeast(4f))
            shader.setFloatUniform("uRefract", params.refractionDp * d)
            shader.setFloatUniform("uMag", params.magnification)
            shader.setFloatUniform("uDisp", params.dispersion)
            shader.setFloatUniform("uSurface", sr, sg, sb)
            shader.setFloatUniform("uFrostMix", frostMix)
            shader.setFloatUniform("uFaceTone", lift, gain, curve)
            shader.setFloatUniform("uSaturation", sat)
            shader.setFloatUniform("uFaceLight", shine, sheen)
            shader.setFloatUniform("uHairline", hairA, hairCap)
            shader.setFloatUniform("uFollow", follow)
            shader.setFloatUniform("uLightDir", params.lightDirX / lightLen, params.lightDirY / lightLen)
            shader.setFloatUniform("uTint", tr, tg, tb)
            shader.setFloatUniform("uTintMix", effectiveTintMix)
            shader.setFloatUniform("uSolidTint", if (isSolidTint) 1f else 0f)
            shader.setFloatUniform(
                "uLight",
                params.pointerX,
                params.pointerY,
                params.pointerRadius.coerceAtLeast(16f),
                params.pointerStrength.coerceIn(0f, 1f)
            )
            shader.setFloatUniform("uShSoft", (shSoftDp * d).coerceAtLeast(1f))
            shader.setFloatUniform("uShOff", shOffDp * d)
            shader.setFloatUniform("uShOp", shOp)
            shader.setFloatUniform("uIsDark", if (isDark) 1f else 0f)
            shader.setFloatUniform("uFaceBend", faceBezelPx, facePullShare, faceSplit, spillEnable)
            shader.setFloatUniform("uKitOptics", params.rimIntensity, params.innerShade, params.topReflection, params.caustic)
            shader.setFloatUniform("uFrostCenter", fcr, fcg, fcb)
            shader.setFloatUniform("uFrostEdge", fer, feg, feb)
            shader.setFloatUniform("uFrostCover", params.frostCover.coerceIn(0f, 1f))
            shader.setFloatUniform("uSquircle", if (params.squircle) 1f else 0f)

            shaderPaint.shader = shader
            val shOffPx = shOffDp * d
            val shSoftPx = (shSoftDp * d).coerceAtLeast(1f)
            val margin = if (shOp > 0.001f) (shSoftPx * 2.4f + abs(shOffPx) + 3f * d) else (3f * d)
            val dl = (params.centerX - scaledHalfW - margin).coerceAtLeast(0f)
            val dt = (params.centerY - scaledHalfH - margin).coerceAtLeast(0f)
            val dr = (params.centerX + scaledHalfW + margin).coerceAtMost(w)
            val db = (params.centerY + scaledHalfH + margin).coerceAtMost(h)
            if (dr > dl && db > dt) {
                canvas.drawRect(dl, dt, dr, db, shaderPaint)
            }
            return
        }

        drawFallbackLens(canvas, params)
    }

    /** Single-texture overload for `drawMetaball`. */
    fun drawMetaball(
        canvas: Canvas,
        viewW: Float,
        viewH: Float,
        bodyCx: Float,
        bodyCy: Float,
        bodyHx: Float,
        bodyHy: Float,
        bodyR: Float,
        drop1: FloatArray,
        drop2: FloatArray,
        drop3: FloatArray,
        smoothPx: Float,
        density: Float,
        surface: GlassSurface,
        tintColor: Int,
        tintMix: Float,
        pointerX: Float,
        pointerY: Float,
        pointerStrength: Float,
        backdropShader: BitmapShader?
    ) {
        drawMetaball(
            canvas, viewW, viewH, bodyCx, bodyCy, bodyHx, bodyHy, bodyR,
            drop1, drop2, drop3, smoothPx, density, surface, tintColor, tintMix,
            pointerX, pointerY, pointerStrength, obtainSinglePair(backdropShader)
        )
    }

    fun drawMetaball(
        canvas: Canvas,
        viewW: Float,
        viewH: Float,
        bodyCx: Float,
        bodyCy: Float,
        bodyHx: Float,
        bodyHy: Float,
        bodyR: Float,
        drop1: FloatArray,
        drop2: FloatArray,
        drop3: FloatArray,
        smoothPx: Float,
        density: Float,
        surface: GlassSurface,
        tintColor: Int,
        tintMix: Float,
        pointerX: Float,
        pointerY: Float,
        pointerStrength: Float,
        pair: GlassBackdropLayout.BackdropPair?
    ) {
        val d = density.coerceAtLeast(1f)
        val p = GlassConfig.palette
        val o = GlassOptics.forSurface(surface)
        val isDark = p.isDark
        val isClear = surface == GlassSurface.CLEAR
        val isHybrid = surface == GlassSurface.HYBRID
        val isLiquid = surface == GlassSurface.LIQUID
        val isSolidTint = tintColor != Color.TRANSPARENT && tintMix >= 0.72f
        if (GlassBackdropLayout.isFastBackdropCapture) {
            scratchParams.viewWidth = viewW
            scratchParams.viewHeight = viewH
            scratchParams.centerX = bodyCx
            scratchParams.centerY = bodyCy
            scratchParams.halfW = bodyHx
            scratchParams.halfH = bodyHy
            scratchParams.stretchX = 1f
            scratchParams.stretchY = 1f
            scratchParams.cornerRadius = bodyR
            scratchParams.density = d
            scratchParams.surface = surface
            scratchParams.material = if (isSolidTint) GlassMaterial.TINTED else GlassMaterial.CLEAR
            scratchParams.tintColor = tintColor
            scratchParams.tintMix = tintMix
            scratchParams.palette = p
            scratchParams.frostCover = 0f
            scratchParams.frostCenterColor = null
            drawFastBackdropProxy(canvas, scratchParams)
            return
        }

        val shader = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) GlassShaders.obtainMetaballShader() else null
        if (shader != null && pair != null && canvas.isHardwareAccelerated && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val shorterDp = maxOf(1f, minOf(bodyHx, bodyHy) * 2f / d)
            val panelT = ((shorterDp - 64f) / 96f).coerceIn(0f, 1f)

            val lift = if (isClear || isLiquid) 0f else if (isDark) 30f / 255f else 128f / 255f
            val gain = when {
                isClear || isLiquid -> 1f
                isHybrid && isDark -> 0.62f
                isDark -> 0.83f
                else -> 0.55f
            }
            val curve = when {
                isClear || isLiquid -> 0f
                isHybrid && isDark -> 0.34f
                isDark -> 0.405f
                else -> 0.06f
            }
            val sat = if (isClear || isLiquid) 1f else if (isDark) 1.3f else 1.2f
            val baseShine = when {
                isClear -> if (isDark) 0.22f else 0.165f
                else -> if (isDark) 0.275f else 0.198f
            }
            val shine = if (isHybrid && !isDark) baseShine * 1.5f else baseShine
            val sheen = if (isDark) 0.0825f else 0.099f
            val hairA = when {
                isSolidTint || isLiquid || (isHybrid && isDark) -> 0.0f
                isClear -> 0.34f
                else -> if (isDark) 0.46f else 0.38f
            }
            val hairCap = if (isDark) 0.0f else 0.3f

            val dxL = pointerX - bodyCx
            val dyL = pointerY - bodyCy
            val lenL = hypot(dxL.toDouble(), dyL.toDouble()).toFloat()
            val ldx = if (pointerStrength > 0.01f && lenL > 2f) dxL / lenL else 0.55f
            val ldy = if (pointerStrength > 0.01f && lenL > 2f) dyL / lenL else -0.83f
            val activeMix = if (pointerStrength > 0.01f) (pointerStrength / 0.25f).coerceIn(0f, 1f) else 0f
            val follow = when {
                isSolidTint || isLiquid || (isHybrid && isDark) -> -1.0f - activeMix
                isHybrid && !isDark -> activeMix
                else -> 0.0f
            }

            // Only full-screen backdrop glasses use `faceGlass` (`faceOf`); self-contained controls
            // (`GlassBadge`, `GlassCheckbox`, `GlassTabBar` lifted lens) use their own optical lens params.
            val useFace = !isLiquid && !isSolidTint && pair.isFullScreen
            val faceBezelPx = if (useFace) minOf(20f, shorterDp * (if (isClear) 0.28f else 0.25f)) * d else 0f
            val facePullShare = if (useFace) minOf(if (isClear) 0.48f else 0.72f, 120f / shorterDp) else 0f
            val faceSplit = if (isClear) 0.20f else 0f
            val spillEnable = if (pair.isFullScreen) 1f else 0f

            val frostMix = when {
                isClear || isLiquid -> 0f
                isHybrid -> 1f
                else -> o.frostAmount.coerceIn(0f, 1f)
            }

            val shOffDp = GlassMath.lerp(7f, 8f, panelT)
            val shSoftDp = GlassMath.lerp(2.2f, 12f, panelT)
            val shOp = GlassMath.lerp(if (isDark) 0.06f else 0.012f, if (isDark) 0.14f else 0.06f, panelT)

            val sr = Color.red(p.surface) * INV_255
            val sg = Color.green(p.surface) * INV_255
            val sb = Color.blue(p.surface) * INV_255
            val effectiveTintColor = if (tintColor != Color.TRANSPARENT) tintColor else p.accent
            val tr = Color.red(effectiveTintColor) * INV_255
            val tg = Color.green(effectiveTintColor) * INV_255
            val tb = Color.blue(effectiveTintColor) * INV_255
            val lightRadius = (maxOf(bodyHx, bodyHy) * 2f * GlassLightSpec.SIZE_RATIO).coerceIn(36f * d, 180f * d)

            shader.setInputShader("uBack", pair.sharp)
            shader.setInputShader("uFrostBack", pair.frost)
            shader.setFloatUniform("uSize", viewW, viewH)
            shader.setFloatUniform("uUnit", d)
            shader.setFloatUniform("uBody", bodyCx, bodyCy, bodyHx, bodyHy)
            shader.setFloatUniform("uBodyR", bodyR)
            shader.setFloatUniform("uDrop1", drop1[0], drop1[1], drop1[2], drop1[3])
            shader.setFloatUniform("uDrop2", drop2[0], drop2[1], drop2[2], drop2[3])
            shader.setFloatUniform("uDrop3", drop3[0], drop3[1], drop3[2], drop3[3])
            shader.setFloatUniform("uSmooth", smoothPx)
            shader.setFloatUniform("uBevel", (o.bevelDp * d).coerceAtLeast(4f))
            shader.setFloatUniform("uRefract", o.refractionDp * d)
            shader.setFloatUniform("uDisp", o.dispersion)
            shader.setFloatUniform("uSurface", sr, sg, sb)
            shader.setFloatUniform("uFrostMix", frostMix)
            shader.setFloatUniform("uFaceTone", lift, gain, curve)
            shader.setFloatUniform("uSaturation", sat)
            shader.setFloatUniform("uFaceLight", shine, sheen)
            shader.setFloatUniform("uHairline", hairA, hairCap)
            shader.setFloatUniform("uFollow", follow)
            shader.setFloatUniform("uTint", tr, tg, tb)
            shader.setFloatUniform("uTintMix", if (isSolidTint) 0f else tintMix.coerceIn(0f, 1f))
            shader.setFloatUniform("uSolidTint", if (isSolidTint) 1f else 0f)
            shader.setFloatUniform("uLightDir", ldx, ldy)
            shader.setFloatUniform("uLight", pointerX, pointerY, lightRadius, pointerStrength.coerceIn(0f, 1f))
            shader.setFloatUniform("uIsDark", if (isDark) 1f else 0f)
            shader.setFloatUniform("uShOff", shOffDp * d)
            shader.setFloatUniform("uShSoft", (shSoftDp * d).coerceAtLeast(1f))
            shader.setFloatUniform("uShOp", shOp)
            shader.setFloatUniform("uFaceBend", faceBezelPx, facePullShare, faceSplit, spillEnable)
            shader.setFloatUniform("uKitOptics", o.rimIntensity, o.innerShade, o.topReflection, o.caustic)
            shaderPaint.shader = shader
            val shOffPx = shOffDp * d
            val shSoftPx = (shSoftDp * d).coerceAtLeast(1f)
            val margin = if (shOp > 0.001f) (shSoftPx * 2.4f + abs(shOffPx) + 3f * d) else (3f * d)
            var minX = bodyCx - bodyHx
            var minY = bodyCy - bodyHy
            var maxX = bodyCx + bodyHx
            var maxY = bodyCy + bodyHy
            if (drop1[2] > 0.5f && drop1[3] > 0.5f) {
                minX = minOf(minX, drop1[0] - drop1[2]); minY = minOf(minY, drop1[1] - drop1[3])
                maxX = maxOf(maxX, drop1[0] + drop1[2]); maxY = maxOf(maxY, drop1[1] + drop1[3])
            }
            if (drop2[2] > 0.5f && drop2[3] > 0.5f) {
                minX = minOf(minX, drop2[0] - drop2[2]); minY = minOf(minY, drop2[1] - drop2[3])
                maxX = maxOf(maxX, drop2[0] + drop2[2]); maxY = maxOf(maxY, drop2[1] + drop2[3])
            }
            if (drop3[2] > 0.5f && drop3[3] > 0.5f) {
                minX = minOf(minX, drop3[0] - drop3[2]); minY = minOf(minY, drop3[1] - drop3[3])
                maxX = maxOf(maxX, drop3[0] + drop3[2]); maxY = maxOf(maxY, drop3[1] + drop3[3])
            }
            val pad = smoothPx * 0.5f + margin
            val dl = (minX - pad).coerceAtLeast(0f)
            val dt = (minY - pad).coerceAtLeast(0f)
            val dr = (maxX + pad).coerceAtMost(viewW)
            val db = (maxY + pad).coerceAtMost(viewH)
            if (dr > dl && db > dt) {
                canvas.drawRect(dl, dt, dr, db, shaderPaint)
            }
            return
        }

        // Refined API 26–32 fallback (zero per-frame allocations)
        fun drawCapsule(cx: Float, cy: Float, hx: Float, hy: Float, r: Float) {
            if (hx <= 0.5f || hy <= 0.5f) return
            scratchParams.viewWidth = viewW
            scratchParams.viewHeight = viewH
            scratchParams.centerX = cx
            scratchParams.centerY = cy
            scratchParams.halfW = hx
            scratchParams.halfH = hy
            scratchParams.stretchX = 1f
            scratchParams.stretchY = 1f
            scratchParams.cornerRadius = r
            scratchParams.density = d
            scratchParams.surface = surface
            scratchParams.material = if (isSolidTint) GlassMaterial.TINTED else GlassMaterial.CLEAR
            scratchParams.tintColor = tintColor
            scratchParams.tintMix = tintMix
            scratchParams.palette = p
            scratchParams.pointerStrength = 0f
            scratchParams.shadowOffset = 5f
            scratchParams.shadowSoft = 6f
            scratchParams.shadowOpacity = if (p.isDark) 0.14f else 0.035f
            scratchParams.frostCover = 0f
            scratchParams.frostCenterColor = null
            drawFallbackLens(canvas, scratchParams)
        }
        drawCapsule(bodyCx, bodyCy, bodyHx, bodyHy, bodyR)
        if (drop1[2] > 1f && drop1[3] > 1f) drawCapsule(drop1[0], drop1[1], drop1[2], drop1[3], minOf(drop1[2], drop1[3]))
        if (drop2[2] > 1f && drop2[3] > 1f) drawCapsule(drop2[0], drop2[1], drop2[2], drop2[3], minOf(drop2[2], drop2[3]))
        if (drop3[2] > 1f && drop3[3] > 1f) drawCapsule(drop3[0], drop3[1], drop3[2], drop3[3], minOf(drop3[2], drop3[3]))
    }

    private fun obtainFillGradient(baseFill: Int, isDark: Boolean): LinearGradient {
        val existing = cachedFillGrad
        if (existing != null && cachedFillKeyColor == baseFill && cachedFillKeyDark == isDark) {
            return existing
        }
        val grad = LinearGradient(
            0f, 0f, 0f, 1f,
            intArrayOf(
                blendColor(baseFill, Color.WHITE, if (isDark) 0.08f else 0.20f),
                baseFill
            ),
            FALLBACK_FILL_STOPS,
            Shader.TileMode.CLAMP
        )
        cachedFillGrad = grad
        cachedFillKeyColor = baseFill
        cachedFillKeyDark = isDark
        return grad
    }

    private fun obtainRimGradient(isDark: Boolean): LinearGradient {
        val existing = cachedRimGrad
        if (existing != null && cachedRimValid && cachedRimKeyDark == isDark) {
            return existing
        }
        val grad = LinearGradient(
            0f, 0f, 0f, 1f,
            intArrayOf(
                withAlpha(Color.WHITE, if (isDark) 0.28f else 0.55f),
                withAlpha(Color.WHITE, if (isDark) 0.05f else 0.08f),
                withAlpha(Color.WHITE, if (isDark) 0.14f else 0.24f)
            ),
            FALLBACK_RIM_STOPS,
            Shader.TileMode.CLAMP
        )
        cachedRimGrad = grad
        cachedRimKeyDark = isDark
        cachedRimValid = true
        return grad
    }

    private fun obtainPointerGradient(alphaByte: Int): RadialGradient {
        val existing = cachedPtrGrad
        if (existing != null && cachedPtrAlpha == alphaByte) {
            return existing
        }
        val grad = RadialGradient(
            0f, 0f, 1f,
            Color.argb(alphaByte, 255, 255, 255),
            Color.TRANSPARENT,
            Shader.TileMode.CLAMP
        )
        cachedPtrGrad = grad
        cachedPtrAlpha = alphaByte
        return grad
    }

    /**
     * Ultra-fast single-pass flat rounded-rect proxy used ONLY while [GlassBackdropLayout] is
     * rasterizing underlying children into a low-res blurred band bitmap for floating bars
     * (`GlassTabBar`, top bar). Behind a 10dp Gaussian frost blur it is visually identical to
     * multi-ring shadows + gradients while running >10× faster in software Canvas!
     */
    private fun drawFastBackdropProxy(canvas: Canvas, params: MutableGlassDrawParams) {
        val hw = params.halfW * params.stretchX
        val hh = params.halfH * params.stretchY
        if (hw <= 0.5f || hh <= 0.5f) return
        val r = (params.cornerRadius * minOf(params.stretchX, params.stretchY)).coerceAtMost(minOf(hw, hh))
        fallbackRect.set(params.centerX - hw, params.centerY - hh, params.centerX + hw, params.centerY + hh)
        val p = params.palette
        val baseFill = if (params.frostCover > 0.5f) {
            params.frostCenterColor ?: p.frostCenter
        } else if (params.material == GlassMaterial.TINTED && params.tintColor != Color.TRANSPARENT) {
            params.tintColor
        } else if (params.tintMix > 0.01f && params.tintColor != Color.TRANSPARENT) {
            blendColor(
                withAlpha(if (p.isDark) FALLBACK_DARK_BASE else Color.WHITE, if (p.isDark) 0.72f else 0.76f),
                withAlpha(params.tintColor, 0.88f),
                params.tintMix
            )
        } else {
            val a = when (params.surface) {
                GlassSurface.CLEAR -> if (p.isDark) 0.24f else 0.42f
                GlassSurface.LIQUID -> if (p.isDark) 0.34f else 0.54f
                GlassSurface.HYBRID -> if (p.isDark) 0.62f else 0.76f
                GlassSurface.FROSTED -> if (p.isDark) 0.70f else 0.82f
            }
            withAlpha(if (p.isDark) FALLBACK_DARK_BASE else Color.WHITE, a)
        }
        fallbackPaint.shader = null
        fallbackPaint.color = baseFill
        canvas.drawRoundRect(fallbackRect, r, r, fallbackPaint)
    }

    private fun drawFallbackLens(canvas: Canvas, params: MutableGlassDrawParams) {
        val d = params.density.coerceAtLeast(1f)
        val hw = params.halfW * params.stretchX
        val hh = params.halfH * params.stretchY
        val r = (params.cornerRadius * minOf(params.stretchX, params.stretchY)).coerceAtMost(minOf(hw, hh))
        fallbackRect.set(params.centerX - hw, params.centerY - hh, params.centerX + hw, params.centerY + hh)
        val p = params.palette

        // Soft multi-ring ambient drop shadow (works identically on HW-accelerated API 26-37 without setShadowLayer bleed)
        if (params.shadowOpacity > 0.004f) {
            shadowPaint.shader = null
            shadowPaint.style = Paint.Style.FILL
            val offY = (params.shadowOffset * d * 0.45f).coerceAtMost(8f * d)
            val spread = (params.shadowSoft * d * 0.35f).coerceIn(1.5f * d, 8f * d)
            val baseA = (params.shadowOpacity * 0.45f).coerceAtMost(0.14f)
            for (ring in 2 downTo 0) {
                val expand = spread * (ring + 1) / 3f
                val alpha = baseA * ((3 - ring) / 6f)
                shadowRect.set(
                    fallbackRect.left - expand * 0.5f,
                    fallbackRect.top + offY - expand * 0.25f,
                    fallbackRect.right + expand * 0.5f,
                    fallbackRect.bottom + offY + expand * 0.75f
                )
                shadowPaint.color = withAlpha(Color.BLACK, alpha)
                canvas.drawRoundRect(shadowRect, r + expand * 0.4f, r + expand * 0.4f, shadowPaint)
            }
        }

        val baseFill = if (params.frostCover > 0.5f) {
            params.frostCenterColor ?: p.frostCenter
        } else if (params.material == GlassMaterial.TINTED && params.tintColor != Color.TRANSPARENT) {
            params.tintColor
        } else if (params.tintMix > 0.01f && params.tintColor != Color.TRANSPARENT) {
            blendColor(
                withAlpha(if (p.isDark) FALLBACK_DARK_BASE else Color.WHITE, if (p.isDark) 0.76f else 0.78f),
                withAlpha(params.tintColor, 0.88f),
                params.tintMix
            )
        } else {
            val a = when (params.surface) {
                GlassSurface.CLEAR -> if (p.isDark) 0.28f else 0.46f
                GlassSurface.LIQUID -> if (p.isDark) 0.36f else 0.58f
                GlassSurface.HYBRID -> if (p.isDark) 0.68f else 0.78f
                GlassSurface.FROSTED -> if (p.isDark) 0.74f else 0.84f
            }
            withAlpha(if (p.isDark) FALLBACK_DARK_BASE else Color.WHITE, a)
        }

        val fillGrad = obtainFillGradient(baseFill, p.isDark)
        fillGradMatrix.setScale(1f, fallbackRect.height().coerceAtLeast(1f))
        fillGradMatrix.postTranslate(0f, fallbackRect.top)
        fillGrad.setLocalMatrix(fillGradMatrix)
        fallbackPaint.shader = fillGrad
        canvas.drawRoundRect(fallbackRect, r, r, fallbackPaint)

        if (params.pointerStrength > 0.01f) {
            val ptrAlpha = ((params.pointerStrength * 0.45f).coerceAtMost(0.35f) * 255f).toInt().coerceIn(1, 255)
            val ptrGrad = obtainPointerGradient(ptrAlpha)
            val ptrRad = params.pointerRadius.coerceAtLeast(24f)
            ptrGradMatrix.setScale(ptrRad, ptrRad)
            ptrGradMatrix.postTranslate(params.centerX + params.pointerX, params.centerY + params.pointerY)
            ptrGrad.setLocalMatrix(ptrGradMatrix)
            fallbackPaint.shader = ptrGrad
            canvas.drawRoundRect(fallbackRect, r, r, fallbackPaint)
        }

        // 1) Crisp top-specular rim sheen (cached unit gradient + matrix, zero allocs)
        val strokeW = (1.0f * d).coerceAtLeast(1f)
        strokePaint.strokeWidth = strokeW
        rect.set(fallbackRect)
        val inset = strokeW * 0.5f
        rect.inset(inset, inset)
        val innerR = (r - inset).coerceAtLeast(0f)
        val rimGrad = obtainRimGradient(p.isDark)
        rimGradMatrix.setScale(1f, rect.height().coerceAtLeast(1f))
        rimGradMatrix.postTranslate(0f, rect.top)
        rimGrad.setLocalMatrix(rimGradMatrix)
        strokePaint.shader = rimGrad
        canvas.drawRoundRect(rect, innerR, innerR, strokePaint)

        // 2) Subtle outer dark hairline (matches faceHairline in light mode)
        if (!p.isDark && params.material != GlassMaterial.TINTED) {
            strokePaint.shader = null
            strokePaint.strokeWidth = (0.85f * d).coerceAtLeast(1f)
            strokePaint.color = withAlpha(Color.BLACK, 0.09f)
            canvas.drawRoundRect(fallbackRect, r, r, strokePaint)
        }
    }
}
