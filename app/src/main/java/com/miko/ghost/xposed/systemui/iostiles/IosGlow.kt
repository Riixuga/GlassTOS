package com.miko.ghost.xposed.systemui.iostiles

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import com.miko.ghost.xposed.hook.Guard
import java.util.WeakHashMap
import kotlin.math.abs
import kotlin.math.min

/**
 * The soft glow under the finger on the stock blocks: the media card, the brightness and volume sliders and the round
 * and wide tiles that are not stretched (the stretched tiles, the folder and its dialog paint their own glow together
 * with their grow and bounce). Only the glow is added, what the stock block does when it is touched is not touched.
 *
 * It only looks at the touch events that reach the control center panel and paints on the overlay of the panel's
 * content, above the stock glass, so it does not depend on how or in which order a stock view draws itself.
 */
internal object IosGlow {

    private class Spot(
        val view: View,
        /** The slider under the finger, when the block is the pair of sliders. */
        val sub: View?,
        /** 0 or 1 when only the half of the block is known (the left or the right slider), -1 otherwise. */
        val half: Int,
        val card: Boolean,
        val content: ViewGroup,
        /** A round 1x1 tile: it also gets the grow and bounce press animation. */
        val bounce: Boolean = false
    ) {
        val press = PressState(1f)
    }

    private val spots = ArrayList<Spot>()
    private var held: Spot? = null
    private val drawables = WeakHashMap<View, GlowDrawable>()
    private val screen = IntArray(2)
    private val origin = IntArray(2)
    private val rect = RectF()

    /** [bodies] is only asked for when a finger goes down. */
    fun touch(event: MotionEvent, bodies: () -> List<IosBody>) {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                release()
                if (IosTiles.isEditing() || IosTiles.isDialogOpen()) return
                val spot = find(event.rawX, event.rawY, bodies()) ?: return
                attach(spot.content)
                spots.add(spot)
                held = spot
                spot.content.getLocationOnScreen(origin)
                spot.press.down(event.rawX - origin[0], event.rawY - origin[1], SystemClock.uptimeMillis())
                if (spot.bounce) {
                    spot.view.getLocationOnScreen(screen)
                    IosPress.of(spot.view, IosPress.ROUND_PRESS_SCALE).down(event.rawX - screen[0], event.rawY - screen[1])
                }
                spot.content.invalidate()
            }
            MotionEvent.ACTION_MOVE -> {
                val spot = held ?: return
                spot.content.getLocationOnScreen(origin)
                spot.press.move(0f, 0f, event.rawX - origin[0], event.rawY - origin[1])
                if (spot.bounce) {
                    spot.view.getLocationOnScreen(screen)
                    IosPress.of(spot.view).move(event.rawX - screen[0], event.rawY - screen[1])
                }
                spot.content.invalidate()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> release()
        }
    }

    private fun release() {
        val spot = held ?: return
        held = null
        spot.press.up(SystemClock.uptimeMillis())
        if (spot.bounce) IosPress.of(spot.view).up()
        spot.content.invalidate()
    }

    private fun find(x: Float, y: Float, bodies: List<IosBody>): Spot? {
        for (body in bodies) {
            val blocks = IosTiles.blocksOf(body)
            for (index in blocks.indices.reversed()) {
                val view = blocks[index]
                if (view is IosFolderView || IosTiles.isResized(view)) continue
                if (view.visibility != View.VISIBLE || view.width <= 0 || view.height <= 0) continue
                if (!contains(view, x, y)) continue
                if (view === body.seek) {
                    val slider = sliderAt(view, x, y)
                    if (slider != null) return Spot(view, slider, -1, false, body.content)
                    view.getLocationOnScreen(screen)
                    val half = if (x < screen[0] + view.width / 2f) 0 else 1
                    return Spot(view, null, half, false, body.content)
                }
                val round = view !== body.media && !view.isWideShape()
                return Spot(view, null, -1, view === body.media, body.content, bounce = round)
            }
        }
        return null
    }

    /** True for a wide tile, false for the square 1x1 ones (the round tiles). */
    private fun View.isWideShape(): Boolean =
        width > 0 && height > 0 && abs(width - height) > 2

    private fun contains(view: View, x: Float, y: Float): Boolean {
        view.getLocationOnScreen(screen)
        val width = view.width * view.scaleX
        val height = view.height * view.scaleY
        return x >= screen[0] && x <= screen[0] + width && y >= screen[1] && y <= screen[1] + height
    }

    /** The slider of the pair under the point: the child of the block that is a pill of its own, not a wrapper around both. */
    private fun sliderAt(seek: View, x: Float, y: Float): View? {
        val group = seek as? ViewGroup ?: return null
        val found = childAt(group, x, y, 0) ?: return null
        return if (found.width >= seek.width * 0.25f && found.width < seek.width * 0.9f) found else null
    }

    private fun childAt(group: ViewGroup, x: Float, y: Float, depth: Int): View? {
        for (index in group.childCount - 1 downTo 0) {
            val child = group.getChildAt(index)
            if (child.visibility != View.VISIBLE || child.width <= 0 || child.height <= 0) continue
            if (!contains(child, x, y)) continue
            if (child is ViewGroup && depth < 2 && child.width >= group.width * 0.9f) {
                val inner = childAt(child, x, y, depth + 1)
                if (inner != null) return inner
            }
            return child
        }
        return null
    }

    private fun attach(content: ViewGroup) {
        if (drawables.containsKey(content)) return
        val drawable = GlowDrawable(content)
        drawables[content] = drawable
        content.overlay.add(drawable)
    }

    private fun paint(canvas: Canvas, content: ViewGroup) {
        val now = SystemClock.uptimeMillis()
        var again = false
        val iterator = spots.iterator()
        while (iterator.hasNext()) {
            val spot = iterator.next()
            if (spot.content !== content) continue
            val moving = spot.press.tick(now)
            val glow = spot.press.glow * IosTiles.panelFraction()
            if (spot !== held && !moving && glow <= 0.001f) {
                iterator.remove()
                continue
            }
            if (moving) again = true
            draw(canvas, spot)
        }
        if (again) content.postInvalidateOnAnimation()
    }

    private fun draw(canvas: Canvas, spot: Spot) {
        if (IosTiles.panelFraction() <= 0.001f) return
        val target = spot.sub ?: spot.view
        if (!target.isAttachedToWindow || target.width <= 0 || target.height <= 0) return
        target.getLocationOnScreen(screen)
        spot.content.getLocationOnScreen(origin)
        var left = (screen[0] - origin[0]).toFloat()
        val top = (screen[1] - origin[1]).toFloat()
        var width = target.width * target.scaleX
        val height = target.height * target.scaleY
        if (spot.half >= 0) {
            // Only the block is known, not its two sliders: the sliders are 45 % of the width each, with a gap.
            val full = width
            width = full * 0.45f
            if (spot.half == 1) left += full * 0.55f
        }
        rect.set(left, top, left + width, top + height)
        val radius = if (spot.card) min(IosTiles.cardRadius(), min(width, height) / 2f) else min(width, height) / 2f
        IosPress.drawGlow(canvas, rect, radius, spot.press.glow * IosTiles.panelFraction(), spot.press.touchX, spot.press.touchY)
    }

    private class GlowDrawable(private val content: ViewGroup) : Drawable() {
        override fun draw(canvas: Canvas) {
            Guard.run("IosGlow.paint", Unit) { IosGlow.paint(canvas, content) }
        }

        override fun setAlpha(alpha: Int) {}

        override fun setColorFilter(colorFilter: ColorFilter?) {}

        @Suppress("OVERRIDE_DEPRECATION")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }
}
