package com.miko.ghost.xposed.systemui

import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Choreographer
import android.view.View
import android.view.ViewGroup
import com.miko.ghost.xposed.hook.Guard
import com.miko.ghost.xposed.hook.HookEnv
import com.miko.ghost.xposed.hook.call
import com.miko.ghost.xposed.hook.field
import com.miko.ghost.xposed.hook.hookAllAfter
import java.lang.ref.WeakReference
import java.util.WeakHashMap
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * iOS tiles: the "iOS tiles" page switch (`GlassConfig.iosTilesActive`). Only positions change, no tile, state,
 * glass or animation code is touched.
 *
 * The XOS control center is built from three containers laid one under the other in a vertical LinearLayout:
 *
 *  - `QSItemAdapterLayout` (the header): the resident tiles group (a `CustomGridLayout` with the Wi-Fi and mobile
 *    data pills), the `QuickCenterMediaView` and the `SeekLayout` (brightness and volume as one view);
 *  - `TrQSPanel` with the `TrTileLayout`: the ordinary round tiles in a fixed grid.
 *
 * All of them are `clipChildren = false`. To arrange them as one grid, the header, the resident group and the tile
 * layout are each made as tall as the whole arrangement and the panel is pulled up with a negative top margin until
 * it covers the header. Every block is then placed by its own container, in one shared cell grid. The containers
 * overlap but their empty areas do not take touches, so every block stays touchable.
 *
 * The connectivity folder is one extra view added to the header; it drives the real connectivity tiles, which are
 * collapsed to nothing while the folder holds them. The pencil button opens the iOS editor (see [IosTilesEditor])
 * while the switch is on, and the stock tile editor is one button away inside it.
 */
object IosTiles {

    private const val HEADER = "com.android.systemui.qs.QSItemAdapterLayout"
    private const val GRID = "com.transsion.systemui.controlcenter.widget.CustomGridLayout"
    private val TILE_LAYOUTS = listOf(
        "com.android.systemui.qs.TrTileLayout",
        "com.android.systemui.qs.TrSideLabelTileLayout",
        "com.transsion.systemui.controlcenter.qscontrol.TrQSPanel\$QSSideLabelTileLayout"
    )
    private const val TAG = "IosTiles"
    private const val DIM_ALPHA = 0.4f
    private const val MAX_DROP_ROW = 30
    private const val MAX_VISIT = 800
    private const val OFFSCREEN = 20000
    /** How long a new cell must stay unchanged before a tile slides to it. */
    private const val SETTLE_MS = 90L
    private const val SLIDE_MS = 240L
    /** Deadline (uptime ms) until which a user-initiated cell change may slide its tile. */
    private var slideDeadline = 0L

    /** One slide in progress (or waiting to start, when [startedAt] is 0). [x] / [y] are the current position. */
    private class Motion(
        var x: Float,
        var y: Float,
        val fromX: Float,
        val fromY: Float,
        val targetX: Int,
        val targetY: Int,
        val width: Int,
        val height: Int,
        var startedAt: Long
    )

    private val mainHandler = Handler(Looper.getMainLooper())

    /** Header blocks seen so far, so a switch change can lay them out again. */
    private val headers = WeakHashMap<ViewGroup, Boolean>()
    private val folders = WeakHashMap<ViewGroup, IosFolderView>()
    private val margins = WeakHashMap<ViewGroup, Int>()
    private val dimmed = WeakHashMap<View, Boolean>()
    private val pencils = WeakHashMap<ViewGroup, View>()
    private val hiddenViews = WeakHashMap<View, Boolean>()
    /** Target layout cell of every view placed by the iOS grid, so a new cell can be reached with a slide. */
    private val placements = WeakHashMap<View, IntArray>()
    private val motions = WeakHashMap<View, Motion>()
    private val pendingMoves = WeakHashMap<View, Runnable>()
    private var framePosted = false
    private val choreographer by lazy { Choreographer.getInstance() }
    private val frameCallback = Choreographer.FrameCallback { onFrame() }

    private var editing = false
    private var editor: IosTilesEditor? = null
    private var dialog: IosFolderDialog? = null

