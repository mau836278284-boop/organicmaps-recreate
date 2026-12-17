package app.organicmaps.widget

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.ActivityManager
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Outline
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.Drawable
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.view.MotionEvent
import android.view.View
import android.view.ViewOutlineProvider
import android.view.accessibility.AccessibilityManager
import android.view.animation.DecelerateInterpolator
import androidx.annotation.ColorInt
import androidx.annotation.DrawableRes
import androidx.core.content.ContextCompat
import app.organicmaps.R
import com.google.android.material.floatingactionbutton.FloatingActionButton

/**
 * Coordinates optical Liquid Glass rendering across panels, pills, tinted CTA buttons, and FABs.
 * Uses GPU RenderEffect blur + AGSL SDF lens refraction on API 33+, RenderEffect blur on API 31-32,
 * and automatic accessibility / power-save / low-RAM / pre-API-31 drawables.
 */
object LiquidGlassHelper {
    private const val PRESS_SCALE = 0.96f
    private const val PRESS_DURATION_MS = 150L
    private const val HIGH_TEXT_CONTRAST_KEY = "high_text_contrast_enabled"

    @JvmStatic
    fun isHighContrastOrPowerSave(context: Context): Boolean {
        val highContrast = runCatching {
            Settings.Secure.getInt(context.contentResolver, HIGH_TEXT_CONTRAST_KEY, 0) == 1
        }.getOrDefault(false)
        if (highContrast) return true

        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        return am?.isLowRamDevice == true
    }

