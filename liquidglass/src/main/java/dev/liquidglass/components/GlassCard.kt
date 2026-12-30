package dev.liquidglass.components

import android.content.Context
import android.graphics.Color
import android.util.AttributeSet
import dev.liquidglass.core.GlassMaterial
import dev.liquidglass.core.GlassSurface
import dev.liquidglass.core.GlassSurfaceView
import dev.liquidglass.core.dpPx

/**
 * `GlassCard` (Hold) — holds arbitrary Android child views on a frosted, clear, hybrid, or
 * liquid glass slab (`rounded-[28px]` per `glass-card.tsx`) whose rounded rim bends whatever
 * sits or scrolls behind it.
 */
class GlassCard @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : GlassSurfaceView(context, attrs, defStyleAttr) {

    init {
        cornerRadiusDp = 28f
        glassSurface = GlassSurface.FROSTED
        glassMaterial = GlassMaterial.CLEAR
        // Analytic rounded-box SDF (zero atan/finite-diff squircle overhead during 120Hz list scrolling!)
        squircleCorners = false
        shadowOffsetDp = 6f
        shadowSoftDp = 10f
        shadowOpacity = 0.06f
        // Account for 6dp shadowInsetDp gutter so visual inner padding defaults to a comfortable 16x14dp
        setContentPadding(dpPx(16f), dpPx(14f), dpPx(16f), dpPx(14f))
    }

    /**
     * Sets visible inner padding inside the drawn glass rim (automatically adding [shadowInsetDp]
     * on all 4 sides so content never crowds the curved glass edge).
     */
    fun setContentPadding(leftPx: Int, topPx: Int, rightPx: Int, bottomPx: Int) {
        val gutter = dpPx(shadowInsetDp)
        setPadding(leftPx + gutter, topPx + gutter, rightPx + gutter, bottomPx + gutter)
    }

    fun setTint(color: Int, mix: Float = 0.25f) {
        glassTintColor = color
        glassTintMix = mix
        glassMaterial = if (mix >= 0.45f) GlassMaterial.TINTED else GlassMaterial.CLEAR
    }

    fun setClearGlass() {
        glassSurface = GlassSurface.CLEAR
        glassMaterial = GlassMaterial.CLEAR
        glassTintColor = Color.TRANSPARENT
        glassTintMix = 0f
    }
}
