package com.miko.ghost.xposed.glass

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min

// Canvas version of the glass rim and reflection, drawn where the shader is not (switch tracks, button outlines, the
// rim laid over content). It follows the same look as LiquidGlassShader:
//   rim        a crisp near-white line whose brightness is a gradient along the box diagonal: full at the top left and
//              at the bottom right, gone at the two other corners (so it is not a vertical top-to-bottom fade),
//   reflection a soft glare in the upper right of the shape; on a long shape it slides toward the far end.
internal object GlassRim {

    private const val STROKE_DP = 1.1f
    private const val GLOW_STROKE_DP = 2.6f
    private const val GLOW_SCALE = 0.2f
    private const val LIGHT_ALPHA = 0.9f
    private const val BOUNCE_ALPHA = 0.95f
    private const val TAPER_LO = 0.06f
    private const val TAPER_HI = 0.9f
    private const val SEAM_ALPHA = 0.04f
    private const val SEAM_RADIUS_DP = 8f

    // The glare is drawn over a canvas that already has content, so it is weaker than in the shader (peak ~0.56 there).
    private const val GLARE_ALPHA = 0.5f
    private const val GLARE_MAX_DP = 140f
    private const val GLARE_RADIUS = 5f
    private const val GLARE_CORE = 0.44f
    private const val GLARE_CORE_K = 1.39f
    private const val GLARE_HALO = 0.12f
    private const val GLARE_HALO_K = 0.10f

    // Position of each gradient stop along the diagonal (0 = top left, 1 = bottom right) and the rim strength there.
    private val RIM_STOPS = FloatArray(13) { it / 12f }
    private val RIM_TAPER = FloatArray(13) { taper(RIM_STOPS[it]) }
    private val rimColors = IntArray(13)

