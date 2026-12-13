package com.miko.ghost.xposed.glass

import android.graphics.Color
import android.graphics.RuntimeShader

object LiquidGlassShader {

    private const val REFRACTION_RATIO = 0.18f
    private const val MAX_EDGE_PX = 40f
    private const val DISPERSION = 0.06f
    // 1.0 = no saturation boost. The original value was 1.15, which made colours behind the notifications look stronger.
    private const val SATURATION = 1.10f
    // Width of the rim band in screen px (the solid white core is about a quarter of it, the rest falls off). It was
    // 2.5, which read as a hairline; the glass reference has a crisp line, so it is wider now and fades out toward the
    // two dark corners (top right and bottom left).
    private const val RIM_WIDTH = 7f
    // The interior glare is sized from the short side of the shape, capped here (screen px) so a big panel keeps a
    // corner-sized glare instead of a glare as large as the panel.
    private const val GLOW_MAX_PX = 190f

    private const val SOURCE = """
        uniform shader image;
        uniform float2 origin;
        uniform float2 size;
        uniform float4 radii;
        uniform float refraction;
        uniform float edge;
        uniform float dispersion;
        uniform float rim;
        uniform float rimWidth;
        uniform float overlay;
        uniform float reflection;
        uniform float shadow;
        uniform float saturation;
        uniform float4 dim;
        uniform float join;
        uniform float2 joinOrigin;
        uniform float2 joinSize;
        uniform float4 joinRadii;
        uniform float2 lightDir;
        uniform float glow;

        // Look of the three light layers, fitted against the reference render (rim / reflection / shadow).
        // Rim: a crisp line that is brightest on the two corners the light axis points at (top-left = light,
        // bottom-right = bounce with the default light) and fades out toward the other two corners.
        const float RIM_LIGHT = 0.9;
        const float RIM_BOUNCE = 0.95;
        const float RIM_TAPER_LO = 0.06;
        const float RIM_TAPER_HI = 0.9;
        const float RIM_TAPER_W = 0.0;
        // Share of the rim band that stays at full strength before it falls off (a flat-topped line, not a smear).
        const float RIM_FLAT = 0.25;
        // Reflection: a soft elliptical glare near the corner opposite the light (top-right by default), a core and
        // a wide halo, plus a narrow glow on the inner edge that faces the light.
        const float GLARE_CORE = 0.44;
        const float GLARE_CORE_K = 1.39;
        const float GLARE_HALO = 0.12;
        const float GLARE_HALO_K = 0.10;
        const float GLARE_AX0 = 0.34;
        const float GLARE_AX1 = 0.48;
        const float GLARE_AY0 = 0.36;
        const float GLARE_AY1 = 0.12;
        const float GLARE_RX0 = 0.30;
        const float GLARE_RX1 = 0.67;
        const float GLARE_RY = 0.38;
        const float EDGE_GLOW = 0.26;
        // Shadow: inner shade under the edge that faces the light (strong) and a faint band above the opposite edge.
        // Both are measured in "edge" units (the refraction band) and never reach the middle of the shape.
        const float TOP_SHADE = 0.08;
        const float TOP_OFFSET = 2.4;
        const float TOP_SOFT = 1.1;
        const float BOTTOM_SHADE = 0.032;
        const float BOTTOM_OFFSET = 2.4;
        const float BOTTOM_SOFT = 0.85;

        float corner(float2 a, float r) {
            float2 q = r - a;
            float k = max(min(edge * 0.5, r), 1.0);
            float h = clamp(0.5 + 0.5 * (q.y - q.x) / k, 0.0, 1.0);
            float inside = mix(q.x, q.y, h) + k * h * (1.0 - h);
            return length(max(q, 0.0)) + min(inside, 0.0) - r;
        }

        float roundedBox(float2 p, float2 boxSize, float4 corners) {
            float2 far = boxSize - p;
            float d = corner(p, corners.x);
            d = max(d, corner(float2(far.x, p.y), corners.y));
            d = max(d, corner(far, corners.z));
            return max(d, corner(float2(p.x, far.y), corners.w));
        }

        float shape(float2 coord) {
            float d = roundedBox(coord - origin, size, radii);
            if (join > 0.5) d = min(d, roundedBox(coord - joinOrigin, joinSize, joinRadii));
            return d;
        }

        // Interior glare of the reflection layer. Measured from the corner on the far side of the light, in units of
        // the short side (capped by glow): the anchor moves along the long axis as the shape gets longer, so a pill
        // keeps its glare near the end cap while a square or circle keeps it up in the corner. Tall shapes swap axes.
        float glare(float2 pos, float2 away, float d) {
            float hc = max(min(min(size.x, size.y), glow), 1.0);
            float s = clamp((max(size.x, size.y) / hc - 1.0) / 2.6, 0.0, 1.0);
            float2 cs = float2(away.x > 0.0 ? size.x - pos.x : pos.x, away.y > 0.0 ? size.y - pos.y : pos.y);
            if (size.y > size.x) cs = cs.yx;
            float2 anchor = hc * float2(GLARE_AX0 + GLARE_AX1 * s, GLARE_AY0 + GLARE_AY1 * s);
            float2 g = (cs - anchor) / (hc * float2(GLARE_RX0 + GLARE_RX1 * s, GLARE_RY));
            float r2 = dot(g, g);
            float v = GLARE_CORE * exp(-GLARE_CORE_K * r2) + GLARE_HALO * exp(-GLARE_HALO_K * r2);
            return v * (1.0 - 0.5 * (1.0 - smoothstep(0.0, max(edge * 0.6, 1.0), -d)));
        }

        half4 main(float2 coord) {
            float d = shape(coord);
            float2 pos = coord - origin;
            // Sign pattern of the light: (-1, -1) = from the top-left with the default light. It follows the view's
            // own transform (see GlassLight), so rotated or mirrored views keep the same look.
            float2 flip = float2(lightDir.x < 0.0 ? -1.0 : 1.0, lightDir.y < 0.0 ? -1.0 : 1.0);
            // Deeper inside the shape than the refraction band, the rim and the inner shade reach, nothing bends the
            // image or shades it, so the result is the plain backdrop sample plus the interior glare. Most of a big
            // card is like that: it skips the extra shape() evaluations and three of the four image samples.
            float reach = max(max(edge * (max(TOP_OFFSET, BOTTOM_OFFSET) + 0.1), 1.0), rimWidth);
            if (d <= -reach) {
                if (overlay > 0.5) return half4(0.0);
                half4 plain = image.eval(coord);
                half plainLuma = dot(plain.rgb, half3(0.2126, 0.7152, 0.0722));
                plain.rgb = clamp(mix(half3(plainLuma), plain.rgb, half(saturation)), 0.0, 1.0);
                plain.rgb = mix(plain.rgb, half3(dim.rgb), half(dim.a));
                plain.a = clamp(plain.a, 0.0, 1.0);
                half sheen = half(clamp(reflection * glare(pos, float2(-flip.x, flip.y), d), 0.0, 1.0));
                plain.rgb += (half3(plain.a) - plain.rgb) * sheen;
                plain.rgb = clamp(plain.rgb, 0.0, plain.a);
                if (plain.a < 0.02) return half4(0.0);
                return plain;
            }

            float2 e = float2(1.0, 0.0);
            float2 normal = float2(
                shape(coord + e.xy) - shape(coord - e.xy),
                shape(coord + e.yx) - shape(coord - e.yx)
            );
            normal = normal / max(length(normal), 0.0001);

            float band = clamp(1.0 + d / max(edge, 1.0), 0.0, 1.0);
            float bend = band * band * band;
            float2 offset = -normal * refraction * bend;
            // Rim, glow and shade belong to the inside of the shape only. Pixels the clip path still paints beyond the
            // rounded box (d > 0) must not get the full-strength highlight, or they read as a thick outer border.
            float within = 1.0 - smoothstep(0.0, 1.0, d);

            // Rim. The brightness is a gradient across the box along the light diagonal, measured in the box's own
            // 0..1 coordinates: full on the light corner and on the opposite (bounce) corner, nothing on the other
            // two. The line also gets thinner as it fades, which is what makes the ends taper to a point.
            float2 q = (pos / max(size, float2(1.0)) - 0.5) * flip;
            float diagonal = q.x + q.y;
            float taper = smoothstep(RIM_TAPER_LO, RIM_TAPER_HI, abs(diagonal));
            float rimWide = rimWidth * (1.0 - RIM_TAPER_W + RIM_TAPER_W * taper);
            float rimLit = rim * taper * (diagonal > 0.0 ? RIM_LIGHT : RIM_BOUNCE) * (1.0 - smoothstep(RIM_FLAT * rimWide, rimWide, -d)) * within;

            // Reflection, edge part: a narrow glow just inside the edge that faces the light.
            float light = clamp(dot(normal, lightDir), 0.0, 1.0);
            float edgeLit = reflection * EDGE_GLOW * band * band * within * light;

            // Shadow. An inner shadow is the part of the shape that is not covered by a copy of itself moved along
            // the light axis. Using the shape's own distance field for that (instead of its normal) keeps it smooth
            // all the way in and leaves the sides that run along the light axis without any shade.
            float2 axis = abs(lightDir.y) >= abs(lightDir.x) ? float2(0.0, -flip.y) : float2(-flip.x, 0.0);
            float dLit = shape(coord - axis * (edge * TOP_OFFSET));
            float dFar = shape(coord + axis * (edge * BOTTOM_OFFSET));
            float shade = TOP_SHADE * smoothstep(-edge * TOP_SOFT, edge * TOP_SOFT, dLit - edge * TOP_SOFT)
                + BOTTOM_SHADE * smoothstep(-edge * BOTTOM_SOFT, edge * BOTTOM_SOFT, dFar - edge * BOTTOM_SOFT);
            float darkAmount = shadow * shade * within;

            if (overlay > 0.5) {
                // The overlay is painted over the content, so it only carries the thin parts (rim, edge glow and the
                // shade right at the edge), never the interior glare.
                half highlight = half(clamp(rimLit + edgeLit, 0.0, 1.0));
                half darken = half(clamp(darkAmount * band * band, 0.0, 1.0));
                return half4(highlight, highlight, highlight, clamp(highlight + darken, 0.0, 1.0));
            }

            // One sample serves both green and alpha (they were two identical image.eval calls).
            half4 centre = image.eval(coord + offset);
            half4 color;
            color.r = image.eval(coord + offset * (1.0 + dispersion)).r;
            color.g = centre.g;
            color.b = image.eval(coord + offset * (1.0 - dispersion)).b;
            color.a = centre.a;
            half luma = dot(color.rgb, half3(0.2126, 0.7152, 0.0722));
            color.rgb = clamp(mix(half3(luma), color.rgb, half(saturation)), 0.0, 1.0);
            color.rgb = mix(color.rgb, half3(dim.rgb), half(dim.a));
            // The glare lights the backdrop that is there (a blend toward white, so it can never clip); it does not
            // add opacity where there is none.
            half sheen = half(clamp(reflection * glare(pos, float2(-flip.x, flip.y), d), 0.0, 1.0));
            color.rgb += (half3(color.a) - color.rgb) * sheen;

            // Black shade first, then the white light on top of it (premultiplied "over"), which is the layer order of
            // the reference: the rim line stays fully white even where the inner shade runs under it. A plain add
            // would clip to white on any bright backdrop.
            half dark = half(clamp(darkAmount, 0.0, 1.0));
            half lit = half(clamp(rimLit + edgeLit, 0.0, 1.0));
            color.rgb *= (1.0 - dark);
            color.a = dark + color.a * (1.0 - dark);
            color.rgb = half3(lit) + color.rgb * (1.0 - lit);
            color.a = lit + color.a * (1.0 - lit);
            color.rgb = clamp(color.rgb, 0.0, color.a);
            if (color.a < 0.02) return half4(0.0);
            return color;
        }
    """

