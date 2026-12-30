package dev.liquidglass.components

import android.content.Context
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import dev.liquidglass.core.GlassConfig
import dev.liquidglass.core.GlassIconType
import dev.liquidglass.core.dpPx
import dev.liquidglass.core.glassHapticClick
import dev.liquidglass.core.glassSp
import dev.liquidglass.core.withAlpha

/**
 * `GlassSelect` (Stretch) — floating Liquid Glass dropdown menu sized cleanly to its options,
 * scrollable for long lists (e.g. MC versions / Modrinth releases), edge-aligned with its trigger,
 * with concentric selected-row highlights and crisp contrast over busy backgrounds.
 */
class GlassSelect @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : GlassButton(context, attrs, defStyleAttr) {

    var options: List<String> = listOf("Standard (3–5 days)", "Express (1–2 days)", "Overnight Air", "Pickup")
        set(value) {
            field = value
            if (selectedIndex in value.indices) text = value[selectedIndex]
        }

    var placeholder: String = "Choose a speed"
        set(value) {
            field = value
            if (selectedIndex < 0) text = value
        }

    var selectedIndex: Int = -1
        set(value) {
            field = value
            text = if (value in options.indices) options[value] else placeholder
        }

    var onOptionSelected: ((index: Int, value: String) -> Unit)? = null

    private var activeOverlay: GlassPopupOverlay? = null
    private val measurePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.DEFAULT_BOLD
        textSize = context.glassSp(14.5f)
    }

    init {
        text = placeholder
        icon = GlassIconType.CHEVRON_DOWN
        iconAtStart = false
        buttonSize = GlassButtonSize.MD
        onClick = { openDropdown() }
    }

    override fun onDetachedFromWindow() {
        activeOverlay?.dismissImmediate()
        activeOverlay = null
        super.onDetachedFromWindow()
    }

    private fun openDropdown() {
        if (activeOverlay != null) {
            activeOverlay?.dismiss()
            return
        }
        if (options.isEmpty()) return

        val p = GlassConfig.palette
        val pad = dpPx(6f)
        val itemH = dpPx(44f)
        val screenW = resources.displayMetrics.widthPixels
        val screenH = resources.displayMetrics.heightPixels

        // Measure actual option widths so short lists stay sleek & compact while long versions fit cleanly
        measurePaint.textSize = context.glassSp(14.5f)
        var maxLabelPx = 0f
        for (opt in options) {
            val w = measurePaint.measureText(opt)
            if (w > maxLabelPx) maxLabelPx = w
        }
        val checkSlotPx = dpPx(24f)
        val rowPadPx = dpPx(28f)
        val idealW = (maxLabelPx + checkSlotPx + rowPadPx + pad * 2f + dpPx(8f)).toInt()
        val minW = maxOf(width, dpPx(148f))
        val maxW = minOf(screenW - dpPx(32f), dpPx(300f))
        val totalW = idealW.coerceIn(minW, maxW.coerceAtLeast(minW))

        val rawContentH = itemH * options.size + pad * 2
        val maxPanelH = minOf(dpPx(308f), (screenH * 0.44f).toInt().coerceAtLeast(dpPx(180f)))
        val totalH = rawContentH.coerceAtMost(maxPanelH)

        val list = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }

        val overlayHolder = arrayOfNulls<GlassPopupOverlay>(1)
        val activeRowBg = withAlpha(p.accent, if (p.isDark) 0.22f else 0.13f)
        val activeRowStroke = withAlpha(p.accent, if (p.isDark) 0.42f else 0.24f)

        options.forEachIndexed { i, opt ->
            val selected = (i == selectedIndex)
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dpPx(12f), 0, dpPx(12f), 0)
                if (selected) {
                    background = GradientDrawable().apply {
                        // Concentric corner radius: 20dp panel corner - 6dp pad = 14dp exact match!
                        cornerRadius = dpPx(14f).toFloat()
                        setColor(activeRowBg)
                        setStroke(dpPx(1f).coerceAtLeast(1), activeRowStroke)
                    }
                }
                setOnClickListener {
                    glassHapticClick()
                    selectedIndex = i
                    onOptionSelected?.invoke(i, opt)
                    overlayHolder[0]?.dismiss()
                }
            }

            val labelTv = TextView(context).apply {
                text = opt
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                typeface = if (selected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                setTextColor(if (selected) p.accent else p.text)
                maxLines = 1
                isSingleLine = true
                ellipsize = TextUtils.TruncateAt.END
            }
            val checkTv = TextView(context).apply {
                text = if (selected) "✓" else ""
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(p.accent)
                gravity = Gravity.END or Gravity.CENTER_VERTICAL
                visibility = if (selected) View.VISIBLE else View.GONE
            }

            row.addView(labelTv, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(checkTv, LinearLayout.LayoutParams(dpPx(20f), LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                leftMargin = dpPx(6f)
            })
            list.addView(row, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, itemH))
        }

        val content: View = if (rawContentH > totalH) {
            ScrollView(context).apply {
                isVerticalScrollBarEnabled = true
                overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
                addView(
                    list,
                    FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    )
                )
            }
        } else {
            list
        }

        val overlay = GlassPopupOverlay(
            context = context,
            anchorView = this,
            opening = GlassPopupOpening.STRETCH,
            panelWidthPx = totalW,
            panelHeightPx = totalH,
            contentView = content,
            onDismissed = { activeOverlay = null }
        )
        overlayHolder[0] = overlay
        activeOverlay = overlay
        overlay.show()
    }
}
