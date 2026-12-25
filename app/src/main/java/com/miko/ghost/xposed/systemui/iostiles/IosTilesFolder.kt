package com.miko.ghost.xposed.systemui.iostiles

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Animatable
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
import com.miko.ghost.xposed.systemui.GlassConfig
import com.miko.ghost.xposed.systemui.TranssionGlassOverlay
import com.miko.ghost.xposed.hook.Guard
import com.miko.ghost.xposed.hook.HookEnv
import com.miko.ghost.xposed.hook.call
import com.miko.ghost.xposed.hook.field
import com.miko.ghost.xposed.hook.findMethod
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.WeakHashMap
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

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

    /**
     * The glyph of the tile as a still white picture of its settled state. The stock icon is an animated vector that
     * a view other than its own cannot play reliably: drawn live it showed up in the corner of the folder, empty or
     * as a bare dot while it ran. A picture has no animation to go wrong, so the circle around it can be animated
     * freely.
     */
    var icon: Bitmap? = null
        private set

    /** True while the user hid this tile in the editor: the folder leaves it out (dimmed while the editor is open). */
    var hidden: Boolean = false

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
        val loaded = loadIcon(source)
        if (loaded != null) icon = loaded
        return true
    }

    /** The first source that draws something: the state's own icon, then whatever the tile view shows. */
    private fun loadIcon(source: Any?): Bitmap? {
        val candidates = ArrayList<Drawable>()
        (source.call("getDrawable", view.context) as? Drawable)?.let { candidates.add(it) }
        (source.call("loadDrawable", view.context) as? Drawable)?.let { candidates.add(it) }
        firstImage(view)?.drawable?.let { candidates.add(it) }
        for (candidate in candidates) {
            val picture = still(candidate)
            if (picture != null && !isBlank(picture)) return picture
        }
        return null
    }

    /**
     * Draws a private copy of [base] into a bitmap, white, with its animation already run to the end. The copy is
     * never the stock instance (that one belongs to the hidden tile), and nothing keeps animating afterwards.
     */
    private fun still(base: Drawable): Bitmap? = runCatching {
        val state = base.constantState ?: return@runCatching null
        val copy = state.newDrawable().mutate()
        // Keep the stock drawable's level and state: wifi and mobile data icons are level-list drawables, and a copy
        // starts at level 0, which draws nothing.
        copy.setLevel(base.level)
        copy.setState(base.state)
        copy.setVisible(true, false)
        copy.alpha = 255
        val bitmap = Bitmap.createBitmap(ICON_PX, ICON_PX, Bitmap.Config.ARGB_8888)
        copy.setBounds(0, 0, ICON_PX, ICON_PX)
        copy.setTint(Color.WHITE)
        if (copy is Animatable) {
            runCatching { copy.start() }
            runCatching { copy.stop() }
        }
        copy.jumpToCurrentState()
        copy.draw(Canvas(bitmap))
        bitmap
    }.getOrNull()

    private fun isBlank(bitmap: Bitmap): Boolean {
        val small = Bitmap.createScaledBitmap(bitmap, 16, 16, true)
        val pixels = IntArray(256)
        small.getPixels(pixels, 0, 16, 0, 0, 16, 16)
        for (pixel in pixels) {
            if ((pixel ushr 24) > 24) return false
        }
        return true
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

    /**
     * The anchor a tile dialog opens from. The tile view of a folder member is hidden: collapsed to nothing and moved
     * far off screen. The stock dialog and launch animations read the anchor's size and position, and starting them
     * from such a view takes SystemUI down. So the dialog is anchored to [anchor], a view that is on screen and has a
     * size (the folder), or to nothing at all, which the stock code accepts and answers by simply showing the dialog.
     */
    private fun expandableFor(anchor: View?): Any? {
        if (anchor == null || !anchor.isAttachedToWindow || anchor.width <= 0 || anchor.height <= 0) return null
        return runCatching {
            val type = Class.forName("com.android.systemui.animation.Expandable", false, HookEnv.classLoader)
            var owner: Any? = null
            var method: Method? = type.methods.firstOrNull { it.name == "fromView" && Modifier.isStatic(it.modifiers) && takesView(it) }
            if (method == null) {
                owner = type.getField("Companion").get(null)
                method = owner?.javaClass?.methods?.firstOrNull { it.name == "fromView" && takesView(it) }
            }
            val found = method ?: return@runCatching null
            val args = arrayOfNulls<Any?>(found.parameterTypes.size)
            args[0] = anchor
            if (args.size > 1) args[1] = if (found.parameterTypes[1].isPrimitive) 0 else null
            found.invoke(owner, *args)
        }.getOrNull()
    }

    private fun takesView(method: Method): Boolean =
        method.parameterTypes.isNotEmpty() && method.parameterTypes.size <= 2 && method.parameterTypes[0].isAssignableFrom(View::class.java)

    private fun invoke(name: String, anchor: View?) {
        val tile = tile() ?: return
        val expandable = expandableFor(anchor)
        val method = tile.javaClass.findMethod(name) {
            it.parameterTypes.size == 1 && it.parameterTypes[0].name.endsWith("Expandable")
        }
        if (method == null) {
            tile.call(name, expandable)
            return
        }
        runCatching { method.invoke(tile, expandable) }
    }

    fun click(anchor: View? = null) {
        invoke("click", anchor)
    }

    fun longClick(anchor: View? = null) {
        invoke("longClick", anchor)
    }

    fun secondaryClick(anchor: View? = null) {
        invoke("secondaryClick", anchor)
    }

    fun accent(): Int = when (conn) {
        CONN_AIRPLANE -> 0xFFFF9F0A.toInt()
        CONN_CELL, CONN_HOTSPOT -> 0xFF30D158.toInt()
        else -> 0xFF0A84FF.toInt()
    }

    companion object {
        private const val ICON_PX = 96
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
 * The connectivity folder: a 2x2 card with Airplane, Quick Share and Wi-Fi as big buttons and, in the last cell, the
 * small ones: mobile data, Bluetooth, hotspot and NFC (VPN takes a free cell). A tile the user hid in the editor is
 * left out and the small buttons close up. Tap a big button to toggle it; tap the small ones, the card between the
 * buttons, or hold the card, to expand it into [IosFolderDialog]. Stretched to 4x2 in the editor, the folder shows
 * every tile as an equal round button and each one toggles on a tap.
 *
 * Every button answers a touch like a round tile: it grows a little with a small bounce, springs back when let go and
 * glows while held. The card itself does the same when it is touched between the buttons. A swipe is left to the
 * panel: it moves the whole control center, and the folder with it.
 */
internal class IosFolderView(context: Context, private val onOpen: () -> Unit) : View(context) {

    private var members: List<IosTileRef> = emptyList()
    private var editing = false
    /** True while the folder is stretched to 4x2: equal round buttons in two rows instead of the 2x2 arrangement. */
    private var wide = false
    private var memberSignature = ""
    private val ui = Handler(Looper.getMainLooper())
    private val card = Paint(Paint.ANTI_ALIAS_FLAG)
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val glyph = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val rects = Array(SLOTS) { RectF() }
    /** The tile (CONN_*) shown by every button slot; CONN_NONE for an empty one. */
    private val slotConn = IntArray(SLOTS)
    private val presses = Array(SLOTS) { PressState(IosPress.BUTTON_SCALE) }
    /** How far every button has moved from the off colour to the on colour, and for which tile that is valid. */
    private val mix = FloatArray(SLOTS)
    private val mixConn = IntArray(SLOTS)
    private val dest = RectF()
    private val area = RectF()
    private var lastDraw = 0L
    private var downX = 0f
    private var downY = 0f
    private var downRawX = 0f
    private var downRawY = 0f
    private var animateUntil = 0L
    private var pressedSlot = -1
    private var cardPressed = false
    private var longFired = false
    private var moved = false
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private val longPress = Runnable {
        if (!longFired && !moved && isAttachedToWindow) {
            longFired = true
            releasePress()
            val ref = if (pressedSlot >= 0) refFor(slotConn[pressedSlot]) else null
            if (ref != null) ref.longClick(null) else onOpen()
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
                    downRawX = event.rawX
                    downRawY = event.rawY
                    longFired = false
                    moved = false
                    pressedSlot = slotAt(event.x, event.y)
                    if (pressedSlot >= 0) {
                        presses[pressedSlot].down(event.x, event.y, SystemClock.uptimeMillis())
                    } else {
                        cardPressed = true
                        IosPress.of(this).down(event.x, event.y)
                    }
                    invalidate()
                    ui.removeCallbacks(longPress)
                    ui.postDelayed(longPress, ViewConfiguration.getLongPressTimeout().toLong())
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val offsetX = event.rawX - downRawX
                    val offsetY = event.rawY - downRawY
                    if (!moved && (abs(offsetX) > slop || abs(offsetY) > slop)) {
                        moved = true
                        ui.removeCallbacks(longPress)
                    }
                    if (pressedSlot >= 0) {
                        presses[pressedSlot].move(0f, 0f, event.x, event.y)
                    } else if (cardPressed) {
                        IosPress.of(this).move(event.x, event.y)
                    }
                    invalidate()
                    true
                }
                MotionEvent.ACTION_UP -> {
                    ui.removeCallbacks(longPress)
                    releasePress()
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
                    releasePress()
                    true
                }
                else -> true
            }
        }
    }

    /** Lets go of whatever is held: the button grows back with its bounce, or the whole card does. */
    private fun releasePress() {
        val now = SystemClock.uptimeMillis()
        for (press in presses) {
            if (press.held) press.up(now)
        }
        if (cardPressed) {
            cardPressed = false
            IosPress.of(this).up()
        }
        invalidate()
    }

    /**
     * [list] is every connectivity tile of the panel. [editing] keeps the tiles the user hid in their place, dimmed, so
     * the editor can switch them back on; otherwise they are left out and the small buttons close up.
     */
    fun setMembers(list: List<IosTileRef>, editing: Boolean) {
        val signature = StringBuilder()
        signature.append(editing)
        for (ref in list) signature.append('|').append(ref.conn).append(if (ref.hidden) 'h' else 'v')
        var same = members.size == list.size && memberSignature == signature.toString()
        if (same) {
            for (index in list.indices) {
                if (members[index] !== list[index]) same = false
            }
        }
        if (same) return
        members = list
        this.editing = editing
        memberSignature = signature.toString()
        assignSlots()
        refreshMembers()
        invalidate()
    }

    fun currentMembers(): List<IosTileRef> = members

    /** Switches between the 2x2 arrangement and the stretched 4x2 one. */
    fun setWide(value: Boolean) {
        if (wide == value) return
        wide = value
        layoutButtons(width.toFloat(), height.toFloat())
        assignSlots()
        invalidate()
    }

    /** Round button of the tile [conn] in this view's own coordinates; null when the folder shows no such button. */
    fun buttonRect(conn: Int): RectF? {
        for (slot in 0 until SLOTS) {
            if (slotConn[slot] == conn) return RectF(rects[slot])
        }
        return null
    }

    /** The big buttons keep their cells; the small ones fill the last cell in order, skipping tiles that are not shown. */
    private fun assignSlots() {
        if (wide) {
            // Stretched: every shown tile in reading order, closing up over the ones that are not shown.
            var next = 0
            for (conn in WIDE_ORDER) {
                if (next >= SLOTS) break
                if (shownRef(conn) != null) {
                    slotConn[next] = conn
                    next++
                }
            }
            while (next < SLOTS) {
                slotConn[next] = CONN_NONE
                next++
            }
            return
        }
        for (slot in 0 until BIG_ORDER.size) {
            slotConn[slot] = if (shownRef(BIG_ORDER[slot]) != null) BIG_ORDER[slot] else CONN_NONE
        }
        var next = BIG_ORDER.size
        for (conn in SMALL_ORDER) {
            if (next >= BIG_ORDER.size + SMALL_CELLS) break
            if (shownRef(conn) != null) {
                slotConn[next] = conn
                next++
            }
        }
        while (next < SLOTS) {
            slotConn[next] = CONN_NONE
            next++
        }
    }

    private fun shownRef(conn: Int): IosTileRef? {
        val ref = refFor(conn) ?: return null
        return if (ref.hidden && !editing) null else ref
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
            if (slotConn[slot] != CONN_NONE && rects[slot].contains(x, y)) return slot
        }
        return -1
    }

    /** The small buttons of the 2x2 arrangement: pressing them expands the folder instead of toggling a tile. */
    private fun isSmall(slot: Int): Boolean = !wide && slot >= BIG_ORDER.size

    private fun handleTap(slot: Int) {
        if (isSmall(slot)) {
            onOpen()
            return
        }
        val ref = refFor(slotConn[slot])
        if (ref != null) {
            ref.click(this)
            animateUntil = SystemClock.uptimeMillis() + FOLLOW_FOR_MS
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
        layoutButtons(w.toFloat(), h.toFloat())
    }

    private fun layoutButtons(width: Float, height: Float) {
        if (width <= 0f || height <= 0f) return
        for (rect in rects) rect.setEmpty()
        if (wide) {
            val padX = height * 0.10f
            val padY = height * 0.12f
            val cellX = (width - 2f * padX) / WIDE_COLUMNS
            val cellY = (height - 2f * padY) / 2f
            val diameter = min(cellX, cellY) * 0.84f
            for (slot in 0 until SLOTS) {
                val cx = padX + (slot % WIDE_COLUMNS + 0.5f) * cellX
                val cy = padY + (slot / WIDE_COLUMNS + 0.5f) * cellY
                rects[slot].set(cx - diameter / 2f, cy - diameter / 2f, cx + diameter / 2f, cy + diameter / 2f)
            }
            return
        }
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
        val radius = min(IosTiles.cardRadius(), min(width, height) / 2f)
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
        IosPress.drawGlow(canvas, this, area, radius)
        val now = SystemClock.uptimeMillis()
        val elapsed = if (lastDraw == 0L) 0L else (now - lastDraw).coerceIn(0L, 64L)
        lastDraw = now
        var animating = false
        for (slot in 0 until SLOTS) {
            val conn = slotConn[slot]
            if (conn == CONN_NONE) {
                if (presses[slot].tick(now)) animating = true
                continue
            }
            val ref = refFor(conn) ?: continue
            if (drawButton(canvas, rects[slot], ref, now, elapsed, slot)) animating = true
        }
        if (animating) postInvalidateOnAnimation() else lastDraw = 0L
    }

    /** The shared tile glass (blur, refraction, rim, tint) like the tiles; false keeps the flat body as fallback. */
    private fun drawGlass(canvas: Canvas, rect: RectF, radius: Float): Boolean =
        Guard.run("IosTiles.folder_glass", false) {
            TranssionGlassOverlay.drawTiles(this, canvas, rect, radius, null, 1f)
        }

    /**
     * One round button: its colour fades between off and on, it grows, follows the finger and glows with its own
     * [PressState], and its still glyph is drawn inside the circle. True while it is still moving.
     */
    private fun drawButton(canvas: Canvas, rect: RectF, ref: IosTileRef, now: Long, elapsed: Long, slot: Int): Boolean {
        val press = presses[slot]
        var animating = press.tick(now)
        val target = if (ref.on) 1f else 0f
        if (mixConn[slot] != ref.conn) {
            mixConn[slot] = ref.conn
            mix[slot] = target
        } else if (mix[slot] != target) {
            val step = elapsed / MIX_MS
            mix[slot] = if (mix[slot] < target) min(target, mix[slot] + step) else max(target, mix[slot] - step)
        }
        if (mix[slot] != target) animating = true
        val dim = if (ref.hidden) 0.35f else 1f
        fill.style = Paint.Style.FILL
        fill.color = blend(OFF_COLOR, ref.accent(), mix[slot], dim)
        val radius = rect.width() / 2f
        val saved = canvas.save()
        canvas.translate(press.dx, press.dy)
        canvas.scale(press.scale, press.scale, rect.centerX(), rect.centerY())
        canvas.drawCircle(rect.centerX(), rect.centerY(), radius, fill)
        IosPress.drawGlow(canvas, rect, radius, press.glow, press.touchX, press.touchY)
        val icon = ref.icon
        if (icon != null) {
            val half = radius * 0.5f
            dest.set(rect.centerX() - half, rect.centerY() - half, rect.centerX() + half, rect.centerY() + half)
            glyph.alpha = (255f * dim).toInt()
            canvas.drawBitmap(icon, null, dest, glyph)
        }
        canvas.restoreToCount(saved)
        return animating
    }

    private fun blend(from: Int, to: Int, amount: Float, alpha: Float): Int {
        val t = amount.coerceIn(0f, 1f)
        val a = Color.alpha(from) + (Color.alpha(to) - Color.alpha(from)) * t
        val r = Color.red(from) + (Color.red(to) - Color.red(from)) * t
        val g = Color.green(from) + (Color.green(to) - Color.green(from)) * t
        val b = Color.blue(from) + (Color.blue(to) - Color.blue(from)) * t
        return Color.argb((a * alpha).toInt(), r.toInt(), g.toInt(), b.toInt())
    }

    private companion object {
        const val SLOTS = 8
        const val SMALL_CELLS = 4
        const val WIDE_COLUMNS = 4
        const val REFRESH_MS = 1000L
        const val FOLLOW_MS = 16L
        const val FOLLOW_FOR_MS = 1400L
        const val MIX_MS = 200f
        val OFF_COLOR = Color.argb(64, 255, 255, 255)
        val BIG_ORDER = intArrayOf(CONN_AIRPLANE, CONN_SHARE, CONN_WIFI)
        val SMALL_ORDER = intArrayOf(CONN_CELL, CONN_BLUETOOTH, CONN_HOTSPOT, CONN_NFC, CONN_VPN)
        val WIDE_ORDER = intArrayOf(CONN_AIRPLANE, CONN_SHARE, CONN_WIFI, CONN_CELL, CONN_BLUETOOTH, CONN_HOTSPOT, CONN_NFC, CONN_VPN)
    }
}

