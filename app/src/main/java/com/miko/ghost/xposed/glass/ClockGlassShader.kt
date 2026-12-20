package com.miko.ghost.xposed.glass

import android.graphics.BitmapShader
import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import kotlin.math.max

internal object ClockGlassShader {

    const val CLOCK = "clock"
    const val WALLPAPER = "wallpaper"
    const val MASK = "mask"
    const val SHADOW_MASK = "shadowMask"
    const val REFRACTION_RATIO = 0.18f
    const val MAX_EDGE_DP = 9f
    const val MAX_REFRACTION_DP = 11f
    private const val DISPERSION = 0.06f

    // Drop shadow under the glass digits: standard deviation of the blur, how far it falls, and its opacity at the
    // default Shadow slider (100%). The slider scales the opacity, 0 switches the layer off.
    const val SHADOW_BLUR_DP = 14f
    const val SHADOW_OFFSET_DP = 7f
    const val SHADOW_OPACITY = 0.34f

    fun edge(shortSide: Float, density: Float): Float = minOf(shortSide * REFRACTION_RATIO, MAX_EDGE_DP * density)

    /** Blur sigma (view px) to pass to [ClockMasks.build]; 0 when the shadow is off. */
    fun shadowSigma(shadow: Float, density: Float): Float = if (shadow > 0f) SHADOW_BLUR_DP * density else 0f

    fun effect(
        shader: RuntimeShader,
        wallpaper: BitmapShader,
        mask: ClockMask,
        shortSide: Float,
        density: Float,
        refraction: Float,
        reflection: Float,
        rim: Float,
        tint: Float,
        saturation: Float,
        shadow: Float = 0f,
        viewWidth: Float = 0f,
        viewHeight: Float = 0f
    ): RenderEffect {
        shader.setInputShader(WALLPAPER, wallpaper)
        shader.setInputShader(MASK, mask.shader)
        // The child shader has to be set even when there is no shadow, so the glass mask stands in for it.
        val shadowShader = mask.shadow
        shader.setInputShader(SHADOW_MASK, shadowShader ?: mask.shader)
        shader.setFloatUniform("shadowOrigin", mask.shadowOriginX / mask.scale, mask.shadowOriginY / mask.scale)
        shader.setFloatUniform("shadowOffset", 0f, SHADOW_OFFSET_DP * density)
        shader.setFloatUniform("shadowAlpha", if (shadowShader == null) 0f else SHADOW_OPACITY * shadow)
        shader.setFloatUniform("viewSize", viewWidth, viewHeight)
        // The render effect cannot draw outside the view, so the shadow fades out before the view edge instead of
        // being cut off by it.
        shader.setFloatUniform("shadowFade", SHADOW_BLUR_DP * density * 1.5f)
        shader.setFloatUniform("maskOrigin", mask.originX / mask.scale, mask.originY / mask.scale)
        shader.setFloatUniform("maskScale", mask.scale)
        shader.setFloatUniform("maskRange", mask.range / mask.scale)
        shader.setFloatUniform("refraction", minOf(shortSide * REFRACTION_RATIO, MAX_REFRACTION_DP * density) * refraction)
        shader.setFloatUniform("edge", max(1f, edge(shortSide, density)))
        shader.setFloatUniform("dispersion", DISPERSION)
        shader.setFloatUniform("reflection", reflection)
        shader.setFloatUniform("rim", rim)
        shader.setFloatUniform("tint", tint)
        shader.setFloatUniform("saturation", saturation)
        return RenderEffect.createRuntimeShaderEffect(shader, CLOCK)
    }