    fun install(): Int {
        var count = 0
        val header = HookEnv.findClass(HEADER)
        if (header != null) {
            count += header.hookAllAfter("onMeasure") { chain, _ ->
                Guard.run("IosTiles.headerMeasure", Unit) { onHeaderMeasure(chain.thisObject) }
            }
            count += header.hookAllAfter("onLayout") { chain, _ ->
                Guard.run("IosTiles.headerLayout", Unit) { onHeaderLayout(chain.thisObject) }
            }
        }
        val grid = HookEnv.findClass(GRID)
        if (grid != null) {
            count += grid.hookAllAfter("onLayout") { chain, _ ->
                Guard.run("IosTiles.groupLayout", Unit) { onGroupLayout(chain.thisObject) }
            }
        }
        for (name in TILE_LAYOUTS) {
            val tiles = HookEnv.findClass(name) ?: continue
            count += tiles.hookAllAfter("onMeasure") { chain, _ ->
                Guard.run("IosTiles.tilesMeasure", Unit) { onTilesMeasure(chain.thisObject) }
            }
            count += tiles.hookAllAfter("onLayout") { chain, _ ->
                Guard.run("IosTiles.tilesLayout", Unit) { onTilesLayout(chain.thisObject) }
            }
        }
        return count
    }

    /** Runs when the switches change: lays the panel out again, or puts everything back when the layout is off. */
    fun refresh() {
        val targets = synchronized(headers) { headers.keys.toList() }
        if (targets.isEmpty()) return
        mainHandler.post {
            for (header in targets) {
                Guard.run("IosTiles.refresh", Unit) {
                    if (!GlassConfig.iosTilesActive) deactivate(header)
                    val body = IosLayout.bodyOf(header)
                    if (body != null) relayout(body)
                }
            }
        }
    }

    // Hooks --------------------------------------------------------------------------------------------------

    private fun onHeaderMeasure(target: Any?) {
        val header = target as? ViewGroup ?: return
        synchronized(headers) { headers[header] = true }
        val body = IosLayout.bodyOf(header) ?: return
        val plan = activePlan(body)
        if (plan == null) {
            restoreMargin(body)
            return
        }
        val height = plan.bodyHeight
        header.call("setMeasuredDimension", header.measuredWidth, height)
        val group = body.group
        if (group != null) group.call("setMeasuredDimension", group.measuredWidth, height)
        measureFolder(body, plan)
        val params = body.panel.layoutParams as? ViewGroup.MarginLayoutParams ?: return
        if (!margins.containsKey(body.panel)) margins[body.panel] = params.topMargin
        params.topMargin = -height
    }

    private fun onHeaderLayout(target: Any?) {
        val header = target as? ViewGroup ?: return
        val body = IosLayout.bodyOf(header) ?: return
        if (GlassConfig.iosTilesActive) wrapPencil(body)
        val plan = activePlan(body) ?: return
        measureFolder(body, plan)
        val group = body.group
        if (group != null) group.layout(plan.inset, 0, plan.inset + group.measuredWidth, plan.bodyHeight)
        for (slot in plan.slots) {
            if (slot.item.owner != OWNER_HEADER) continue
            place(slot, plan.inset + slot.col * plan.pitchX, slot.row * plan.pitchY)
        }
        collapseStray(body.header, plan.slots)
    }

    private fun onGroupLayout(target: Any?) {
        val group = target as? ViewGroup ?: return
        val body = IosLayout.bodyOf(group) ?: return
        if (body.group !== group) return
        val plan = activePlan(body) ?: return
        for (slot in plan.slots) {
            if (slot.item.owner != OWNER_GROUP) continue
            place(slot, slot.col * plan.pitchX, slot.row * plan.pitchY)
        }
        collapseStray(group, plan.slots)
    }

    private fun onTilesMeasure(target: Any?) {
        val tiles = target as? ViewGroup ?: return
        val body = IosLayout.bodyOf(tiles) ?: return
        if (body.tiles !== tiles) return
        val plan = activePlan(body) ?: return
        tiles.call("setMeasuredDimension", tiles.measuredWidth, plan.bodyHeight)
        // The header only measures again when something asks it to, so a tile added or removed in the stock editor
        // has to ask for it here.
        if (abs(body.header.measuredHeight - plan.bodyHeight) > 1 && !body.header.isLayoutRequested) {
            body.header.requestLayout()
        }
    }