    fun create(): RuntimeShader = RuntimeShader(SOURCE)

    fun join(shader: RuntimeShader, join: GlassJoin, offset: Float, scale: Float) {
        val rect = join.rect
        if (rect.isEmpty) return
        val width = rect.width() * scale
        val height = rect.height() * scale
        val radii = join.radii
        val topLeft = radii[0].coerceAtLeast(0f) * scale
        val topRight = radii[2].coerceAtLeast(0f) * scale
        val bottomRight = radii[4].coerceAtLeast(0f) * scale
        val bottomLeft = radii[6].coerceAtLeast(0f) * scale
        val fit = fitScale(width, height, topLeft, topRight, bottomRight, bottomLeft)
        shader.setFloatUniform("join", 1f)
        shader.setFloatUniform("joinOrigin", offset + rect.left * scale, offset + rect.top * scale)
        shader.setFloatUniform("joinSize", width, height)
        shader.setFloatUniform("joinRadii", topLeft * fit, topRight * fit, bottomRight * fit, bottomLeft * fit)
    }

    fun update(
        shader: RuntimeShader,
        originX: Float,
        originY: Float,
        width: Float,
        height: Float,
        radii: FloatArray,
        tint: Int,
        style: LiquidGlassStyle,
        resolution: Float = 1f,
        lightX: Float = GlassLight.defaultX,
        lightY: Float = GlassLight.defaultY
    ) {
        shader.setFloatUniform("lightDir", lightX, lightY)
        val base = (minOf(width, height) * REFRACTION_RATIO).coerceAtMost(MAX_EDGE_PX * resolution)
        shader.setFloatUniform("origin", originX, originY)
        shader.setFloatUniform("size", width, height)
        val topLeft = radii[0].coerceAtLeast(0f)
        val topRight = radii[1].coerceAtLeast(0f)
        val bottomRight = radii[2].coerceAtLeast(0f)
        val bottomLeft = radii[3].coerceAtLeast(0f)
        val fit = fitScale(width, height, topLeft, topRight, bottomRight, bottomLeft)
        shader.setFloatUniform("radii", topLeft * fit, topRight * fit, bottomRight * fit, bottomLeft * fit)
        shader.setFloatUniform("refraction", base * style.refraction)
        shader.setFloatUniform("edge", base.coerceAtLeast(1f))
        shader.setFloatUniform("dispersion", DISPERSION)
        shader.setFloatUniform("rim", style.rim)
        shader.setFloatUniform("overlay", if (style.overlay) 1f else 0f)
        shader.setFloatUniform("rimWidth", (RIM_WIDTH * resolution * style.rimWidth).coerceAtLeast(0.5f))
        shader.setFloatUniform("reflection", style.reflection)
        shader.setFloatUniform("shadow", style.shadow)
        shader.setFloatUniform("saturation", SATURATION)
        shader.setFloatUniform("glow", GLOW_MAX_PX * resolution)
        shader.setFloatUniform("join", 0f)
        val dimmed = withDim(tint, style.dim)
        shader.setFloatUniform(
            "dim",
            Color.red(dimmed) / 255f,
            Color.green(dimmed) / 255f,
            Color.blue(dimmed) / 255f,
            Color.alpha(dimmed) / 255f
        )
    }

