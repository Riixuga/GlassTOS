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
import android.graphics.RuntimeShader
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.TextPaint
import android.text.TextUtils
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewTreeObserver
import android.view.ViewGroup
import android.widget.FrameLayout
import android.view.animation.PathInterpolator
import android.widget.ImageView
import com.miko.ghost.data.source.PrefKeys
import com.miko.ghost.xposed.systemui.GlassConfig
import com.miko.ghost.xposed.systemui.TranssionGlassOverlay
import com.miko.ghost.xposed.hook.Guard
import com.miko.ghost.xposed.hook.HookEnv
import com.miko.ghost.xposed.hook.call
import com.miko.ghost.xposed.hook.field
import java.util.WeakHashMap

/**
 * Live view of one quick settings tile for the folder and its dialog: label, state and icon are read from the tile
 * behind the tile view, and a tap goes back to that tile. Nothing here replaces the tile, it only drives it.
 */
internal class IosTileRef(val view: View, val conn: Int) {

    var label: String = ""
        private set
    var secondary: String = ""
        private set
    var on: Boolean = false
        private set
    var unavailable: Boolean = false
        private set
    var icon: Drawable? = null
        private set

    private var signature = ""

    private fun tile(): Any? = view.field("mTile")

    /** Reads the tile's current state. Returns true when something visible changed. */
    fun refresh(): Boolean {
        val tile = tile() ?: return false
        val state = tile.call("getState")
        val level = state.field("state") as? Int ?: 1
        val title = ((state.field("label") as? CharSequence) ?: (tile.call("getTileLabel") as? CharSequence))?.toString().orEmpty()
        val sub = (state.field("secondaryLabel") as? CharSequence)?.toString().orEmpty()
        val source = state.field("icon")
        val sign = level.toString() + "|" + title + "|" + sub + "|" + (source?.toString() ?: "")
        if (sign == signature && icon != null) return false
        signature = sign
        label = title
        secondary = sub
        on = level == 2
        unavailable = level == 0
        icon = loadIcon(source)
        return true
    }

    private fun loadIcon(source: Any?): Drawable? {
        val direct = source.call("getDrawable", view.context) as? Drawable
        val base = direct ?: firstImage(view)?.drawable
        val copy = base?.constantState?.newDrawable()?.mutate() ?: base
        copy?.setTint(Color.WHITE)
        return copy
    }

    private fun firstImage(root: View): ImageView? {
        if (root is ImageView) return root
        if (root is ViewGroup) {
            for (index in 0 until root.childCount) {
                val found = firstImage(root.getChildAt(index))
                if (found != null) return found
            }
        }
        return null
    }

    /** The stock anchor object of the tile view, so a tile dialog opens from the same place as in stock. */
    private fun expandable(): Any? {
        view.field("mExpandable")?.let { return it }
        val frame = view.field("mIconFrame") ?: return null
        return runCatching {
            val type = Class.forName("com.android.systemui.animation.Expandable\$Companion\$fromView\$1", false, HookEnv.classLoader)
            val ctor = type.getDeclaredConstructor(Any::class.java, Int::class.javaPrimitiveType)
            ctor.isAccessible = true
            ctor.newInstance(frame, 0)
        }.getOrNull()
    }

    fun click() {
        tile().call("click", expandable())
    }

    fun longClick() {
        tile().call("longClick", expandable())
    }

    fun secondaryClick() {
        tile().call("secondaryClick", expandable())
    }

    fun accent(): Int = when (conn) {
        CONN_AIRPLANE -> 0xFFFF9F0A.toInt()
        CONN_CELL, CONN_HOTSPOT -> 0xFF30D158.toInt()
        else -> 0xFF0A84FF.toInt()
    }

    companion object {
        private val cache = WeakHashMap<View, IosTileRef>()

        /** One shared reference per tile view, so the folder does not rebuild icons on every layout pass. */
        fun of(view: View, conn: Int): IosTileRef {
            synchronized(cache) {
                val known = cache[view]
                if (known != null) return known
                val created = IosTileRef(view, conn)
                cache[view] = created
                return created
            }
        }
    }
}

