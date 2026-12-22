package com.miko.ghost.xposed.systemui.iostiles

import android.content.res.Resources
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.os.SystemClock
import android.view.View
import android.view.animation.OvershootInterpolator
import java.util.WeakHashMap
import kotlin.math.max
import kotlin.math.min
import kotlin.math.tanh

/**
 * The touch response of a tile: it grows a little with a small bounce while it is held, springs back with a bounce
 * when it is let go, and glows softly while it is held. A swipe never moves the tile on its own (the panel, or in the
 * dialog the whole group of cards, takes the swipe); [dx] and [dy] only carry the offset of such a group, which
 * springs back the same way. It is driven by time, not by an animator, so a view that paints its own buttons (the
 * folder and its dialog) can use it the same way as a real view.
 */
internal class PressState(private val peak: Float = IosPress.PRESS_SCALE) {

    var scale = 1f
        private set
    var glow = 0f
        private set
    var dx = 0f
        private set
    var dy = 0f
        private set
    var touchX = 0f
        private set
    var touchY = 0f
        private set
    var held = false
        private set

    private var phase = IDLE
    private var phaseAt = 0L
    private var fromScale = 1f
    private var fromGlow = 0f
    private var fromDx = 0f
    private var fromDy = 0f

    /** True from the touch down until the release animation has finished. */
    val active: Boolean
        get() = phase != IDLE

    fun down(x: Float, y: Float, now: Long) {
        touchX = x
        touchY = y
        held = true
        fromScale = scale
        fromGlow = glow
        phase = DOWN
        phaseAt = now
    }

    /** [offsetX] and [offsetY] are the distance a group follows the finger, already limited by the caller. */
    fun move(offsetX: Float, offsetY: Float, x: Float, y: Float) {
        if (!held) return
        dx = offsetX
        dy = offsetY
        touchX = x
        touchY = y
    }

    fun up(now: Long) {
        if (phase == IDLE) return
        held = false
        fromScale = scale
        fromGlow = glow
        fromDx = dx
        fromDy = dy
        phase = UP
        phaseAt = now
    }

    /** Moves the state to [now]. True while it still changes, so the caller has to draw again. */
    fun tick(now: Long): Boolean {
        when (phase) {
            DOWN -> {
                val t = ((now - phaseAt).toFloat() / DOWN_MS).coerceIn(0f, 1f)
                scale = fromScale + (peak - fromScale) * DOWN_CURVE.getInterpolation(t)
                glow = fromGlow + (1f - fromGlow) * smooth(t)
                if (t >= 1f) {
                    scale = peak
                    glow = 1f
                    phase = HELD
                }
                return true
            }
            UP -> {
                val elapsed = (now - phaseAt).toFloat()
                val t = (elapsed / UP_MS).coerceIn(0f, 1f)
                val bounce = UP_CURVE.getInterpolation(t)
                scale = fromScale + (1f - fromScale) * bounce
                dx = fromDx * (1f - bounce)
                dy = fromDy * (1f - bounce)
                glow = fromGlow * (1f - smooth((elapsed / GLOW_OUT_MS).coerceIn(0f, 1f)))
                if (t >= 1f) {
                    scale = 1f
                    dx = 0f
                    dy = 0f
                    glow = 0f
                    phase = IDLE
                    return false
                }
                return true
            }
        }
        return false
    }

    private fun smooth(t: Float): Float = t * t * (3f - 2f * t)

    private companion object {
        const val IDLE = 0
        const val DOWN = 1
        const val HELD = 2
        const val UP = 3
        const val DOWN_MS = 170f
        const val UP_MS = 480f
        const val GLOW_OUT_MS = 360f
        val DOWN_CURVE = OvershootInterpolator(2.0f)
        val UP_CURVE = OvershootInterpolator(3.4f)
    }
}

/** [PressState] applied to a real view: scale of the view itself, glow drawn by whoever paints it. */
internal class ViewPress(private val view: View, val motion: Boolean, val peak: Float = if (motion) IosPress.PRESS_SCALE else 1f) {

    val state = PressState(peak)

    private val frame = object : Runnable {
        override fun run() {
            val more = state.tick(SystemClock.uptimeMillis())
            apply()
            if (more) view.postOnAnimation(this)
        }
    }

    fun down(x: Float, y: Float) {
        if (motion) {
            view.pivotX = view.width / 2f
            view.pivotY = view.height / 2f
        }
        view.removeCallbacks(frame)
        state.down(x, y, SystemClock.uptimeMillis())
        frame.run()
    }

    /** The finger moved to [x], [y] in the view's own coordinates: only the glow follows it. */
    fun move(x: Float, y: Float) {
        state.move(0f, 0f, x, y)
        apply()
    }

