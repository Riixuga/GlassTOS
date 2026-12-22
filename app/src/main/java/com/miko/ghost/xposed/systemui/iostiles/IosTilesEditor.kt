package com.miko.ghost.xposed.systemui.iostiles

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * The iOS tiles editor. It sits on top of the control center while editing and only draws and listens: a badge on
 * every block, a resize handle on every tile, a ghost while one is dragged, and three buttons at the
 * bottom. What a drop or a badge tap
 * means is decided by the [Host], which stores the new arrangement and lays the panel out again.
 *
 * Block rectangles are in window coordinates, so the editor draws with the view's own window offset removed.
 */
internal class IosTilesEditor(context: Context, private val host: Host) : View(context) {

    /**
     * One block of the arrangement. A [child] cell is a tile inside the folder: it only has its own small on/off
     * badge on its button, it cannot be dragged or resized on its own (the folder moves as one).
     */
    class Cell(val id: String, val rect: RectF, val hidden: Boolean, val cols: Int, val rows: Int, val child: Boolean = false)

    interface Host {
        fun cells(): List<Cell>
        /** Cell pitch and gap in pixels: pitchX, pitchY, gapX, gapY. */
        fun cellMetrics(): FloatArray?
        fun snap(id: String, left: Float, top: Float): RectF?
        fun drop(id: String, left: Float, top: Float)
        fun toggle(id: String)
        fun resizable(id: String): Boolean
        /** The shapes (columns, rows) the block can take, in the order a tap on its handle steps through them. */
        fun shapes(id: String): List<Pair<Int, Int>>
        fun resize(id: String, cols: Int, rows: Int)
        fun scrollBy(dy: Int)
        fun reset()
        fun tiles()
        fun done()
    }

    private var cells: List<Cell> = emptyList()
    private val origin = IntArray(2)
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private val buttons = Array(BUTTONS) { RectF() }

    private val outline = Paint(Paint.ANTI_ALIAS_FLAG)
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val glyph = Paint(Paint.ANTI_ALIAS_FLAG)
    private val text = Paint(Paint.ANTI_ALIAS_FLAG)

    private var pending = NONE
    private var pendingId = ""
    private var pendingButton = -1
    private var dragging = false
    private var downX = 0f
    private var downY = 0f
    private var start = RectF()
    private val ghost = RectF()
    private var target: RectF? = null
    // Scrolling the tile list in edit mode: a drag that starts on empty space moves the page, never the panel.
    private var scrolling = false
    private var lastScrollY = 0f

    // Resizing: the cell's rectangle at the start, the shape it would get now and the cell pitch it snaps to.
    private var resizing = false
    private val resizeStart = RectF()
    private var resizeRect: RectF? = null
    private var resizeCols = 1
    private var resizeRows = 1
    private var startCols = 1
    private var startRows = 1
    private var pitchX = 1f
    private var pitchY = 1f
    private var gapX = 0f
    private var gapY = 0f

    init {
        isClickable = true
        outline.style = Paint.Style.STROKE
        outline.strokeWidth = 4f
        glyph.style = Paint.Style.STROKE
        glyph.strokeWidth = 7f
        glyph.strokeCap = Paint.Cap.ROUND
        glyph.color = Color.WHITE
        text.color = Color.WHITE
        text.textAlign = Paint.Align.CENTER
        text.typeface = Typeface.DEFAULT_BOLD
        text.textSize = 44f
    }

    fun reload() {
        cells = host.cells()
        invalidate()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        reload()
    }

    override fun onDetachedFromWindow() {
        host.done()
        super.onDetachedFromWindow()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val buttonWidth = 300f
        val gap = 40f
        val total = BUTTONS * buttonWidth + (BUTTONS - 1) * gap
        var x = (w - total) / 2f
        val top = h - 330f
        for (index in 0 until BUTTONS) {
            buttons[index].set(x, top, x + buttonWidth, top + 120f)
            x += buttonWidth + gap
        }
    }

