package dev.liquidglass.components

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import dev.liquidglass.core.GlassBackdropLayout
import dev.liquidglass.core.GlassChoreographerTicker
import dev.liquidglass.core.GlassConfig
import dev.liquidglass.core.GlassIconType
import dev.liquidglass.core.GlassIcons
import dev.liquidglass.core.GlassMaterial
import dev.liquidglass.core.GlassMath
import dev.liquidglass.core.GlassOptics
import dev.liquidglass.core.GlassRenderer
import dev.liquidglass.core.GlassSurface
import dev.liquidglass.core.MutableGlassDrawParams
import dev.liquidglass.core.SpringParams
import dev.liquidglass.core.SpringState
import dev.liquidglass.core.blendColor
import dev.liquidglass.core.dp
import dev.liquidglass.core.glassHapticTick
import dev.liquidglass.core.glassSp
import dev.liquidglass.core.withAlpha
import kotlin.math.abs

data class GlassTabItem(val label: String, val icon: GlassIconType)

/**
 * `GlassTabBar` (Navigate) — matches `glass-tab-bar.tsx` + `glass-tab-bar-motion.ts`:
 * - Resting selection is a quiet flat pill inside the frosted floating bar (`bg-black/[0.075]` light,
 *   `dark:bg-black/[0.34]` dark, `#0055B3` / `#7AC0FF` active accent) — NEVER punches through to raw page text!
 * - Pressing or dragging lifts the selection (`hang = 0.22s` minimum hold) into an overhanging clear
 *   magnifying lens (`+14dp` lift, `magnify = 0.12`, velocity squash/stretch) that bends the bar & tab icons/labels!
 * - Dragging inside or past any edge pulls and stretches the entire bar in 2D (`pullX` & `pullY`) with rubber-band resistance.
 *
 * Performance architecture (locked 60/120fps on both API 33+ and API 26–32):
 * - Caches the lifted lens's bar+accent texture in ping-pong double-buffered bitmaps (API 33+ only),
 *   re-baking ONLY when `(size, theme, surface, items, backdropGen)` actually changes — NEVER on spring
 *   animation frames! Pull/stretch transforms are applied via zero-cost `BitmapShader.setLocalMatrix()`.
 * - On API 26–32 fallback, skips offscreen bitmap creation completely and renders the magnified active
 *   lens directly on the hardware canvas.
 * - VSYNC-paced [GlassChoreographerTicker] with spike clamping, zero per-frame object/color/shader
 *   allocations, and zero wasted frames when a touch is held stationary.
 */
