package com.miko.ghost.xposed.systemui.iostiles

import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.animation.PathInterpolator
import android.widget.TextView
import com.miko.ghost.xposed.systemui.GlassConfig
import io.github.libxposed.api.XposedInterface.Chain
import com.miko.ghost.xposed.hook.Guard
import com.miko.ghost.xposed.hook.HookEnv
import com.miko.ghost.xposed.hook.call
import com.miko.ghost.xposed.hook.field
import com.miko.ghost.xposed.hook.hookAllAfter
import java.lang.ref.WeakReference
import java.util.WeakHashMap
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * iOS tiles: the "iOS tiles" page switch (`GlassConfig.iosTilesActive`). Only positions and shapes change, no tile
 * state or action code is touched.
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
 * A tile can take more than one cell (the editor's resize handle): the layout measures it to the exact size of its
 * cells, and [cornerRadius] tells the glass overlay how round the body of such a tile is.
 *
 * The connectivity folder is one extra view added to the tile layout; it drives the real connectivity tiles, which
 * are collapsed to nothing while the folder holds them. The pencil button opens the iOS editor (see
 * [IosTilesEditor]) while the switch is on, and the stock tile editor is one button away inside it.
 *
 * While the control center opens or closes, every block follows the panel fraction with one vertical motion and one
 * fade (see [applyMotion]).
 */
object IosTiles {

    private const val HEADER = "com.android.systemui.qs.QSItemAdapterLayout"
    private const val GRID = "com.transsion.systemui.controlcenter.widget.CustomGridLayout"
    private const val ANIM_HELPER = "com.transsion.systemui.controlcenter.ControlCenterAnimHelper"
    private const val ANIM_UPDATE = "com.transsion.systemui.controlcenter.ControlCenterAnimHelper\$handleItemAnimator\$1"
    private const val TILE_VIEW = "com.transsion.systemui.qs.tileimpl.TrQSTileView"
    private val TILE_LAYOUTS = listOf(
        "com.android.systemui.qs.TrTileLayout",
        "com.android.systemui.qs.TrSideLabelTileLayout",
        "com.transsion.systemui.controlcenter.qscontrol.TrQSPanel\$QSSideLabelTileLayout"
    )
    private const val DIM_ALPHA = 0.4f
    private const val MAX_DROP_ROW = 30
    private const val MAX_VISIT = 800
    private const val OFFSCREEN = 20000
    private const val DEFAULT_EXPAND_MS = 300L
    private const val RESIZE_MS = 260L
    private const val FADE_OUT_MS = 180L
    private const val FADE_IN_MS = 220L
    private const val SETTLED = 0.999f

    private val ENTER = PathInterpolator(0.22f, 1f, 0.36f, 1f)
    private val SLIDE = PathInterpolator(0.2f, 0.9f, 0.1f, 1f)

    private val mainHandler = Handler(Looper.getMainLooper())

    /** Header blocks seen so far, so a switch change can lay them out again. */
    private val headers = WeakHashMap<ViewGroup, Boolean>()
    private val folders = WeakHashMap<ViewGroup, IosFolderView>()
    private val margins = WeakHashMap<ViewGroup, Int>()
    private val dimmed = WeakHashMap<View, Boolean>()
    private val pencils = WeakHashMap<ViewGroup, View>()
    private val hiddenViews = WeakHashMap<View, Boolean>()
    /** Corner radius of every tile that takes more than one cell. */
    private val radii = WeakHashMap<View, Float>()
    /** Where a resized tile was before the new shape, so it can grow from there. */
    private val movedFrom = WeakHashMap<View, RectF>()
    /** Label gravities of a tile before the layout changed them. */
    private val labelGravity = WeakHashMap<View, IntArray>()
    private val savedAlpha = WeakHashMap<View, Float>()

    private var fadedContent: WeakReference<View>? = null
    private var panelFraction = 1f
    private var lastExpanded = true
    private var motionStart = 0L
    private var motionLast = 0L

    private var editing = false
    private var editor: IosTilesEditor? = null
    private var dialog: IosFolderDialog? = null

    fun install(): Int {
        HookEnv.log("IosTiles v5: shared tile glass, single dim, vertical panel motion, resize shapes")
        var count = 0
        val header = HookEnv.findClass(HEADER)
        if (header != null) {
            count += header.hookAllAfter("onLayout") { chain, _ ->
                Guard.run("IosTiles.headerLayout", Unit) { onHeaderLayout(chain.thisObject) }
            }
            count += header.hookAllAfter("onMeasure") { chain, _ ->
                Guard.run("IosTiles.headerMeasure", Unit) { onHeaderMeasure(chain.thisObject) }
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
            count += tiles.hookAllAfter("onLayout") { chain, _ ->
                Guard.run("IosTiles.tilesLayout", Unit) { onTilesLayout(chain.thisObject) }
            }
            count += tiles.hookAllAfter("onMeasure") { chain, _ ->
                Guard.run("IosTiles.tilesMeasure", Unit) { onTilesMeasure(chain.thisObject) }
            }
        }
        val helper = HookEnv.findClass(ANIM_HELPER)
        if (helper != null) {
            count += helper.hookAllAfter("updateItemFraction") { chain, _ ->
                Guard.run("IosTiles.panelMotion", Unit) {
                    val fraction = chain.args.firstOrNull() as? Float ?: 1f
                    if (GlassConfig.iosTilesActive) applyMotion(fraction.coerceIn(0f, 1f))
                }
            }
        }
        val tileView = HookEnv.findClass(TILE_VIEW)
        if (tileView != null) {
            count += tileView.hookAllAfter("onStateChanged") { chain, _ ->
                Guard.run("IosTiles.tileStateChanged", Unit) { onTileStateChanged(chain.thisObject) }
            }
        }
        val update = HookEnv.findClass(ANIM_UPDATE)
        if (update != null) {
            count += update.hookAllAfter("onAnimationUpdate") { chain, _ ->
                Guard.run("IosTiles.panelFrame", Unit) { onPanelFrame(chain) }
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

    /** Corner radius of a tile that takes more than one cell, 0 for every other view. */
    fun cornerRadius(view: View): Float = radii[view] ?: 0f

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
            place(slot, plan.inset + slot.col * plan.pitchX, slot.row * plan.pitchY, plan, false)
        }
    }

    private fun onGroupLayout(target: Any?) {
        val group = target as? ViewGroup ?: return
        val body = IosLayout.bodyOf(group) ?: return
        if (body.group !== group) return
        val plan = activePlan(body) ?: return
        for (slot in plan.slots) {
            if (slot.item.owner != OWNER_GROUP) continue
            place(slot, slot.col * plan.pitchX, slot.row * plan.pitchY, plan, true)
        }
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
            val isFolder = slot.item.id == ID_FOLDER
            val x = if (isFolder) plan.inset + slot.col * plan.pitchX else slot.col * plan.pitchX
            place(slot, x, slot.row * plan.pitchY, plan, !isFolder)
            if (isFolder) bringToFront(slot.item.view)
        }
    }

    /**
     * Tiles that took more than one cell show their label, every other tile keeps the label hidden. The stock code
     * resets this whenever the tile state changes, so it is put back right after.
     */
    private fun onTileStateChanged(target: Any?) {
        val view = target as? View ?: return
        val labels = view.field("mLabelContainer") as? View
        if (cornerRadius(view) > 0f) {
            view.call("setLabelVisibility", true)
            if (labels != null) {
                labels.visibility = View.VISIBLE
                labels.alpha = 1f
            }
        } else if (labels != null) {
            labels.visibility = View.GONE
        }
    }

    /** The control center's own item animator reports its frames here; they drive [applyMotion] from the stock timing. */
    private fun onPanelFrame(chain: Chain) {
        if (!GlassConfig.iosTilesActive) return
        val animator = chain.thisObject
        val expanded = animator.field("\$expanded") as? Boolean ?: return
        val owner = animator.field("this\$0")
        val configured = owner?.field("EXPAND_ALPHA_DURATION") as? Long
        val duration = (configured ?: DEFAULT_EXPAND_MS).coerceIn(80L, 1200L)
        val now = SystemClock.uptimeMillis()
        if (expanded != lastExpanded || now - motionLast > 120L) {
            lastExpanded = expanded
            motionStart = now
        }
        motionLast = now
        var fraction = ((now - motionStart).toFloat() / duration).coerceIn(0f, 1f)
        if (!expanded) fraction = 1f - fraction
        applyMotion(fraction)
    }

    // Motion -------------------------------------------------------------------------------------------------

    /**
     * One vertical motion for the whole panel: every block fades in while it slides down from above its own top
     * edge, and slides back up the same way when the control center closes.
     */
    private fun applyMotion(fraction: Float) {
        panelFraction = fraction.coerceIn(0f, 1f)
        val eased = ENTER.getInterpolation(panelFraction)
        val targets = synchronized(headers) { headers.keys.toList() }
        for (header in targets) {
            val body = IosLayout.bodyOf(header) ?: continue
            val folder = folders[body.tiles]
            val views = ArrayList<View>()
            body.media?.let { views.add(it) }
            body.seek?.let { views.add(it) }
            val group = body.group
            if (group != null) {
                for (index in 0 until group.childCount) {
                    val child = group.getChildAt(index)
                    if (IosLayout.isTile(child)) views.add(child)
                }
            }
            for (index in 0 until body.tiles.childCount) {
                val child = body.tiles.getChildAt(index)
                if (child === folder || IosLayout.isTile(child)) views.add(child)
            }
            if (folder != null && folder.visibility == View.VISIBLE && !views.contains(folder)) views.add(folder)
            for (view in views) {
                if (view.visibility != View.VISIBLE || view.width <= 0 || view.height <= 0) continue
                val base = if (dimmed.containsKey(view)) DIM_ALPHA else 1f
                if (eased < SETTLED) view.animate().cancel()
                view.alpha = base * eased
                view.scaleX = 1f
                view.scaleY = 1f
                view.translationX = 0f
                view.translationY = (1f - eased) * -(view.height + view.top).toFloat()
            }
        }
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

    /**
     * Puts one block at [x], [y]. A hidden block is made invisible and moved far outside the panel (a tile collapsed
     * to zero size still draws its icon and labels around its corner); whoever shows it again is overruled on the
     * next layout. [resize] measures the block to the exact size of its cells.
     */
    private fun place(slot: IosSlot, x: Int, y: Int, plan: IosPlan, resize: Boolean) {
        val item = slot.item
        val view = item.view
        if (!slot.visible) {
            if (view.visibility == View.VISIBLE) {
                view.visibility = View.INVISIBLE
                hiddenViews[view] = true
            }
            dimmed.remove(view)
            movedFrom.remove(view)
            view.layout(-OFFSCREEN, -OFFSCREEN, -OFFSCREEN, -OFFSCREEN)
            return
        }
        if (view.visibility != View.VISIBLE) view.visibility = View.VISIBLE
        hiddenViews.remove(view)
        var width = view.measuredWidth
        var height = view.measuredHeight
        if (resize) {
            val cellWidth = plan.pitchX * item.cols - plan.gapX
            val cellHeight = plan.pitchY * item.rows - plan.gapY
            if (cellWidth > 0 && cellHeight > 0) {
                if (view.measuredWidth != cellWidth || view.measuredHeight != cellHeight) {
                    view.measure(
                        View.MeasureSpec.makeMeasureSpec(cellWidth, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(cellHeight, View.MeasureSpec.EXACTLY)
                    )
                }
                if (item.cols > 1 || item.rows > 1) {
                    radii[view] = if (item.cols == 2 && item.rows == 2) cellWidth * 0.28f else min(cellWidth, cellHeight) / 2f
                } else {
                    radii.remove(view)
                }
                width = cellWidth
                height = cellHeight
            }
        }
        if (slot.dim) dimmed[view] = true else dimmed.remove(view)
        if (width <= 0) width = view.measuredWidth
        if (height <= 0) height = view.measuredHeight
        view.layout(x, y, x + width, y + height)
        if (item.id == ID_FOLDER) {
            bringToFront(view)
        } else if (resize) {
            layoutLabel(view, item)
        }
        settle(view, slot.dim, x, y, width, height)
    }

    /** A tile of more than one cell gets its icon and its label laid out inside the bigger body. */
    private fun layoutLabel(view: View, item: IosItem) {
        if (item.cols > 1 || item.rows > 1) {
            val width = view.width
            val height = view.height
            if (width <= 0 || height <= 0) return
            val frame = view.field("mIconFrame") as? View ?: return
            val labels = view.field("mLabelContainer") as? View ?: return
            labels.visibility = View.VISIBLE
            labels.alpha = 1f
            val label = view.field("mLabel") as? TextView
            val second = view.field("mSecondLabel") as? TextView
            if (!labelGravity.containsKey(view)) {
                labelGravity[view] = intArrayOf(label?.gravity ?: 0, second?.gravity ?: 0)
            }
            label?.gravity = Gravity.START or Gravity.CENTER_VERTICAL
            second?.gravity = Gravity.START or Gravity.CENTER_VERTICAL
            val pad = (min(width, height) * 0.13f).roundToInt()
            val gap = (min(width, height) * 0.05f).roundToInt()
            val frameWidth = frame.measuredWidth
            val frameHeight = frame.measuredHeight
            if (item.cols == 2 && item.rows == 1) {
                // Wide: the icon on the left, the label next to it.
                val top = (height - frameHeight) / 2
                frame.layout(pad, top, pad + frameWidth, top + frameHeight)
                val labelWidth = max(1, width - pad - frameWidth - gap - pad)
                val left = pad + frameWidth + gap
                layoutLabelBox(labels, left, labelWidth, height, true)
            } else if (item.cols == 1 && item.rows == 2) {
                // Tall: the label on top, the icon at the bottom.
                val top = height - pad - frameHeight
                frame.layout(pad, top, pad + frameWidth, top + frameHeight)
                val labelWidth = max(1, width - 2 * pad)
                layoutLabelBox(labels, pad, labelWidth, height, false, pad)
            } else {
                // Big: the label on the left, the icon on the right.
                val left = width - pad - frameWidth
                val top = (height - frameHeight) / 2
                frame.layout(left, top, left + frameWidth, top + frameHeight)
                val labelWidth = max(1, left - gap - pad)
                layoutLabelBox(labels, pad, labelWidth, height, true)
            }
            frame.invalidate()
            labels.invalidate()
        } else {
            val saved = labelGravity.remove(view)
            if (saved != null) {
                (view.field("mLabel") as? TextView)?.gravity = saved[0]
                (view.field("mSecondLabel") as? TextView)?.gravity = saved[1]
            }
            (view.field("mLabelContainer") as? View)?.visibility = View.GONE
        }
    }

    private fun layoutLabelBox(labels: View, left: Int, width: Int, height: Int, centered: Boolean, top: Int = 0) {
        labels.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.AT_MOST)
        )
        val labelHeight = labels.measuredHeight.coerceIn(1, height)
        val labelTop = if (centered) (height - labelHeight) / 2 else top
        labels.layout(left, labelTop, left + width, labelTop + labelHeight)
    }

    /**
     * After a block was laid out: while the panel opens or closes the motion of [applyMotion] owns its alpha and
     * position; once it is settled the block only keeps its dim, and a block that changed shape grows from where it
     * was.
     */
    private fun settle(view: View, dim: Boolean, x: Int, y: Int, width: Int, height: Int) {
        val base = if (dim) DIM_ALPHA else 1f
        if (panelFraction < SETTLED) {
            movedFrom.remove(view)
            val eased = ENTER.getInterpolation(panelFraction.coerceIn(0f, 1f))
            view.animate().cancel()
            view.alpha = base * eased
            view.scaleX = 1f
            view.scaleY = 1f
            view.translationX = 0f
            view.translationY = (1f - eased) * -(view.height + view.top).toFloat()
            return
        }
        view.alpha = base
        val from = movedFrom.remove(view)
        if (from == null || width <= 0 || height <= 0 || dim) return
        view.animate().cancel()
        view.pivotX = 0f
        view.pivotY = 0f
        view.translationX = from.left - x
        view.translationY = from.top - y
        view.scaleX = from.width() / width
        view.scaleY = from.height() / height
        view.animate().translationX(0f).translationY(0f).scaleX(1f).scaleY(1f).setDuration(RESIZE_MS)
            .setInterpolator(SLIDE).start()
    }

    private fun bringToFront(view: View) {
        val parent = view.parent as? ViewGroup ?: return
        if (parent.indexOfChild(view) != parent.childCount - 1) view.bringToFront()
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
        panelFraction = 1f
        for (view in dimmed.keys.toList()) view.alpha = 1f
        dimmed.clear()
        for (view in hiddenViews.keys.toList()) view.visibility = View.VISIBLE
        hiddenViews.clear()
        radii.clear()
        val body = IosLayout.bodyOf(header) ?: return
        fadeContent(body.content, false, false)
        val folder = folders[body.tiles]
        if (folder != null) {
            folders.remove(body.tiles)
            body.tiles.removeView(folder)
        }
        restoreMargin(body)
    }

    // Folder -------------------------------------------------------------------------------------------------

    /** The folder card lives in the tile layout; it reserves its own cells there and is drawn by the layout. */
    private fun ensureFolder(body: IosBody): IosFolderView? {
        val host = body.tiles
        var folder = folders[host]
        if (!GlassConfig.iosFolderActive || !IosLayout.hasConnectivity(body)) {
            if (folder != null) {
                folders.remove(host)
                host.removeView(folder)
            }
            return null
        }
        if (folder == null) {
            val header = body.header
            folder = IosFolderView(host.context) { openDialog(header) }
            folders[host] = folder
        }
        val parent = folder.parent as? ViewGroup
        if (parent !== host) {
            parent?.removeView(folder)
            host.addView(folder, ViewGroup.MarginLayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        val open = dialog
        if (open != null && open.parent == null) dialog = null
        if (dialog == null && folder.visibility != View.VISIBLE) folder.visibility = View.VISIBLE
        if (panelFraction >= SETTLED) {
            folder.alpha = 1f
            folder.scaleX = 1f
            folder.scaleY = 1f
            folder.translationX = 0f
            folder.translationY = 0f
        }
        bringToFront(folder)
        return folder
    }

    private fun measureFolder(body: IosBody, plan: IosPlan) {
        val folder = folders[body.tiles] ?: return
        folder.measure(
            View.MeasureSpec.makeMeasureSpec(2 * plan.pitchX - plan.gapX, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(2 * plan.pitchY - plan.gapY, View.MeasureSpec.EXACTLY)
        )
        folder.invalidate()
    }

    private fun openDialog(header: ViewGroup) {
        val body = IosLayout.bodyOf(header) ?: return
        val folder = folders[body.tiles] ?: return
        val root = controlRoot(body) ?: return
        closeDialog()
        val refs = ArrayList<IosTileRef>()
        for (member in folder.currentMembers()) refs.add(IosTileRef(member.view, member.conn))
        val view = IosFolderDialog(root.context, refs) { removeDialog(it) }
        root.addView(view, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        dialog = view
        folder.visibility = View.INVISIBLE
        fadedContent = WeakReference(body.content)
        fadeContent(body.content, true, true)
    }

    /** Takes the dialog away at once (switch off, editor opening); the dialog's own close animation uses [removeDialog]. */
    private fun closeDialog() {
        val view = dialog
        if (view == null) {
            showFolders()
            return
        }
        dialog = null
        (view.parent as? ViewGroup)?.removeView(view)
        restoreContent(false)
        showFolders()
    }

    private fun removeDialog(view: View) {
        if (dialog === view) dialog = null
        (view.parent as? ViewGroup)?.removeView(view)
        restoreContent(true)
        showFolders()
    }

    private fun showFolders() {
        for (folder in folders.values.toList()) folder.visibility = View.VISIBLE
    }

    /** Fades the control center behind the dialog out, and back in when the dialog is gone. */
    private fun fadeContent(view: View, hide: Boolean, animate: Boolean) {
        view.animate().cancel()
        if (hide) {
            if (!savedAlpha.containsKey(view)) savedAlpha[view] = view.alpha
            if (animate && view.isAttachedToWindow) {
                view.animate().alpha(0f).setDuration(FADE_OUT_MS).setInterpolator(SLIDE).start()
            } else {
                view.alpha = 0f
            }
            return
        }
        val target = savedAlpha.remove(view) ?: 1f
        if (animate && view.isAttachedToWindow) {
            view.animate().alpha(target).setDuration(FADE_IN_MS).setInterpolator(SLIDE).start()
        } else {
            view.alpha = target
        }
    }

    private fun restoreContent(animate: Boolean) {
        val view = fadedContent?.get() ?: return
        fadeContent(view, false, animate)
        if (!animate) fadedContent = null
    }

    private fun controlRoot(body: IosBody): ViewGroup? {
        val parent = body.content.parent as? ViewGroup ?: return null
        return parent.parent as? ViewGroup ?: parent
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
        HookEnv.log("IosTiles startEdit: opening editor")
        val view = IosTilesEditor(root.context, EditHost(header, pencil))
        view.elevation = 1000f
        view.z = 1000f
        root.addView(view, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        view.bringToFront()
        root.invalidate()
        view.invalidate()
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
                result.add(
                    IosTilesEditor.Cell(
                        slot.item.id,
                        rect,
                        IosTilesStore.isHidden(slot.item.id),
                        slot.item.cols,
                        slot.item.rows
                    )
                )
            }
            return result
        }

        override fun cellMetrics(): FloatArray? {
            val body = IosLayout.bodyOf(header) ?: return null
            val plan = IosTiles.activePlan(body) ?: return null
            return floatArrayOf(plan.pitchX.toFloat(), plan.pitchY.toFloat(), plan.gapX.toFloat(), plan.gapY.toFloat())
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

        override fun resizable(id: String): Boolean = id != ID_FOLDER && id != ID_MEDIA && id != ID_SEEK

        override fun resize(id: String, cols: Int, rows: Int) {
            val body = IosLayout.bodyOf(header) ?: return
            val plan = IosTiles.activePlan(body)
            var view: View? = null
            if (plan != null) {
                for (slot in plan.slots) {
                    if (slot.item.id == id && slot.visible) view = slot.item.view
                }
            }
            if (view != null) IosTiles.movedFrom[view] = RectF(view.left.toFloat(), view.top.toFloat(), view.right.toFloat(), view.bottom.toFloat())
            IosTilesStore.setSize(id, cols, rows)
            IosTiles.relayout(body)
            IosTiles.editor?.post { IosTiles.editor?.reload() }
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