/**
 * The connectivity folder: a 2x2 card with Airplane, Quick Share and Wi-Fi as big buttons and mobile data,
 * Bluetooth, hotspot and VPN as the small ones in the last cell. Tap a button to toggle it; tap the card or hold it
 * to expand it into [IosFolderDialog].
 */
internal class IosFolderView(context: Context, private val onOpen: () -> Unit) : View(context) {

    private var members: List<IosTileRef> = emptyList()
    private val ui = Handler(Looper.getMainLooper())
    private val card = Paint(Paint.ANTI_ALIAS_FLAG)
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rects = Array(SLOTS) { RectF() }
    private val area = RectF()
    private val pulseStart = LongArray(SLOTS) { -PULSE_MS }
    private var downX = 0f
    private var downY = 0f
    private var animateUntil = 0L
    private var pressedSlot = -1
    private var longFired = false
    private var moved = false
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private val longPress = Runnable {
        if (!longFired && !moved && isAttachedToWindow) {
            longFired = true
            val ref = if (pressedSlot >= 0) refFor(SLOT_CONN[pressedSlot]) else null
            if (ref != null) ref.longClick() else onOpen()
        }
    }

    private val ticker = object : Runnable {
        override fun run() {
            if (refreshMembers()) invalidate()
            ui.postDelayed(this, REFRESH_MS)
        }
    }

    /** After a tap the buttons follow the tile's state change frame by frame instead of waiting for the ticker. */
    private val follow = object : Runnable {
        override fun run() {
            refreshMembers()
            invalidate()
            if (SystemClock.uptimeMillis() < animateUntil) ui.postDelayed(this, FOLLOW_MS)
        }
    }