    private fun onTilesLayout(target: Any?) {
        val tiles = target as? ViewGroup ?: return
        val body = IosLayout.bodyOf(tiles) ?: return
        if (body.tiles !== tiles) return
        val plan = activePlan(body) ?: return
        for (slot in plan.slots) {
            if (slot.item.owner != OWNER_TILES) continue
            place(slot, slot.col * plan.pitchX, slot.row * plan.pitchY)
        }
        collapseStray(tiles, plan.slots)
    }

    // Arrangement --------------------------------------------------------------------------------------------

    private fun activePlan(body: IosBody): IosPlan? {
        if (!GlassConfig.iosTilesActive) return null
        val metrics = IosLayout.metrics(body) ?: return null
        val folder = ensureFolder(body)
        val items = IosLayout.collect(body, metrics, folder)
        if (folder != null) {
            val refs = ArrayList<IosTileRef>()
            for (item in items) {
                if (item.conn != CONN_NONE) refs.add(IosTileRef.of(item.view, item.conn))
            }
            folder.setMembers(refs)
        }
        return IosLayout.plan(metrics, items, editing, folder != null)
    }

    private fun place(slot: IosSlot, x: Int, y: Int) {
        val view = slot.item.view
        if (slot.visible) {
            if (hiddenViews.remove(view) != null && view.visibility == View.INVISIBLE) view.visibility = View.VISIBLE
        }
        setDim(view, slot.visible && slot.dim)
        if (!slot.visible) {
            cancelMotion(view)
            if (view.visibility == View.VISIBLE) {
                view.visibility = View.INVISIBLE
                hiddenViews[view] = true
            }
            view.layout(-OFFSCREEN, -OFFSCREEN, -OFFSCREEN, -OFFSCREEN)
            placements[view] = intArrayOf(x, y)
            return
        }
        val width = if (view.measuredWidth > 0) view.measuredWidth else view.width
        val height = if (view.measuredHeight > 0) view.measuredHeight else view.height
        val previous = placements[view]
        val motion = motions[view]
        if (motion != null && motion.targetX == x && motion.targetY == y) {
            // Same cell while the slide runs or waits: keep it. A repeated layout pass neither restarts the slide nor
            // snaps the view to the end.
            if (motion.startedAt == 0L) {
                val left = motion.x.roundToInt()
                val top = motion.y.roundToInt()
                view.layout(left, top, left + motion.width, top + motion.height)
            } else {
                applyMotion(view, motion)
            }
            placements[view] = intArrayOf(x, y)
            return
        }
        if (previous == null || (previous[0] == x && previous[1] == y)) {
            cancelMotion(view)
            view.layout(x, y, x + width, y + height)
            placements[view] = intArrayOf(x, y)
            return
        }
        val fromX = motion?.x ?: previous[0].toFloat()
        val fromY = motion?.y ?: previous[1].toFloat()
        cancelMotion(view)
        placements[view] = intArrayOf(x, y)
        if (fromX == x.toFloat() && fromY == y.toFloat()) {
            view.layout(x, y, x + width, y + height)
            return
        }
        if (!view.isAttachedToWindow) {
            view.layout(x, y, x + width, y + height)
            return
        }
        if (SystemClock.uptimeMillis() >= slideDeadline) {
            // No user-initiated slide for this layout pass: snap at once, no animation.
            view.layout(x, y, x + width, y + height)
            return
        }
        // Wait until the cell stays unchanged for a moment. Layout passes that run during a transition can report a
        // different size for a frame or two; sliding on those is what made tiles shake. The view stays at its old
        // cell while it waits, so there is no jump before the slide.
        val wait = Motion(fromX, fromY, fromX, fromY, x, y, width, height, 0L)
        motions[view] = wait
        val left = fromX.roundToInt()
        val top = fromY.roundToInt()
        view.layout(left, top, left + width, top + height)
        val runnable = Runnable { startMotion(view) }
        pendingMoves[view] = runnable
        mainHandler.postDelayed(runnable, SETTLE_MS)
    }

