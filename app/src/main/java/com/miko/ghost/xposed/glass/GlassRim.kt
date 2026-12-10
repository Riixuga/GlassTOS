package com.miko.ghost.xposed.glass

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader

internal object GlassRim {

    // iOS-style rim: one crisp light line on the edge plus a narrow inner glow that falls off fast. The line is
    // brightest at the top (the light comes from above the screen), stays faintly visible at the middle and keeps
    // a small bounce light at the bottom, so the shape never reads as a dark outline.
    private const val STROKE_DP = 0.9f
    private const val GLOW_STROKE_DP = 2.2f
    private const val GLOW_SCALE = 0.16f
    private const val TOP_ALPHA = 0.62f
    private const val MID_ALPHA = 0.20f
    private const val BOTTOM_ALPHA = 0.12f
    private const val SHEEN_ALPHA = 0.14f
    private const val SHEEN_SPAN = 0.55f
    private const val SHEEN_MAX_DP = 32f
    private const val FADE_STOP = 0.5f
    private const val SEAM_ALPHA = 0.04f
    private const val SEAM_RADIUS_DP = 8f

    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
    }
    private val sheenPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()
    private val rect = RectF()

    fun draw(canvas: Canvas, bounds: Rect, radii: FloatArray, density: Float, alpha: Float, sheen: Boolean = true, rim: Float = 1f, reflection: Float = 1f) {
        rect.set(bounds)
        draw(canvas, rect, radii, density, alpha, sheen, rim, reflection)
    }

    fun draw(canvas: Canvas, bounds: RectF, radii: FloatArray, density: Float, alpha: Float, sheen: Boolean = true, rim: Float = 1f, reflection: Float = 1f) {
        if (bounds.isEmpty || alpha <= 0f) return
        if (sheen && reflection > 0f) {
            path.rewind()
            path.addRoundRect(bounds, radii, Path.Direction.CW)
            sheenPaint.shader = LinearGradient(
                0f,
                bounds.top,
                0f,
                bounds.top + minOf(bounds.height() * SHEEN_SPAN, SHEEN_MAX_DP * density),
                white(SHEEN_ALPHA * alpha * reflection),
                Color.TRANSPARENT,
                Shader.TileMode.CLAMP
            )
            canvas.drawPath(path, sheenPaint)
        }
        if (rim <= 0f) return
        val inset = FloatArray(radii.size) { (radii[it] - STROKE_DP * density / 2f).coerceAtLeast(0f) }
        rect.set(
            bounds.left + STROKE_DP * density / 2f,
            bounds.top + STROKE_DP * density / 2f,
            bounds.right - STROKE_DP * density / 2f,
            bounds.bottom - STROKE_DP * density / 2f
        )
        path.rewind()
        path.addRoundRect(rect, inset, Path.Direction.CW)
        stroke(canvas, bounds, density, alpha, rim, TOP_ALPHA, MID_ALPHA, BOTTOM_ALPHA)
    }

    fun drawSegment(canvas: Canvas, bounds: Rect, radii: FloatArray, density: Float, alpha: Float, rim: Float = 1f, reflection: Float = 1f) {
        if (bounds.isEmpty || alpha <= 0f) return
        val seam = SEAM_RADIUS_DP * density
        val openTop = maxOf(radii[0], radii[2]) <= seam
        val openBottom = maxOf(radii[4], radii[6]) <= seam
        rect.set(bounds)
        if (!openTop && reflection > 0f) {
            path.rewind()
            path.addRoundRect(rect, radii, Path.Direction.CW)
            sheenPaint.shader = LinearGradient(
                0f,
                rect.top,
                0f,
                rect.top + minOf(rect.height() * SHEEN_SPAN, SHEEN_MAX_DP * density),
                white(SHEEN_ALPHA * alpha * reflection),
                Color.TRANSPARENT,
                Shader.TileMode.CLAMP
            )
            canvas.drawPath(path, sheenPaint)
        }
        if (rim <= 0f) return
        val inset = FloatArray(radii.size) { (radii[it] - STROKE_DP * density / 2f).coerceAtLeast(0f) }
        rect.set(
            bounds.left + STROKE_DP * density / 2f,
            bounds.top + STROKE_DP * density / 2f,
            bounds.right - STROKE_DP * density / 2f,
            bounds.bottom - STROKE_DP * density / 2f
        )
        path.rewind()
        path.addRoundRect(rect, inset, Path.Direction.CW)
        stroke(
            canvas,
            bounds,
            density,
            alpha,
            rim,
            if (openTop) SEAM_ALPHA else TOP_ALPHA,
            SEAM_ALPHA,
            if (openBottom) SEAM_ALPHA else BOTTOM_ALPHA
        )
    }

    // Glow first (wide, low alpha), then the crisp line on top of it.
    private fun stroke(
        canvas: Canvas,
        bounds: RectF,
        density: Float,
        alpha: Float,
        rim: Float,
        top: Float,
        mid: Float,
        bottom: Float
    ) {
        strokePaint.strokeWidth = GLOW_STROKE_DP * density
        strokePaint.shader = gradient(bounds, top * GLOW_SCALE * alpha * rim, mid * GLOW_SCALE * alpha * rim, bottom * GLOW_SCALE * alpha * rim)
        canvas.drawPath(path, strokePaint)
        strokePaint.strokeWidth = STROKE_DP * density
        strokePaint.shader = gradient(bounds, top * alpha * rim, mid * alpha * rim, bottom * alpha * rim)
        canvas.drawPath(path, strokePaint)
        strokePaint.shader = null
    }

    private fun gradient(bounds: RectF, top: Float, mid: Float, bottom: Float): Shader = LinearGradient(
        0f,
        bounds.top,
        0f,
        bounds.bottom,
        intArrayOf(white(top), white(mid), white(bottom)),
        floatArrayOf(0f, FADE_STOP, 1f),
        Shader.TileMode.CLAMP
    )

    private fun white(alpha: Float): Int = Color.argb((alpha.coerceIn(0f, 1f) * 255).toInt(), 255, 255, 255)
}
