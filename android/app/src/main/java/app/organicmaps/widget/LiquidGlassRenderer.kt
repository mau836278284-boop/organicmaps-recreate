package app.organicmaps.widget

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RenderEffect
import android.graphics.RenderNode
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.os.Build
import android.util.Log
import android.view.View
import androidx.annotation.RequiresApi
import app.organicmaps.R
import app.organicmaps.sdk.MapView
import java.lang.ref.WeakReference
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/**
 * Real-time GPU optical Liquid Glass renderer modeled after Apple's iOS 26 material:
 * live backdrop capture -> RenderEffect Gaussian blur -> single-pass AGSL SDF rounded-rect optics
 * (bevel mirror refraction, chromatic dispersion, vibrancy + adaptive luminance tint, two-lobe specular rim).
 * Gracefully degrades to blur-only on API 31-32 and crisp translucent drawables on older/accessibility modes.
 */
internal class LiquidGlassRenderer(
    private val hostView: View,
    var config: GlassConfig,
) {
    data class GlassConfig(
        val blurRadiusDp: Float = 18f,
        val bevelDp: Float = 16f,
        val refractDp: Float = 20f,
        val dispersion: Float = 0.28f,
        val rimSoftPx: Float = 2.0f,
        val falloff: Float = 1.85f,
        val specStrength: Float = 0.92f,
        val rimBandMaxPx: Float = 8f,
        val saturationPct: Float = 118f,
        val adaptiveTint: Boolean = true,
        val regularStrength: Float = 0.0f,
        val fixedTintColor: Int = Color.TRANSPARENT,
        val glassTintColor: Int = Color.TRANSPARENT,
        val dimAmount: Float = 0.02f,
        val radiusTopLeftDp: Float = 24f,
        val radiusTopRightDp: Float = 24f,
        val radiusBottomRightDp: Float = 24f,
        val radiusBottomLeftDp: Float = 24f,
        val pillMode: Boolean = false,
        val useTiltLight: Boolean = true,
    )

    companion object {
        private const val TAG = "LiquidGlassRenderer"

        @Volatile
        private var shaderBroken = false

        private const val LENS_AGSL = """
            uniform shader content;
            uniform float  margin;
            uniform float2 viewSize;
            uniform float4 radii;
            uniform float  bevel;
            uniform float  refractPx;
            uniform float  falloff;
            uniform float  rimSoft;
            uniform float2 sampleLo;
            uniform float2 sampleHi;
            uniform float  dispersion;
            uniform float2 lightDir;
            uniform float  specStrength;
            uniform float  rimBandMax;
            uniform float4 tintColor;
            uniform float  adaptiveTint;
            uniform float  regularStrength;
            uniform float4 glassTint;
            uniform float  dimAmount;
            uniform float  satFactor;
            uniform float  press;
            uniform float2 touchPos;
            uniform float  touchAmp;

            float sdRoundedBox4(float2 p, float2 b, float4 r) {
                float rx = (p.x > 0.0) ? ((p.y > 0.0) ? r.z : r.y) : ((p.y > 0.0) ? r.w : r.x);
                rx = min(rx, min(b.x, b.y));
                float2 q = abs(p) - b + rx;
                return length(max(q, float2(0.0))) + min(max(q.x, q.y), 0.0) - rx;
            }

            half4 main(float2 coord) {
                float2 p = coord - float2(margin, margin);
                if (p.x < 0.0 || p.y < 0.0 || p.x > viewSize.x || p.y > viewSize.y) {
                    return half4(0.0);
                }
                float2 halfSize = viewSize * 0.5;
                float2 localP = p - halfSize;
                float d = sdRoundedBox4(localP, halfSize, radii);

                float cov = clamp(0.5 - d / 1.5, 0.0, 1.0);
                if (cov <= 0.004) {
                    return half4(0.0);
                }

                float2 n = float2(
                    sdRoundedBox4(localP + float2(1.0, 0.0), halfSize, radii) - sdRoundedBox4(localP - float2(1.0, 0.0), halfSize, radii),
                    sdRoundedBox4(localP + float2(0.0, 1.0), halfSize, radii) - sdRoundedBox4(localP - float2(0.0, 1.0), halfSize, radii)
                );
                float nLen = length(n);
                n = (nLen > 0.0001) ? (n / nLen) : float2(0.0, -1.0);

                float t = clamp(-d / max(bevel, 1.0), 0.0, 1.0);
                float gB = pow(5.0, -falloff);
                float slope = (pow(1.0 + 4.0 * t, -falloff) - gB) / max(1.0 - gB, 0.0001);

                float refr = refractPx * (1.0 + 0.55 * press);
                float2 offset = -n * (slope * refr);

                if (touchAmp > 0.001) {
                    float2 tp = p - touchPos;
                    float tr = length(tp);
                    float sigma = max(max(halfSize.x, halfSize.y), 1.0);
                    float bump = touchAmp * exp(-(tr * tr) / (sigma * sigma * 0.30));
                    if (tr > 1.0) {
                        offset -= (tp / tr) * (bump * refr * 0.45);
                    }
                }

                float2 cR = clamp(coord + offset * (1.0 - dispersion * slope), sampleLo, sampleHi);
                float2 cG = clamp(coord + offset, sampleLo, sampleHi);
                float2 cB = clamp(coord + offset * (1.0 + dispersion * slope), sampleLo, sampleHi);

                float3 col;
                if (rimSoft > 0.01 && slope > 0.001) {
                    float2 sm = n * (rimSoft * slope);
                    float2 cR1 = clamp(cR - sm, sampleLo, sampleHi);
                    float2 cR2 = clamp(cR + sm, sampleLo, sampleHi);
                    float2 cG1 = clamp(cG - sm, sampleLo, sampleHi);
                    float2 cG2 = clamp(cG + sm, sampleLo, sampleHi);
                    float2 cB1 = clamp(cB - sm, sampleLo, sampleHi);
                    float2 cB2 = clamp(cB + sm, sampleLo, sampleHi);
                    col = float3(
                        (content.eval(cR).r + content.eval(cR1).r + content.eval(cR2).r) / 3.0,
                        (content.eval(cG).g + content.eval(cG1).g + content.eval(cG2).g) / 3.0,
                        (content.eval(cB).b + content.eval(cB1).b + content.eval(cB2).b) / 3.0
                    );
                } else {
                    col = float3(content.eval(cR).r, content.eval(cG).g, content.eval(cB).b);
                }

                float lum = dot(col, float3(0.2126, 0.7152, 0.0722));
                if (satFactor <= 1.0) {
                    col = mix(float3(lum), col, satFactor);
                } else {
                    float satNow = max(col.r, max(col.g, col.b)) - min(col.r, min(col.g, col.b));
                    float room = 1.0 - smoothstep(0.2, 0.85, satNow);
                    float hl = 1.0 - smoothstep(0.75, 0.98, lum);
                    float amount = 1.0 + (satFactor - 1.0) * mix(0.3, 1.0, room * hl);
                    col = clamp(mix(float3(lum), col, amount), float3(0.0), float3(1.0));
                }

                if (adaptiveTint > 0.5) {
                    float lumT = dot(col, float3(0.2126, 0.7152, 0.0722));
                    float e = smoothstep(0.28, 0.72, lumT);
                    float3 darkFrost = float3(0.24, 0.30, 0.38);
                    float3 lightFrost = float3(0.95, 0.97, 1.00);
                    float darkAmt = mix(0.20, 0.32, regularStrength);
                    float lightAmt = mix(0.16, 0.34, regularStrength);
                    col = mix(col, mix(darkFrost, lightFrost, e), mix(darkAmt, lightAmt, e));
                } else {
                    col = mix(col, tintColor.rgb, tintColor.a);
                }
                col = col * (1.0 - dimAmount);

                if (glassTint.a > 0.002) {
                    float lumTint = dot(col, float3(0.2126, 0.7152, 0.0722));
                    float3 absorbed = col * mix(float3(1.0), glassTint.rgb, 0.75);
                    float3 scattered = glassTint.rgb * (0.48 + 0.25 * (1.0 - lumTint));
                    col = mix(col, clamp(absorbed + scattered, float3(0.0), float3(1.0)), glassTint.a);
                }

                float facing = dot(n, -lightDir);
                float lobeF = pow(max(facing, 0.0), 4.5);
                float lobeB = pow(max(-facing, 0.0), 4.5);

                float bandW = clamp(bevel * 0.32, 2.0, rimBandMax);
                float glowIn = clamp((-d - 1.0) / 2.0, 0.0, 1.0);
                float glow = glowIn * pow(clamp(1.0 - (-d - 3.0) / bandW, 0.0, 1.0), 1.5) * cov;
                float hair = clamp(1.0 - abs(d + 1.0) / 2.0, 0.0, 1.0) * cov;
                float spec = (hair * 0.78 * (lobeF + lobeB) + glow * 0.14 * lobeF) * specStrength * (1.0 - 0.30 * press);
                col = clamp(col + float3(spec), float3(0.0), float3(1.0));

                return half4(half3(col * cov), half(cov));
            }
        """
    }

    private var backdropRef: WeakReference<View>? = null
    private var attachedToBackdrop = false
    private val hostLoc = IntArray(2)
    private val backdropLoc = IntArray(2)
    private val baseFillPaint = Paint()

    private var renderNode: Any? = null
    private var shader: Any? = null
    private var lastBlurEffect: Any? = null
    private var lastBlurPx = -1f

    @Volatile
    private var invalidationQueued = false

    var pressAmount: Float = 0f
    var touchX: Float = 0f
    var touchY: Float = 0f
    var touchAmp: Float = 0f

    private val frameListener = Runnable {
        if (!invalidationQueued && hostView.isAttachedToWindow && hostView.isShown) {
            invalidationQueued = true
            hostView.postInvalidateOnAnimation()
        }
    }

    private val lightListener: () -> Unit = {
        if (!invalidationQueued && hostView.isAttachedToWindow && hostView.isShown) {
            invalidationQueued = true
            hostView.postInvalidateOnAnimation()
        }
    }

    fun onAttached() {
        findAndBindBackdrop()
        if (config.useTiltLight) {
            LiquidGlassLightSource.register(hostView.context, lightListener)
        }
    }

    fun onDetached() {
        val bd = backdropRef?.get()
        if (attachedToBackdrop && bd is MapView) {
            bd.removeFrameUpdateListener(frameListener)
        }
        attachedToBackdrop = false
        backdropRef = null
        LiquidGlassLightSource.unregister(lightListener)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            (renderNode as? RenderNode)?.discardDisplayList()
        }
        renderNode = null
        shader = null
        lastBlurEffect = null
    }

    private fun findAndBindBackdrop(): View? {
        val current = backdropRef?.get()
        if (current != null && current.isAttachedToWindow) {
            if (!attachedToBackdrop && current is MapView) {
                current.addFrameUpdateListener(frameListener)
                attachedToBackdrop = true
            }
            return current
        }

        val root = hostView.rootView ?: return null
        val target = root.findViewById<View>(R.id.map)
            ?: root.findViewById<View>(R.id.settings_backdrop)
            ?: return null

        backdropRef = WeakReference(target)
        if (target is MapView) {
            target.addFrameUpdateListener(frameListener)
            attachedToBackdrop = true
        }
        return target
    }

    fun draw(canvas: Canvas, width: Int, height: Int): Boolean {
        invalidationQueued = false
        if (width <= 0 || height <= 0 || !canvas.isHardwareAccelerated) return false
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return false
        if (LiquidGlassHelper.isHighContrastOrPowerSave(hostView.context)) return false

        val backdrop = findAndBindBackdrop() ?: return false
        if (backdrop.width <= 0 || backdrop.height <= 0) return false
        if (backdrop is MapView && !backdrop.isAvailable) return false

        hostView.getLocationInWindow(hostLoc)
        backdrop.getLocationInWindow(backdropLoc)
        val offsetX = (hostLoc[0] - backdropLoc[0]).toFloat()
        val offsetY = (hostLoc[1] - backdropLoc[1]).toFloat()

        val density = hostView.resources.displayMetrics.density
        val blurPx = (config.blurRadiusDp * density).coerceIn(1f, 72f)
        val margin = ceil(blurPx * 1.5f).toInt().coerceIn(8, 56)

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !shaderBroken) {
            drawAgslApi33(canvas, backdrop, width, height, offsetX, offsetY, margin, blurPx, density)
        } else {
            drawBlurFallbackApi31(canvas, backdrop, width, height, offsetX, offsetY, margin, blurPx, density)
        }
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun drawAgslApi33(
        canvas: Canvas,
        backdrop: View,
        width: Int,
        height: Int,
        offsetX: Float,
        offsetY: Float,
        margin: Int,
        blurPx: Float,
        density: Float,
    ): Boolean {
        val node = (renderNode as? RenderNode) ?: RenderNode("LiquidGlassLens").also { renderNode = it }
        val recW = width + 2 * margin
        val recH = height + 2 * margin

        val minSide = min(width, height).toFloat()
        val bevelPx = min(config.bevelDp * density, minSide * 0.42f).coerceAtLeast(2f)
        val refractPx = min(config.refractDp * density, minSide * 0.55f).coerceAtLeast(2f)

        val (tl, tr, br, bl) = if (config.pillMode) {
            val r = minSide * 0.5f
            floatArrayOf(r, r, r, r)
        } else {
            floatArrayOf(
                config.radiusTopLeftDp * density,
                config.radiusTopRightDp * density,
                config.radiusBottomRightDp * density,
                config.radiusBottomLeftDp * density,
            )
        }

        val effect = try {
            val sh = (shader as? RuntimeShader) ?: RuntimeShader(LENS_AGSL).also { shader = it }
            sh.setFloatUniform("margin", margin.toFloat())
            sh.setFloatUniform("viewSize", width.toFloat(), height.toFloat())
            sh.setFloatUniform("radii", tl, tr, br, bl)
            sh.setFloatUniform("bevel", bevelPx)
            sh.setFloatUniform("refractPx", refractPx)
            sh.setFloatUniform("falloff", config.falloff)
            sh.setFloatUniform("rimSoft", config.rimSoftPx)
            sh.setFloatUniform("sampleLo", margin + 1f, margin + 1f)
            sh.setFloatUniform("sampleHi", margin + width - 1f, margin + height - 1f)
            sh.setFloatUniform("dispersion", config.dispersion)
            val lx = if (config.useTiltLight) LiquidGlassLightSource.lightX else -0.52f
            val ly = if (config.useTiltLight) LiquidGlassLightSource.lightY else -0.85f
            sh.setFloatUniform("lightDir", lx, ly)
            sh.setFloatUniform("specStrength", config.specStrength)
            sh.setFloatUniform("rimBandMax", config.rimBandMaxPx)
            sh.setFloatUniform(
                "tintColor",
                Color.red(config.fixedTintColor) / 255f,
                Color.green(config.fixedTintColor) / 255f,
                Color.blue(config.fixedTintColor) / 255f,
                Color.alpha(config.fixedTintColor) / 255f,
            )
            sh.setFloatUniform("adaptiveTint", if (config.adaptiveTint) 1f else 0f)
            sh.setFloatUniform("regularStrength", config.regularStrength)
            sh.setFloatUniform(
                "glassTint",
                Color.red(config.glassTintColor) / 255f,
                Color.green(config.glassTintColor) / 255f,
                Color.blue(config.glassTintColor) / 255f,
                Color.alpha(config.glassTintColor) / 255f,
            )
            sh.setFloatUniform("dimAmount", config.dimAmount)
            sh.setFloatUniform("satFactor", config.saturationPct / 100f)
            sh.setFloatUniform("press", pressAmount)
            sh.setFloatUniform("touchPos", if (touchAmp > 0f) touchX else width * 0.5f, if (touchAmp > 0f) touchY else height * 0.5f)
            sh.setFloatUniform("touchAmp", touchAmp)

            val lensEffect = RenderEffect.createRuntimeShaderEffect(sh, "content")
            val blurEffect = if (lastBlurEffect != null && kotlin.math.abs(lastBlurPx - blurPx) < 0.1f) {
                lastBlurEffect as RenderEffect
            } else {
                RenderEffect.createBlurEffect(blurPx, blurPx, Shader.TileMode.CLAMP).also {
                    lastBlurEffect = it
                    lastBlurPx = blurPx
                }
            }
            RenderEffect.createChainEffect(lensEffect, blurEffect)
        } catch (t: Throwable) {
            Log.e(TAG, "AGSL Liquid Glass build failed, falling back", t)
            shaderBroken = true
            return false
        }

        node.setRenderEffect(effect)
        node.setPosition(-margin, -margin, width + margin, height + margin)
        val recCanvas = node.beginRecording(recW, recH)
        try {
            baseFillPaint.color = backdropFallbackFill(hostView.context)
            recCanvas.drawRect(0f, 0f, recW.toFloat(), recH.toFloat(), baseFillPaint)
            recCanvas.save()
            recCanvas.translate(margin - offsetX, margin - offsetY)
            backdrop.draw(recCanvas)
            recCanvas.restore()
        } finally {
            node.endRecording()
        }
        canvas.drawRenderNode(node)
        return true
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun drawBlurFallbackApi31(
        canvas: Canvas,
        backdrop: View,
        width: Int,
        height: Int,
        offsetX: Float,
        offsetY: Float,
        margin: Int,
        blurPx: Float,
        density: Float,
    ): Boolean {
        val node = (renderNode as? RenderNode) ?: RenderNode("LiquidGlassBlur").also { renderNode = it }
        val recW = width + 2 * margin
        val recH = height + 2 * margin
        val blurEffect = if (lastBlurEffect != null && kotlin.math.abs(lastBlurPx - blurPx) < 0.1f) {
            lastBlurEffect as RenderEffect
        } else {
            RenderEffect.createBlurEffect(blurPx, blurPx, Shader.TileMode.CLAMP).also {
                lastBlurEffect = it
                lastBlurPx = blurPx
            }
        }
        node.setRenderEffect(blurEffect)
        node.setPosition(-margin, -margin, width + margin, height + margin)
        val recCanvas = node.beginRecording(recW, recH)
        try {
            baseFillPaint.color = backdropFallbackFill(hostView.context)
            recCanvas.drawRect(0f, 0f, recW.toFloat(), recH.toFloat(), baseFillPaint)
            recCanvas.save()
            recCanvas.translate(margin - offsetX, margin - offsetY)
            backdrop.draw(recCanvas)
            recCanvas.restore()
        } finally {
            node.endRecording()
        }

        val minSide = min(width, height).toFloat()
        val r = if (config.pillMode) minSide * 0.5f else max(
            max(config.radiusTopLeftDp, config.radiusTopRightDp),
            max(config.radiusBottomLeftDp, config.radiusBottomRightDp),
        ) * density
        val save = canvas.save()
        if (r > 0f) {
            val path = android.graphics.Path().apply {
                addRoundRect(0f, 0f, width.toFloat(), height.toFloat(), r, r, android.graphics.Path.Direction.CW)
            }
            canvas.clipPath(path)
        } else {
            canvas.clipRect(0, 0, width, height)
        }
        canvas.drawRenderNode(node)
        canvas.restoreToCount(save)
        return true
    }

    private fun backdropFallbackFill(context: Context): Int {
        val night = (context.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES
        return if (night) 0xFF1A1E24.toInt() else 0xFFF2EFE9.toInt()
    }
}