    private fun startMotion(view: View) {
        pendingMoves.remove(view)
        val motion = motions[view] ?: return
        if (!view.isAttachedToWindow || SystemClock.uptimeMillis() >= slideDeadline) {
            snapMotion(view, motion)
            return
        }
        motion.startedAt = SystemClock.uptimeMillis()
        if (!framePosted) {
            framePosted = true
            choreographer.postFrameCallback(frameCallback)
        }
    }

    private fun onFrame() {
        framePosted = false
        var running = false
        val now = SystemClock.uptimeMillis()
        for (view in motions.keys.toList()) {
            val motion = motions[view] ?: continue
            if (motion.startedAt == 0L) continue
            if (!view.isAttachedToWindow) {
                snapMotion(view, motion)
                continue
            }
            val t = ((now - motion.startedAt).toFloat() / SLIDE_MS).coerceIn(0f, 1f)
            val rest = 1f - t
            val eased = 1f - rest * rest * rest
            motion.x = motion.fromX + (motion.targetX - motion.fromX) * eased
            motion.y = motion.fromY + (motion.targetY - motion.fromY) * eased
            if (t >= 1f) {
                motions.remove(view)
                view.layout(motion.targetX, motion.targetY, motion.targetX + motion.width, motion.targetY + motion.height)
            } else {
                applyMotion(view, motion)
                running = true
            }
        }
        if (running && !framePosted) {
            framePosted = true
            choreographer.postFrameCallback(frameCallback)
        }
    }

    private fun applyMotion(view: View, motion: Motion) {
        val left = motion.x.roundToInt()
        val top = motion.y.roundToInt()
        view.layout(left, top, left + motion.width, top + motion.height)
    }

    private fun snapMotion(view: View, motion: Motion) {
        cancelMotion(view)
        view.layout(motion.targetX, motion.targetY, motion.targetX + motion.width, motion.targetY + motion.height)
    }

    private fun cancelMotion(view: View) {
        pendingMoves.remove(view)?.let { mainHandler.removeCallbacks(it) }
        motions.remove(view)
    }

    /** Allow the next relayout (triggered by a drop or toggle in the iOS editor) to slide tiles. */
    fun requestSlide() {
        slideDeadline = SystemClock.uptimeMillis() + 500L
    }

    /** Tiles that are in the container but not in the plan go to zero size, so no stock position shows through. */
    private fun collapseStray(container: ViewGroup, slots: List<IosSlot>) {
        val known = HashSet<View>()
        for (slot in slots) known.add(slot.item.view)
        for (index in 0 until container.childCount) {
            val child = container.getChildAt(index)
            if (!IosLayout.isTile(child) || known.contains(child)) continue
            cancelMotion(child)
            placements.remove(child)
            child.layout(0, 0, 0, 0)
        }
    }

    private fun setDim(view: View, on: Boolean) {
        if (on) {
            dimmed[view] = true
            view.alpha = DIM_ALPHA
        } else if (dimmed.remove(view) != null) {
            view.alpha = 1f
        }
    }

    private fun restoreMargin(body: IosBody) {
        val saved = margins.remove(body.panel) ?: return
        val params = body.panel.layoutParams as? ViewGroup.MarginLayoutParams ?: return
        params.topMargin = saved
    }

    private fun relayout(body: IosBody) {
        body.header.requestLayout()
        body.tiles.requestLayout()
        body.content.requestLayout()
    }

    private fun deactivate(header: ViewGroup) {
        stopEdit()
        closeDialog()
        val folder = folders.remove(header)
        if (folder != null) header.removeView(folder)
        for (view in dimmed.keys.toList()) view.alpha = 1f
        dimmed.clear()
        for (view in motions.keys.toList()) cancelMotion(view)
        for (view in placements.keys.toList()) cancelMotion(view)
        for (view in hiddenViews.keys.toList()) view.visibility = View.VISIBLE
        hiddenViews.clear()
        pendingMoves.clear()
        placements.clear()
        val body = IosLayout.bodyOf(header)
        if (body != null) restoreMargin(body)
    }