class GlassTabBar @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    var items: List<GlassTabItem> = listOf(
        GlassTabItem("Overview", GlassIconType.HOME),
        GlassTabItem("Controls", GlassIconType.SLIDERS),
        GlassTabItem("Pickers", GlassIconType.CALENDAR),
        GlassTabItem("Overlays", GlassIconType.LAYERS)
    )
        set(value) {
            field = value.ifEmpty { listOf(GlassTabItem("Home", GlassIconType.HOME)) }
            itemsVersion++
            selectedIndex = selectedIndex.coerceIn(0, field.lastIndex)
            posSpring.snap(selectedIndex.toFloat())
            invalidate()
        }

    private var selectedIndexField: Int = 0

    var selectedIndex: Int
        get() = selectedIndexField
        set(value) {
            setSelectedIndex(value, animate = true, notify = true)
        }

    /** Programmatically selects [index] with fine-grained control over animation and listener invocation. */
    fun setSelectedIndex(index: Int, animate: Boolean = true, notify: Boolean = true) {
        val next = index.coerceIn(0, maxOf(0, items.lastIndex))
        if (selectedIndexField == next) return
        internalSetSelectedIndex(next, animate, notify)
    }

    private fun internalSetSelectedIndex(next: Int, animate: Boolean, notify: Boolean) {
        selectedIndexField = next
        if (!animate || !isAttachedToWindow || GlassConfig.isReducedMotion()) {
            posSpring.snap(next.toFloat())
            invalidate()
        } else {
            raised = true
            raisedForSec = 0f
            lowering = true
            scheduleTick()
        }
        if (notify) {
            onTabSelected?.invoke(next)
        }
    }

    private var surfaceOverride: GlassSurface? = null
    var surface: GlassSurface
        get() = surfaceOverride ?: GlassConfig.defaultSurface
        set(value) {
            surfaceOverride = value
            invalidate()
        }

    var onTabSelected: ((Int) -> Unit)? = null

    private val renderer = GlassRenderer()
    private val pillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val pillRect = RectF()
    private val barClipRect = RectF()
    private val barClipPath = Path()
    private val lensClipPath = Path()
    private val backdropBakePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val surfaceWashPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        textSize = context.glassSp(10.5f)
    }

    // Zero-allocation reusable draw params
    private val barDrawParams = MutableGlassDrawParams()
    private val lensDrawParams = MutableGlassDrawParams()
    private val lensTexMatrix = Matrix()

    // Ping-pong 2-slot cached lens texture (API 33+ only): zero CPU redraw / GPU upload during spring frames!
    private var lensBmps: Array<Bitmap>? = null
    private var lensCanvases: Array<Canvas>? = null
    private var lensShaders: Array<BitmapShader>? = null
    private var lensPairs: Array<GlassBackdropLayout.BackdropPair>? = null
    private var activeLensSlot = 0

    private var itemsVersion = 0
    private var bakedW = 0
    private var bakedH = 0
    private var bakedDark = false
    private var bakedSurface: GlassSurface? = null
    private var bakedItemsVersion = -1
    private var bakedBackdropGen = Long.MIN_VALUE

    // Exact period springs from `glass-tab-bar-motion.ts`: omega = 2*PI / response
    private val settleParams = SpringParams(omega = 15.71f, zeta = 0.85f) // response 0.40, damping 0.85
    private val followParams = SpringParams(omega = 31.42f, zeta = 0.85f) // response 0.20, damping 0.85
    private val riseParams = SpringParams(omega = 25.13f, zeta = 1.0f)    // response 0.25, damping 1.0
    private val fadeParams = SpringParams(omega = 15.71f, zeta = 1.0f)    // response 0.40, damping 1.0
    private val barHoldParams = SpringParams(omega = 20.5f, zeta = 0.625f)
    private val barReleaseParams = SpringParams(omega = 17.4f, zeta = 0.55f)

    private val posSpring = SpringState(0f, 0f)
    private val pullXSpring = SpringState(0f, 0f)
    private val pullYSpring = SpringState(0f, 0f)
    private val barGrowSpring = SpringState(1f, 0f)
    private val liftSpring = SpringState(0f, 0f)
    private val clearSpring = SpringState(0f, 0f)

    private var held = false
    private var dragged = false
    private var raised = false
    private var lowering = false
    private var raisedForSec = 0f
    private var downX = 0f
    private var downY = 0f
    private var downIdx = 0
    private var dragPos = 0f
    private var pullTargetX = 0f
    private var pullTargetY = 0f
    private var lastHapticIdx = -1

    private val ticker = GlassChoreographerTicker { dt, _ ->
        val rm = GlassConfig.isReducedMotion()
        val goalPos = if (held && dragged) dragPos else if (held) downIdx.toFloat() else selectedIndexField.toFloat()
        val m1 = posSpring.step(goalPos, if (held && dragged) followParams else settleParams, dt, rm)

        if (raised) raisedForSec += dt
        val nearTarget = abs(posSpring.x - goalPos) < 0.10f
        if (!held && nearTarget && raisedForSec >= 0.22f) {
            raised = false
            lowering = false
        }

        val m2 = liftSpring.step(if (raised) 1f else 0f, riseParams, dt, rm)
        val m3 = clearSpring.step(if (raised) 1f else 0f, if (raised) riseParams else fadeParams, dt, rm)
        val barSp = if (held) barHoldParams else barReleaseParams
        val m4 = pullXSpring.step(if (held) pullTargetX else 0f, barSp, dt, rm)
        val m5 = pullYSpring.step(if (held) pullTargetY else 0f, barSp, dt, rm)
        val m6 = barGrowSpring.step(if (held) 1.022f else 1f, barSp, dt, rm)

        invalidate()
        // Stop ticking when finger is held completely still and all springs have settled!
        m1 || m2 || m3 || m4 || m5 || m6 || (!held && raised)
    }

    private val themeListener: () -> Unit = {
        bakedBackdropGen = Long.MIN_VALUE
        invalidate()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        GlassConfig.addThemeListener(themeListener)
    }

    override fun onDetachedFromWindow() {
        GlassConfig.removeThemeListener(themeListener)
        ticker.stop()
        lensBmps = null
        lensCanvases = null
        lensShaders = null
        lensPairs = null
        bakedBackdropGen = Long.MIN_VALUE
        super.onDetachedFromWindow()
    }

    private fun scheduleTick() {
        ticker.start()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val marginH = dp(18f)
        val barH = dp(62f)
        val barTop = (height - barH) * 0.5f
        val innerW = (width - marginH * 2f).coerceAtLeast(1f)
        val segW = innerW / items.size.coerceAtLeast(1)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                held = true
                dragged = false
                downX = event.x
                downY = event.y
                val rel = event.x - marginH
                val raw = ((rel - segW * 0.5f) / segW).coerceIn(0f, items.lastIndex.toFloat())
                downIdx = Math.round(raw).coerceIn(0, items.lastIndex)
                dragPos = downIdx.toFloat()
                pullTargetX = 0f
                pullTargetY = 0f
                raised = true
                lowering = false
                raisedForSec = 0f
                lastHapticIdx = downIdx
                glassHapticTick()
                parent?.requestDisallowInterceptTouchEvent(true)
                scheduleTick()
            }
            MotionEvent.ACTION_MOVE -> {
                if (!held) return false
                if (!dragged && (abs(event.x - downX) > dp(3f) || abs(event.y - downY) > dp(3f))) {
                    dragged = true
                }
                val relX = event.x - marginH
                val relY = event.y - barTop
                val raw = (relX - segW * 0.5f) / segW
                dragPos = raw.coerceIn(0f, items.lastIndex.toFloat())

                // Exact `pullTo` law from `glass-tab-bar-motion.ts`: 25% inside bar, 100% outside bar, rubber-banded up to 26dp
                val startRelX = downX - marginH
                val startRelY = downY - barTop
                val wayX = relX - startRelX
                val insideX = relX.coerceIn(0f, innerW) - startRelX.coerceIn(0f, innerW)
                val effDx = kotlin.math.sign(wayX) * (abs(wayX) - 0.75f * abs(insideX))
                val wayY = relY - startRelY
                val insideY = relY.coerceIn(0f, barH) - startRelY.coerceIn(0f, barH)
                val effDy = kotlin.math.sign(wayY) * (abs(wayY) - 0.75f * abs(insideY))

                pullTargetX = GlassMath.rubberBand(effDx, dp(26f), 0.55f)
                pullTargetY = GlassMath.rubberBand(effDy, dp(16f), 0.55f)

                val idx = Math.round(dragPos).coerceIn(0, items.lastIndex)
                if (idx != lastHapticIdx) {
                    glassHapticTick()
                    lastHapticIdx = idx
                }
                scheduleTick()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (!held) return false
                val choose = event.actionMasked == MotionEvent.ACTION_UP
                val nextIdx = if (dragged) Math.round(dragPos).coerceIn(0, items.lastIndex) else downIdx
                held = false
                dragged = false
                pullTargetX = 0f
                pullTargetY = 0f
                lowering = true
                lastHapticIdx = -1
                parent?.requestDisallowInterceptTouchEvent(false)
                if (choose) {
                    if (nextIdx != selectedIndexField) {
                        internalSetSelectedIndex(nextIdx, animate = true, notify = true)
                    } else {
                        onTabSelected?.invoke(nextIdx)
                    }
                }
                scheduleTick()
            }
        }
        return true
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val h = dp(96f).toInt()
        setMeasuredDimension(
            resolveSize(dp(348f).toInt(), widthMeasureSpec),
            resolveSize(h, heightMeasureSpec)
        )
    }

    private fun ensureLensTexture(
        barW: Float,
        barH: Float,
        barSurface: GlassSurface,
        pair: GlassBackdropLayout.BackdropPair?
    ): GlassBackdropLayout.BackdropPair? {
        val p = GlassConfig.palette
        val gen = pair?.generation ?: -1L
        val existingBmps = lensBmps
        val sizeChanged = existingBmps == null || existingBmps[0].width != width || existingBmps[0].height != height
        val needsRebake = sizeChanged ||
            bakedW != width || bakedH != height ||
            bakedDark != p.isDark ||
            bakedSurface != barSurface ||
            bakedItemsVersion != itemsVersion ||
            bakedBackdropGen != gen

        if (sizeChanged) {
            val b0 = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            val b1 = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            val s0 = BitmapShader(b0, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
            val s1 = BitmapShader(b1, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
            lensBmps = arrayOf(b0, b1)
            lensCanvases = arrayOf(Canvas(b0), Canvas(b1))
            lensShaders = arrayOf(s0, s1)
            lensPairs = arrayOf(
                GlassBackdropLayout.BackdropPair(s0, s0, isFullScreen = false, generation = 0L),
                GlassBackdropLayout.BackdropPair(s1, s1, isFullScreen = false, generation = 0L)
            )
            activeLensSlot = 0
        }

        if (needsRebake) {
            val bmps = lensBmps ?: return null
            val canvases = lensCanvases ?: return null
            val nextSlot = (activeLensSlot + 1) and 1
            val bmp = bmps[nextSlot]
            val c = canvases[nextSlot]
            bmp.eraseColor(Color.TRANSPARENT)

            // Bake resting (un-stretched) bar surface + vibrant accent icons/labels ONCE.
            // Any rubber-band pull/stretch is applied on GPU via `BitmapShader.setLocalMatrix()`!
            val restCx = width * 0.5f
            val restCy = height * 0.5f
            barClipRect.set(restCx - barW * 0.5f, restCy - barH * 0.5f, restCx + barW * 0.5f, restCy + barH * 0.5f)
            barClipPath.reset()
            barClipPath.addRoundRect(barClipRect, barH * 0.5f, barH * 0.5f, Path.Direction.CW)

            c.save()
            c.clipPath(barClipPath)
            if (pair != null) {
                backdropBakePaint.shader = pair.frost
                c.drawRect(barClipRect, backdropBakePaint)
                backdropBakePaint.shader = null
            }
            // Match the frosted/liquid outer bar face brightness seamlessly so lifting has zero pop.
            val washColor = when {
                barSurface == GlassSurface.LIQUID && p.isDark -> withAlpha(DARK_BAR_WASH, 0.42f)
                barSurface == GlassSurface.LIQUID -> withAlpha(Color.WHITE, 0.36f)
                p.isDark -> withAlpha(DARK_BAR_WASH, 0.52f)
                else -> withAlpha(Color.WHITE, 0.58f)
            }
            surfaceWashPaint.color = washColor
            c.drawRect(barClipRect, surfaceWashPaint)

            // Draw all tab icons & labels in vibrant active accent color so whichever item passes
            // through the magnifying clear glass lens gleams in active color!
            val accentCol = if (p.isDark) ACCENT_DARK else ACCENT_LIGHT
            val rowIn = dp(8f)
            val segW = (barW - rowIn * 2f) / items.size.coerceAtLeast(1)
            val rowLeft = restCx - barW * 0.5f + rowIn
            val fm = labelPaint.fontMetrics
            val textBaseOff = dp(15.5f) - (fm.ascent + fm.descent) * 0.5f
            val iconY = restCy - dp(8.5f)
            val iconSz = dp(21f)
            val iconStroke = dp(1.9f)
            val labelY = restCy + textBaseOff - dp(2.5f)
            labelPaint.color = accentCol
            for (i in items.indices) {
                val item = items[i]
                val cx = rowLeft + segW * (i + 0.5f)
                GlassIcons.draw(c, item.icon, cx, iconY, iconSz, accentCol, iconStroke)
                c.drawText(item.label, cx, labelY, labelPaint)
            }
            c.restore()

            activeLensSlot = nextSlot
            bakedW = width
            bakedH = height
            bakedDark = p.isDark
            bakedSurface = barSurface
            bakedItemsVersion = itemsVersion
            bakedBackdropGen = gen
        }

        return lensPairs?.get(activeLensSlot)
    }

    private fun drawItemsOnCanvas(
        canvas: Canvas,
        barCx: Float,
        barCy: Float,
        barW: Float,
        sx: Float,
        up: Float,
        forceAccent: Boolean
    ) {
        val p = GlassConfig.palette
        val accentCol = if (p.isDark) ACCENT_DARK else ACCENT_LIGHT
        val inactiveCol = withAlpha(p.text, if (p.isDark) 0.68f else 0.62f)
        val rowIn = dp(8f) * sx
        val segW = (barW * sx - rowIn * 2f) / items.size.coerceAtLeast(1)
        val rowLeft = barCx - (barW * sx) * 0.5f + rowIn
        val fm = labelPaint.fontMetrics
        val textBaseOff = dp(15.5f) - (fm.ascent + fm.descent) * 0.5f
        val iconY = barCy - dp(8.5f)
        val iconSz = dp(21f)
        val iconStroke = dp(1.9f)
        val labelY = barCy + textBaseOff - dp(2.5f)

        for (i in items.indices) {
            val item = items[i]
            val cx = rowLeft + segW * (i + 0.5f)
            val col = if (forceAccent) {
                accentCol
            } else if (up >= 0.25f) {
                inactiveCol
            } else {
                val dist = abs(posSpring.x - i)
                val active = (1f - dist).coerceIn(0f, 1f)
                blendColor(inactiveCol, accentCol, active)
            }
            GlassIcons.draw(canvas, item.icon, cx, iconY, iconSz, col, iconStroke)
            labelPaint.color = col
            canvas.drawText(item.label, cx, labelY, labelPaint)
        }
    }

    override fun onDraw(canvas: Canvas) {
        if (width <= 0 || height <= 0) return
        val d = resources.displayMetrics.density
        val p = GlassConfig.palette
        val marginH = dp(18f)
        val barH = dp(62f)
        val barW = (width - marginH * 2f).coerceAtLeast(dp(120f))

        val pxOff = pullXSpring.x
        val pyOff = pullYSpring.x
        val strain = ((abs(pxOff) - abs(pyOff)) / barW).coerceIn(-0.08f, 0.08f)
        val sx = (barGrowSpring.x + strain).coerceAtLeast(0.9f)
        val sy = (barGrowSpring.x - strain).coerceAtLeast(0.9f)
        val barCx = width * 0.5f + pxOff
        val barCy = height * 0.5f + pyOff

        val rowIn = dp(8f) * sx
        val pillOver = dp(4f)
        val segW = (barW * sx - rowIn * 2f) / items.size.coerceAtLeast(1)
        val rowLeft = barCx - (barW * sx) * 0.5f + rowIn

        val up = clearSpring.x.coerceIn(0f, 1f)
        val lift = liftSpring.x.coerceIn(0f, 1.15f)
        val vel = abs(posSpring.v).coerceAtMost(3.5f)
        val flexX = 1f + vel * 0.032f
        val flexY = 1f - vel * 0.016f

        val lensCx = rowLeft + segW * (posSpring.x + 0.5f)
        val basePillHw = segW * 0.5f + pillOver * 0.5f
        val basePillHh = (barH * sy - dp(8f)) * 0.5f
        val liftGrowPx = dp(14f) * lift
        val lensHw = (basePillHw + liftGrowPx * 0.5f) * flexX
        val lensHh = (basePillHh + liftGrowPx * 0.5f) * flexY

        val effectiveSurface = surface
        val barSurface = if (effectiveSurface == GlassSurface.LIQUID) GlassSurface.LIQUID else GlassSurface.FROSTED
        val useAgsl = renderer.isUsingAgsl && canvas.isHardwareAccelerated
        // Never force backdrop re-capture on tab bar spring ticks — static backdrop stays cached!
        val pair = if (useAgsl) {
            GlassBackdropLayout.findNearest(this)?.getBackdropPairFor(this, forceRefresh = false)
        } else {
            null
        }

        // 1. Outer floating glass bar (zero-alloc MutableGlassDrawParams!)
        // When `surface == LIQUID`, use `FROSTED` when only blurred band capture is active or keep LIQUID;
        // note that resting (`up <= 0.015f`) draws directly via FAST_FROSTED_AGSL with ZERO lensBmps work!
        barDrawParams.viewWidth = width.toFloat()
        barDrawParams.viewHeight = height.toFloat()
        barDrawParams.centerX = barCx
        barDrawParams.centerY = barCy
        barDrawParams.halfW = barW * 0.5f
        barDrawParams.halfH = barH * 0.5f
        barDrawParams.stretchX = sx
        barDrawParams.stretchY = sy
        barDrawParams.cornerRadius = barH * 0.5f
        barDrawParams.density = d
        barDrawParams.surface = barSurface
        barDrawParams.material = GlassMaterial.CLEAR
        barDrawParams.tintColor = Color.TRANSPARENT
        barDrawParams.tintMix = 0f
        barDrawParams.setOptics(GlassOptics.forSurface(barSurface))
        barDrawParams.bevelDp = 14f
        barDrawParams.refractionDp = 6f
        barDrawParams.frostAmount = if (barSurface == GlassSurface.LIQUID) 0.22f else 1.0f
        barDrawParams.palette = p
        barDrawParams.pointerStrength = 0f
        barDrawParams.lightMix = 0f
        barDrawParams.shadowOffset = 8f
        barDrawParams.shadowSoft = 18f
        barDrawParams.shadowOpacity = if (p.isDark) 0.20f else 0.11f
        barDrawParams.backFallbackColor = null
        barDrawParams.frostCover = 0f
        barDrawParams.floating = false
        barDrawParams.squircle = false
        renderer.drawLens(canvas, barDrawParams, pair)

        // 2. Resting selection pill (flat translucent fill — NEVER samples raw page backdrop!)
        val pillOpacity = (1f - up).coerceIn(0f, 1f)
        if (pillOpacity > 0.01f) {
            pillRect.set(lensCx - basePillHw, barCy - basePillHh, lensCx + basePillHw, barCy + basePillHh)
            pillPaint.color = if (barSurface == GlassSurface.LIQUID && p.isDark) {
                withAlpha(Color.WHITE, 0.12f * pillOpacity)
            } else {
                withAlpha(Color.BLACK, (if (p.isDark) 0.34f else 0.075f) * pillOpacity)
            }
            canvas.drawRoundRect(pillRect, basePillHh, basePillHh, pillPaint)
        }

        // 3. Tab icons & labels on bar
        drawItemsOnCanvas(canvas, barCx, barCy, barW, sx, up, forceAccent = false)

        // 4. Lifted overhanging magnifying clear glass lens
        if (up > 0.015f) {
            lensDrawParams.viewWidth = width.toFloat()
            lensDrawParams.viewHeight = height.toFloat()
            lensDrawParams.centerX = lensCx
            lensDrawParams.centerY = barCy
            lensDrawParams.halfW = lensHw
            lensDrawParams.halfH = lensHh
            lensDrawParams.stretchX = 1f
            lensDrawParams.stretchY = 1f
            lensDrawParams.cornerRadius = lensHh
            lensDrawParams.density = d
            lensDrawParams.surface = GlassSurface.CLEAR
            lensDrawParams.material = GlassMaterial.CLEAR
            lensDrawParams.tintColor = Color.TRANSPARENT
            lensDrawParams.tintMix = 0f
            lensDrawParams.setOptics(GlassOptics.LENS_CAPSULE)
            lensDrawParams.bevelDp = 14f
            lensDrawParams.refractionDp = 6.5f * up
            lensDrawParams.magnification = 0.12f * lift.coerceIn(0f, 1f)
            lensDrawParams.dispersion = 0.16f * up
            lensDrawParams.frostAmount = 0f
            lensDrawParams.palette = p
            lensDrawParams.pointerX = 0f
            lensDrawParams.pointerY = 0f
            lensDrawParams.pointerStrength = 0.08f * up
            lensDrawParams.pointerRadius = lensHw * 1.4f
            lensDrawParams.lightMix = 0f
            lensDrawParams.shadowOffset = 5f * up
            lensDrawParams.shadowSoft = 10f * up
            lensDrawParams.shadowOpacity = (if (p.isDark) 0.18f else 0.10f) * up
            lensDrawParams.backFallbackColor = if (p.isDark) LENS_FALLBACK_DARK else LENS_FALLBACK_LIGHT
            lensDrawParams.frostCover = 0f
            lensDrawParams.floating = false
            lensDrawParams.squircle = false

            if (useAgsl) {
                val lensPair = ensureLensTexture(barW, barH, barSurface, pair)
                if (lensPair != null) {
                    // Apply bar pull/stretch transform cleanly on GPU via shader matrix (0 CPU draw / 0 upload!)
                    lensTexMatrix.reset()
                    lensTexMatrix.setScale(sx, sy, width * 0.5f, height * 0.5f)
                    lensTexMatrix.postTranslate(pxOff, pyOff)
                    lensPair.sharp.setLocalMatrix(lensTexMatrix)
                    renderer.drawLens(canvas, lensDrawParams, lensPair)
                }
            } else {
                // API 26–32 hardware-accelerated specular fallback: zero offscreen bitmap allocation!
                renderer.drawLens(canvas, lensDrawParams, null as GlassBackdropLayout.BackdropPair?)
                lensClipPath.reset()
                pillRect.set(lensCx - lensHw, barCy - lensHh, lensCx + lensHw, barCy + lensHh)
                lensClipPath.addRoundRect(pillRect, lensHh, lensHh, Path.Direction.CW)
                val mag = 1f + 0.10f * lift.coerceIn(0f, 1f)
                canvas.save()
                canvas.clipPath(lensClipPath)
                canvas.scale(mag, mag, lensCx, barCy)
                drawItemsOnCanvas(canvas, barCx, barCy, barW, sx, up = 0f, forceAccent = true)
                canvas.restore()
            }
        }
    }

    companion object {
        private const val ACCENT_DARK = 0xFF7AC0FF.toInt()
        private const val ACCENT_LIGHT = 0xFF0055B3.toInt()
        private const val DARK_BAR_WASH = 0xFF1C1E24.toInt()
        private const val LENS_FALLBACK_DARK = 0xFF1D1F24.toInt()
        private const val LENS_FALLBACK_LIGHT = 0xFFECEEF2.toInt()
    }
}