    init {
        isClickable = true
        isLongClickable = true
        setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.x
                    downY = event.y
                    longFired = false
                    moved = false
                    pressedSlot = slotAt(event.x, event.y)
                    parent?.requestDisallowInterceptTouchEvent(true)
                    ui.removeCallbacks(longPress)
                    ui.postDelayed(longPress, ViewConfiguration.getLongPressTimeout().toLong())
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!moved && (kotlin.math.abs(event.x - downX) > slop || kotlin.math.abs(event.y - downY) > slop)) {
                        moved = true
                        ui.removeCallbacks(longPress)
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    ui.removeCallbacks(longPress)
                    if (moved || longFired) return@setOnTouchListener true
                    if (pressedSlot >= 0) {
                        handleTap(pressedSlot)
                    } else {
                        onOpen()
                    }
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    ui.removeCallbacks(longPress)
                    true
                }
                else -> true
            }
        }
    }

    fun setMembers(list: List<IosTileRef>) {
        var same = members.size == list.size
        if (same) {
            for (index in list.indices) {
                if (members[index] !== list[index]) same = false
            }
        }
        if (same) return
        members = list
        refreshMembers()
        invalidate()
    }

    fun currentMembers(): List<IosTileRef> = members

    /** Round button of the tile [conn] in this view's own coordinates; null when the folder has no such button. */
    fun buttonRect(conn: Int): RectF? {
        for (slot in 0 until SLOTS) {
            if (SLOT_CONN[slot] == conn) return RectF(rects[slot])
        }
        return null
    }

    private fun refreshMembers(): Boolean {
        var changed = false
        for (ref in members) {
            if (ref.refresh()) changed = true
        }
        return changed
    }

    private fun refFor(conn: Int): IosTileRef? {
        for (ref in members) {
            if (ref.conn == conn) return ref
        }
        return null
    }

    private fun slotAt(x: Float, y: Float): Int {
        for (slot in 0 until SLOTS) {
            if (rects[slot].contains(x, y)) return slot
        }
        return -1
    }

    private fun handleTap(slot: Int) {
        val ref = refFor(SLOT_CONN[slot])
        if (ref != null) {
            ref.click()
            val now = SystemClock.uptimeMillis()
            pulseStart[slot] = now
            animateUntil = now + FOLLOW_FOR_MS
            ui.removeCallbacks(follow)
            ui.post(follow)
            invalidate()
        } else {
            onOpen()
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        ui.post(ticker)
    }

    override fun onDetachedFromWindow() {
        ui.removeCallbacks(ticker)
        ui.removeCallbacks(follow)
        ui.removeCallbacks(longPress)
        super.onDetachedFromWindow()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val width = w.toFloat()
        val height = h.toFloat()
        val pad = width * 0.072f
        val big = width * 0.362f
        rects[0].set(pad, pad, pad + big, pad + big)
        rects[1].set(width - pad - big, pad, width - pad, pad + big)
        rects[2].set(pad, height - pad - big, pad + big, height - pad)
        val gap = big * 0.14f
        val small = (big - gap) / 2f
        val x0 = width - pad - big
        val y0 = height - pad - big
        rects[3].set(x0, y0, x0 + small, y0 + small)
        rects[4].set(x0 + small + gap, y0, x0 + big, y0 + small)
        rects[5].set(x0, y0 + small + gap, x0 + small, y0 + big)
        rects[6].set(x0 + small + gap, y0 + small + gap, x0 + big, y0 + big)
    }

    override fun onDraw(canvas: Canvas) {
        val width = this.width.toFloat()
        val height = this.height.toFloat()
        val radius = width * 0.16f
        area.set(0f, 0f, width, height)
        if (!drawGlass(canvas, area, radius)) {
            card.style = Paint.Style.FILL
            card.color = Color.argb(46, 255, 255, 255)
            canvas.drawRoundRect(area, radius, radius, card)
            card.style = Paint.Style.STROKE
            card.strokeWidth = Math.max(2f, width * 0.006f)
            card.color = Color.argb(90, 255, 255, 255)
            canvas.drawRoundRect(area, radius, radius, card)
        }
        val now = SystemClock.uptimeMillis()
        for (slot in 0 until SLOTS) {
            val ref = refFor(SLOT_CONN[slot]) ?: continue
            drawButton(canvas, rects[slot], ref, now, slot)
        }
    }

    /** The shared tile glass (blur, refraction, rim, tint) like the tiles; false keeps the flat body as fallback. */
    private fun drawGlass(canvas: Canvas, rect: RectF, radius: Float): Boolean =
        Guard.run("IosTiles.folder_glass", false) {
            TranssionGlassOverlay.drawTiles(this, canvas, rect, radius, null, 1f)
        }

    private fun drawButton(canvas: Canvas, rect: RectF, ref: IosTileRef, now: Long, slot: Int) {
        fill.style = Paint.Style.FILL
        fill.color = if (ref.on) ref.accent() else Color.argb(64, 255, 255, 255)
        val pulse = pulseOf(now, pulseStart[slot])
        val radius = rect.width() / 2f * pulse
        canvas.drawCircle(rect.centerX(), rect.centerY(), radius, fill)
        val icon = ref.icon ?: return
        val half = radius * 0.5f
        icon.setBounds(
            (rect.centerX() - half).toInt(),
            (rect.centerY() - half).toInt(),
            (rect.centerX() + half).toInt(),
            (rect.centerY() + half).toInt()
        )
        icon.draw(canvas)
    }

    /** One short bump of the tapped button, drawn on the button itself. */
    private fun pulseOf(now: Long, start: Long): Float {
        val t = ((now - start).toFloat() / PULSE_MS).coerceIn(0f, 1f)
        return 1f + 0.14f * kotlin.math.sin(Math.PI.toFloat() * t)
    }

    private companion object {
        const val SLOTS = 7
        const val REFRESH_MS = 1000L
        const val FOLLOW_MS = 16L
        const val FOLLOW_FOR_MS = 1400L
        const val PULSE_MS = 240L
        val SLOT_CONN = intArrayOf(CONN_AIRPLANE, CONN_SHARE, CONN_WIFI, CONN_CELL, CONN_BLUETOOTH, CONN_HOTSPOT, CONN_VPN)
    }
}