    override fun onDraw(canvas: Canvas) {
        getLocationInWindow(origin)
        drawChrome(canvas)
        if (cells.isEmpty()) return
        canvas.save()
        canvas.translate(-origin[0].toFloat(), -origin[1].toFloat())
        for (cell in cells) {
            val moving = dragging && cell.id == pendingId
            drawCell(canvas, cell, if (moving) 0.25f else 1f)
        }
        if (dragging) {
            val snapped = target
            if (snapped != null) {
                fill.style = Paint.Style.FILL
                fill.color = Color.argb(60, 10, 132, 255)
                canvas.drawRoundRect(snapped, radiusOf(snapped), radiusOf(snapped), fill)
            }
            fill.style = Paint.Style.FILL
            fill.color = Color.argb(70, 255, 255, 255)
            canvas.drawRoundRect(ghost, radiusOf(ghost), radiusOf(ghost), fill)
            outline.color = Color.WHITE
            canvas.drawRoundRect(ghost, radiusOf(ghost), radiusOf(ghost), outline)
        }
        val shape = resizeRect
        if (resizing && shape != null) {
            val radius = radiusOf(shape)
            fill.style = Paint.Style.FILL
            fill.color = Color.argb(65, 10, 132, 255)
            canvas.drawRoundRect(shape, radius, radius, fill)
            outline.color = Color.argb(235, 10, 132, 255)
            outline.strokeWidth = 5f
            canvas.drawRoundRect(shape, radius, radius, outline)
            text.color = Color.WHITE
            text.textSize = 44f
            canvas.drawText(resizeCols.toString() + "×" + resizeRows, shape.centerX(), shape.centerY() + 15f, text)
            outline.strokeWidth = 4f
        }
        canvas.restore()
    }

    /** Wide and tall shapes and small ones are fully rounded, a big square keeps the stock softer corner. */
    private fun radiusOf(rect: RectF): Float {
        val width = rect.width()
        val height = rect.height()
        val shortSide = min(width, height)
        return if (shortSide <= 260f) shortSide / 2f else min(IosTiles.cardRadius(), shortSide / 2f)
    }

    /** The allowed shape of the block closest to what the handle is dragged to; the bigger one when it is a tie. */
    private fun nearestShape(id: String, cols: Int, rows: Int): Pair<Int, Int> {
        val shapes = host.shapes(id)
        var best = shapes[0]
        var bestDistance = Int.MAX_VALUE
        for (shape in shapes) {
            val distance = abs(shape.first - cols) + abs(shape.second - rows)
            if (distance <= bestDistance) {
                best = shape
                bestDistance = distance
            }
        }
        return best
    }

    private fun handleRect(rect: RectF): RectF =
        RectF(rect.right - HANDLE_SIZE - BADGE_INSET, rect.bottom - HANDLE_SIZE - BADGE_INSET, rect.right - BADGE_INSET, rect.bottom - BADGE_INSET)

    private fun onHandle(cell: Cell, x: Float, y: Float): Boolean {
        if (cell.child || !host.resizable(cell.id)) return false
        val area = handleRect(cell.rect)
        area.inset(-HANDLE_SLOP, -HANDLE_SLOP)
        return area.contains(x, y)
    }

    private fun badgeX(cell: Cell): Float = if (cell.child) cell.rect.right - CHILD_INSET else cell.rect.left + BADGE_INSET

    private fun badgeY(cell: Cell): Float = if (cell.child) cell.rect.top + CHILD_INSET else cell.rect.top + BADGE_INSET

    private fun badgeRadius(cell: Cell): Float = if (cell.child) CHILD_RADIUS else BADGE_RADIUS

