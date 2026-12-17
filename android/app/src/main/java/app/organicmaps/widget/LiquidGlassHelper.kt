package app.organicmaps.widget

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.RuntimeShader
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityManager
import android.view.animation.DecelerateInterpolator
import androidx.annotation.DrawableRes
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import app.organicmaps.R
import com.google.android.material.floatingactionbutton.FloatingActionButton

/**
 * Adaptive Liquid Glass styling helper for View/XML surfaces over native SurfaceView maps.
 * Uses layered translucent drawables, specular rims, optional API 33+ AGSL sheen on panels,
 * and automatic high-contrast / power-save / low-RAM / reduced-motion fallbacks.
 */
object LiquidGlassHelper {
    private const val PRESS_SCALE = 0.965f
    private const val PRESS_DURATION_MS = 130L
    private const val HIGH_TEXT_CONTRAST_KEY = "high_text_contrast_enabled"

    private const val AGSL_SPECULAR_SHEEN = """
        uniform float2 uSize;
        uniform float4 uHighlight;
        half4 main(float2 fragCoord) {
            float2 uv = fragCoord / max(uSize, float2(1.0));
            float topRim = smoothstep(0.28, 0.0, uv.y);
            float diag = smoothstep(0.85, 0.0, abs(uv.x * 0.65 + uv.y * 0.35 - 0.35));
            float intensity = clamp(topRim * 0.72 + diag * 0.22, 0.0, 1.0);
            return half4(uHighlight.rgb * intensity, uHighlight.a * intensity);
        }
    """

    @JvmStatic
    fun isHighContrastOrPowerSave(context: Context): Boolean {
        val powerManager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        if (powerManager?.isPowerSaveMode == true) return true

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
        val context = view.context
        val useFallback = isHighContrastOrPowerSave(context)
        val baseDrawable = ContextCompat.getDrawable(
            context,
            if (useFallback) fallbackDrawableRes else glassDrawableRes,
        )
        if (baseDrawable != null) {
            if (!useFallback && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val radiusPx = cornerRadiusDp * context.resources.displayMetrics.density
                val sheen = SpecularSheenDrawable(radiusPx)
                view.background = LayerDrawable(arrayOf(baseDrawable, sheen))
            } else {
                view.background = baseDrawable
            }
        }
        view.backgroundTintList = null
        view.elevation = elevationDp * context.resources.displayMetrics.density
        view.clipToOutline = cornerRadiusDp > 0f
    }

    @JvmStatic
    fun applyGlassFab(fab: FloatingActionButton) {
        val context = fab.context
        val useFallback = isHighContrastOrPowerSave(context)
        val fillColor = ContextCompat.getColor(
            context,
            if (useFallback) R.color.liquid_glass_surface_fallback else R.color.liquid_glass_fab_tint,
        )
        val strokeColor = ContextCompat.getColor(
            context,
            if (useFallback) R.color.liquid_glass_border_fallback else R.color.liquid_glass_fab_stroke,
        )
        fab.backgroundTintList = ColorStateList.valueOf(fillColor)
        fab.compatElevation = 6f * context.resources.displayMetrics.density
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val density = context.resources.displayMetrics.density
            val defaultSizePx = 56f * density
            val cornerSize = fab.shapeAppearanceModel.topLeftCornerSize.getCornerSize(
                RectF(0f, 0f, defaultSizePx, defaultSizePx),
            )
            val rim = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = cornerSize
                setColor(android.graphics.Color.TRANSPARENT)
                setStroke((1f * density).toInt().coerceAtLeast(1), strokeColor)
            }
            fab.foreground = rim
        }
        attachLiquidPress(fab)
    }

    @SuppressLint("ClickableViewAccessibility")
    @JvmStatic
    fun attachLiquidPress(view: View) {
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
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.animate()
                        .scaleX(1f)
                        .scaleY(1f)
                        .setDuration(PRESS_DURATION_MS)
                        .setInterpolator(interpolator)
                        .start()
                }
            }
            false
        }
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private class SpecularSheenDrawable(private val cornerRadiusPx: Float) : Drawable() {
        private val shader = RuntimeShader(AGSL_SPECULAR_SHEEN)
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.shader = this@SpecularSheenDrawable.shader
        }
        private val rect = RectF()

        override fun onBoundsChange(bounds: android.graphics.Rect) {
            super.onBoundsChange(bounds)
            rect.set(bounds)
            shader.setFloatUniform("uSize", bounds.width().toFloat(), bounds.height().toFloat())
            shader.setFloatUniform("uHighlight", 1f, 1f, 1f, 0.16f)
        }

        override fun draw(canvas: Canvas) {
            if (rect.isEmpty) return
            if (cornerRadiusPx > 0f) {
                canvas.drawRoundRect(rect, cornerRadiusPx, cornerRadiusPx, paint)
            } else {
                canvas.drawRect(rect, paint)
            }
        }

        override fun setAlpha(alpha: Int) {
            paint.alpha = alpha
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            paint.colorFilter = colorFilter
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }
}