    private val GLARE_STOPS = floatArrayOf(0f, 0.07f, 0.14f, 0.21f, 0.28f, 0.36f, 0.46f, 0.6f, 0.76f, 1f)
    private val GLARE_FALLOFF = FloatArray(GLARE_STOPS.size) { glareFalloff(GLARE_STOPS[it] * GLARE_RADIUS) }
    private val glareColors = IntArray(GLARE_STOPS.size)

    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
    }
    private val glarePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()
    private val rect = RectF()
    private val inner = RectF()
    private val matrix = Matrix()
    private var insetRadii = FloatArray(8)

    fun draw(canvas: Canvas, bounds: Rect, radii: FloatArray, density: Float, alpha: Float, sheen: Boolean = true, rim: Float = 1f, reflection: Float = 1f) {
        rect.set(bounds)
        draw(canvas, rect, radii, density, alpha, sheen, rim, reflection)
    }

    fun draw(canvas: Canvas, bounds: RectF, radii: FloatArray, density: Float, alpha: Float, sheen: Boolean = true, rim: Float = 1f, reflection: Float = 1f) {
        if (bounds.isEmpty || alpha <= 0f) return
        if (sheen && reflection > 0f) glare(canvas, bounds, radii, density, alpha * reflection)
        if (rim <= 0f) return
        stroke(canvas, bounds, radii, density, alpha * rim, LIGHT_ALPHA, BOUNCE_ALPHA, 0f)
    }

    fun drawSegment(canvas: Canvas, bounds: Rect, radii: FloatArray, density: Float, alpha: Float, rim: Float = 1f, reflection: Float = 1f) {
        if (bounds.isEmpty || alpha <= 0f) return
        val seam = SEAM_RADIUS_DP * density
        val openTop = maxOf(radii[0], radii[2]) <= seam
        val openBottom = maxOf(radii[4], radii[6]) <= seam
        rect.set(bounds)
        if (!openTop && reflection > 0f) glare(canvas, rect, radii, density, alpha * reflection)
        if (rim <= 0f) return
        stroke(
            canvas,
            rect,
            radii,
            density,
            alpha * rim,
            if (openTop) SEAM_ALPHA else LIGHT_ALPHA,
            if (openBottom) SEAM_ALPHA else BOUNCE_ALPHA,
            SEAM_ALPHA
        )
    }

    // Glow first (wide, low alpha), then the crisp line on top of it. Both use one diagonal gradient.
    private fun stroke(
        canvas: Canvas,
        bounds: RectF,
        radii: FloatArray,
        density: Float,
        strength: Float,
        topLeft: Float,
        bottomRight: Float,
        floor: Float
    ) {
        if (strength <= 0f || bounds.width() <= 0f || bounds.height() <= 0f) return
        for (i in rimColors.indices) {
            val side = if (RIM_STOPS[i] < 0.5f) topLeft else bottomRight
            rimColors[i] = white(max(floor, side * RIM_TAPER[i]) * strength)
        }
        // A unit gradient from (0,0) to (1,1), stretched over the box: its parameter is (u + v) / 2 in the box's own
        // coordinates, so the diagonal follows the shape the way the shader's does.
        val gradient = LinearGradient(0f, 0f, 1f, 1f, rimColors, RIM_STOPS, Shader.TileMode.CLAMP)
        matrix.setScale(bounds.width(), bounds.height())
        matrix.postTranslate(bounds.left, bounds.top)
        gradient.setLocalMatrix(matrix)
        strokePaint.shader = gradient
        strokeInside(canvas, bounds, radii, GLOW_STROKE_DP * density, (GLOW_SCALE * 255f).toInt())
        strokeInside(canvas, bounds, radii, STROKE_DP * density, 255)
        strokePaint.shader = null
        strokePaint.alpha = 255
    }

    // A stroke whose outer edge sits exactly on the bounds (the path runs along the middle of the stroke).
    private fun strokeInside(canvas: Canvas, bounds: RectF, radii: FloatArray, width: Float, paintAlpha: Int) {
        val half = width / 2f
        inner.set(bounds.left + half, bounds.top + half, bounds.right - half, bounds.bottom - half)
        if (inner.width() <= 0f || inner.height() <= 0f) return
        if (insetRadii.size != radii.size) insetRadii = FloatArray(radii.size)
        for (i in radii.indices) insetRadii[i] = (radii[i] - half).coerceAtLeast(0f)
        path.rewind()
        path.addRoundRect(inner, insetRadii, Path.Direction.CW)
        strokePaint.strokeWidth = width
        strokePaint.alpha = paintAlpha
        canvas.drawPath(path, strokePaint)
    }

    // The soft glare in the upper right. It is a core plus a wide halo (an ellipse), centred a little in from the
    // top-right corner and pushed toward the far end on an elongated shape, the same as the shader's glare().
    private fun glare(canvas: Canvas, bounds: RectF, radii: FloatArray, density: Float, strength: Float) {
        val peak = GLARE_ALPHA * strength
        if (peak <= 0.001f) return
        val width = bounds.width()
        val height = bounds.height()
        val base = max(min(min(width, height), GLARE_MAX_DP * density), 1f)
        val stretch = ((max(width, height) / base - 1f) / 2.6f).coerceIn(0f, 1f)
        // Distances are measured from the top-right corner; on a tall shape the long axis is the vertical one.
        val along = base * (0.34f + 0.48f * stretch)
        val across = base * (0.36f + 0.12f * stretch)
        val radiusAlong = base * (0.30f + 0.67f * stretch) * GLARE_RADIUS
        val radiusAcross = base * 0.38f * GLARE_RADIUS
        val tall = height > width
        val centerX = bounds.right - if (tall) across else along
        val centerY = bounds.top + if (tall) along else across
        for (i in glareColors.indices) glareColors[i] = white(peak * GLARE_FALLOFF[i])
        val gradient = RadialGradient(0f, 0f, 1f, glareColors, GLARE_STOPS, Shader.TileMode.CLAMP)
        matrix.setScale(if (tall) radiusAcross else radiusAlong, if (tall) radiusAlong else radiusAcross)
        matrix.postTranslate(centerX, centerY)
        gradient.setLocalMatrix(matrix)
        glarePaint.shader = gradient
        path.rewind()
        path.addRoundRect(bounds, radii, Path.Direction.CW)
        canvas.drawPath(path, glarePaint)
        glarePaint.shader = null
    }

    // Rim strength along the diagonal: smoothstep of the distance from the middle of the diagonal.
    private fun taper(t: Float): Float {
        val x = ((kotlin.math.abs(2f * t - 1f) - TAPER_LO) / (TAPER_HI - TAPER_LO)).coerceIn(0f, 1f)
        return x * x * (3f - 2f * x)
    }

    private fun glareFalloff(r: Float): Float {
        if (r >= GLARE_RADIUS) return 0f
        val r2 = r * r
        return GLARE_CORE * exp(-GLARE_CORE_K * r2) + GLARE_HALO * exp(-GLARE_HALO_K * r2)
    }

    private fun white(alpha: Float): Int = Color.argb((alpha.coerceIn(0f, 1f) * 255f + 0.5f).toInt(), 255, 255, 255)
}