    // The tint laid over a black layer of alpha [dim] (source-over). The shader mixes one colour into the backdrop,
    // and mix(mix(c, black, d), tint, a) is the same as mixing the combined colour computed here, so the dim stays
    // independent of the tint colour and never stacks into the tint alpha twice.
    private fun withDim(tint: Int, dim: Float): Int {
        if (dim <= 0f) return tint
        val black = dim.coerceAtMost(1f)
        val top = Color.alpha(tint) / 255f
        val alpha = top + black * (1f - top)
        if (alpha <= 0f) return tint
        fun channel(value: Int): Int = ((value * top) / alpha).toInt().coerceIn(0, 255)
        return Color.argb(
            (alpha * 255f).toInt().coerceIn(0, 255),
            channel(Color.red(tint)),
            channel(Color.green(tint)),
            channel(Color.blue(tint))
        )
    }

    private fun fitScale(width: Float, height: Float, topLeft: Float, topRight: Float, bottomRight: Float, bottomLeft: Float): Float {
        var scale = 1f
        scale = minOf(scale, sideScale(width, topLeft + topRight))
        scale = minOf(scale, sideScale(height, topRight + bottomRight))
        scale = minOf(scale, sideScale(width, bottomRight + bottomLeft))
        scale = minOf(scale, sideScale(height, bottomLeft + topLeft))
        return scale
    }

    private fun sideScale(side: Float, sum: Float): Float = if (sum > side && sum > 0f) side / sum else 1f
}