    // Folder -------------------------------------------------------------------------------------------------

    private fun ensureFolder(body: IosBody): IosFolderView? {
        val header = body.header
        var folder = folders[header]
        if (!GlassConfig.iosFolderActive || !IosLayout.hasConnectivity(body)) {
            if (folder != null) {
                header.removeView(folder)
                folders.remove(header)
            }
            return null
        }
        if (folder == null) {
            folder = IosFolderView(header.context) { openDialog(header) }
            folders[header] = folder
        }
        if (folder.parent !== header) {
            header.addView(folder, ViewGroup.MarginLayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        return folder
    }

    private fun measureFolder(body: IosBody, plan: IosPlan) {
        val folder = folders[body.header] ?: return
        val width = 2 * plan.pitchX - plan.gapX
        val height = 2 * plan.pitchY - plan.gapY
        folder.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY)
        )
    }

    private fun openDialog(header: ViewGroup) {
        val body = IosLayout.bodyOf(header) ?: return
        val folder = folders[header] ?: return
        val root = controlRoot(body) ?: return
        closeDialog()
        val refs = ArrayList<IosTileRef>()
        for (member in folder.currentMembers()) refs.add(IosTileRef(member.view, member.conn))
        val view = IosFolderDialog(root.context, refs) { removeDialog(it) }
        root.addView(view, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        dialog = view
    }

    private fun closeDialog() {
        dialog?.dismiss()
    }

    private fun removeDialog(view: View) {
        if (dialog === view) dialog = null
        (view.parent as? ViewGroup)?.removeView(view)
    }

    private fun controlRoot(body: IosBody): ViewGroup? {
        val scroll = body.content.parent as? ViewGroup ?: return null
        return scroll.parent as? ViewGroup ?: scroll
    }

    // Pencil and editor --------------------------------------------------------------------------------------

    private class PencilWrapper(
        val original: View.OnClickListener?,
        private val header: WeakReference<ViewGroup>
    ) : View.OnClickListener {
        override fun onClick(view: View) {
            val target = header.get()
            if (GlassConfig.iosTilesActive && target != null && IosTiles.startEdit(target, view)) return
            original?.onClick(view)
        }
    }

    private fun currentClick(view: View): View.OnClickListener? =
        view.field("mListenerInfo").field("mOnClickListener") as? View.OnClickListener

    private fun wrapPencil(body: IosBody) {
        val header = body.header
        var pencil = pencils[header]
        if (pencil == null) {
            val root = controlRoot(body) ?: return
            pencil = findPencil(root) ?: return
            pencils[header] = pencil
        }
        val current = currentClick(pencil)
        if (current == null || current is PencilWrapper) return
        pencil.setOnClickListener(PencilWrapper(current, WeakReference(header)))
    }

    /** The pencil is the left one of the two round icon buttons of the control center's top bar. */
    private fun findPencil(root: View): View? {
        var best: View? = null
        var bestX = Int.MAX_VALUE
        val location = IntArray(2)
        val stack = ArrayList<View>()
        stack.add(root)
        var visited = 0
        while (stack.isNotEmpty() && visited < MAX_VISIT) {
            val view = stack.removeAt(stack.size - 1)
            visited++
            if (view.javaClass.simpleName.endsWith("OSIconTextView")) {
                view.getLocationInWindow(location)
                if (location[0] < bestX) {
                    bestX = location[0]
                    best = view
                }
            }
            if (view is ViewGroup && !IosLayout.hasType(view, "TrTileLayout") && !IosLayout.hasType(view, "QSItemAdapterLayout")) {
                for (index in 0 until view.childCount) stack.add(view.getChildAt(index))
            }
        }
        return best
    }

    private fun startEdit(header: ViewGroup, pencil: View): Boolean {
        val body = IosLayout.bodyOf(header) ?: return false
        if (IosLayout.metrics(body) == null) return false
        val root = controlRoot(body) ?: return false
        if (editing) return true
        closeDialog()
        editing = true
        val view = IosTilesEditor(root.context, EditHost(header, pencil))
        root.addView(view, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        editor = view
        relayout(body)
        return true
    }

    private fun stopEdit() {
        val view = editor
        if (!editing && view == null) return
        editor = null
        editing = false
        if (view != null) (view.parent as? ViewGroup)?.removeView(view)
        val targets = synchronized(headers) { headers.keys.toList() }
        for (header in targets) {
            val body = IosLayout.bodyOf(header)
            if (body != null) relayout(body)
        }
    }

    private fun locate(plan: IosPlan, id: String, header: ViewGroup, left: Float, top: Float): IosTilesStore.Cell? {
        var item: IosItem? = null
        for (slot in plan.slots) {
            if (slot.item.id == id) item = slot.item
        }
        val target = item ?: return null
        val origin = IntArray(2)
        header.getLocationInWindow(origin)
        val col = ((left - origin[0] - plan.inset) / plan.pitchX).roundToInt().coerceIn(0, IOS_COLUMNS - target.cols)
        val row = ((top - origin[1]) / plan.pitchY).roundToInt().coerceIn(0, MAX_DROP_ROW)
        return IosTilesStore.Cell(col, row)
    }

    private fun rectOf(plan: IosPlan, origin: IntArray, col: Int, row: Int, cols: Int, rows: Int): RectF {
        val left = origin[0] + plan.inset + col * plan.pitchX
        val top = origin[1] + row * plan.pitchY
        return RectF(
            left.toFloat(),
            top.toFloat(),
            (left + cols * plan.pitchX - plan.gapX).toFloat(),
            (top + rows * plan.pitchY - plan.gapY).toFloat()
        )
    }

    private class EditHost(private val header: ViewGroup, private val pencil: View) : IosTilesEditor.Host {

        override fun cells(): List<IosTilesEditor.Cell> {
            val body = IosLayout.bodyOf(header) ?: return emptyList()
            val plan = IosTiles.activePlan(body) ?: return emptyList()
            val origin = IntArray(2)
            header.getLocationInWindow(origin)
            val result = ArrayList<IosTilesEditor.Cell>()
            for (slot in plan.slots) {
                if (!slot.visible) continue
                val rect = IosTiles.rectOf(plan, origin, slot.col, slot.row, slot.item.cols, slot.item.rows)
                result.add(IosTilesEditor.Cell(slot.item.id, rect, IosTilesStore.isHidden(slot.item.id)))
            }
            return result
        }

        override fun snap(id: String, left: Float, top: Float): RectF? {
            val body = IosLayout.bodyOf(header) ?: return null
            val plan = IosTiles.activePlan(body) ?: return null
            val cell = IosTiles.locate(plan, id, header, left, top) ?: return null
            var cols = 1
            var rows = 1
            for (slot in plan.slots) {
                if (slot.item.id == id) {
                    cols = slot.item.cols
                    rows = slot.item.rows
                }
            }
            val origin = IntArray(2)
            header.getLocationInWindow(origin)
            return IosTiles.rectOf(plan, origin, cell.col, cell.row, cols, rows)
        }

        override fun drop(id: String, left: Float, top: Float) {
            val body = IosLayout.bodyOf(header) ?: return
            val plan = IosTiles.activePlan(body) ?: return
            val cell = IosTiles.locate(plan, id, header, left, top) ?: return
            IosTilesStore.pin(id, cell.col, cell.row)
            IosTiles.requestSlide()
            IosTiles.relayout(body)
        }

        override fun toggle(id: String) {
            IosTilesStore.setHidden(id, !IosTilesStore.isHidden(id))
            IosTiles.requestSlide()
            IosLayout.bodyOf(header)?.let { IosTiles.relayout(it) }
        }

        override fun reset() {
            IosTilesStore.reset()
            IosTiles.requestSlide()
            IosLayout.bodyOf(header)?.let { IosTiles.relayout(it) }
        }

        override fun tiles() {
            IosTiles.stopEdit()
            (IosTiles.currentClick(pencil) as? PencilWrapper)?.original?.onClick(pencil)
        }

        override fun done() {
            IosTiles.stopEdit()
        }
    }
}