/**
 * The expanded folder: every connectivity tile as a card, Airplane first, then the big Wi-Fi / Quick Share / mobile
 * data / Bluetooth cards, then the wide ones (hotspot, VPN, NFC). A tap toggles the tile, holding opens its own
 * settings, a tap outside closes the dialog.
 *
 * Opening: every card grows out of the round button of its own tile in the folder (no fade at all, the glass is
 * fully there from the first frame). While the cards stretch to their places they overlap and run together; a
 * smooth-union field (see [NECK_SHADER]) paints the liquid bridges between them, and the bridges thin out and snap
 * when the cards pull apart. Closing plays the same motion backwards into the folder buttons.
 */
internal class IosFolderDialog(
    context: Context,
    private val refs: List<IosTileRef>,
    startRect: RectF,
    /** Round button of every tile in the folder, in this view's coordinates, keyed by tile id (CONN_*). */
    private val startIcons: Map<Int, RectF>,
    private val onClose: (View) -> Unit
) : View(context) {

    private class Card(val ref: IosTileRef, val rect: RectF, val square: Boolean) {
        /** Icon circle of the finished card. */
        val icon = RectF()
        var unit = 0f
        var edge = 0f
        /** Corner radius of the finished card. */
        var radius = 0f
    }

    private val cards = ArrayList<Card>()
    /** Start shape of every card: the folder button of its tile (or a slice of the folder card as fallback). */
    private val pieces = ArrayList<RectF>()
    private val iconStarts = ArrayList<RectF>()
    private var startRadius = FloatArray(0)
    private var live: Array<RectF> = emptyArray()
    private var liveRadius = FloatArray(0)
    private var liveMove = FloatArray(0)
    private val startArea = RectF(startRect)
    private val ui = Handler(Looper.getMainLooper())
    private val pulseStart = WeakHashMap<IosTileRef, Long>()
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val label = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private val sub = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private val captureBounds = Rect()
    private val clip = Path()
    private val iconRect = RectF()
    private val neck = Paint()
    private val neckBounds = RectF()
    private val boxes = FloatArray(NECK_MAX * 4)
    private val radii = FloatArray(NECK_MAX)
    private var neckShader: RuntimeShader? = null
    private var neckBroken = false
    private var downX = 0f
    private var downY = 0f
    private var downTime = 0L
    private var scale = 1f
    private var progress = 0f
    private var closing = false
    private var animator: ValueAnimator? = null
    private var followUntil = 0L

    private val ticker = object : Runnable {
        override fun run() {
            if (refresh()) invalidate()
            ui.postDelayed(this, REFRESH_MS)
        }
    }

    /** Follows a toggled tile frame by frame for a moment so its card updates and pulses in place. */
    private val follow = object : Runnable {
        override fun run() {
            refresh()
            invalidate()
            if (SystemClock.uptimeMillis() < followUntil) ui.postDelayed(this, FOLLOW_MS)
        }
    }

    init {
        isClickable = true
        label.typeface = Typeface.DEFAULT_BOLD
        sub.typeface = Typeface.DEFAULT
    }

    /** Plays the close animation first; the host removes the view when [onClose] fires. */
    fun dismiss() {
        if (closing) return
        closing = true
        ui.removeCallbacks(ticker)
        animateTo(0f, CLOSE_MS) { onClose(this) }
    }

    private fun animateTo(target: Float, duration: Long, end: (() -> Unit)? = null) {
        animator?.cancel()
        val animation = ValueAnimator.ofFloat(progress, target)
        animation.duration = duration
        animation.interpolator = LINEAR
        animation.addUpdateListener {
            progress = it.animatedValue as Float
            invalidate()
        }
        animation.addListener(object : AnimatorListenerAdapter() {
            private var cancelled = false
            override fun onAnimationCancel(a: Animator) {
                cancelled = true
            }
            override fun onAnimationEnd(a: Animator) {
                if (!cancelled) end?.invoke()
            }
        })
        animator = animation
        animation.start()
    }

    private fun refresh(): Boolean {
        var changed = false
        for (ref in refs) {
            if (ref.refresh()) changed = true
        }
        return changed
    }

    private fun refOf(conn: Int): IosTileRef? {
        for (ref in refs) {
            if (ref.conn == conn) return ref
        }
        return null
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        refresh()
        if (!closing) {
            progress = 0f
            animateTo(1f, OPEN_MS)
        }
        ui.post(ticker)
    }

    override fun onDetachedFromWindow() {
        animator?.cancel()
        animator = null
        ui.removeCallbacks(ticker)
        ui.removeCallbacks(follow)
        super.onDetachedFromWindow()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        scale = w / 1080f
        cards.clear()
        val margin = 105f * scale
        val gap = 43f * scale
        val cardWidth = w - 2f * margin
        val pill = 188f * scale
        val square = (cardWidth - gap) / 2f
        val squareHeight = 420f * scale
        var y = 345f * scale

        val first = refOf(CONN_AIRPLANE)
        if (first != null) {
            cards.add(Card(first, RectF(margin, y, margin + cardWidth, y + pill), false))
            y += pill + gap
        }
        val squares = ArrayList<IosTileRef>()
        for (conn in SQUARE_ORDER) {
            val ref = refOf(conn)
            if (ref != null) squares.add(ref)
        }
        var index = 0
        while (index < squares.size) {
            cards.add(Card(squares[index], RectF(margin, y, margin + square, y + squareHeight), true))
            if (index + 1 < squares.size) {
                cards.add(Card(squares[index + 1], RectF(margin + square + gap, y, margin + cardWidth, y + squareHeight), true))
            }
            y += squareHeight + gap
            index += 2
        }
        for (conn in PILL_ORDER) {
            val ref = refOf(conn) ?: continue
            cards.add(Card(ref, RectF(margin, y, margin + cardWidth, y + pill), false))
            y += pill + gap
        }
        for (card in cards) layoutCard(card)
        live = Array(cards.size) { RectF() }
        liveRadius = FloatArray(cards.size)
        liveMove = FloatArray(cards.size)
        buildPieces()
    }

    /** Where the icon circle and the corners of a finished card are. */
    private fun layoutCard(card: Card) {
        val rect = card.rect
        val width = rect.width()
        val height = rect.height()
        card.unit = minOf(112f * scale, if (card.square) minOf(width, height) * 0.42f else height * 0.58f)
        card.edge = minOf(28f * scale, if (card.square) minOf(width, height) * 0.07f else height * 0.14f)
        val left = rect.left + card.edge
        val top = if (card.square) rect.top + card.edge else rect.centerY() - card.unit / 2f
        card.icon.set(left, top, left + card.unit, top + card.unit)
        card.radius = if (card.square) minOf(width, height) * 0.16f else height / 2f
    }

    /** Every card starts as the round button of its own tile; without that button it is a slice of the folder card. */
    private fun buildPieces() {
        pieces.clear()
        iconStarts.clear()
        startRadius = FloatArray(cards.size)
        if (cards.isEmpty()) return
        val sliceable = startArea.width() >= 8f && startArea.height() >= 8f
        val cols = 2
        val rows = (cards.size + cols - 1) / cols
        val cellW = startArea.width() / cols
        val cellH = startArea.height() / rows
        val inset = minOf(cellW, cellH) * 0.06f
        for (index in cards.indices) {
            val card = cards[index]
            val button = startIcons[card.ref.conn]
            if (button != null && button.width() >= 8f && button.height() >= 8f) {
                pieces.add(RectF(button))
                iconStarts.add(RectF(button))
                startRadius[index] = minOf(button.width(), button.height()) / 2f
                continue
            }
            val piece: RectF
            if (sliceable) {
                val col = index % cols
                val row = (index / cols).coerceAtMost(rows - 1)
                val left = startArea.left + col * cellW + inset
                val top = startArea.top + row * cellH + inset
                piece = RectF(left, top, left + cellW - 2f * inset, top + cellH - 2f * inset)
            } else {
                piece = RectF(card.rect)
            }
            val half = card.unit * 0.25f
            pieces.add(piece)
            iconStarts.add(RectF(piece.centerX() - half, piece.centerY() - half, piece.centerX() + half, piece.centerY() + half))
            startRadius[index] = minOf(piece.width(), piece.height()) * 0.16f
        }
    }

    override fun onDraw(canvas: Canvas) {
        val t = progress.coerceIn(0f, 1f)
        if (t <= 0.001f || cards.isEmpty() || pieces.size != cards.size) return
        val now = SystemClock.uptimeMillis()
        val count = cards.size
        // Every card has its own clock (a small stagger), so they do not all arrive at the same moment and the
        // gaps between them open one after the other.
        for (index in 0 until count) {
            val card = cards[index]
            val piece = pieces[index]
            val delay = STAGGER * index / maxOf(count - 1, 1)
            val local = ((t - delay) / (1f - delay)).coerceIn(0f, 1f)
            val eased = LIQUID.getInterpolation(local).coerceIn(0f, 1.1f)
            val rect = live[index]
            rect.left = piece.left + (card.rect.left - piece.left) * eased
            rect.top = piece.top + (card.rect.top - piece.top) * eased
            rect.right = piece.right + (card.rect.right - piece.right) * eased
            rect.bottom = piece.bottom + (card.rect.bottom - piece.bottom) * eased
            // A small squash while it travels: the card bulges along its path and settles flat.
            val bulge = kotlin.math.sin(Math.PI.toFloat() * local) * (1f - local)
            val cx = rect.centerX()
            val cy = rect.centerY()
            val halfW = rect.width() * (1f + 0.05f * bulge) / 2f
            val halfH = rect.height() * (1f - 0.035f * bulge) / 2f
            rect.set(cx - halfW, cy - halfH, cx + halfW, cy + halfH)
            // The corners go from the circle of the button to the corners of the card with the same motion.
            val morph = eased.coerceIn(0f, 1f)
            liveRadius[index] = (startRadius[index] + (card.radius - startRadius[index]) * morph)
                .coerceAtMost(minOf(halfW, halfH)).coerceAtLeast(0f)
            liveMove[index] = eased
        }
        drawNecks(canvas, count, t)
        for (index in 0 until count) {
            drawCard(canvas, cards[index], live[index], liveRadius[index], liveMove[index], index, now)
        }
    }

    /** Liquid bridges between the cards: the union of all card shapes with a smooth minimum, minus the cards. */
    private fun drawNecks(canvas: Canvas, count: Int, t: Float) {
        if (neckBroken || count < 2 || !GlassConfig.tilesActive) return
        val k = NECK_K * scale * neckCurve(t)
        if (k < 2f) return
        val shader = neckShader ?: createNeckShader() ?: return
        val used = minOf(count, NECK_MAX)
        neckBounds.setEmpty()
        for (index in 0 until NECK_MAX) {
            if (index < used) {
                val rect = live[index]
                val halfW = rect.width() / 2f
                val halfH = rect.height() / 2f
                boxes[index * 4] = rect.centerX()
                boxes[index * 4 + 1] = rect.centerY()
                boxes[index * 4 + 2] = halfW
                boxes[index * 4 + 3] = halfH
                radii[index] = minOf(liveRadius[index], minOf(halfW, halfH))
                neckBounds.union(rect)
            } else {
                boxes[index * 4] = 0f
                boxes[index * 4 + 1] = 0f
                boxes[index * 4 + 2] = 0f
                boxes[index * 4 + 3] = 0f
                radii[index] = 0f
            }
        }
        neckBounds.inset(-k, -k)
        Guard.run("IosTiles.folder_necks", Unit) {
            shader.setFloatUniform("box", boxes)
            shader.setFloatUniform("rad", radii)
            shader.setFloatUniform("count", used.toFloat())
            shader.setFloatUniform("k", k)
            shader.setFloatUniform("tint", 1f, 1f, 1f, GlassConfig.tileTint.coerceIn(0.10f, 0.55f))
            shader.setFloatUniform("rimAlpha", NECK_RIM)
            neck.shader = shader
            canvas.drawRect(neckBounds, neck)
        }
    }

    private fun createNeckShader(): RuntimeShader? = try {
        RuntimeShader(NECK_SHADER).also { neckShader = it }
    } catch (error: Throwable) {
        neckBroken = true
        HookEnv.log("IosFolderDialog: liquid neck shader failed, cards open without bridges", error)
        null
    }

    /** How far the bridges reach: none at the start (the cards are far apart), widest while they overlap, none at the end. */
    private fun neckCurve(t: Float): Float = smooth(0.05f, 0.30f, t) * (1f - smooth(0.55f, 0.95f, t))

    private fun smooth(from: Float, to: Float, x: Float): Float {
        val v = ((x - from) / (to - from)).coerceIn(0f, 1f)
        return v * v * (3f - 2f * v)
    }

    /** The shared tile glass for one card; false keeps the flat body as fallback. */
    private fun drawGlass(canvas: Canvas, rect: RectF, radius: Float): Boolean {
        if (!isAttachedToWindow || width <= 0 || height <= 0) return false
        captureBounds.set(0, 0, width, height)
        return Guard.run("IosTiles.folder_dialog_glass", false) {
            TranssionGlassOverlay.drawTiles(this, canvas, rect, radius, captureBounds, 1f)
        }
    }

    private fun drawCard(canvas: Canvas, card: Card, rect: RectF, radius: Float, move: Float, index: Int, now: Long) {
        val ref = card.ref
        // Fully there from the first frame: no alpha ramp on the glass, the icon or the text.
        if (!drawGlass(canvas, rect, radius)) {
            fill.style = Paint.Style.FILL
            fill.color = Color.argb(if (ref.on) 70 else 44, 255, 255, 255)
            canvas.drawRoundRect(rect, radius, radius, fill)
            fill.style = Paint.Style.STROKE
            fill.strokeWidth = Math.max(2f, 3f * scale)
            fill.color = Color.argb(80, 255, 255, 255)
            canvas.drawRoundRect(rect, radius, radius, fill)
        }

        // The icon circle travels from the folder button to its place in the card.
        val from = iconStarts[index]
        val to = card.icon
        iconRect.left = from.left + (to.left - from.left) * move
        iconRect.top = from.top + (to.top - from.top) * move
        iconRect.right = from.right + (to.right - from.right) * move
        iconRect.bottom = from.bottom + (to.bottom - from.bottom) * move
        val pulse = pulseOf(now, pulseStart[ref] ?: -PULSE_MS)
        val diameter = minOf(iconRect.width(), iconRect.height()) * pulse
        val cx = iconRect.centerX()
        val cy = iconRect.centerY()
        fill.style = Paint.Style.FILL
        fill.color = if (ref.on) ref.accent() else Color.argb(64, 255, 255, 255)
        canvas.drawCircle(cx, cy, diameter / 2f, fill)
        val icon = ref.icon
        if (icon != null) {
            val half = diameter * 0.26f
            icon.alpha = 255
            icon.setBounds((cx - half).toInt(), (cy - half).toInt(), (cx + half).toInt(), (cy + half).toInt())
            icon.draw(canvas)
        }

        // The text sits at its final place and is only uncovered by the growing card (clipped to it).
        val final = card.rect
        val height = final.height()
        label.color = Color.WHITE
        sub.color = Color.argb(170, 255, 255, 255)
        label.textSize = minOf(46f * scale, height * 0.15f)
        sub.textSize = minOf(40f * scale, height * 0.13f)
        val textLeft: Float
        val labelY: Float
        val subY: Float
        if (card.square) {
            textLeft = final.left + card.edge * 1.25f
            labelY = final.bottom - height * 0.12f - sub.textSize
            subY = final.bottom - height * 0.075f
        } else {
            textLeft = final.left + card.edge + card.unit + card.edge
            labelY = final.centerY() - 4f * scale
            subY = final.centerY() + 46f * scale
        }
        val room = (final.right - textLeft - card.edge).coerceAtLeast(1f)
        clip.reset()
        clip.addRoundRect(rect, radius, radius, Path.Direction.CW)
        val saved = canvas.save()
        canvas.clipPath(clip)
        canvas.drawText(TextUtils.ellipsize(ref.label, label, room, TextUtils.TruncateAt.END).toString(), textLeft, labelY, label)
        if (ref.secondary.isNotEmpty()) {
            canvas.drawText(TextUtils.ellipsize(ref.secondary, sub, room, TextUtils.TruncateAt.END).toString(), textLeft, subY, sub)
        }
        canvas.restoreToCount(saved)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
                downTime = SystemClock.uptimeMillis()
                parent?.requestDisallowInterceptTouchEvent(true)
            }
            MotionEvent.ACTION_UP -> {
                val held = SystemClock.uptimeMillis() - downTime
                val card = cardAt(event.x, event.y)
                if (card == null) {
                    dismiss()
                } else if (cardAt(downX, downY) === card) {
                    if (held > LONG_PRESS_MS) {
                        // Holding a tile opens its own stock dialog. Remove this overlay first so the stock
                        // dialog (Wi-Fi list, mobile data, ...) is what the user sees, not this folder.
                        val ref = card.ref
                        onClose(this)
                        ref.longClick()
                    } else {
                        val now = SystemClock.uptimeMillis()
                        card.ref.click()
                        pulseStart[card.ref] = now
                        followUntil = now + FOLLOW_FOR_MS
                        ui.removeCallbacks(follow)
                        ui.post(follow)
                        invalidate()
                    }
                }
            }
        }
        return true
    }

    private fun cardAt(x: Float, y: Float): Card? {
        for (card in cards) {
            if (card.rect.contains(x, y)) return card
        }
        return null
    }

    /** One short bump of the tapped card icon, drawn on the card itself. */
    private fun pulseOf(now: Long, start: Long): Float {
        val p = ((now - start).toFloat() / PULSE_MS).coerceIn(0f, 1f)
        return 1f + 0.14f * kotlin.math.sin(Math.PI.toFloat() * p)
    }

    private companion object {
        const val REFRESH_MS = 500L
        const val FOLLOW_MS = 16L
        const val FOLLOW_FOR_MS = 500L
        const val PULSE_MS = 260L
        const val LONG_PRESS_MS = 450L
        // Slower than before so the split can be seen. The timing of the whole motion is these two numbers.
        const val OPEN_MS = 560L
        const val CLOSE_MS = 400L
        // Share of the motion by which the last card starts later than the first one.
        const val STAGGER = 0.22f
        // Reach of the liquid bridges at their widest, in px at 1080 wide. A bridge between two cards exists while
        // this is more than twice the gap between them, so the cards pull apart (and the bridges snap) when it
        // falls below 2 * 43 = 86.
        const val NECK_K = 110f
        const val NECK_RIM = 0.35f
        const val NECK_MAX = 8
        val LINEAR = android.view.animation.LinearInterpolator()
        val LIQUID = PathInterpolator(0.22f, 1.28f, 0.36f, 1f)
        val SQUARE_ORDER = intArrayOf(CONN_WIFI, CONN_SHARE, CONN_CELL, CONN_BLUETOOTH)
        val PILL_ORDER = intArrayOf(CONN_HOTSPOT, CONN_VPN, CONN_NFC)

        const val NECK_SHADER = """
            uniform float4 box[8];
            uniform float rad[8];
            uniform float count;
            uniform float k;
            uniform float4 tint;
            uniform float rimAlpha;

            float sdBox(float2 p, float4 b, float r) {
                float2 q = abs(p - b.xy) - b.zw + r;
                return length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - r;
            }

            float smin2(float a, float b, float kk) {
                float h = max(kk - abs(a - b), 0.0) / kk;
                return min(a, b) - h * h * kk * 0.25;
            }

            half4 main(float2 p) {
                float dmin = 100000.0;
                float du = 100000.0;
                for (int i = 0; i < 8; i++) {
                    if (float(i) < count) {
                        float d = sdBox(p, box[i], rad[i]);
                        dmin = min(dmin, d);
                        du = smin2(du, d, k);
                    }
                }
                float inside = clamp(0.5 - du, 0.0, 1.0);
                // Only the part that is outside every card (2 px under them, so no seam shows at their edges).
                float outside = clamp((dmin + 2.0) / 2.0, 0.0, 1.0);
                float a = inside * outside;
                if (a <= 0.0) return half4(0.0);
                float rim = 1.0 - clamp(-du / 3.0, 0.0, 1.0);
                float alpha = clamp(tint.a + rimAlpha * rim, 0.0, 1.0);
                return half4(half3(tint.rgb * (alpha * a)), half(alpha * a));
            }
        """
    }
}
