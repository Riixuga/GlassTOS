package com.miko.ghost.xposed.systemui.iostiles

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.TextPaint
import android.text.TextUtils
import android.view.MotionEvent
import android.view.View
import android.view.ViewTreeObserver
import android.view.ViewGroup
import android.widget.FrameLayout
import android.view.animation.PathInterpolator
import android.widget.ImageView
import com.miko.ghost.data.source.PrefKeys
import com.miko.ghost.xposed.systemui.GlassConfig
import com.miko.ghost.xposed.glass.ComposeLiquidGlass
import com.miko.ghost.xposed.hook.Guard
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

    fun click() {
        tile().call("click", null as Any?)
    }

    fun longClick() {
        tile().call("longClick", null as Any?)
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
    private val captureBounds = Rect()
    private var downX = 0f
    private var downY = 0f

    private val ticker = object : Runnable {
        override fun run() {
            if (refreshMembers()) invalidate()
            ui.postDelayed(this, REFRESH_MS)
        }
    }

    init {
        isClickable = true
        isLongClickable = true
        setOnTouchListener { _, event ->
            if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                downX = event.x
                downY = event.y
            }
            false
        }
        setOnClickListener { handleTap() }
        setOnLongClickListener {
            onOpen()
            true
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

    private fun handleTap() {
        for (slot in 0 until SLOTS) {
            if (!rects[slot].contains(downX, downY)) continue
            val ref = refFor(SLOT_CONN[slot])
            if (ref != null) {
                ref.click()
                ui.postDelayed({ if (refreshMembers()) invalidate() }, 250L)
                return
            }
        }
        onOpen()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        ComposeLiquidGlass.keepAlive(this, true)
        ui.post(ticker)
    }

    override fun onDetachedFromWindow() {
        ui.removeCallbacks(ticker)
        ComposeLiquidGlass.keepAlive(this, false)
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
        val radius = width * 0.24f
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
        for (slot in 0 until SLOTS) {
            val ref = refFor(SLOT_CONN[slot]) ?: continue
            drawButton(canvas, rects[slot], ref)
        }
    }

    /** Live glass card (blur, refraction, rim) like the tiles; false keeps the flat body as fallback. */
    private fun drawGlass(canvas: Canvas, rect: RectF, radius: Float): Boolean {
        if (!GlassConfig.tilesActive || !isAttachedToWindow || width <= 0 || height <= 0) return false
        val surface = GlassConfig.surface(PrefKeys.TILES)
        val fraction = GlassConfig.tileTint
        val tint = Color.argb((fraction * 255f).toInt().coerceIn(0, 255), 255, 255, 255)
        val r = radius.coerceIn(0f, minOf(rect.width(), rect.height()) / 2f)
        captureBounds.set(0, 0, width, height)
        return Guard.run("IosTiles.folder_glass", false) {
            ComposeLiquidGlass.drawView(
                this,
                canvas,
                rect.left,
                rect.top,
                rect.width(),
                rect.height(),
                FloatArray(8) { r },
                surface.blurRadiusPx,
                tint,
                surface.style,
                captureBounds = captureBounds
            )
        }
    }

    private fun drawButton(canvas: Canvas, rect: RectF, ref: IosTileRef) {
        fill.style = Paint.Style.FILL
        fill.color = if (ref.on) ref.accent() else Color.argb(64, 255, 255, 255)
        val radius = rect.width() / 2f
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

    private companion object {
        const val SLOTS = 7
        const val REFRESH_MS = 500L
        val SLOT_CONN = intArrayOf(CONN_AIRPLANE, CONN_SHARE, CONN_WIFI, CONN_CELL, CONN_BLUETOOTH, CONN_HOTSPOT, CONN_VPN)
    }
}

/**
 * The expanded folder: every connectivity tile as a card, Airplane first, then the big Wi-Fi / Quick Share / mobile
 * data / Bluetooth cards, then the wide ones (hotspot, VPN, NFC). A tap toggles the tile, holding opens its own
 * settings, a tap outside closes the dialog.
 */
internal class IosFolderDialog(
    context: Context,
    private val refs: List<IosTileRef>,
    private val onClose: (View) -> Unit
) : View(context) {

    private class Card(val ref: IosTileRef, val rect: RectF, val square: Boolean)

    private val cards = ArrayList<Card>()
    private val ui = Handler(Looper.getMainLooper())
    private val scrim = Paint(Paint.ANTI_ALIAS_FLAG)
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val label = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private val sub = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private val captureBounds = Rect()
    private val movingRect = RectF()
    private var downX = 0f
    private var downY = 0f
    private var downTime = 0L
    private var scale = 1f
    private var progress = 0f
    private var closing = false
    private var animator: ValueAnimator? = null

    private val ticker = object : Runnable {
        override fun run() {
            if (refresh()) invalidate()
            ui.postDelayed(this, REFRESH_MS)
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
        animation.interpolator = EASE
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
        ComposeLiquidGlass.keepAlive(this, true)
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
        ComposeLiquidGlass.keepAlive(this, false)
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
    }

    override fun onDraw(canvas: Canvas) {
        val t = progress.coerceIn(0f, 1f)
        val full = width.toFloat()
        val heightF = height.toFloat()
        scrim.color = Color.argb((SCRIM_ALPHA * t).toInt().coerceIn(0, 255), 0, 0, 0)
        canvas.drawRect(0f, 0f, full, heightF, scrim)
        if (t <= 0.001f) return
        // Cards are offset by their own rect instead of a canvas translate: ComposeLiquidGlass.drawView takes the
        // glass box in view coordinates and ignores canvas transforms, so a translated canvas made the glass sample
        // a backdrop region shifted by the rise during the open animation.
        val rise = (1f - t) * RISE_PX * scale
        for (card in cards) {
            movingRect.set(card.rect)
            movingRect.offset(0f, rise)
            drawCard(canvas, card, movingRect, t)
        }
    }

    /** Live glass card with the Tiles surface and tint; false keeps the flat body as fallback. */
    private fun drawGlass(canvas: Canvas, rect: RectF, radius: Float, active: Boolean, alpha: Float): Boolean {
        if (!GlassConfig.tilesActive || !isAttachedToWindow || width <= 0 || height <= 0) return false
        val surface = GlassConfig.surface(PrefKeys.TILES)
        val fraction = if (active) GlassConfig.activeTileTint else GlassConfig.tileTint
        val tint = Color.argb((fraction * 255f).toInt().coerceIn(0, 255), 255, 255, 255)
        val r = radius.coerceIn(0f, minOf(rect.width(), rect.height()) / 2f)
        captureBounds.set(0, 0, width, height)
        return Guard.run("IosTiles.folder_dialog_glass", false) {
            ComposeLiquidGlass.drawView(
                this,
                canvas,
                rect.left,
                rect.top,
                rect.width(),
                rect.height(),
                FloatArray(8) { r },
                surface.blurRadiusPx,
                tint,
                surface.style,
                alpha = alpha,
                captureBounds = captureBounds
            )
        }
    }

    private fun drawCard(canvas: Canvas, card: Card, rect: RectF, t: Float) {
        val ref = card.ref
        val radius = if (card.square) 110f * scale else rect.height() / 2f
        if (!drawGlass(canvas, rect, radius, ref.on, t)) {
            fill.style = Paint.Style.FILL
            fill.color = Color.argb(((if (ref.on) 70 else 44) * t).toInt().coerceIn(0, 255), 255, 255, 255)
            canvas.drawRoundRect(rect, radius, radius, fill)
            fill.style = Paint.Style.STROKE
            fill.strokeWidth = Math.max(2f, 3f * scale)
            fill.color = Color.argb((80 * t).toInt().coerceIn(0, 255), 255, 255, 255)
            canvas.drawRoundRect(rect, radius, radius, fill)
        }

        val diameter = 112f * scale
        val iconLeft = rect.left + 28f * scale
        val iconTop = if (card.square) rect.top + 28f * scale else rect.centerY() - diameter / 2f
        fill.style = Paint.Style.FILL
        fill.color = if (ref.on) ref.accent() else Color.argb(64, 255, 255, 255)
        fill.color = translucent(fill.color, t)
        canvas.drawCircle(iconLeft + diameter / 2f, iconTop + diameter / 2f, diameter / 2f, fill)
        val icon = ref.icon
        if (icon != null) {
            val half = diameter * 0.26f
            val cx = iconLeft + diameter / 2f
            val cy = iconTop + diameter / 2f
            icon.alpha = (255 * t).toInt().coerceIn(0, 255)
            icon.setBounds((cx - half).toInt(), (cy - half).toInt(), (cx + half).toInt(), (cy + half).toInt())
            icon.draw(canvas)
        }

        label.color = Color.argb((255 * t).toInt().coerceIn(0, 255), 255, 255, 255)
        sub.color = Color.argb((170 * t).toInt().coerceIn(0, 255), 255, 255, 255)
        label.textSize = 46f * scale
        sub.textSize = 40f * scale
        val textLeft: Float
        val labelY: Float
        val subY: Float
        if (card.square) {
            textLeft = rect.left + 36f * scale
            labelY = rect.bottom - 100f * scale
            subY = rect.bottom - 44f * scale
        } else {
            textLeft = iconLeft + diameter + 28f * scale
            labelY = rect.centerY() - 4f * scale
            subY = rect.centerY() + 46f * scale
        }
        val room = rect.right - textLeft - 28f * scale
        canvas.drawText(TextUtils.ellipsize(ref.label, label, room, TextUtils.TruncateAt.END).toString(), textLeft, labelY, label)
        if (ref.secondary.isNotEmpty()) {
            canvas.drawText(TextUtils.ellipsize(ref.secondary, sub, room, TextUtils.TruncateAt.END).toString(), textLeft, subY, sub)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
                downTime = SystemClock.uptimeMillis()
            }
            MotionEvent.ACTION_UP -> {
                val held = SystemClock.uptimeMillis() - downTime
                val card = cardAt(event.x, event.y)
                if (card == null) {
                    dismiss()
                } else if (cardAt(downX, downY) === card) {
                    if (held > LONG_PRESS_MS) {
                        card.ref.longClick()
                        dismiss()
                    } else {
                        card.ref.click()
                        ui.postDelayed({ if (refresh()) invalidate() }, 250L)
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

    private fun translucent(color: Int, t: Float): Int =
        Color.argb((Color.alpha(color) * t).toInt().coerceIn(0, 255), Color.red(color), Color.green(color), Color.blue(color))

    private companion object {
        const val REFRESH_MS = 500L
        const val LONG_PRESS_MS = 450L
        const val SCRIM_ALPHA = 150
        const val RISE_PX = 46f
        const val OPEN_MS = 260L
        const val CLOSE_MS = 180L
        val EASE = PathInterpolator(0.2f, 0f, 0f, 1f)
        val SQUARE_ORDER = intArrayOf(CONN_WIFI, CONN_SHARE, CONN_CELL, CONN_BLUETOOTH)
        val PILL_ORDER = intArrayOf(CONN_HOTSPOT, CONN_VPN, CONN_NFC)
    }
}


/**
 * Draws the folder above the control center instead of inside it. The folder's cell is still reserved by an empty
 * anchor view in the tile layout, so the arrangement does not change; this layer follows the anchor's place on screen
 * (and its visibility and alpha) before every frame. Touches outside the folder fall through to the panel below.
 */
internal class IosFolderLayer(
    context: Context,
    private val anchor: View,
    private val folder: View
) : FrameLayout(context) {

    private val here = IntArray(2)
    private val there = IntArray(2)
    private var observer: ViewTreeObserver? = null
    private val listener = ViewTreeObserver.OnPreDrawListener {
        follow()
        true
    }

    init {
        clipChildren = false
        clipToPadding = false
        addView(folder, FrameLayout.LayoutParams(1, 1))
    }

    /** The folder card has the size of the two cells the anchor stands for. */
    fun setSize(width: Int, height: Int) {
        val params = folder.layoutParams
        if (params.width == width && params.height == height) return
        params.width = width
        params.height = height
        folder.layoutParams = params
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        val current = viewTreeObserver
        observer = current
        current.addOnPreDrawListener(listener)
    }

    override fun onDetachedFromWindow() {
        val current = observer
        observer = null
        if (current != null && current.isAlive) current.removeOnPreDrawListener(listener)
        super.onDetachedFromWindow()
    }

    private fun follow() {
        val shown = anchor.isAttachedToWindow && anchor.isShown && anchor.width > 0 && anchor.height > 0
        val state = if (shown) View.VISIBLE else View.INVISIBLE
        if (folder.visibility != state) folder.visibility = state
        if (!shown) return
        anchor.getLocationInWindow(there)
        getLocationInWindow(here)
        folder.translationX = (there[0] - here[0]).toFloat()
        folder.translationY = (there[1] - here[1]).toFloat()
        var alpha = 1f
        val stop = parent as? View
        var view: View? = anchor
        while (view != null && view !== stop) {
            alpha *= view.alpha
            view = view.parent as? View
        }
        folder.alpha = alpha
    }
}
