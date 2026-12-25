package com.miko.ghost.xposed.systemui.iostiles

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.app.NotificationManager
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.os.SystemClock
import android.service.notification.Condition
import android.text.TextPaint
import android.text.TextUtils
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.LinearInterpolator
import android.view.animation.PathInterpolator
import com.miko.ghost.xposed.hook.Guard
import com.miko.ghost.xposed.hook.findMethod
import com.miko.ghost.xposed.systemui.TranssionGlassOverlay
import java.util.WeakHashMap
import kotlin.math.abs
import kotlin.math.min

/**
 * The Do Not Disturb tile as a Focus control, like iOS. The tile reads "Focus" with a pair of small chevrons while it
 * is off. A tap offers the four modes in [IosFocusDialog]; picking one switches it on and the tile then shows the
 * name of that mode. A tap on the tile while a mode is on switches it off again, and the next tap offers the modes.
 *
 * Do Not Disturb and the other modes all work through the system's own do not disturb: Sleep, Work and Personal use
 * the mode of that name when the system has one (the automatic rules), otherwise Sleep lets only alarms through and
 * Work and Personal the priority interruptions the user has set up. The tile's own state is what the system reports,
 * so a mode switched on or off anywhere else is followed.
 */
internal object IosFocus {

    const val DND = 0
    const val PERSONAL = 1
    const val WORK = 2
    const val SLEEP = 3

    class Mode(val id: Int, val title: String, val subtitle: String)

    val MODES = listOf(
        Mode(DND, "Do Not Disturb", "Silence all notifications"),
        Mode(PERSONAL, "Personal", "Turn off work, focus on you"),
        Mode(WORK, "Work", "Get things done"),
        Mode(SLEEP, "Sleep", "Relax and get some rest")
    )

    private const val DEFAULT_TITLE = "Focus"
    private const val GRACE_MS = 2500L

    /** Name of the mode the user picked last, while the system's do not disturb is on. */
    @Volatile
    var selected: String? = null
        private set

    private var selectedAt = 0L
    private var activeRule: String? = null
    private val kinds = WeakHashMap<View, Boolean>()

    fun isFocusTile(view: View?): Boolean {
        if (view == null) return false
        val known = synchronized(kinds) { kinds[view] }
        if (known != null) return known
        val key = IosLayout.keyFor(view)
        val focus = key.contains("dnd") || key.contains("donotdisturb") || key.contains("zen")
        synchronized(kinds) { kinds[view] = focus }
        return focus
    }

    /** What the tile reads: the picked mode while one is on, "Focus" while it is off. */
    fun titleFor(active: Boolean): String = if (active) (selected ?: MODES[0].title) else DEFAULT_TITLE

    /** Forgets the picked mode once the system says do not disturb is off (not in the first moments after a pick). */
    fun clearSelection() {
        if (selected != null && SystemClock.uptimeMillis() - selectedAt > GRACE_MS) selected = null
    }

    fun select(context: Context, mode: Mode) {
        selected = mode.title
        selectedAt = SystemClock.uptimeMillis()
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (activateRule(manager, mode)) return
        val filter = if (mode.id == SLEEP) {
            NotificationManager.INTERRUPTION_FILTER_ALARMS
        } else {
            NotificationManager.INTERRUPTION_FILTER_PRIORITY
        }
        runCatching { manager.setInterruptionFilter(filter) }
    }

    fun turnOff(context: Context) {
        selected = null
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        val id = activeRule
        if (id != null) {
            activeRule = null
            runCatching {
                val rule = manager.getAutomaticZenRule(id)
                if (rule != null) setRuleState(manager, id, Condition(rule.conditionId, "", Condition.STATE_FALSE))
            }
        }
        runCatching { manager.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_ALL) }
    }

    /** Switches on the system's mode of that name, when there is one. */
    private fun activateRule(manager: NotificationManager, mode: Mode): Boolean {
        if (mode.id == DND) return false
        val rules = runCatching { manager.automaticZenRules }.getOrNull() ?: return false
        val words = when (mode.id) {
            SLEEP -> listOf("sleep", "bedtime", "tidur")
            WORK -> listOf("work", "kerja")
            else -> listOf("personal", "pribadi")
        }
        for ((id, rule) in rules) {
            val name = rule.name?.lowercase() ?: continue
            if (words.none { name.contains(it) }) continue
            val switched = runCatching { setRuleState(manager, id, Condition(rule.conditionId, "", Condition.STATE_TRUE)) }.getOrDefault(false)
            if (switched) {
                activeRule = id
                return true
            }
        }
        return false
    }

    private fun setRuleState(manager: NotificationManager, id: String, condition: Condition): Boolean {
        val method = manager.javaClass.findMethod("setAutomaticZenRuleState") { it.parameterTypes.size == 2 } ?: return false
        method.invoke(manager, id, condition)
        return true
    }
}

