package com.miko.ghost.xposed.systemui.iostiles

import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import com.miko.ghost.xposed.systemui.GlassConfig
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
    private const val FOLDER_SCRIM_HIDE = 0f

    private val mainHandler = Handler(Looper.getMainLooper())

    /** Header blocks seen so far, so a switch change can lay them out again. */
    private val headers = WeakHashMap<ViewGroup, Boolean>()
    private val folders = WeakHashMap<ViewGroup, FolderHolder>()
    private val margins = WeakHashMap<ViewGroup, Int>()
    private val dimmed = WeakHashMap<View, Boolean>()
    private val pencils = WeakHashMap<ViewGroup, View>()
    private val hiddenViews = WeakHashMap<View, Boolean>()
    private val folderLogged = WeakHashMap<View, Boolean>()
    private var dialogScroll: WeakReference<View>? = null
    private var dialogScrollAlpha = 1f

    /** The anchor reserves the folder's cells in the tile layout; [layer] draws the card above the control center. */
    private class FolderHolder(val anchor: View, val view: IosFolderView, val layer: IosFolderLayer)

    private var editing = false
    private var editor: IosTilesEditor? = null
    private var dialog: IosFolderDialog? = null

    fun install(): Int {
        HookEnv.log("IosTiles v4: layout engine, hidden blocks moved off-screen, folder drawn in an overlay layer")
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
        measureFolder(body, plan)
        for (slot in plan.slots) {
            if (slot.item.owner != OWNER_TILES) continue
            val x = if (slot.item.id == ID_FOLDER) plan.inset + slot.col * plan.pitchX else slot.col * plan.pitchX
            place(slot, x, slot.row * plan.pitchY)
            if (slot.item.id == ID_FOLDER) reportFolder(slot, tiles)
        }
        collapseStray(tiles, plan.slots)
    }

    // Arrangement --------------------------------------------------------------------------------------------

    private fun activePlan(body: IosBody): IosPlan? {
        if (!GlassConfig.iosTilesActive) return null
        val metrics = IosLayout.metrics(body) ?: return null
        val holder = ensureFolder(body)
        val items = IosLayout.collect(body, metrics, holder?.anchor)
        if (holder != null) {
            val refs = ArrayList<IosTileRef>()
            for (item in items) {
                if (item.conn != CONN_NONE) refs.add(IosTileRef.of(item.view, item.conn))
            }
            holder.view.setMembers(refs)
        }
        return IosLayout.plan(metrics, items, editing, holder != null)
    }

    private fun place(slot: IosSlot, x: Int, y: Int) {
        val view = slot.item.view
        if (slot.visible) {
            showView(view)
            view.layout(x, y, x + view.measuredWidth, y + view.measuredHeight)
        } else {
            hideView(view)
            view.layout(-OFFSCREEN, -OFFSCREEN, -OFFSCREEN, -OFFSCREEN)
        }
        setDim(view, slot.visible && slot.dim)
    }

    /**
     * A tile collapsed to zero size still draws its icon and labels around its corner, so a hidden block is also made
     * invisible and moved far outside the panel. Whoever shows it again (the stock layout does on every pass) is
     * overruled on the next layout.
     */
    private fun hideView(view: View) {
        if (view.visibility == View.VISIBLE) {
            view.visibility = View.INVISIBLE
            hiddenViews[view] = true
        }
    }

    private fun showView(view: View) {
        if (hiddenViews.remove(view) != null && view.visibility == View.INVISIBLE) view.visibility = View.VISIBLE
    }

    /** Tiles that are in the container but not in the plan go to zero size, so no stock position shows through. */
    private fun collapseStray(container: ViewGroup, slots: List<IosSlot>) {
        val known = HashSet<View>()
        for (slot in slots) known.add(slot.item.view)
        for (index in 0 until container.childCount) {
            val child = container.getChildAt(index)
            if (!IosLayout.isTile(child) || known.contains(child)) continue
            if (child.visibility == View.VISIBLE) {
                child.visibility = View.INVISIBLE
                hiddenViews[child] = true
            }
            child.layout(0, 0, 0, 0)
        }
    }

    private fun reportFolder(slot: IosSlot, tiles: ViewGroup) {
        val view = slot.item.view
        val holder = folders[tiles] ?: return
        if (folderLogged.put(view, true) != null) return
        val layer = holder.layer
        HookEnv.log(
            "IosTiles folder: anchor=[" + view.left + "," + view.top + "," + view.right + "," + view.bottom + "] visible=" +
                slot.visible + " shown=" + view.isShown + " card=" + holder.view.width + "x" + holder.view.height +
                " cardVis=" + holder.view.visibility + " cardAlpha=" + holder.view.alpha +
                " tx=" + holder.view.translationX + " ty=" + holder.view.translationY +
                " layerParent=" + (layer.parent?.javaClass?.simpleName ?: "none") + " layerAttached=" + layer.isAttachedToWindow
        )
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
        for (view in dimmed.keys.toList()) view.alpha = 1f
        dimmed.clear()
        for (view in hiddenViews.keys.toList()) view.visibility = View.VISIBLE
        hiddenViews.clear()
        val body = IosLayout.bodyOf(header) ?: return
        val holder = folders[body.tiles]
        if (holder != null) removeFolder(body.tiles, holder)
        restoreMargin(body)
    }

    // Folder -------------------------------------------------------------------------------------------------

    private fun ensureFolder(body: IosBody): FolderHolder? {
        val host = body.tiles
        var holder = folders[host]
        val root = controlRoot(body)
        if (root == null || !GlassConfig.iosFolderActive || !IosLayout.hasConnectivity(body)) {
            if (holder != null) removeFolder(host, holder)
            return null
        }
        if (holder == null) {
            val header = body.header
            val anchor = View(host.context)
            val view = IosFolderView(host.context) { openDialog(header) }
            holder = FolderHolder(anchor, view, IosFolderLayer(host.context, anchor, view))
            folders[host] = holder
        }
        if (holder.anchor.parent !== host) {
            host.addView(holder.anchor, ViewGroup.MarginLayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        if (holder.layer.parent !== root) {
            (holder.layer.parent as? ViewGroup)?.removeView(holder.layer)
            root.addView(holder.layer, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }
        return holder
    }

    private fun removeFolder(host: ViewGroup, holder: FolderHolder) {
        folders.remove(host)
        host.removeView(holder.anchor)
        (holder.layer.parent as? ViewGroup)?.removeView(holder.layer)
    }

    private fun measureFolder(body: IosBody, plan: IosPlan) {
        val holder = folders[body.tiles] ?: return
        val width = 2 * plan.pitchX - plan.gapX
        val height = 2 * plan.pitchY - plan.gapY
        holder.anchor.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY)
        )
        holder.layer.setSize(width, height)
    }

    private fun openDialog(header: ViewGroup) {
        val body = IosLayout.bodyOf(header) ?: return
        val holder = folders[body.tiles] ?: return
        val root = controlRoot(body) ?: return
        closeDialog()
        val refs = ArrayList<IosTileRef>()
        for (member in holder.view.currentMembers()) refs.add(IosTileRef(member.view, member.conn))
        val view = IosFolderDialog(root.context, refs) { removeDialog(it) }
        root.addView(view, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        dialog = view
        holder.layer.visibility = View.INVISIBLE
        val scroll = body.content.parent as? View
        if (scroll != null) {
            dialogScroll = WeakReference(scroll)
            dialogScrollAlpha = scroll.alpha
            scroll.alpha = FOLDER_SCRIM_HIDE
        }
    }

    private fun closeDialog() {
        val scroll = dialogScroll?.get()
        dialogScroll = null
        if (scroll != null) scroll.alpha = dialogScrollAlpha
        for (holder in folders.values.toList()) holder.layer.visibility = View.VISIBLE
        val view = dialog ?: return
        dialog = null
        view.dismiss()
    }

    private fun removeDialog(view: View) {
        if (dialog === view) dialog = null
        (view.parent as? ViewGroup)?.removeView(view)
        for (holder in folders.values.toList()) holder.layer.visibility = View.VISIBLE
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
            IosTiles.relayout(body)
        }

        override fun toggle(id: String) {
            IosTilesStore.setHidden(id, !IosTilesStore.isHidden(id))
            IosLayout.bodyOf(header)?.let { IosTiles.relayout(it) }
        }

        override fun reset() {
            IosTilesStore.reset()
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
