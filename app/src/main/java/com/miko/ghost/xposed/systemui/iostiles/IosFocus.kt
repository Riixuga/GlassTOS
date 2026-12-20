package com.miko.ghost.xposed.systemui.iostiles

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.PathInterpolator
import com.miko.ghost.xposed.hook.Guard
import com.miko.ghost.xposed.systemui.TranssionGlassOverlay
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** The four Focus choices shown by the Focus dialog, in the same order as the iOS reference. */
internal object IosFocus {
    class Option(val title: String, val subtitle: String, val icon: Int)

    const val DEFAULT = "Focus"
    const val ICON_MOON = 0
    const val ICON_PERSON = 1
    const val ICON_WORK = 2
    const val ICON_BED = 3

    val OPTIONS = listOf(
        Option("Do Not Disturb", "Silence all notifications", ICON_MOON),
        Option("Personal", "Turn off work, focus on you", ICON_PERSON),
        Option("Work", "Get things done", ICON_WORK),
        Option("Sleep", "Relax and get some rest", ICON_BED)
    )
}

/**
 * The Focus dialog: four horizontal glass pills centered on the screen (Do Not Disturb, Personal, Work, Sleep).
 * Tapping a pill closes the dialog and reports its title; tapping outside closes it without a change.
 */
internal class IosFocusDialog(
    context: Context,
    private val selected: String,
    private val onSelect: (View, String) -> Unit,
    private val onDismiss: (View) -> Unit
) : View(context) {

    private class Card(val option: IosFocus.Option) {
        val rect = RectF()
        val press = PressState(1.04f)
    }

    private val cards = ArrayList<Card>()
    private val ui = android.os.Handler(android.os.Looper.getMainLooper())
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val title = Paint(Paint.ANTI_ALIAS_FLAG)
    private val sub = Paint(Paint.ANTI_ALIAS_FLAG)
    private val check = Paint(Paint.ANTI_ALIAS_FLAG)
    private val captureBounds = Rect()
    private val shown = RectF()
    private val iconBox = RectF()
    private val path = Path()
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private var scale = 1f
    private var progress = 0f
    private var closing = false
    private var animator: ValueAnimator? = null
    private var pressCard: Card? = null
    private var moved = false
    private var downX = 0f
    private var downY = 0f
    private var downRawX = 0f
    private var downRawY = 0f
    private var pendingMode: String? = null
    private var lastDraw = 0L

    init {
        isClickable = true
        title.typeface = Typeface.DEFAULT_BOLD
        title.textAlign = Paint.Align.CENTER
        sub.textAlign = Paint.Align.CENTER
        sub.typeface = Typeface.DEFAULT
        iconPaint.style = Paint.Style.FILL
        iconPaint.color = Color.WHITE
        check.style = Paint.Style.STROKE
        check.strokeCap = Paint.Cap.ROUND
        check.strokeJoin = Paint.Join.ROUND
        check.color = Color.WHITE
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        progress = 0f
        animateTo(1f, OPEN_MS) { }
    }

    override fun onDetachedFromWindow() {
        animator?.cancel()
        animator = null
        super.onDetachedFromWindow()
    }

    private fun animateTo(target: Float, duration: Long, end: () -> Unit) {
        animator?.cancel()
        val start = progress.coerceIn(0f, 1f)
        val opening = target > start
        val animation = ValueAnimator.ofFloat(0f, 1f)
        animation.duration = duration
        animation.interpolator = LINEAR
        animation.addUpdateListener {
            val u = it.animatedValue as Float
            progress = if (opening) {
                start + (target - start) * OPEN.getInterpolation(u)
            } else {
                start + (target - start) * CLOSE.getInterpolation(u)
            }
            invalidate()
        }
        animation.addListener(object : AnimatorListenerAdapter() {
            private var cancelled = false
            override fun onAnimationCancel(a: Animator) {
                cancelled = true
            }
            override fun onAnimationEnd(a: Animator) {
                if (!cancelled) end()
            }
        })
        animator = animation
        animation.start()
    }

    private fun dismiss(mode: String?) {
        if (closing) return
        closing = true
        pendingMode = mode
        animateTo(0f, CLOSE_MS) {
            val chosen = pendingMode
            if (chosen != null) onSelect(this, chosen) else onDismiss(this)
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        scale = w / 1080f
        cards.clear()
        for (option in IosFocus.OPTIONS) cards.add(Card(option))
        val margin = 105f * scale
        val gap = 44f * scale
        val pill = 188f * scale
        val total = cards.size * pill + (cards.size - 1) * gap
        var y = (h - total) / 2f
        for (card in cards) {
            card.rect.set(margin, y, w - margin, y + pill)
            y += pill + gap
        }
    }

    override fun onDraw(canvas: Canvas) {
        val t = progress.coerceIn(0f, 1f)
        if (t <= 0.001f || cards.isEmpty()) return
        val now = SystemClock.uptimeMillis()
        val elapsed = if (lastDraw == 0L) 0L else (now - lastDraw).coerceIn(0L, 64L)
        lastDraw = now
        var animating = false
        val count = cards.size
        for (index in 0 until count) {
            val card = cards[index]
            val press = card.press
            if (press.tick(now)) animating = true
            val delay = STAGGER * index / max(count - 1, 1)
            val local = if (closing) t else ((t - delay) / (1f - delay)).coerceIn(0f, 1f)
            val grow = press.scale
            shown.set(card.rect)
            if (grow != 1f) {
                val halfW = card.rect.width() * grow / 2f
                val halfH = card.rect.height() * grow / 2f
                shown.set(
                    card.rect.centerX() - halfW,
                    card.rect.centerY() - halfH,
                    card.rect.centerX() + halfW,
                    card.rect.centerY() + halfH
                )
            }
            val alpha = local.coerceIn(0f, 1f)
            val radius = shown.height() / 2f
            if (!drawGlass(canvas, shown, radius, alpha)) {
                fill.style = Paint.Style.FILL
                fill.color = Color.argb((58 * alpha).toInt().coerceIn(0, 255), 255, 255, 255)
                canvas.drawRoundRect(shown, radius, radius, fill)
                fill.style = Paint.Style.STROKE
                fill.strokeWidth = max(2f, 2.5f * scale)
                fill.color = Color.argb((92 * alpha).toInt().coerceIn(0, 255), 255, 255, 255)
                canvas.drawRoundRect(shown, radius, radius, fill)
            }
            IosPress.drawGlow(canvas, shown, radius, press.glow * alpha, press.touchX, press.touchY)

            val centerY = shown.centerY()
            val iconSize = 62f * scale * grow
            val iconCx = shown.left + 112f * scale * grow
            iconBox.set(iconCx - iconSize / 2f, centerY - iconSize / 2f, iconCx + iconSize / 2f, centerY + iconSize / 2f)
            drawIcon(canvas, card.option.icon, iconBox, alpha)

            title.color = Color.argb((255 * alpha).toInt().coerceIn(0, 255), 255, 255, 255)
            sub.color = Color.argb((178 * alpha).toInt().coerceIn(0, 255), 255, 255, 255)
            title.textSize = 47f * scale
            sub.textSize = 39f * scale
            val textX = shown.centerX()
            canvas.drawText(card.option.title, textX, centerY - 7f * scale, title)
            canvas.drawText(card.option.subtitle, textX, centerY + 45f * scale, sub)

            if (card.option.title == selected) {
                check.strokeWidth = 7f * scale
                check.alpha = (235 * alpha).toInt().coerceIn(0, 255)
                val cx = shown.right - 96f * scale
                val cy = centerY
                val arm = 18f * scale
                canvas.drawLine(cx - arm, cy, cx - arm * 0.25f, cy + arm * 0.75f, check)
                canvas.drawLine(cx - arm * 0.25f, cy + arm * 0.75f, cx + arm, cy - arm * 0.7f, check)
                check.alpha = 255
            }
        }
        if (animating) postInvalidateOnAnimation() else lastDraw = 0L
    }

    private fun drawGlass(canvas: Canvas, rect: RectF, radius: Float, alpha: Float): Boolean {
        if (!isAttachedToWindow || width <= 0 || height <= 0) return false
        captureBounds.set(0, 0, width, height)
        return Guard.run("IosTiles.focus_glass", false) {
            TranssionGlassOverlay.drawTiles(this, canvas, rect, radius, captureBounds, alpha)
        }
    }

    private fun drawIcon(canvas: Canvas, icon: Int, box: RectF, alpha: Float) {
        iconPaint.alpha = (255 * alpha).toInt().coerceIn(0, 255)
        val w = box.width()
        val h = box.height()
        when (icon) {
            IosFocus.ICON_MOON -> {
                path.reset()
                path.addCircle(box.centerX() - w * 0.05f, box.centerY(), w * 0.43f, Path.Direction.CW)
                path.addCircle(box.centerX() + w * 0.19f, box.centerY() - h * 0.15f, w * 0.36f, Path.Direction.CW)
                path.fillType = Path.FillType.EVEN_ODD
                canvas.drawPath(path, iconPaint)
                path.fillType = Path.FillType.WINDING
            }
            IosFocus.ICON_PERSON -> {
                canvas.drawCircle(box.centerX(), box.top + h * 0.28f, w * 0.19f, iconPaint)
                fill.style = Paint.Style.FILL
                fill.color = iconPaint.color
                fill.alpha = iconPaint.alpha
                canvas.drawRoundRect(
                    box.centerX() - w * 0.32f, box.top + h * 0.56f,
                    box.centerX() + w * 0.32f, box.bottom - h * 0.02f,
                    w * 0.28f, w * 0.28f, fill
                )
                fill.alpha = 255
            }
            IosFocus.ICON_WORK -> {
                fill.style = Paint.Style.FILL
                fill.color = iconPaint.color
                fill.alpha = iconPaint.alpha
                val left = box.left + w * 0.08f
                val right = box.right - w * 0.08f
                val top = box.top + h * 0.27f
                val bottom = box.bottom - h * 0.07f
                canvas.drawRoundRect(left, top, right, bottom, w * 0.11f, w * 0.11f, fill)
                check.color = iconPaint.color
                check.alpha = iconPaint.alpha
                check.strokeWidth = w * 0.09f
                canvas.drawRoundRect(
                    box.centerX() - w * 0.16f, box.top + h * 0.10f,
                    box.centerX() + w * 0.16f, top + h * 0.08f,
                    w * 0.06f, w * 0.06f, check
                )
                check.color = Color.WHITE
                check.alpha = 255
                // Inner cut of the briefcase so it reads as an icon, not a solid block.
                fill.color = 0xFF000000.toInt()
                fill.alpha = 0
                fill.style = Paint.Style.FILL
            }
            IosFocus.ICON_BED -> {
                fill.style = Paint.Style.FILL
                fill.color = iconPaint.color
                fill.alpha = iconPaint.alpha
                // Headboard and mattress.
                canvas.drawRoundRect(box.left + w * 0.06f, box.top + h * 0.12f, box.left + w * 0.20f, box.bottom - h * 0.08f, w * 0.06f, w * 0.06f, fill)
                canvas.drawRoundRect(box.left + w * 0.06f, box.top + h * 0.40f, box.right - w * 0.05f, box.top + h * 0.66f, w * 0.10f, w * 0.10f, fill)
                canvas.drawRoundRect(box.left + w * 0.12f, box.top + h * 0.25f, box.left + w * 0.44f, box.top + h * 0.50f, w * 0.10f, w * 0.10f, fill)
                canvas.drawRoundRect(box.right - w * 0.17f, box.top + h * 0.45f, box.right - w * 0.05f, box.bottom - h * 0.06f, w * 0.05f, w * 0.05f, fill)
                fill.alpha = 255
            }
        }
        iconPaint.alpha = 255
    }

    private fun cardAt(x: Float, y: Float): Card? {
        for (card in cards) {
            if (card.rect.contains(x, y)) return card
        }
        return null
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
                downRawX = event.rawX
                downRawY = event.rawY
                moved = false
                parent?.requestDisallowInterceptTouchEvent(true)
                val card = cardAt(event.x, event.y)
                pressCard = card
                card?.press?.down(event.x, event.y, SystemClock.uptimeMillis())
                invalidate()
            }
            MotionEvent.ACTION_MOVE -> {
                if (!moved && (abs(event.rawX - downRawX) > slop || abs(event.rawY - downRawY) > slop)) moved = true
                pressCard?.press?.move(0f, 0f, event.x, event.y)
                invalidate()
            }
            MotionEvent.ACTION_UP -> {
                val now = SystemClock.uptimeMillis()
                val pressed = pressCard
                pressCard = null
                pressed?.press?.up(now)
                invalidate()
                if (!moved && pressed != null && cardAt(event.x, event.y) === pressed) {
                    dismiss(pressed.option.title)
                } else if (!moved && pressed == null && cardAt(event.x, event.y) == null) {
                    dismiss(null)
                }
            }
            MotionEvent.ACTION_CANCEL -> {
                val now = SystemClock.uptimeMillis()
                pressCard?.press?.up(now)
                pressCard = null
                invalidate()
            }
        }
        return true
    }

    private companion object {
        const val OPEN_MS = 260L
        const val CLOSE_MS = 190L
        const val STAGGER = 0.16f
        val LINEAR = android.view.animation.LinearInterpolator()
        val OPEN = PathInterpolator(0.2f, 1f, 0.3f, 1f)
        val CLOSE = PathInterpolator(0.16f, 1f, 0.3f, 1f)
    }
}
