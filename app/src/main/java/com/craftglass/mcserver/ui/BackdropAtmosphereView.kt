package com.craftglass.mcserver.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import com.craftglass.mcserver.model.BackdropStyle
import dev.liquidglass.core.GlassConfig
import dev.liquidglass.core.withAlpha

/**
 * GPU-friendly atmospheric backdrop designed specifically to make `:liquidglass` refraction
 * and chromatic dispersion shine in both Light and Dark themes.
 *
 * - Zero per-frame allocations in [onDraw]: all shaders, paths, and voxel accent rectangles
 *   are rebuilt ONLY when view dimensions, [isDark], or [backdropStyle] change.
 * - Static high-contrast soft gradients keep GPU/CPU frame budgets completely idle between
 *   user interactions while giving `GlassBackdropLayout` rich color information to bend.
 */
class BackdropAtmosphereView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    private var isDark: Boolean = GlassConfig.isDark
    private var backdropStyle: BackdropStyle = BackdropStyle.AURORA

    private val basePaint = Paint(Paint.DITHER_FLAG)
    private val orbPaints = Array(4) { Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG) }
    private val orbCenters = Array(4) { FloatArray(3) } // cx, cy, radius

    private val minorGridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val majorGridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val voxelFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val voxelStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val auroraRibbonPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

    private val minorGridPath = Path()
    private val majorGridPath = Path()
    private val auroraRibbonPath = Path()
    private val voxelRects = mutableListOf<RectF>()
    private val voxelAlphas = mutableListOf<Float>()

    private var cachedW = 0
    private var cachedH = 0
    private var geometryDirty = true

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    fun setDarkTheme(dark: Boolean) {
        if (isDark == dark) return
        isDark = dark
        geometryDirty = true
        invalidate()
    }

    fun setBackdropStyle(style: BackdropStyle) {
        if (backdropStyle == style) return
        backdropStyle = style
        geometryDirty = true
        invalidate()
    }

    fun configure(dark: Boolean, style: BackdropStyle) {
        if (isDark == dark && backdropStyle == style) return
        isDark = dark
        backdropStyle = style
        geometryDirty = true
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        cachedW = w
        cachedH = h
        geometryDirty = true
    }

    override fun onDraw(canvas: Canvas) {
        val w = width
        val h = height
        if (w <= 0 || h <= 0) return

        if (geometryDirty || cachedW != w || cachedH != h) {
            cachedW = w
            cachedH = h
            rebuildCachedAssets(w.toFloat(), h.toFloat())
            geometryDirty = false
        }

        // 1. Base atmospheric gradient
        canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), basePaint)

        // 2. Soft luminous color orbs (provide vibrant refraction behind Liquid Glass rims)
        for (i in orbPaints.indices) {
            val c = orbCenters[i]
            canvas.drawCircle(c[0], c[1], c[2], orbPaints[i])
        }

        // 3. Mode-specific subtle geometric artistry
        when (backdropStyle) {
            BackdropStyle.AURORA -> {
                canvas.drawPath(auroraRibbonPath, auroraRibbonPaint)
            }

            BackdropStyle.GRID -> {
                canvas.drawPath(minorGridPath, minorGridPaint)
                canvas.drawPath(majorGridPath, majorGridPaint)
                drawCachedVoxels(canvas)
            }
        }
    }

    private fun drawCachedVoxels(canvas: Canvas) {
        val baseColor = if (isDark) Color.parseColor("#34D399") else Color.parseColor("#0EA5E9")
        val corner = 6f.dpF(context)
        for (i in voxelRects.indices) {
            val rect = voxelRects[i]
            val alpha = voxelAlphas[i]
            voxelFillPaint.color = withAlpha(baseColor, alpha)
            canvas.drawRoundRect(rect, corner, corner, voxelFillPaint)
            voxelStrokePaint.color = withAlpha(
                if (isDark) Color.WHITE else baseColor,
                alpha * 1.4f,
            )
            canvas.drawRoundRect(rect, corner, corner, voxelStrokePaint)
        }
    }

    private fun rebuildCachedAssets(w: Float, h: Float) {
        val density = resources.displayMetrics.density
        val minDim = minOf(w, h)

        // Base canvas gradient
        val baseColors = when {
            isDark && backdropStyle == BackdropStyle.AURORA -> intArrayOf(
                Color.parseColor("#060B17"),
                Color.parseColor("#0A1526"),
                Color.parseColor("#081B1E"),
            )
            isDark && backdropStyle == BackdropStyle.GRID -> intArrayOf(
                Color.parseColor("#070B12"),
                Color.parseColor("#0C1320"),
                Color.parseColor("#0A171A"),
            )
            !isDark && backdropStyle == BackdropStyle.AURORA -> intArrayOf(
                Color.parseColor("#EAF4FF"),
                Color.parseColor("#F5F9FF"),
                Color.parseColor("#E6FBF2"),
            )
            else -> intArrayOf(
                Color.parseColor("#EEF4FA"),
                Color.parseColor("#F7FAFD"),
                Color.parseColor("#ECF6F3"),
            )
        }
        basePaint.shader = LinearGradient(
            0f, 0f, w * 0.45f, h,
            baseColors,
            floatArrayOf(0f, 0.52f, 1f),
            Shader.TileMode.CLAMP,
        )

        // 4 multi-chromatic orbs for lush Liquid Glass refraction
        val orbBoost = if (backdropStyle == BackdropStyle.AURORA) 1.0f else 0.72f
        val orbSpecs = if (isDark) {
            arrayOf(
                // Top-left Minecraft Emerald glow
                floatArrayOf(w * 0.14f, h * 0.14f, minDim * 0.72f) to intArrayOf(
                    withAlpha(Color.parseColor("#10B981"), 0.44f * orbBoost),
                    withAlpha(Color.parseColor("#059669"), 0.16f * orbBoost),
                    Color.TRANSPARENT,
                ),
                // Upper-right Ocean Cyan glow
                floatArrayOf(w * 0.90f, h * 0.28f, minDim * 0.78f) to intArrayOf(
                    withAlpha(Color.parseColor("#0EA5E9"), 0.42f * orbBoost),
                    withAlpha(Color.parseColor("#2563EB"), 0.16f * orbBoost),
                    Color.TRANSPARENT,
                ),
                // Mid-left Mystic Amethyst glow
                floatArrayOf(w * 0.18f, h * 0.68f, minDim * 0.68f) to intArrayOf(
                    withAlpha(Color.parseColor("#7C3AED"), 0.34f * orbBoost),
                    withAlpha(Color.parseColor("#4F46E5"), 0.12f * orbBoost),
                    Color.TRANSPARENT,
                ),
                // Lower-right Warm Teal-Jade glow (directly behind floating GlassTabBar!)
                floatArrayOf(w * 0.80f, h * 0.90f, minDim * 0.72f) to intArrayOf(
                    withAlpha(Color.parseColor("#14B8A6"), 0.38f * orbBoost),
                    withAlpha(Color.parseColor("#38BDF8"), 0.15f * orbBoost),
                    Color.TRANSPARENT,
                ),
            )
        } else {
            arrayOf(
                // Top-left Fresh Emerald-Mint bloom
                floatArrayOf(w * 0.16f, h * 0.12f, minDim * 0.74f) to intArrayOf(
                    withAlpha(Color.parseColor("#34D399"), 0.42f * orbBoost),
                    withAlpha(Color.parseColor("#6EE7B7"), 0.18f * orbBoost),
                    Color.TRANSPARENT,
                ),
                // Upper-right Clear Sky Cyan bloom
                floatArrayOf(w * 0.88f, h * 0.26f, minDim * 0.80f) to intArrayOf(
                    withAlpha(Color.parseColor("#38BDF8"), 0.40f * orbBoost),
                    withAlpha(Color.parseColor("#7DD3FC"), 0.16f * orbBoost),
                    Color.TRANSPARENT,
                ),
                // Mid-left Soft Periwinkle bloom
                floatArrayOf(w * 0.16f, h * 0.68f, minDim * 0.70f) to intArrayOf(
                    withAlpha(Color.parseColor("#818CF8"), 0.30f * orbBoost),
                    withAlpha(Color.parseColor("#C4B5FD"), 0.12f * orbBoost),
                    Color.TRANSPARENT,
                ),
                // Lower-right Vibrant Aqua-Mint bloom (behind bottom GlassTabBar!)
                floatArrayOf(w * 0.78f, h * 0.90f, minDim * 0.72f) to intArrayOf(
                    withAlpha(Color.parseColor("#2DD4BF"), 0.36f * orbBoost),
                    withAlpha(Color.parseColor("#60A5FA"), 0.16f * orbBoost),
                    Color.TRANSPARENT,
                ),
            )
        }

        for (i in orbSpecs.indices) {
            val (geom, colors) = orbSpecs[i]
            orbCenters[i][0] = geom[0]
            orbCenters[i][1] = geom[1]
            orbCenters[i][2] = geom[2].coerceAtLeast(1f)
            orbPaints[i].shader = RadialGradient(
                geom[0], geom[1], geom[2].coerceAtLeast(1f),
                colors,
                floatArrayOf(0f, 0.52f, 1f),
                Shader.TileMode.CLAMP,
            )
        }

        // Flowing translucent aurora silk ribbon
        auroraRibbonPath.reset()
        auroraRibbonPath.moveTo(0f, h * 0.22f)
        auroraRibbonPath.cubicTo(w * 0.28f, h * 0.10f, w * 0.62f, h * 0.40f, w, h * 0.24f)
        auroraRibbonPath.lineTo(w, h * 0.44f)
        auroraRibbonPath.cubicTo(w * 0.64f, h * 0.58f, w * 0.28f, h * 0.28f, 0f, h * 0.40f)
        auroraRibbonPath.close()
        auroraRibbonPaint.shader = LinearGradient(
            0f, h * 0.14f, w, h * 0.48f,
            if (isDark) {
                intArrayOf(
                    withAlpha(Color.parseColor("#34D399"), 0.11f),
                    withAlpha(Color.parseColor("#38BDF8"), 0.15f),
                    withAlpha(Color.parseColor("#818CF8"), 0.10f),
                )
            } else {
                intArrayOf(
                    withAlpha(Color.parseColor("#10B981"), 0.10f),
                    withAlpha(Color.parseColor("#0EA5E9"), 0.14f),
                    withAlpha(Color.parseColor("#6366F1"), 0.08f),
                )
            },
            floatArrayOf(0f, 0.5f, 1f),
            Shader.TileMode.CLAMP,
        )

        // Minecraft chunk-inspired geometric grid
        val cellPx = 32f * density
        val majorEvery = 4
        minorGridPath.reset()
        majorGridPath.reset()
        var col = 0
        var x = 0f
        while (x <= w) {
            val target = if (col % majorEvery == 0) majorGridPath else minorGridPath
            target.moveTo(x, 0f)
            target.lineTo(x, h)
            x += cellPx
            col++
        }
        var row = 0
        var y = 0f
        while (y <= h) {
            val target = if (row % majorEvery == 0) majorGridPath else minorGridPath
            target.moveTo(0f, y)
            target.lineTo(w, y)
            y += cellPx
            row++
        }
        minorGridPaint.strokeWidth = 0.75f * density
        minorGridPaint.color = if (isDark) Color.argb(22, 148, 197, 255) else Color.argb(22, 15, 42, 74)
        majorGridPaint.strokeWidth = 1.15f * density
        majorGridPaint.color = if (isDark) Color.argb(42, 52, 211, 153) else Color.argb(36, 14, 165, 233)
        voxelStrokePaint.strokeWidth = 1f * density

        // Subtle deterministic voxel tiles aligned to grid cells (GRID mode only)
        voxelRects.clear()
        voxelAlphas.clear()
        if (backdropStyle == BackdropStyle.GRID) {
            val inset = 3f * density
            val tileCoords = arrayOf(
                intArrayOf(1, 2) to 0.14f,
                intArrayOf(2, 2) to 0.08f,
                intArrayOf(6, 4) to 0.12f,
                intArrayOf(9, 7) to 0.14f,
                intArrayOf(3, 10) to 0.10f,
                intArrayOf(8, 13) to 0.13f,
                intArrayOf(2, 16) to 0.11f,
                intArrayOf(7, 19) to 0.15f,
            )
            for ((coords, alpha) in tileCoords) {
                val left = coords[0] * cellPx + inset
                val top = coords[1] * cellPx + inset
                if (left < w && top < h) {
                    voxelRects.add(RectF(left, top, left + cellPx - inset * 2f, top + cellPx - inset * 2f))
                    voxelAlphas.add(if (isDark) alpha else alpha * 0.9f)
                }
            }
        }
    }
}