    private fun drawCell(canvas: Canvas, cell: Cell, strength: Float) {
        val rect = cell.rect
        val cx = badgeX(cell)
        val cy = badgeY(cell)
        val radius = badgeRadius(cell)
        fill.style = Paint.Style.FILL
        fill.color = if (cell.hidden) Color.argb((strength * 255).toInt(), 48, 209, 88) else Color.argb((strength * 255).toInt(), 255, 69, 58)
        canvas.drawCircle(cx, cy, radius, fill)
        val arm = radius * 0.45f
        if (cell.child) glyph.strokeWidth = 5f
        canvas.drawLine(cx - arm, cy, cx + arm, cy, glyph)
        if (cell.hidden) canvas.drawLine(cx, cy - arm, cx, cy + arm, glyph)
        if (cell.child) glyph.strokeWidth = 7f
        if (cell.child || !host.resizable(cell.id)) return
        val handle = handleRect(rect)
        fill.style = Paint.Style.FILL
        fill.color = Color.argb((strength * 220).toInt(), 255, 255, 255)
        canvas.drawRoundRect(handle, 14f, 14f, fill)
        glyph.color = Color.argb((strength * 255).toInt(), 0, 0, 0)
        val centerX = handle.centerX()
        val centerY = handle.centerY()
        val half = handle.width() / 2f * 0.42f
        val x0 = centerX - half
        val y0 = centerY + half
        val x1 = centerX + half
        val y1 = centerY - half
        canvas.drawLine(x0, y0, x1, y1, glyph)
        val tick = half * 0.45f
        canvas.drawLine(x1, y1, x1 - tick, y1, glyph)
        canvas.drawLine(x1, y1, x1, y1 + tick, glyph)
        canvas.drawLine(x0, y0, x0 + tick, y0, glyph)
        canvas.drawLine(x0, y0, x0, y0 - tick, glyph)
        glyph.color = Color.WHITE
    }

    private fun drawChrome(canvas: Canvas) {
        for (index in 0 until BUTTONS) {
            val rect = buttons[index]
            fill.style = Paint.Style.FILL
            fill.color = if (index == BUTTONS - 1) Color.argb(235, 10, 132, 255) else Color.argb(110, 255, 255, 255)
            canvas.drawRoundRect(rect, 60f, 60f, fill)
            canvas.drawText(LABELS[index], rect.centerX(), rect.centerY() + 15f, text)
        }
        if (cells.isNotEmpty()) {
            var top = Float.MAX_VALUE
            for (cell in cells) top = min(top, cell.rect.top)
            canvas.drawText("Hold and drag to rearrange", width / 2f, top - origin[1] - 40f, text)
        }
    }

    private fun chromeAt(x: Float, y: Float): Int {
        for (index in 0 until BUTTONS) {
            if (buttons[index].contains(x, y)) return index
        }
        return -1
    }

    /** The topmost cell under the point. A tile inside the folder only counts on its badge, elsewhere the folder does. */
    private fun cellAt(x: Float, y: Float): Cell? {
        for (index in cells.indices.reversed()) {
            val cell = cells[index]
            if (cell.child) {
                if (onBadge(cell, x, y)) return cell
            } else if (cell.rect.contains(x, y)) {
                return cell
            }
        }
        return null
    }

