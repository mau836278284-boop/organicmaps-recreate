package app.organicmaps.widget

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.animation.DecelerateInterpolator
import androidx.core.content.ContextCompat
import app.organicmaps.R
import com.google.android.material.floatingactionbutton.FloatingActionButton

/**
 * FloatingActionButton subclass that renders real-time blurred & SDF-refracted Liquid Glass
 * directly behind the FAB icon while keeping all Material FAB APIs, badges, and tinting intact.
 */
open class LiquidGlassFab @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = com.google.android.material.R.attr.floatingActionButtonStyle,
) : FloatingActionButton(context, attrs, defStyleAttr) {

    private val renderer: LiquidGlassRenderer
    private val fallbackDrawable = GradientDrawable()
    private val boundsRectF = RectF()
    private var pressAnimator: ValueAnimator? = null
    private var isGlassInitialized = false

    init {
        val density = context.resources.displayMetrics.density
        val initConfig = LiquidGlassRenderer.GlassConfig(
            blurRadiusDp = 15f,
            bevelDp = 12f,
            refractDp = 18f,
            dispersion = 0.30f,
            rimSoftPx = 1.8f,
            falloff = 1.85f,
            specStrength = 0.95f,
            rimBandMaxPx = 6f,
            saturationPct = 122f,
            adaptiveTint = true,
            dimAmount = 0.03f,
            radiusTopLeftDp = 28f,
            radiusTopRightDp = 28f,
            radiusBottomRightDp = 28f,
            radiusBottomLeftDp = 28f,
            pillMode = false,
            useTiltLight = true,
        )
        renderer = LiquidGlassRenderer(this, initConfig)
        isGlassInitialized = true
        refreshGlassAppearance(width.coerceAtLeast((48 * density).toInt()), height.coerceAtLeast((48 * density).toInt()))
    }

    fun refreshGlassAppearance() {
        val density = resources.displayMetrics.density
        val w = width.coerceAtLeast((48 * density).toInt())
        val h = height.coerceAtLeast((48 * density).toInt())
        refreshGlassAppearance(w, h)
    }

    private fun refreshGlassAppearance(w: Int, h: Int) {
        if (!isGlassInitialized) return
        val density = resources.displayMetrics.density
        boundsRectF.set(0f, 0f, w.toFloat(), h.toFloat())
        val cornerPx = shapeAppearanceModel.topLeftCornerSize.getCornerSize(boundsRectF)
        val cornerDp = (cornerPx / density).coerceAtLeast(8f)
        val isCircle = cornerPx >= minOf(w, h) * 0.45f

        renderer.config = renderer.config.copy(
            radiusTopLeftDp = cornerDp,
            radiusTopRightDp = cornerDp,
            radiusBottomRightDp = cornerDp,
            radiusBottomLeftDp = cornerDp,
            pillMode = isCircle,
        )

        val useFallback = LiquidGlassHelper.isHighContrastOrPowerSave(context) ||
            Build.VERSION.SDK_INT < Build.VERSION_CODES.S
        val fillColor = ContextCompat.getColor(
            context,
            if (useFallback) R.color.liquid_glass_surface_fallback else R.color.liquid_glass_fab_tint,
        )
        val strokeColor = ContextCompat.getColor(
            context,
            if (useFallback) R.color.liquid_glass_border_fallback else R.color.liquid_glass_fab_stroke,
        )
        fallbackDrawable.apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = cornerPx
            setColor(fillColor)
            setStroke((1f * density).toInt().coerceAtLeast(1), strokeColor)
        }

        backgroundTintList = ColorStateList.valueOf(Color.TRANSPARENT)
        compatElevation = if (useFallback) 5f * density else 0f
        if (useFallback) {
            clipToOutline = true
        } else {
            stateListAnimator = null
            outlineProvider = null
        }
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w > 0 && h > 0) {
            refreshGlassAppearance(w, h)
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        renderer.onAttached()
    }

    override fun onDetachedFromWindow() {
        pressAnimator?.cancel()
        renderer.onDetached()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        if (!renderer.draw(canvas, width, height)) {
            fallbackDrawable.setBounds(0, 0, width, height)
            fallbackDrawable.draw(canvas)
        }
        super.onDraw(canvas)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(ev: MotionEvent): Boolean {
        val handled = super.onTouchEvent(ev)
        if (!LiquidGlassHelper.areAnimationsReduced(context)) {
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    animatePress(true, ev.x, ev.y)
                }
                MotionEvent.ACTION_MOVE -> {
                    renderer.touchX = ev.x
                    renderer.touchY = ev.y
                    invalidate()
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    animatePress(false, ev.x, ev.y)
                }
            }
        }
        return handled
    }

    private fun animatePress(pressed: Boolean, x: Float, y: Float) {
        val interpolator = DecelerateInterpolator()
        animate()
            .scaleX(if (pressed) 0.935f else 1f)
            .scaleY(if (pressed) 0.935f else 1f)
            .setDuration(if (pressed) 130L else 240L)
            .setInterpolator(interpolator)
            .start()

        pressAnimator?.cancel()
        if (pressed) {
            renderer.touchX = x
            renderer.touchY = y
        }
        pressAnimator = ValueAnimator.ofFloat(renderer.pressAmount, if (pressed) 1f else 0f).apply {
            duration = if (pressed) 140L else 260L
            this.interpolator = interpolator
            addUpdateListener { a ->
                val v = a.animatedValue as Float
                renderer.pressAmount = v
                renderer.touchAmp = v * 0.9f
                invalidate()
            }
            start()
        }
    }
}