    const val SOURCE = """
        uniform shader clock;
        uniform shader wallpaper;
        uniform shader mask;
        uniform shader shadowMask;
        uniform float2 maskOrigin;
        uniform float maskScale;
        uniform float maskRange;
        uniform float2 shadowOrigin;
        uniform float2 shadowOffset;
        uniform float shadowAlpha;
        uniform float2 viewSize;
        uniform float shadowFade;
        uniform float refraction;
        uniform float edge;
        uniform float dispersion;
        uniform float reflection;
        uniform float rim;
        uniform float tint;
        uniform float saturation;

        float maskDistance(float2 coord) {
            float m = mask.eval((coord - maskOrigin) * maskScale).a;
            return (0.5 - m) * 2.0 * maskRange;
        }

        // Soft black shadow of the digits, moved down. Premultiplied, so it can be put under whatever is drawn on top.
        half4 dropShadow(float2 position) {
            if (shadowAlpha <= 0.0) return half4(0.0);
            float s = shadowMask.eval((position - shadowOffset - shadowOrigin) * maskScale).a;
            float room = min(min(position.x, viewSize.x - position.x), min(position.y, viewSize.y - position.y));
            float fade = viewSize.x > 0.0 ? smoothstep(0.0, max(shadowFade, 1.0), room) : 1.0;
            return half4(0.0, 0.0, 0.0, half(clamp(s * shadowAlpha * fade, 0.0, 1.0)));
        }

        half4 main(float2 position) {
            half4 glyph = clock.eval(position);
            float d = maskDistance(position);
            half4 under = dropShadow(position);
            // The shape comes from the mask, not from the pixels the view drew: XOS paints its digits through a union
            // render effect, so the content layer stays transparent once the stock blur is switched off.
            float shape = clamp(0.5 - d, 0.0, 1.0);
            if (shape <= 0.001) return glyph + under * half(1.0 - glyph.a);
            float2 m = float2(2.0, 0.0);
            float2 normal = float2(
                maskDistance(position + m.xy) - maskDistance(position - m.xy),
                maskDistance(position + m.yx) - maskDistance(position - m.yx)
            );
            float width = min(edge, maskRange * 0.9);
            float strength = smoothstep(0.05, 0.4, length(normal));
            normal = normal / max(length(normal), 0.0001);

            float band = clamp(1.0 + d / max(width, 1.0), 0.0, 1.0) * smoothstep(2.0, -0.5, d);
            float bend = band * band * strength;
            float2 offset = -normal * refraction * bend;
            float2 tangent = float2(-normal.y, normal.x);
            float edgeBlur = bend * 3.0;

            half3 color = half3(0.0);
            if (edgeBlur > 0.05) {
                float2 rPos = position + offset * (1.0 + dispersion);
                float2 gPos = position + offset;
                float2 bPos = position + offset * (1.0 - dispersion);
                float2 s1 = tangent * edgeBlur;
                float2 s2 = normal * (edgeBlur * 0.6);
                color.r = (wallpaper.eval(rPos).r + wallpaper.eval(rPos + s1).r + wallpaper.eval(rPos - s1).r +
                    wallpaper.eval(rPos + s2).r + wallpaper.eval(rPos - s2).r) * 0.2;
                color.g = (wallpaper.eval(gPos).g + wallpaper.eval(gPos + s1).g + wallpaper.eval(gPos - s1).g +
                    wallpaper.eval(gPos + s2).g + wallpaper.eval(gPos - s2).g) * 0.2;
                color.b = (wallpaper.eval(bPos).b + wallpaper.eval(bPos + s1).b + wallpaper.eval(bPos - s1).b +
                    wallpaper.eval(bPos + s2).b + wallpaper.eval(bPos - s2).b) * 0.2;
            } else {
                color.r = wallpaper.eval(position + offset * (1.0 + dispersion)).r;
                color.g = wallpaper.eval(position + offset).g;
                color.b = wallpaper.eval(position + offset * (1.0 - dispersion)).b;
            }

            // Saturation of the backdrop seen through the glyph (1 = unchanged). Applied before the tint and the
            // highlights, so the rim stays white.
            half luma = dot(color, half3(0.2126, 0.7152, 0.0722));
            color = clamp(mix(half3(luma), color, half(saturation)), 0.0, 1.0);

            half3 glyphColor = mix(half3(1.0), glyph.rgb / max(glyph.a, half(0.001)), half(step(0.05, float(glyph.a))));
            color = mix(color, glyphColor, half(tint));

            float rimWidth = max(2.5, width * 0.4);
            float rimBand = smoothstep(-rimWidth, 0.0, d) * smoothstep(2.0, -0.5, d) * strength;
            float2 lightDir = normalize(float2(-0.65, -0.76));
            float topLeft = pow(clamp(dot(normal, lightDir), 0.0, 1.0), 1.5);
            float bottomRight = pow(clamp(dot(normal, -lightDir), 0.0, 1.0), 1.5);
            float specular = topLeft + bottomRight * 0.85;
            color += half3(rim * rimBand * (0.06 + 0.55 * specular));
            color += half3(reflection * bend * 0.16 * specular);
            color += half3(0.03);

            half4 glass = half4(clamp(color, 0.0, 1.0) * half(shape), half(shape)) + glyph * half(1.0 - shape);
            return glass + under * half(1.0 - glass.a);
        }
    """
}