    private fun onBadge(cell: Cell, x: Float, y: Float): Boolean {
        val dx = x - badgeX(cell)
        val dy = y - badgeY(cell)
        val hit = if (cell.child) CHILD_HIT else BADGE_HIT
        return dx * dx + dy * dy <= hit * hit
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        getLocationInWindow(origin)
        val wx = event.x + origin[0]
        val wy = event.y + origin[1]
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                reload()
                pending = NONE
                dragging = false
                resizing = false
                scrolling = false
                resizeRect = null
                downX = wx
                downY = wy
                lastScrollY = wy
                // The editor owns the whole gesture: the control center must not swipe or close under it.
                parent?.requestDisallowInterceptTouchEvent(true)
                val button = chromeAt(event.x, event.y)
                if (button >= 0) {
                    pending = CHROME
                    pendingButton = button
                } else {
                    val cell = cellAt(wx, wy)
                    if (cell != null) {
                        pendingId = cell.id
                        if (onBadge(cell, wx, wy)) {
                            pending = TOGGLE
                        } else if (onHandle(cell, wx, wy)) {
                            pending = RESIZE
                            resizeStart.set(cell.rect)
                            resizeRect = RectF(cell.rect)
                            resizeCols = cell.cols
                            resizeRows = cell.rows
                            startCols = cell.cols
                            startRows = cell.rows
                            val metrics = host.cellMetrics()
                            pitchX = metrics?.get(0) ?: 1f
                            pitchY = metrics?.get(1) ?: 1f
                            gapX = metrics?.get(2) ?: 0f
                            gapY = metrics?.get(3) ?: 0f
                        } else {
                            pending = DRAG
                            start = RectF(cell.rect)
                        }
                    } else {
                        // Empty space: swiping moves the tile list, nothing else.
                        pending = SCROLL
                    }
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (pending == SCROLL) {
                    val dy = wy - lastScrollY
                    if (abs(dy) > 0f) {
                        scrolling = true
                        host.scrollBy(-dy.toInt())
                        lastScrollY = wy
                    }
                }
                if (pending == RESIZE) {
                    val dx = wx - downX
                    val dy = wy - downY
                    if (!resizing && (abs(dx) > slop || abs(dy) > slop)) resizing = true
                    if (resizing) {
                        val rawCols = ((resizeStart.width() + dx + gapX) / pitchX).roundToInt()
                        val rawRows = ((resizeStart.height() + dy + gapY) / pitchY).roundToInt()
                        val shape = nearestShape(pendingId, rawCols, rawRows)
                        val cols = shape.first
                        val rows = shape.second
                        if (cols != resizeCols || rows != resizeRows) {
                            resizeCols = cols
                            resizeRows = rows
                            resizeRect?.set(
                                resizeStart.left,
                                resizeStart.top,
                                resizeStart.left + cols * pitchX - gapX,
                                resizeStart.top + rows * pitchY - gapY
                            )
                            // The tile itself stretches right now, with its small bounce, not only once the finger
                            // lets go.
                            host.resize(pendingId, cols, rows)
                            startCols = cols
                            startRows = rows
                            invalidate()
                        }
                    }
                }
                if (pending == DRAG) {
                    if (!dragging && (abs(wx - downX) > slop || abs(wy - downY) > slop)) dragging = true
                    if (dragging) {
                        ghost.set(start)
                        ghost.offset(wx - downX, wy - downY)
                        target = host.snap(pendingId, ghost.left, ghost.top)
                        invalidate()
                    }
                }
            }
            MotionEvent.ACTION_UP -> {
                if (dragging) {
                    host.drop(pendingId, ghost.left, ghost.top)
                } else if (pending == RESIZE) {
                    if (resizing) {
                        if (resizeCols != startCols || resizeRows != startRows) host.resize(pendingId, resizeCols, resizeRows)
                    } else {
                        // A tap on the handle steps through the shapes of the block (1x1, 1x2, 2x1, 2x2 for a tile).
                        val cell = cellAt(wx, wy)
                        if (cell != null && cell.id == pendingId && onHandle(cell, wx, wy)) {
                            val shapes = host.shapes(cell.id)
                            var index = -1
                            for (position in shapes.indices) {
                                if (shapes[position].first == cell.cols && shapes[position].second == cell.rows) index = position
                            }
                            val next = shapes[(if (index >= 0) index + 1 else 0) % shapes.size]
                            host.resize(pendingId, next.first, next.second)
                        }
                    }
                } else if (pending == TOGGLE) {
                    val cell = cellAt(wx, wy)
                    if (cell != null && cell.id == pendingId && onBadge(cell, wx, wy)) host.toggle(pendingId)
                } else if (pending == CHROME && chromeAt(event.x, event.y) == pendingButton) {
                    when (pendingButton) {
                        0 -> host.reset()
                        1 -> host.tiles()
                        else -> host.done()
                    }
                }
                finishTouch()
            }
            MotionEvent.ACTION_CANCEL -> finishTouch()
        }
        return true
    }

    private fun finishTouch() {
        pending = NONE
        dragging = false
        resizing = false
        scrolling = false
        resizeRect = null
        target = null
        if (isAttachedToWindow) reload()
    }

    private companion object {
        const val BUTTONS = 3
        const val NONE = 0
        const val DRAG = 1
        const val TOGGLE = 2
        const val CHROME = 3
        const val RESIZE = 4
        const val SCROLL = 5
        const val HANDLE_SIZE = 64f
        const val HANDLE_SLOP = 16f
        const val BADGE_INSET = 20f
        const val BADGE_RADIUS = 32f
        const val BADGE_HIT = 56f
        const val CHILD_INSET = 6f
        const val CHILD_RADIUS = 20f
        const val CHILD_HIT = 40f
        val LABELS = arrayOf("Reset", "Tiles", "Done")
    }
}