/**
 * The four Focus modes as long glass pills, in the middle of the screen. They grow out of the Focus tile one after the
 * other with a small bounce and go back into it when the dialog closes (a plain ease, without the bounce, so the
 * close starts at once). A swipe up or down moves all the pills with the finger and they spring back. Tapping a pill
 * picks the mode, tapping anywhere else closes the dialog.
 */
internal class IosFocusDialog(
    context: Context,
    /** The Focus tile, in this view's coordinates. */
    private val anchor: RectF,
    private val selected: String?,
    private val onPick: (IosFocus.Mode) -> Unit,
    private val onClose: (View) -> Unit
) : View(context) {

    private class Card(val mode: IosFocus.Mode) {
        val rect = RectF()
        val press = PressState(1.04f)
    }

    private val cards = IosFocus.MODES.map { Card(it) }
    private val drag = PressState(1f)
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ink = Paint(Paint.ANTI_ALIAS_FLAG)
    private val title = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private val sub = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private val live = RectF()
    private val shown = RectF()
    private val path = Path()
    private val cut = Path()
    private val part = RectF()
    private val clip = Path()
    private val captureBounds = Rect()
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private var scale = 1f
    private var progress = 0f
    private var closing = false
    private var animator: ValueAnimator? = null
    private var lastDraw = 0L
    private var pressCard: Card? = null
    private var moved = false
    private var downRawY = 0f
    private var downRawX = 0f

    init {
        isClickable = true
        title.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        title.textAlign = Paint.Align.CENTER
        sub.textAlign = Paint.Align.CENTER
        ink.style = Paint.Style.FILL
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        animateTo(1f, OPEN_MS, null)
    }

    override fun onDetachedFromWindow() {
        animator?.cancel()
        super.onDetachedFromWindow()
    }

    private fun statusBarInset(): Float {
        val resources = resources
        val id = resources.getIdentifier("status_bar_height", "dimen", "android")
        val bar = if (id > 0) resources.getDimension(id) else 32f * resources.displayMetrics.density
        return bar + 14f * resources.displayMetrics.density
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        // Lay out on a 1080 wide virtual canvas, then fit BOTH axes (like the folder dialog). The cards are kept
        // compact and start a little below the status bar, and the whole stack is capped to 68% of the free
        // height, so the pills stay small on a landscape screen instead of filling it edge to edge.
        val virtualWidth = 1080f
        val virtualMargin = 220f
        val virtualCard = 128f
        val virtualGap = 22f
        val virtualHeight = cards.size * virtualCard + (cards.size - 1) * virtualGap
        val topInset = statusBarInset()
        val available = (h - topInset).coerceAtLeast(1f)
        val fit = minOf(w / virtualWidth, available / virtualHeight * 0.68f)
        scale = fit
        captureBounds.set(0, 0, w, h)
        val contentWidth = virtualWidth * fit
        val offsetX = (w - contentWidth) / 2f
        val margin = virtualMargin * fit
        val cardHeight = virtualCard * fit
        val gap = virtualGap * fit
        val total = cards.size * cardHeight + (cards.size - 1) * gap
        var top = topInset + ((available - total) / 2f).coerceAtLeast(0f)
        for (card in cards) {
            val left = offsetX + margin
            val right = offsetX + (virtualWidth - virtualMargin) * fit
            card.rect.set(left, top, right, top + cardHeight)
            top += cardHeight + gap
        }
    }

    private fun animateTo(target: Float, duration: Long, end: (() -> Unit)?) {
        animator?.cancel()
        val animation = ValueAnimator.ofFloat(progress, target)
        animation.duration = duration
        animation.interpolator = LinearInterpolator()
        animation.addUpdateListener {
            progress = it.animatedValue as Float
            invalidate()
        }
        animation.addListener(object : AnimatorListenerAdapter() {
            private var canceled = false

            override fun onAnimationCancel(animation: Animator) {
                canceled = true
            }

            override fun onAnimationEnd(animation: Animator) {
                if (!canceled) end?.invoke()
            }
        })
        animator = animation
        animation.start()
    }

    private fun dismiss() {
        if (closing) return
        closing = true
        animateTo(0f, CLOSE_MS) { onClose(this) }
    }

    override fun onDraw(canvas: Canvas) {
        val t = progress.coerceIn(0f, 1f)
        if (t <= 0.001f) return
        val now = SystemClock.uptimeMillis()
        lastDraw = now
        var animating = drag.tick(now)
        val count = cards.size
        for (index in 0 until count) {
            val card = cards[index]
            if (card.press.tick(now)) animating = true
            val delay = STAGGER * index / maxOf(count - 1, 1)
            val local = ((t - delay) / (1f - delay)).coerceIn(0f, 1f)
            // Opening overshoots and settles; closing is a plain ease that starts at full speed.
            val eased = if (closing) 1f - CLOSE.getInterpolation(1f - local) else LIQUID.getInterpolation(local).coerceIn(0f, 1.12f)
            val fade = if (closing) ((local - 0.05f) / 0.35f) else ((local - 0.3f) / 0.5f)
            drawCard(canvas, card, eased, fade.coerceIn(0f, 1f))
        }
        if (animating) postInvalidateOnAnimation()
    }

    private fun drawCard(canvas: Canvas, card: Card, eased: Float, inkAlpha: Float) {
        val final = card.rect
        val press = card.press
        val lift = drag.dy
        live.set(
            anchor.left + (final.left - anchor.left) * eased,
            anchor.top + (final.top - anchor.top) * eased,
            anchor.right + (final.right - anchor.right) * eased,
            anchor.bottom + (final.bottom - anchor.bottom) * eased
        )
        val grow = press.scale
        shown.set(live)
        if (grow != 1f || lift != 0f) {
            val halfW = live.width() * grow / 2f
            val halfH = live.height() * grow / 2f
            shown.set(live.centerX() - halfW, live.centerY() - halfH + lift, live.centerX() + halfW, live.centerY() + halfH + lift)
        }
        val radius = shown.height() / 2f
        if (!Guard.run("IosFocus.glass", false) { TranssionGlassOverlay.drawTiles(this, canvas, shown, radius, captureBounds, 1f) }) {
            fill.style = Paint.Style.FILL
            fill.color = Color.argb(60, 255, 255, 255)
            canvas.drawRoundRect(shown, radius, radius, fill)
            fill.style = Paint.Style.STROKE
            fill.strokeWidth = 3f * scale
            fill.color = Color.argb(80, 255, 255, 255)
            canvas.drawRoundRect(shown, radius, radius, fill)
        }
        IosPress.drawGlow(canvas, shown, radius, press.glow, press.touchX, press.touchY)
        if (inkAlpha <= 0.01f) return

        val saved = canvas.save()
        canvas.translate(0f, lift)
        canvas.scale(grow, grow, live.centerX(), live.centerY())
        clip.reset()
        clip.addRoundRect(live, live.height() / 2f, live.height() / 2f, Path.Direction.CW)
        canvas.clipPath(clip)
        val alpha = (255f * inkAlpha).toInt()
        ink.color = Color.argb(alpha, 255, 255, 255)
        drawIcon(canvas, card.mode.id, live.left + 90f * scale, live.centerY(), 28f * scale)

        title.color = Color.argb(alpha, 255, 255, 255)
        sub.color = Color.argb((190f * inkAlpha).toInt(), 255, 255, 255)
        title.textSize = 36f * scale
        sub.textSize = 28f * scale
        val room = (live.width() - 2f * 170f * scale).coerceAtLeast(1f)
        val name = TextUtils.ellipsize(card.mode.title, title, room, TextUtils.TruncateAt.END).toString()
        val line = TextUtils.ellipsize(card.mode.subtitle, sub, room, TextUtils.TruncateAt.END).toString()
        canvas.drawText(name, live.centerX(), live.centerY() - 7f * scale, title)
        canvas.drawText(line, live.centerX(), live.centerY() + 32f * scale, sub)

        val x = live.right - 90f * scale
        if (card.mode.id == IosFocus.DND) {
            for (dot in -1..1) canvas.drawCircle(x + dot * 19f * scale, live.centerY(), 5f * scale, ink)
        } else if (card.mode.title == selected) {
            ink.style = Paint.Style.STROKE
            ink.strokeWidth = 6.5f * scale
            ink.strokeCap = Paint.Cap.ROUND
            ink.strokeJoin = Paint.Join.ROUND
            path.reset()
            path.moveTo(x - 18f * scale, live.centerY())
            path.lineTo(x - 5f * scale, live.centerY() + 14f * scale)
            path.lineTo(x + 20f * scale, live.centerY() - 14f * scale)
            canvas.drawPath(path, ink)
            ink.style = Paint.Style.FILL
        }
        canvas.restoreToCount(saved)
    }

    /** Small flat glyphs: a moon, a person, an ID badge and a bed, white, [r] is half of their size. */
    private fun drawIcon(canvas: Canvas, mode: Int, cx: Float, cy: Float, r: Float) {
        path.reset()
        when (mode) {
            IosFocus.DND -> {
                path.addCircle(cx, cy, r, Path.Direction.CW)
                cut.reset()
                cut.addCircle(cx + r * 0.62f, cy - r * 0.42f, r * 0.88f, Path.Direction.CW)
                path.op(cut, Path.Op.DIFFERENCE)
            }
            IosFocus.PERSONAL -> {
                path.addCircle(cx, cy - r * 0.42f, r * 0.42f, Path.Direction.CW)
                part.set(cx - r * 0.9f, cy + r * 0.18f, cx + r * 0.9f, cy + r * 0.95f)
                val top = r * 0.9f
                path.addRoundRect(part, floatArrayOf(top, top, top, top, r * 0.12f, r * 0.12f, r * 0.12f, r * 0.12f), Path.Direction.CW)
            }
            IosFocus.WORK -> {
                part.set(cx - r * 0.66f, cy - r * 0.95f, cx + r * 0.66f, cy + r * 0.95f)
                path.addRoundRect(part, r * 0.22f, r * 0.22f, Path.Direction.CW)
                cut.reset()
                part.set(cx - r * 0.24f, cy - r * 0.72f, cx + r * 0.24f, cy - r * 0.6f)
                cut.addRoundRect(part, r * 0.06f, r * 0.06f, Path.Direction.CW)
                cut.addCircle(cx, cy - r * 0.12f, r * 0.2f, Path.Direction.CW)
                part.set(cx - r * 0.42f, cy + r * 0.2f, cx + r * 0.42f, cy + r * 0.6f)
                cut.addRoundRect(part, floatArrayOf(r * 0.4f, r * 0.4f, r * 0.4f, r * 0.4f, r * 0.05f, r * 0.05f, r * 0.05f, r * 0.05f), Path.Direction.CW)
                path.op(cut, Path.Op.DIFFERENCE)
            }
            else -> {
                part.set(cx - r * 1.05f, cy - r * 0.62f, cx - r * 0.85f, cy + r * 0.7f)
                path.addRoundRect(part, r * 0.06f, r * 0.06f, Path.Direction.CW)
                part.set(cx - r * 1.05f, cy + r * 0.12f, cx + r * 1.05f, cy + r * 0.52f)
                path.addRoundRect(part, r * 0.1f, r * 0.1f, Path.Direction.CW)
                part.set(cx + r * 0.85f, cy + r * 0.12f, cx + r * 1.05f, cy + r * 0.7f)
                path.addRoundRect(part, r * 0.06f, r * 0.06f, Path.Direction.CW)
                part.set(cx - r * 0.72f, cy - r * 0.24f, cx - r * 0.12f, cy + r * 0.04f)
                path.addRoundRect(part, r * 0.12f, r * 0.12f, Path.Direction.CW)
                part.set(cx - r * 0.02f, cy - r * 0.2f, cx + r * 0.95f, cy + r * 0.04f)
                path.addRoundRect(part, r * 0.1f, r * 0.1f, Path.Direction.CW)
            }
        }
        canvas.drawPath(path, ink)
    }

    private fun cardAt(x: Float, y: Float): Card? {
        for (card in cards) {
            if (card.rect.contains(x, y)) return card
        }
        return null
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (closing) return true
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downRawX = event.rawX
                downRawY = event.rawY
                moved = false
                parent?.requestDisallowInterceptTouchEvent(true)
                val now = SystemClock.uptimeMillis()
                val card = cardAt(event.x, event.y - drag.dy)
                pressCard = card
                card?.press?.down(event.x, event.y, now)
                drag.down(event.x, event.y, now)
                invalidate()
            }
            MotionEvent.ACTION_MOVE -> {
                val offsetX = event.rawX - downRawX
                val offsetY = event.rawY - downRawY
                if (!moved && (abs(offsetX) > slop || abs(offsetY) > slop)) moved = true
                pressCard?.press?.move(0f, 0f, event.x, event.y)
                if (moved) drag.move(0f, IosPress.rubber(offsetY, min(width, height) * 0.6f), event.x, event.y)
                invalidate()
            }
            MotionEvent.ACTION_UP -> {
                val now = SystemClock.uptimeMillis()
                val pressed = pressCard
                pressCard = null
                pressed?.press?.up(now)
                drag.up(now)
                invalidate()
                if (!moved) {
                    if (pressed != null) {
                        onPick(pressed.mode)
                        dismiss()
                    } else {
                        dismiss()
                    }
                }
            }
            MotionEvent.ACTION_CANCEL -> {
                val now = SystemClock.uptimeMillis()
                pressCard?.press?.up(now)
                pressCard = null
                drag.up(now)
                invalidate()
            }
        }
        return true
    }

    private companion object {
        const val OPEN_MS = 560L
        const val CLOSE_MS = 340L
        const val STAGGER = 0.3f
        val LIQUID = PathInterpolator(0.22f, 1.28f, 0.36f, 1f)
        val CLOSE = PathInterpolator(0.15f, 0.45f, 0.2f, 1f)
    }
}