    fun up() {
        view.removeCallbacks(frame)
        state.up(SystemClock.uptimeMillis())
        frame.run()
    }

    private fun apply() {
        if (motion) {
            view.scaleX = state.scale
            view.scaleY = state.scale
        }
        view.invalidate()
    }
}

internal object IosPress {

    /** How much a tile grows while it is held. */
    const val PRESS_SCALE = 1.07f

    /** A slightly bigger bounce for the round 1x1 tiles, so it matches the resized tiles. */
    const val ROUND_PRESS_SCALE = 1.16f

    /** The same for the small round buttons of the folder. */
    const val BUTTON_SCALE = 1.16f

    private val presses = WeakHashMap<View, ViewPress>()
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val clip = Path()
    private val box = RectF()

    init {
        rimPaint.style = Paint.Style.STROKE
    }

    /** Full response (grow, follow the finger, bounce, glow) for [view]. */
    fun of(view: View): ViewPress = of(view, IosPress.PRESS_SCALE)

    /** Same as [of], but with a custom bounce peak (used for the round 1x1 tiles). */
    fun of(view: View, peak: Float): ViewPress = synchronized(presses) {
        val existing = presses[view]
        if (existing != null && existing.peak == peak) return existing
        ViewPress(view, true, peak).also { presses[view] = it }
    }

    /** Glow only: for views whose grow and bounce are done by the stock code (the round tiles). */
    fun glowOnly(view: View): ViewPress = synchronized(presses) {
        presses[view] ?: ViewPress(view, false).also { presses[view] = it }
    }

    fun glowOf(view: View?): Float {
        if (view == null) return 0f
        return synchronized(presses) { presses[view]?.state?.glow ?: 0f }
    }

    fun touchXOf(view: View, fallback: Float): Float = synchronized(presses) { presses[view]?.state?.touchX ?: fallback }

    fun touchYOf(view: View, fallback: Float): Float = synchronized(presses) { presses[view]?.state?.touchY ?: fallback }

    /** True while the view's own scale and translation belong to its touch response. */
    fun busy(view: View): Boolean {
        val press = synchronized(presses) { presses[view] } ?: return false
        return press.motion && press.state.active
    }

    /** How far a group follows the finger: one to one at first, then more and more resisted. */
    fun rubber(delta: Float, size: Float): Float {
        val limit = max(1f, size * 0.30f)
        return limit * tanh(delta / limit)
    }

    /** The glow of a real view, drawn over [rect] with the corners [radius], centred on where the finger is. */
    fun drawGlow(canvas: Canvas, view: View, rect: RectF, radius: Float) {
        val strength = glowOf(view)
        if (strength <= 0.01f) return
        drawGlow(canvas, rect, radius, strength, touchXOf(view, rect.centerX()), touchYOf(view, rect.centerY()))
    }

    /**
     * A soft white light under the finger, clipped to the shape, with a thin brighter edge: the tile looks lit
     * from within while it is held.
     */
    fun drawGlow(canvas: Canvas, rect: RectF, radius: Float, strength: Float, touchX: Float, touchY: Float) {
        val s = strength.coerceIn(0f, 1f)
        if (s <= 0.01f || rect.width() < 8f || rect.height() < 8f) return
        val r = radius.coerceIn(0f, min(rect.width(), rect.height()) / 2f)
        val cx = touchX.coerceIn(rect.left, rect.right)
        val cy = touchY.coerceIn(rect.top, rect.bottom)
        val reach = max(rect.width(), rect.height()) * 0.9f
        glowPaint.shader = RadialGradient(
            cx,
            cy,
            reach,
            intArrayOf(Color.argb((78f * s).toInt(), 255, 255, 255), Color.argb((28f * s).toInt(), 255, 255, 255), 0),
            floatArrayOf(0f, 0.55f, 1f),
            Shader.TileMode.CLAMP
        )
        clip.rewind()
        clip.addRoundRect(rect, r, r, Path.Direction.CW)
        val saved = canvas.save()
        canvas.clipPath(clip)
        canvas.drawRect(rect, glowPaint)
        canvas.restoreToCount(saved)
        glowPaint.shader = null
        // One fixed edge width for every tile size, so a 2x2 card matches the round 1x1 tiles.
        val stroke = max(2f, 2f * Resources.getSystem().displayMetrics.density)
        rimPaint.strokeWidth = stroke
        rimPaint.color = Color.argb((95f * s).toInt(), 255, 255, 255)
        box.set(rect)
        box.inset(stroke / 2f, stroke / 2f)
        val edge = max(0f, r - stroke / 2f)
        canvas.drawRoundRect(box, edge, edge, rimPaint)
    }
}