    @JvmStatic
    fun areAnimationsReduced(context: Context): Boolean {
        if (isHighContrastOrPowerSave(context)) return true
        val powerManager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        if (powerManager?.isPowerSaveMode == true) return true
        val scale = runCatching {
            Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1.0f)
        }.getOrDefault(1.0f)
        if (scale <= 0f) return true
        val a11y = context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
        return a11y?.isEnabled == true && a11y.isTouchExplorationEnabled
    }

    @JvmStatic
    fun applyGlassSurface(
        view: View,
        @DrawableRes glassDrawableRes: Int,
        @DrawableRes fallbackDrawableRes: Int,
        cornerRadiusDp: Float = 24f,
        elevationDp: Float = 10f,
    ) {
        val isTopOnlySheet = glassDrawableRes == R.drawable.bg_liquid_glass_sheet
        val isPill = glassDrawableRes == R.drawable.bg_liquid_glass_dock ||
            glassDrawableRes == R.drawable.routing_toolbar_pill_bg ||
            glassDrawableRes == R.drawable.bg_liquid_glass_close_button
        val isClear = isPill || glassDrawableRes == R.drawable.bg_liquid_glass_close_button

        val config = LiquidGlassRenderer.GlassConfig(
            blurRadiusDp = if (isClear) 16f else 22f,
            bevelDp = if (isClear) 15f else 18f,
            refractDp = if (isClear) 22f else 20f,
            dispersion = if (isClear) 0.30f else 0.24f,
            saturationPct = if (isClear) 126f else 124f,
            adaptiveTint = true,
            regularStrength = if (isClear) 0f else 1f,
            fixedTintColor = Color.TRANSPARENT,
            dimAmount = if (isClear) 0.01f else 0.02f,
            radiusTopLeftDp = cornerRadiusDp,
            radiusTopRightDp = cornerRadiusDp,
            radiusBottomRightDp = if (isTopOnlySheet) 0f else cornerRadiusDp,
            radiusBottomLeftDp = if (isTopOnlySheet) 0f else cornerRadiusDp,
            pillMode = isPill,
            useTiltLight = true,
        )
        applyGlassPanel(view, config, glassDrawableRes, fallbackDrawableRes, elevationDp)
    }

    @JvmStatic
    fun applyGlassTintedButton(
        view: View,
        @ColorInt tintColor: Int,
        @DrawableRes glassDrawableRes: Int,
        @DrawableRes fallbackDrawableRes: Int,
        cornerRadiusDp: Float = 22f,
        elevationDp: Float = 4f,
    ) {
        val config = LiquidGlassRenderer.GlassConfig(
            blurRadiusDp = 14f,
            bevelDp = 14f,
            refractDp = 18f,
            dispersion = 0.26f,
            saturationPct = 120f,
            adaptiveTint = false,
            fixedTintColor = Color.TRANSPARENT,
            glassTintColor = tintColor,
            dimAmount = 0.0f,
            radiusTopLeftDp = cornerRadiusDp,
            radiusTopRightDp = cornerRadiusDp,
            radiusBottomRightDp = cornerRadiusDp,
            radiusBottomLeftDp = cornerRadiusDp,
            pillMode = true,
            useTiltLight = true,
        )
        val renderer = applyGlassPanel(view, config, glassDrawableRes, fallbackDrawableRes, elevationDp)
        attachLiquidPress(view, renderer)
    }

    internal fun applyGlassPanel(
        view: View,
        config: LiquidGlassRenderer.GlassConfig,
        @DrawableRes glassDrawableRes: Int,
        @DrawableRes fallbackDrawableRes: Int,
        elevationDp: Float,
    ): LiquidGlassRenderer? {
        val context = view.context
        val useFallback = isHighContrastOrPowerSave(context) || Build.VERSION.SDK_INT < Build.VERSION_CODES.S
        val fallback = ContextCompat.getDrawable(
            context,
            if (isHighContrastOrPowerSave(context)) fallbackDrawableRes else glassDrawableRes,
        )

        val renderer: LiquidGlassRenderer?
        if (!useFallback && fallback != null) {
            renderer = LiquidGlassRenderer(view, config)
            val drawable = LiquidGlassBackgroundDrawable(renderer, fallback)
            view.background = drawable
            bindLifecycle(view, renderer)
            configureOutline(view, config)
        } else {
            renderer = null
            unbindLifecycle(view)
            if (fallback != null) view.background = fallback
            view.clipToOutline = config.radiusTopLeftDp > 0f &&
                config.radiusBottomLeftDp > 0f &&
                config.radiusBottomRightDp > 0f
        }

        view.backgroundTintList = null
        view.elevation = elevationDp * context.resources.displayMetrics.density
        return renderer
    }

    @JvmStatic
    fun applyGlassFab(fab: FloatingActionButton) {
        if (fab is LiquidGlassFab) {
            fab.refreshGlassAppearance()
            return
        }
        val context = fab.context
        val useFallback = isHighContrastOrPowerSave(context)
        val fillColor = ContextCompat.getColor(
            context,
            if (useFallback) R.color.liquid_glass_surface_fallback else R.color.liquid_glass_fab_tint,
        )
        fab.backgroundTintList = ColorStateList.valueOf(fillColor)
        attachLiquidPress(fab, null)
    }

    @JvmStatic
    fun attachLiquidPress(view: View) {
        val existingRenderer = (view.background as? LiquidGlassBackgroundDrawable)?.renderer
        attachLiquidPress(view, existingRenderer)
    }

    @SuppressLint("ClickableViewAccessibility")
    internal fun attachLiquidPress(view: View, renderer: LiquidGlassRenderer?) {
        if (areAnimationsReduced(view.context)) return
        val interpolator = DecelerateInterpolator()
        view.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.animate()
                        .scaleX(PRESS_SCALE)
                        .scaleY(PRESS_SCALE)
                        .setDuration(PRESS_DURATION_MS)
                        .setInterpolator(interpolator)
                        .start()
                    animateRendererPress(v, renderer, true, event.x, event.y)
                }
                MotionEvent.ACTION_MOVE -> {
                    if (renderer != null) {
                        renderer.touchX = event.x
                        renderer.touchY = event.y
                        v.invalidate()
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.animate()
                        .scaleX(1f)
                        .scaleY(1f)
                        .setDuration(PRESS_DURATION_MS)
                        .setInterpolator(interpolator)
                        .start()
                    animateRendererPress(v, renderer, false, event.x, event.y)
                }
            }
            false
        }
    }

    private fun animateRendererPress(
        view: View,
        renderer: LiquidGlassRenderer?,
        pressed: Boolean,
        x: Float,
        y: Float,
    ) {
        if (renderer == null) return
        (view.getTag(R.id.liquid_glass_press_tag) as? ValueAnimator)?.cancel()
        if (pressed) {
            renderer.touchX = x
            renderer.touchY = y
        }
        val anim = ValueAnimator.ofFloat(renderer.pressAmount, if (pressed) 1f else 0f).apply {
            duration = if (pressed) 140L else 260L
            interpolator = DecelerateInterpolator()
            addUpdateListener { a ->
                val v = a.animatedValue as Float
                renderer.pressAmount = v
                renderer.touchAmp = v * 0.85f
                view.invalidate()
            }
        }
        view.setTag(R.id.liquid_glass_press_tag, anim)
        anim.start()
    }

    private fun regularTintColor(context: Context): Int {
        return ContextCompat.getColor(context, R.color.liquid_glass_surface)
    }

    private fun configureOutline(view: View, config: LiquidGlassRenderer.GlassConfig) {
        if (config.pillMode ||
            (config.radiusTopLeftDp == config.radiusBottomLeftDp && config.radiusTopLeftDp > 0f) ||
            (config.radiusTopLeftDp > 0f && config.radiusBottomLeftDp == 0f)
        ) {
            view.outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(v: View, outline: Outline) {
                    val w = v.width
                    val h = v.height
                    if (w <= 0 || h <= 0) return
                    val density = v.resources.displayMetrics.density
                    val radius = if (config.pillMode) {
                        minOf(w, h) * 0.5f
                    } else {
                        config.radiusTopLeftDp * density
                    }
                    if (config.radiusBottomLeftDp == 0f && config.radiusTopLeftDp > 0f) {
                        outline.setRoundRect(0, 0, w, h + radius.toInt(), radius)
                    } else {
                        outline.setRoundRect(0, 0, w, h, radius)
                    }
                }
            }
            view.clipToOutline = true
        } else {
            view.outlineProvider = ViewOutlineProvider.BACKGROUND
            view.clipToOutline = false
        }
    }

    private fun bindLifecycle(view: View, renderer: LiquidGlassRenderer) {
        unbindLifecycle(view)
        val listener = object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) = renderer.onAttached()
            override fun onViewDetachedFromWindow(v: View) = renderer.onDetached()
        }
        view.setTag(R.id.liquid_glass_attach_tag, listener to renderer)
        view.addOnAttachStateChangeListener(listener)
        if (view.isAttachedToWindow) renderer.onAttached()
    }

    private fun unbindLifecycle(view: View) {
        val pair = view.getTag(R.id.liquid_glass_attach_tag) as? Pair<*, *> ?: return
        val listener = pair.first as? View.OnAttachStateChangeListener
        val renderer = pair.second as? LiquidGlassRenderer
        if (listener != null) view.removeOnAttachStateChangeListener(listener)
        renderer?.onDetached()
        view.setTag(R.id.liquid_glass_attach_tag, null)
    }

    internal class LiquidGlassBackgroundDrawable(
        val renderer: LiquidGlassRenderer,
        private val fallback: Drawable,
    ) : Drawable() {
        override fun onBoundsChange(bounds: Rect) {
            super.onBoundsChange(bounds)
            fallback.bounds = bounds
        }

        override fun draw(canvas: Canvas) {
            val w = bounds.width()
            val h = bounds.height()
            if (!renderer.draw(canvas, w, h)) {
                fallback.draw(canvas)
            }
        }

        override fun setAlpha(alpha: Int) {
            fallback.alpha = alpha
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            fallback.colorFilter = colorFilter
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }
}