/**
 * The expanded folder: every connectivity tile as a card, Airplane first, then the big Wi-Fi / Quick Share / mobile
 * data / Bluetooth cards, then the wide ones (hotspot, VPN, NFC). A tap toggles the tile, holding opens its own
 * settings, a tap outside closes the dialog.
 *
 * Opening: every card grows out of the round button of its own tile in the folder (no fade at all, the glass is
 * fully there from the first frame), one after the other with a small bounce, as solid glass shapes. Closing plays
 * the same motion backwards into the folder buttons.
 *
 * Every card answers a touch like a round tile: it grows a little with a small bounce, springs back when let go and
 * glows while held. Swiping up or down moves all the cards together with the finger (with growing resistance) and
 * they spring back with a bounce when it is let go.
 */
internal class IosFolderDialog(
    context: Context,
    private val refs: List<IosTileRef>,
    startRect: RectF,
    /** Round button of every tile in the folder, in this view's coordinates, keyed by tile id (CONN_*). */
    private val startIcons: Map<Int, RectF>,
    /** A visible view with a size (the folder) that a tile's own dialog opens from; the hidden tile views cannot be one. */
    private val anchor: View?,
    /** Called once when the close animation reaches its halfway point, so the panel behind can fade back in. */
    private val onReveal: (() -> Unit)? = null,
    private val onClose: (View) -> Unit
) : View(context) {

    private class Card(val ref: IosTileRef, val rect: RectF, val square: Boolean) {
        /** Touch response of this card: grow, follow the finger, bounce, glow. */
        val press = PressState()
        /** How far the icon circle has moved from the off colour to the on colour. */
        var mix = 0f
        var mixKnown = false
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
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val glyph = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val label = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private val sub = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private val captureBounds = Rect()
    private val clip = Path()
    private val iconRect = RectF()
    private val shown = RectF()
    private val dest = RectF()
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private var lastDraw = 0L
    private var pressCard: Card? = null
    /** The group offset of every card while the finger swipes (no scale, so it only carries the offset). */
    private val drag = PressState(1f)
    private var moved = false
    private var downX = 0f
    private var downY = 0f
    private var downRawX = 0f
    private var downRawY = 0f
    private var downTime = 0L
    private var scale = 1f
    private var progress = 0f
    private var closing = false
    private var revealed = false
    private var animator: ValueAnimator? = null
    private var followUntil = 0L

    private val ticker = object : Runnable {
        override fun run() {
            if (refresh()) invalidate()
            ui.postDelayed(this, REFRESH_MS)
        }
    }

    /** Follows a toggled tile frame by frame for a moment so its card updates in place. */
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
            if (closing) {
                // A small fade at the end of the close: the cards dim as they settle back into the folder buttons.
                alpha = (progress / CLOSE_FADE).coerceIn(0f, 1f)
                // Halfway through the close the control center behind starts to fade back in.
                if (!revealed && progress <= REVEAL_AT) {
                    revealed = true
                    onReveal?.invoke()
                }
            }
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
            alpha = 1f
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
        cards.clear()
        if (w <= 0 || h <= 0) return
        // Lay the cards out on a 1080 wide virtual canvas, then fit that canvas into the real screen. The old code
        // scaled only by the width, so in landscape (or on a short screen) the cards were bigger than the screen and
        // only the first one was visible. Landscape uses two columns so the cards stay readable.
        val landscape = w > h
        val virtualWidth = 1080f
        val columns = if (landscape) 2 else 1
        val margin = if (landscape) 40f else 105f
        val gap = if (landscape) 36f else 43f
        val pillHeight = if (landscape) 150f else 188f
        val squareHeight = if (landscape) 300f else 420f
        val columnWidth = if (columns == 1) virtualWidth - 2f * margin else (virtualWidth - 2f * margin - gap) / 2f
        val padTop = 40f

        class Virtual(val ref: IosTileRef, val x0: Float, val y0: Float, val x1: Float, val y1: Float, val square: Boolean)
        val virtualCards = ArrayList<Virtual>()
        val first = refOf(CONN_AIRPLANE)
        val squares = ArrayList<IosTileRef>()
        for (conn in SQUARE_ORDER) refOf(conn)?.let { squares.add(it) }
        val pills = ArrayList<IosTileRef>()
        for (conn in PILL_ORDER) refOf(conn)?.let { pills.add(it) }

        var usedHeight: Float
        if (columns == 1) {
            var y = padTop
            fun row(items: List<IosTileRef>, square: Boolean, height: Float) {
                if (items.isEmpty()) return
                val cellWidth = (columnWidth - gap * (items.size - 1)) / items.size
                items.forEachIndexed { index, ref ->
                    val x0 = margin + index * (cellWidth + gap)
                    virtualCards.add(Virtual(ref, x0, y, x0 + cellWidth, y + height, square))
                }
                y += height + gap
            }
            first?.let { row(listOf(it), false, pillHeight) }
            squares.chunked(2).forEach { row(it, true, squareHeight) }
            pills.forEach { row(listOf(it), false, pillHeight) }
            usedHeight = y - gap
        } else {
            val colY = FloatArray(columns) { padTop }
            fun place(ref: IosTileRef, square: Boolean, height: Float) {
                var col = 0
                for (c in 1 until columns) if (colY[c] < colY[col]) col = c
                val x0 = margin + col * (columnWidth + gap)
                val y0 = colY[col]
                virtualCards.add(Virtual(ref, x0, y0, x0 + columnWidth, y0 + height, square))
                colY[col] = y0 + height + gap
            }
            first?.let { place(it, false, pillHeight) }
            squares.forEach { place(it, true, squareHeight) }
            pills.forEach { place(it, false, pillHeight) }
            usedHeight = (colY.maxOrNull() ?: padTop) - gap
        }
        val totalVirtual = usedHeight + 2f * padTop
        // Keep the cards below the status bar with a small gap, like the Focus dialog.
        val statusId = resources.getIdentifier("status_bar_height", "dimen", "android")
        val statusBar = if (statusId > 0) resources.getDimension(statusId) else 32f * resources.displayMetrics.density
        val topInset = statusBar + 14f * resources.displayMetrics.density
        val available = (h - topInset).coerceAtLeast(1f)
        val fit = minOf(w / virtualWidth, available / totalVirtual.coerceAtLeast(1f))
        scale = fit
        val offsetX = (w - virtualWidth * fit) / 2f
        val offsetY = topInset + ((available - totalVirtual * fit) / 2f).coerceAtLeast(0f)
        for (card in virtualCards) {
            cards.add(
                Card(
                    card.ref,
                    RectF(
                        offsetX + card.x0 * fit,
                        offsetY + card.y0 * fit,
                        offsetX + card.x1 * fit,
                        offsetY + card.y1 * fit
                    ),
                    card.square
                )
            )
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
        card.radius = if (card.square) minOf(IosTiles.cardRadius(), minOf(width, height) / 2f) else height / 2f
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
        val elapsed = if (lastDraw == 0L) 0L else (now - lastDraw).coerceIn(0L, 64L)
        lastDraw = now
        val count = cards.size
        // Every card has its own clock (a small stagger), so they do not all arrive at the same moment and the
        // gaps between them open one after the other.
        for (index in 0 until count) {
            val card = cards[index]
            val piece = pieces[index]
            val delay = STAGGER * index / maxOf(count - 1, 1)
            val local = ((t - delay) / (1f - delay)).coerceIn(0f, 1f)
            // Opening overshoots and settles (the bounce). Closing must not play that overshoot backwards: it would
            // first push every card away from the button it is going back to, and the close would start late. It is
            // a plain ease from the first frame instead.
            val eased = if (closing) 1f - CLOSE.getInterpolation(1f - local) else LIQUID.getInterpolation(local).coerceIn(0f, 1.1f)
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
        var animating = drag.tick(now)
        for (index in 0 until count) {
            if (drawCard(canvas, cards[index], live[index], liveRadius[index], liveMove[index], index, now, elapsed)) animating = true
        }
        if (animating) postInvalidateOnAnimation() else lastDraw = 0L
    }

    /** The shared tile glass for one card; false keeps the flat body as fallback. */
    private fun drawGlass(canvas: Canvas, rect: RectF, radius: Float): Boolean {
        if (!isAttachedToWindow || width <= 0 || height <= 0) return false
        captureBounds.set(0, 0, width, height)
        return Guard.run("IosTiles.folder_dialog_glass", false) {
            TranssionGlassOverlay.drawTiles(this, canvas, rect, radius, captureBounds, 1f)
        }
    }

    /**
     * One card: the glass, the icon circle (its colour fades between off and on) with the still glyph inside it, and the
     * two text lines. While it is touched the card is drawn grown, moved and glowing. True while it is still moving.
     */
    private fun drawCard(canvas: Canvas, card: Card, rect: RectF, radius: Float, move: Float, index: Int, now: Long, elapsed: Long): Boolean {
        val ref = card.ref
        val press = card.press
        var animating = press.tick(now)
        val target = if (ref.on) 1f else 0f
        if (!card.mixKnown) {
            card.mixKnown = true
            card.mix = target
        } else if (card.mix != target) {
            val step = elapsed / MIX_MS
            card.mix = if (card.mix < target) minOf(target, card.mix + step) else maxOf(target, card.mix - step)
        }
        if (card.mix != target) animating = true

        // The card as it is shown now: the live shape, grown and moved by the touch. The glass is drawn for that
        // shape, so what it blurs and refracts is what is really behind it.
        val grow = press.scale
        shown.set(rect)
        val lift = drag.dy
        if (grow != 1f || lift != 0f) {
            val halfW = rect.width() * grow / 2f
            val halfH = rect.height() * grow / 2f
            shown.set(
                rect.centerX() - halfW,
                rect.centerY() - halfH + lift,
                rect.centerX() + halfW,
                rect.centerY() + halfH + lift
            )
        }
        val shownRadius = radius * grow
        // Fully there from the first frame: no alpha ramp on the glass, the icon or the text.
        if (!drawGlass(canvas, shown, shownRadius)) {
            fill.style = Paint.Style.FILL
            fill.color = Color.argb(if (ref.on) 70 else 44, 255, 255, 255)
            canvas.drawRoundRect(shown, shownRadius, shownRadius, fill)
            fill.style = Paint.Style.STROKE
            fill.strokeWidth = Math.max(2f, 3f * scale)
            fill.color = Color.argb(80, 255, 255, 255)
            canvas.drawRoundRect(shown, shownRadius, shownRadius, fill)
        }
        IosPress.drawGlow(canvas, shown, shownRadius, press.glow, press.touchX, press.touchY)

        val outer = canvas.save()
        canvas.translate(0f, lift)
        canvas.scale(grow, grow, rect.centerX(), rect.centerY())

        // The icon circle travels from the folder button to its place in the card.
        val from = iconStarts[index]
        val to = card.icon
        iconRect.left = from.left + (to.left - from.left) * move
        iconRect.top = from.top + (to.top - from.top) * move
        iconRect.right = from.right + (to.right - from.right) * move
        iconRect.bottom = from.bottom + (to.bottom - from.bottom) * move
        val diameter = minOf(iconRect.width(), iconRect.height())
        val cx = iconRect.centerX()
        val cy = iconRect.centerY()
        fill.style = Paint.Style.FILL
        fill.color = blend(OFF_COLOR, ref.accent(), card.mix)
        canvas.drawCircle(cx, cy, diameter / 2f, fill)
        val icon = ref.icon
        if (icon != null) {
            val half = diameter * 0.26f
            glyph.alpha = 255
            dest.set(cx - half, cy - half, cx + half, cy + half)
            canvas.drawBitmap(icon, null, dest, glyph)
        }

        // The text sits at its final place and is only uncovered by the growing card (clipped to it).
        val final = card.rect
        val height = final.height()
        val titleAlpha = (255f * GlassConfig.fontAlpha()).toInt()
        label.color = Color.argb(titleAlpha, 255, 255, 255)
        sub.color = Color.argb((170f * GlassConfig.fontAlpha()).toInt(), 255, 255, 255)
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
        canvas.restoreToCount(outer)
        return animating
    }

    private fun blend(from: Int, to: Int, amount: Float): Int {
        val t = amount.coerceIn(0f, 1f)
        val a = Color.alpha(from) + (Color.alpha(to) - Color.alpha(from)) * t
        val r = Color.red(from) + (Color.red(to) - Color.red(from)) * t
        val g = Color.green(from) + (Color.green(to) - Color.green(from)) * t
        val b = Color.blue(from) + (Color.blue(to) - Color.blue(from)) * t
        return Color.argb(a.toInt(), r.toInt(), g.toInt(), b.toInt())
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
                downRawX = event.rawX
                downRawY = event.rawY
                downTime = SystemClock.uptimeMillis()
                moved = false
                parent?.requestDisallowInterceptTouchEvent(true)
                val card = cardAt(event.x, event.y)
                pressCard = card
                card?.press?.down(event.x, event.y, downTime)
                drag.down(event.x, event.y, downTime)
                invalidate()
            }
            MotionEvent.ACTION_MOVE -> {
                val offsetX = event.rawX - downRawX
                val offsetY = event.rawY - downRawY
                if (!moved && (abs(offsetX) > slop || abs(offsetY) > slop)) moved = true
                pressCard?.press?.move(0f, 0f, event.x, event.y)
                if (moved) {
                    // Every card follows the finger up or down together.
                    drag.move(0f, IosPress.rubber(offsetY, minOf(width, height) * 0.6f), event.x, event.y)
                }
                invalidate()
            }
            MotionEvent.ACTION_UP -> {
                val now = SystemClock.uptimeMillis()
                val held = now - downTime
                val pressed = pressCard
                pressCard = null
                pressed?.press?.up(now)
                drag.up(now)
                invalidate()
                val card = cardAt(event.x, event.y)
                if (pressed == null) {
                    if (card == null && !moved) dismiss()
                } else if (!moved && card === pressed) {
                    if (held > LONG_PRESS_MS) {
                        // Holding a tile opens its own stock dialog. Remove this overlay first so the stock
                        // dialog (Wi-Fi list, mobile data, ...) is what the user sees, not this folder.
                        val ref = pressed.ref
                        onClose(this)
                        ref.longClick(null)
                    } else {
                        pressed.ref.click(anchor)
                        followUntil = now + FOLLOW_FOR_MS
                        ui.removeCallbacks(follow)
                        ui.post(follow)
                    }
                }
            }
            MotionEvent.ACTION_CANCEL -> {
                val now = SystemClock.uptimeMillis()
                pressCard?.press?.up(now)
                drag.up(now)
                pressCard = null
                invalidate()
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

    private companion object {
        const val REFRESH_MS = 500L
        const val FOLLOW_MS = 16L
        const val FOLLOW_FOR_MS = 500L
        const val MIX_MS = 200f
        const val LONG_PRESS_MS = 450L
        // Slower than before so the split can be seen. The timing of the whole motion is these two numbers.
        const val OPEN_MS = 560L
        const val CLOSE_MS = 400L
        // The last slice of the close over which the dialog fades out (in progress units, 0..1).
        const val CLOSE_FADE = 0.3f
        // Closing progress at which the control center behind starts to fade back in.
        const val REVEAL_AT = 0.5f
        // Share of the motion by which the last card starts later than the first one.
        const val STAGGER = 0.22f
        val LINEAR = android.view.animation.LinearInterpolator()
        val LIQUID = PathInterpolator(0.22f, 1.28f, 0.36f, 1f)
        // Starts at full speed (no soft start) and settles into the button.
        val CLOSE = PathInterpolator(0.15f, 0.45f, 0.2f, 1f)
        val SQUARE_ORDER = intArrayOf(CONN_WIFI, CONN_SHARE, CONN_CELL, CONN_BLUETOOTH)
        val PILL_ORDER = intArrayOf(CONN_HOTSPOT, CONN_VPN, CONN_NFC)
        val OFF_COLOR = Color.argb(64, 255, 255, 255)
    }
}
