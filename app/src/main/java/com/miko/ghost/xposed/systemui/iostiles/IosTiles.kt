package com.miko.ghost.xposed.systemui.iostiles

import android.content.res.ColorStateList
import android.content.res.Resources
import android.graphics.Color
import android.graphics.PorterDuff
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.animation.OvershootInterpolator
import android.view.animation.PathInterpolator
import android.widget.ImageView
import android.widget.TextView
import com.miko.ghost.xposed.systemui.GlassConfig
import io.github.libxposed.api.XposedInterface.Chain
import com.miko.ghost.xposed.hook.Guard
import com.miko.ghost.xposed.hook.HookEnv
import com.miko.ghost.xposed.hook.call
import com.miko.ghost.xposed.hook.field
import com.miko.ghost.xposed.hook.findMethod
import com.miko.ghost.xposed.hook.hookAll
import com.miko.ghost.xposed.hook.hookAllAfter
import com.miko.ghost.xposed.hook.intercept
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
    private const val PANEL_VIEW = "com.transsion.systemui.controlcenter.QCPanelView"
    private const val CENTER_CONTROLLER = "com.transsion.systemui.controlcenter.ControlCenterController"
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
    private const val RESIZE_MS = 360L
    private const val FADE_OUT_MS = 180L
    private const val FADE_IN_MS = 220L
    // Runs while the folder dialog is still closing (second half of CLOSE_MS), so the panel is back as it ends.
    private const val REVEAL_MS = 200L
    private const val SETTLED = 0.999f
    private const val ACCENT_ON = 0xFF0A84FF.toInt()
    private const val CIRCLE_OFF = 0x4DFFFFFF
    private const val TEXT_ON = 0xFFFFFFFF.toInt()
    private const val TEXT_SUB = 0xB3FFFFFF.toInt()

    private val ENTER = PathInterpolator(0.22f, 1f, 0.36f, 1f)
    private val SLIDE = PathInterpolator(0.2f, 0.9f, 0.1f, 1f)
    /** A tile that was stretched grows into its new shape and settles with a small bounce. */
    private val STRETCH = OvershootInterpolator(1.7f)
    private val RINGER_WORDS = listOf("ringer", "silent", "sound", "vibrat")

    /** Shapes (columns, rows) a tile can take in the editor, in the order a tap on the resize handle steps through them. */
    internal val TILE_SHAPES = listOf(Pair(1, 1), Pair(1, 2), Pair(2, 1), Pair(2, 2))

    /** The folder and the media card: 2x2 as in stock, or stretched over the whole width. */
    internal val WIDE_SHAPES = listOf(Pair(2, 2), Pair(4, 2))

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
    /** Shape of every resized tile: columns and rows. */
    private val shapes = WeakHashMap<View, IntArray>()
    /** What a resized tile looked like before it was restyled, so it can be put back. */
    private val styles = WeakHashMap<View, ResizedStyle>()
    /** Geometry and text boxes of every resized tile, used by the glass overlay to draw its circle and text. */
    private val looks = WeakHashMap<View, ResizedLook>()
    /** Touch forwarders on resized tiles and the listeners they replaced. */
    private val touchViews = WeakHashMap<View, Boolean>()
    private val touchOrig = WeakHashMap<View, View.OnTouchListener?>()
    /** Glass-button touch listeners of resized tiles, taken off so their press animation cannot change the icon scale. */
    private val frameTouch = WeakHashMap<View, View.OnTouchListener?>()
    private val frameClickable = WeakHashMap<View, Boolean>()
    private val frameLongClickable = WeakHashMap<View, Boolean>()
    /** Views the stock panel animator already moves itself, so our motion must leave them alone. */
    private val stockAnimated = WeakHashMap<View, Boolean>()
    /** True for the touch that started on our overlay or on the media card: the panel must not close on it. */
    private var touchShield = false
    /** The window observers our per-frame alignment is registered on, one per control center content view. */
    private val aligned = WeakHashMap<View, ViewTreeObserver>()
    /** Until when the grow animation of a resized block owns its translation and scale. */
    private val growing = WeakHashMap<View, Long>()

    /** Where the small icon circle and the two text lines sit inside a resized tile. */
    internal class ResizedLook(
        val cols: Int,
        val rows: Int,
        val cx: Float,
        val cy: Float,
        val radius: Float,
        val textLeft: Float,
        val textWidth: Float,
        val titleSize: Float,
        val subSize: Float,
        /** How many lines the title may take before it is made smaller. */
        val titleLines: Int,
        /** Text centred in its box (tall tiles) instead of starting at [textLeft]. */
        val centerText: Boolean,
        /** Text sits at the bottom, [bottomMargin] above the edge, instead of in the middle (wide tiles). */
        val anchorBottom: Boolean,
        val bottomMargin: Float
    )

    private var fadedContent: WeakReference<View>? = null
    /** True once the panel behind the dialog is fading back in, so the fade is not started twice. */
    private var revealed = false
    private var panelFraction = 1f
    private var lastExpanded = true
    private var motionStart = 0L
    private var motionLast = 0L

    private var editing = false
    private var editor: IosTilesEditor? = null
    private var dialog: View? = null

    fun install(): Int {
        HookEnv.log("IosTiles v7: Focus tile, 4x2 folder and media, stock glow, stretched tile text, live stretch")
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
            count += tileView.hookAllAfter("handleStateChanged") { chain, _ ->
                Guard.run("IosTiles.tileHandleState", Unit) { onTileStateChanged(chain.thisObject) }
            }
            count += tileView.hookAllAfter("onLayout") { chain, _ ->
                Guard.run("IosTiles.tileLayout", Unit) { onTileLaidOut(chain.thisObject) }
            }
            // Newer builds (V2) reset the icon frame layout when the tile state changes; restyle right after.
            count += tileView.hookAllAfter("updateIconFrameLayoutParams") { chain, _ ->
                Guard.run("IosTiles.tileFrameLayout", Unit) { onTileStateChanged(chain.thisObject) }
            }
            count += tileView.hookAllAfter("updateIconFrameColors") { chain, _ ->
                Guard.run("IosTiles.tileFrameColors", Unit) { onTileStateChanged(chain.thisObject) }
            }
        }
        // While our editor or folder dialog is up, or for a touch that starts on the media card, the control
        // center must not intercept the gesture: its swipe would close quick settings and cut the interaction.
        val panel = HookEnv.findClass(PANEL_VIEW)
        if (panel != null) {
            count += panel.hookAll("onInterceptTouchEvent") { chain ->
                val event = chain.args.firstOrNull() as? MotionEvent
                if (event != null && GlassConfig.iosTilesActive && shieldTouch(event)) false else chain.proceed()
            }
            // Every touch that reaches the panel lights up the stock block under the finger (see IosGlow). This only
            // looks at the events: nothing is consumed or changed.
            val dispatch = panel.findMethod("dispatchTouchEvent") { it.parameterTypes.size == 1 }
            val glowHook = dispatch?.intercept { chain ->
                val event = chain.args.firstOrNull() as? MotionEvent
                if (event != null && GlassConfig.iosTilesActive && panel.isInstance(chain.thisObject)) {
                    Guard.run("IosTiles.glow", Unit) { IosGlow.touch(event) { glowBodies() } }
                }
                chain.proceed()
            }
            if (glowHook != null) count++
        }
        val controller = HookEnv.findClass(CENTER_CONTROLLER)
        if (controller != null) {
            count += controller.hookAll("handleEmptySpaceClick") { chain ->
                val event = chain.args.firstOrNull() as? MotionEvent
                if (event != null && GlassConfig.iosTilesActive && emptyClickBlocked(event)) false else chain.proceed()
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

    /** True for a tile that was resized to more than one cell. */
    fun isResized(view: View?): Boolean = view != null && shapes.containsKey(view)

    /** Layout of the icon circle and text inside a resized tile; null for every other view. */
    internal fun lookOf(view: View?): ResizedLook? = if (view == null) null else looks[view]

    /**
     * Title and second line of a resized tile, read from the live tile state. The second line is only kept when it
     * says something: the plain on / off words ("Aktif", "Mati") are left out, so the title takes their place.
     */
    fun resizedLines(view: View): Pair<String, String> {
        val on = (view.field("mState") as? Int) == 2
        if (IosFocus.isFocusTile(view)) {
            if (!on) IosFocus.clearSelection()
            return Pair(IosFocus.titleFor(on), "")
        }
        val tile = view.field("mTile")
        val state = tile?.call("getState")
        var title = ((state?.field("label") as? CharSequence) ?: (view.field("mLabel") as? TextView)?.text)?.toString().orEmpty()
        if (title.isBlank()) title = (tile?.call("getTileLabel") as? CharSequence)?.toString().orEmpty()
        var sub = (state?.field("secondaryLabel") as? CharSequence)?.toString().orEmpty().trim()
        if (sub.lowercase() in PLAIN_STATES) sub = ""
        return Pair(title, sub)
    }

    private val PLAIN_STATES = setOf(
        "aktif", "mati", "on", "off", "nonaktif", "non-aktif", "tidak aktif", "dimatikan", "dinyalakan", "menyala",
        "enabled", "disabled", "hidup", "active", "inactive"
    )

    @Volatile
    private var mediaCorner = 0f

    /** The glass overlay reports the corner of the media card, so the folder and the 2x2 tiles can match it. */
    fun noteMediaRadius(radius: Float) {
        if (radius > 1f) mediaCorner = radius
    }

    /** Corner radius of a 2x2 card: the media card's own corner (28 dp in stock before it has been drawn). */
    fun cardRadius(): Float = if (mediaCorner > 1f) mediaCorner else 28f * Resources.getSystem().displayMetrics.density

    private val kinds = WeakHashMap<View, String>()

    /** True for the ringer / sound mode tile: it is always "on", so its icon circle never turns blue. */
    fun neutralCircle(view: View?): Boolean {
        if (view == null) return false
        val key = synchronized(kinds) { kinds.getOrPut(view) { IosLayout.keyFor(view) } }
        for (word in RINGER_WORDS) {
            if (key.contains(word)) return true
        }
        return false
    }

    /** True while the iOS tile editor is open. */
    fun isEditing(): Boolean = editing

    /** Fraction of the panel open animation (0..1), used to fade glow in and out with the tiles. */
    fun panelFraction(): Float = panelFraction

    /** True while the folder dialog is open. */
    fun isDialogOpen(): Boolean = dialog != null

    /** Redraws the folder and its dialog when a text setting (the font opacity) changes. */
    fun refreshFont() {
        dialog?.invalidate()
        for (folder in folders.values.toList()) folder.invalidate()
    }

    private fun shieldTouch(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                touchShield = editing || dialog != null || overMedia(event.rawX, event.rawY)
                if (touchShield) return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val blocked = editing || dialog != null || touchShield
                touchShield = false
                return blocked
            }
            else -> if (editing || dialog != null || touchShield) return true
        }
        return false
    }

    private fun emptyClickBlocked(event: MotionEvent): Boolean {
        if (editing || dialog != null || touchShield) return true
        return event.actionMasked == MotionEvent.ACTION_UP && overMedia(event.rawX, event.rawY)
    }

    private fun overMedia(x: Float, y: Float): Boolean {
        val location = IntArray(2)
        for (header in synchronized(headers) { headers.keys.toList() }) {
            val media = IosLayout.bodyOf(header)?.media ?: continue
            if (media.visibility != View.VISIBLE || media.width <= 0 || media.height <= 0) continue
            media.getLocationOnScreen(location)
            if (x >= location[0] && x <= location[0] + media.width &&
                y >= location[1] && y <= location[1] + media.height
            ) return true
        }
        return false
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
        if (GlassConfig.iosTilesActive) {
            wrapPencil(body)
            ensureAligner(body)
        }
        val plan = activePlan(body) ?: return
        val group = body.group
        if (group != null) group.layout(plan.inset, 0, plan.inset + group.measuredWidth, plan.bodyHeight)
        for (slot in plan.slots) {
            if (slot.item.owner != OWNER_HEADER) continue
            // The media card can be stretched to 4x2: it is measured to the exact size of its cells then.
            place(slot, plan.inset + slot.col * plan.pitchX, slot.row * plan.pitchY, plan, slot.item.id == ID_MEDIA, true)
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
            val x = plan.inset + slot.col * plan.pitchX
            place(slot, x, slot.row * plan.pitchY, plan, !isFolder)
            if (isFolder) bringToFront(slot.item.view)
        }
    }

    /**
     * Tiles that took more than one cell get their own small icon and their two text lines, every other tile keeps
     * the label hidden. The stock code resets this whenever the tile state changes, so it is put back right after.
     */
    private fun onTileStateChanged(target: Any?) {
        val view = target as? View ?: return
        if (!GlassConfig.iosTilesActive) return
        // A connectivity tile held inside the folder stays invisible: its stock press animation must never
        // appear on top of the folder card.
        if (hiddenViews.containsKey(view)) {
            view.visibility = View.INVISIBLE
            return
        }
        if (shapes.containsKey(view)) {
            applyResized(view)
            return
        }
        val labels = view.field("mLabelContainer") as? View
        if (labels != null && !isResized(view)) labels.visibility = View.GONE
    }

    /** After every layout pass of a tile the stock LinearLayout puts its children back: style resized tiles again. */
    private fun onTileLaidOut(target: Any?) {
        val view = target as? View ?: return
        if (!GlassConfig.iosTilesActive || !isResized(view)) return
        applyResized(view)
    }

    // Alignment ----------------------------------------------------------------------------------------------

    private fun glowBodies(): List<IosBody> {
        val result = ArrayList<IosBody>()
        for (header in synchronized(headers) { headers.keys.toList() }) {
            val body = IosLayout.bodyOf(header)
            if (body != null) result.add(body)
        }
        return result
    }

    /** Every block of the arrangement: media card, sliders, the resident tiles and the tile layout's children. */
    internal fun blocksOf(body: IosBody): List<View> {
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
        val folder = folders[body.tiles]
        for (index in 0 until body.tiles.childCount) {
            val child = body.tiles.getChildAt(index)
            if (child === folder || IosLayout.isTile(child)) views.add(child)
        }
        return views
    }

    /** Runs before every frame of the window the control center is in, once per content view. */
    private fun ensureAligner(body: IosBody) {
        val content = body.content
        val observer = content.viewTreeObserver
        if (!observer.isAlive || aligned[content] === observer) return
        aligned[content] = observer
        val header = WeakReference(body.header)
        observer.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                val target = header.get()
                if (target == null || !target.isAttachedToWindow) {
                    runCatching { observer.removeOnPreDrawListener(this) }
                    return true
                }
                Guard.run("IosTiles.align", Unit) { alignBlocks(target) }
                return true
            }
        })
    }

    /**
     * While the panel is swiped, the stock code moves every tile it knows by its own amount, worked out from where
     * the tile was in the stock grid, not from where it is in this one. Tiles of one row then drift apart and the
     * folder, which the stock code does not know at all, stays behind. Every block is put back on its own place, so
     * all of them travel together with the panel. A block that is growing into a new shape keeps its own motion.
     */
    private fun alignBlocks(header: ViewGroup) {
        if (!GlassConfig.iosTilesActive || panelFraction < SETTLED) return
        val body = IosLayout.bodyOf(header) ?: return
        val now = SystemClock.uptimeMillis()
        for (view in blocksOf(body)) {
            if (view.translationY == 0f) continue
            val until = growing[view]
            if (until != null && now < until) continue
            view.translationY = 0f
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
                // Shorter slide: the tile drops from just above its own place, not from the top of the panel.
                view.translationY = (1f - eased) * -(view.height * 0.6f)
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
                if (item.conn == CONN_NONE) continue
                val ref = IosTileRef.of(item.view, item.conn)
                // A tile switched off in the editor leaves the folder too (dimmed there while the editor is open).
                ref.hidden = IosTilesStore.isHidden(item.id)
                refs.add(ref)
            }
            folder.setMembers(refs, editing)
        }
        return IosLayout.plan(metrics, items, editing, folder != null)
    }

    /**
     * Puts one block at [x], [y]. A hidden block is made invisible and moved far outside the panel (a tile collapsed
     * to zero size still draws its icon and labels around its corner); whoever shows it again is overruled on the
     * next layout. [resize] measures the block to the exact size of its cells.
     */
    private fun place(slot: IosSlot, x: Int, y: Int, plan: IosPlan, resize: Boolean, block: Boolean = false) {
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
                if (block) {
                    radii.remove(view)
                } else if (item.cols > 1 || item.rows > 1) {
                    radii[view] = if (item.cols == 2 && item.rows == 2) min(cardRadius(), min(cellWidth, cellHeight) / 2f) else min(cellWidth, cellHeight) / 2f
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
        if (item.id == ID_MEDIA) {
            // Let the stock media content fill the stretched width instead of keeping its 2x2 left padding.
            val container = view.field("mTopMediaContainer") as? ViewGroup
            val params = container?.layoutParams
            if (params != null) {
                if (params.width != ViewGroup.LayoutParams.MATCH_PARENT) params.width = ViewGroup.LayoutParams.MATCH_PARENT
                if (params is ViewGroup.MarginLayoutParams) {
                    params.leftMargin = 0
                    params.rightMargin = 0
                    params.topMargin = 0
                    params.bottomMargin = 0
                }
                container.layoutParams = params
            }
            container?.setPadding(0, 0, 0, 0)
        }
        if (item.id == ID_FOLDER) {
            bringToFront(view)
        } else if (resize && !block) {
            layoutLabel(view, item)
        }
        settle(view, slot.dim, x, y, width, height)
    }

    /** A tile of more than one cell gets its own small plain icon circle and label lines inside the bigger body. */
    private fun layoutLabel(view: View, item: IosItem) {
        if (item.cols > 1 || item.rows > 1) {
            shapes[view] = intArrayOf(item.cols, item.rows)
            ensureTouch(view)
            applyResized(view)
        } else {
            shapes.remove(view)
            looks.remove(view)
            restoreResized(view)
            (view.field("mLabelContainer") as? View)?.visibility = View.GONE
        }
    }

    private class ResizedStyle(
        val labelSize: Float,
        val secondSize: Float,
        val labelColor: Int,
        val secondColor: Int,
        val labelFace: Typeface?,
        val secondFace: Typeface?,
        val labelGravity: Int,
        val secondGravity: Int,
        val labelMaxLines: Int,
        val secondMaxLines: Int,
        val labelEllipsize: TextUtils.TruncateAt?,
        val secondEllipsize: TextUtils.TruncateAt?,
        val labelPadding: Boolean,
        val secondPadding: Boolean,
        val secondText: String
    ) {
        /** Last stock background of the tile body seen before it was cleared for the glass. */
        var background: Drawable? = null
    }

    /**
     * Styles a resized tile like the reference: no stock white body and a small flat icon circle (accent when on,
     * translucent when off) with the title and state text next to it (wide) or under it (big, tall). The circle and
     * text are painted by [TranssionGlassOverlay] from the [ResizedLook] stored here, so a later stock layout pass
     * can never hide them again. Only the icon itself is moved: its stock frame is put at the circle and scaled.
     */
    private fun applyResized(view: View) {
        val span = shapes[view] ?: return
        val cols = span[0]
        val rows = span[1]
        val width = view.width
        val height = view.height
        if (width <= 0 || height <= 0) return
        val frame = view.field("mIconFrame") as? View ?: return
        val labels = view.field("mLabelContainer") as? View
        val label = view.field("mLabel") as? TextView
        val second = view.field("mSecondLabel") as? TextView
        styles[view] ?: ResizedStyle(
            label?.textSize ?: 0f,
            second?.textSize ?: 0f,
            label?.currentTextColor ?: 0,
            second?.currentTextColor ?: 0,
            label?.typeface,
            second?.typeface,
            label?.gravity ?: 0,
            second?.gravity ?: 0,
            label?.maxLines ?: Int.MAX_VALUE,
            second?.maxLines ?: Int.MAX_VALUE,
            label?.ellipsize,
            second?.ellipsize,
            label?.includeFontPadding ?: true,
            second?.includeFontPadding ?: true,
            second?.text?.toString().orEmpty()
        ).also { styles[view] = it }
        val style = styles[view]!!
        val current = view.background
        if (current != null) {
            style.background = current
            view.background = null
        }
        // The stock label box is hidden; the overlay draws its own text.
        if (labels != null) {
            labels.visibility = View.GONE
            labels.alpha = 0f
        }
        if (label != null) label.visibility = View.GONE
        if (second != null) second.visibility = View.GONE
        frame.visibility = View.VISIBLE
        if (!frameTouch.containsKey(frame)) {
            frameTouch[frame] = runCatching {
                frame.field("mListenerInfo")?.field("mOnTouchListener") as? View.OnTouchListener
            }.getOrNull()
            frameClickable[frame] = frame.isClickable
            frameLongClickable[frame] = frame.isLongClickable
            frame.setOnTouchListener(null)
            frame.isClickable = false
            frame.isLongClickable = false
        }
        // No stock white background on the icon frame: the overlay paints the circle.
        if (frame.background != null) frame.background = null
        // The glyph is white while the tile is off (on the translucent circle) and keeps its stock colour while it is
        // on (on the white circle), like the stock 1x1 round tiles.
        val icon = view.field("mIcon") as? ImageView
        icon?.clearColorFilter()
        val active = (view.field("mState") as? Int) == 2
        if (active) {
            icon?.imageTintList = null
        } else {
            icon?.imageTintList = ColorStateList.valueOf(Color.WHITE)
            icon?.imageTintMode = PorterDuff.Mode.SRC_IN
        }

        val hasSub = resizedLines(view).second.isNotEmpty()
        val pad: Float
        val target: Float
        val cx: Float
        val cy: Float
        val textLeft: Float
        val textWidth: Float
        val titleSize: Float
        val subSize: Float
        val titleLines: Int
        val centerText: Boolean
        val anchorBottom: Boolean
        val bottomMargin: Float
        if (cols >= 2 && rows == 1) {
            // Wide: small icon on the left, the title (up to two lines, smaller when it does not fit) on the right.
            pad = height * 0.14f
            target = height * 0.64f
            cx = pad + target / 2f
            cy = height / 2f
            val gap = height * 0.12f
            textLeft = pad + target + gap
            textWidth = max(1f, width - textLeft - pad)
            titleSize = height * (if (hasSub) 0.2f else 0.215f)
            subSize = height * 0.165f
            titleLines = if (hasSub) 1 else 2
            centerText = false
            anchorBottom = false
            bottomMargin = 0f
        } else if (cols >= 2) {
            // Big: small icon top-left, text at the bottom-left.
            pad = width * 0.085f
            target = width * 0.25f
            cx = pad + target / 2f
            cy = pad + target / 2f
            textLeft = pad
            textWidth = max(1f, width - 2f * pad)
            titleSize = width * 0.085f
            subSize = width * 0.07f
            titleLines = 2
            centerText = false
            anchorBottom = true
            bottomMargin = pad
        } else {
            // Tall: the icon circle as big as the one of a wide tile, centred at the top; the text centred at the
            // bottom, a little higher than the edge.
            pad = width * 0.14f
            target = width * 0.64f
            cx = width / 2f
            cy = pad + target / 2f
            textLeft = width * 0.08f
            textWidth = max(1f, width - 2f * textLeft)
            titleSize = width * 0.125f
            subSize = width * 0.105f
            titleLines = 2
            centerText = true
            anchorBottom = true
            bottomMargin = width * 0.22f
        }
        looks[view] = ResizedLook(
            cols, rows, cx, cy, target / 2f, textLeft, textWidth, titleSize, subSize,
            titleLines, centerText, anchorBottom, bottomMargin
        )

        val fw = (frame.measuredWidth.takeIf { it > 0 } ?: frame.width).coerceAtLeast(1)
        val fh = (frame.measuredHeight.takeIf { it > 0 } ?: frame.height).coerceAtLeast(1)
        frame.pivotX = fw / 2f
        frame.pivotY = fh / 2f
        frame.layout(
            (cx - fw / 2f).roundToInt(),
            (cy - fh / 2f).roundToInt(),
            (cx + fw / 2f).roundToInt(),
            (cy + fh / 2f).roundToInt()
        )
        frame.scaleX = (target / fw).coerceIn(0.1f, 1f)
        frame.scaleY = (target / fh).coerceIn(0.1f, 1f)
        frame.invalidate()
        view.invalidate()
    }

    private fun layoutLine(tv: TextView?, left: Int, top: Int, width: Int, height: Int, size: Float, color: Int, face: Typeface) {
        if (tv == null) return
        tv.includeFontPadding = false
        tv.setTextSize(TypedValue.COMPLEX_UNIT_PX, size)
        tv.setTextColor(color)
        tv.typeface = face
        tv.gravity = Gravity.START or Gravity.CENTER_VERTICAL
        tv.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY)
        )
        tv.layout(left, top, left + width, top + height)
    }

    /** Puts a tile that went back to one cell into its stock look and gives it its own touch handling back. */
    private fun restoreResized(view: View) {
        looks.remove(view)
        val style = styles.remove(view) ?: run {
            removeTouch(view)
            return
        }
        removeTouch(view)
        val frame = view.field("mIconFrame") as? View
        if (frame != null) {
            if (frameTouch.containsKey(frame)) frame.setOnTouchListener(frameTouch.remove(frame))
            frameClickable.remove(frame)?.let { frame.isClickable = it }
            frameLongClickable.remove(frame)?.let { frame.isLongClickable = it }
            frame.scaleX = 1f
            frame.scaleY = 1f
            frame.background = null
            frame.invalidate()
        }
        val label = view.field("mLabel") as? TextView
        if (label != null) {
            label.visibility = View.VISIBLE
            label.includeFontPadding = style.labelPadding
            label.setTextSize(TypedValue.COMPLEX_UNIT_PX, style.labelSize)
            label.setTextColor(style.labelColor)
            label.typeface = style.labelFace
            label.gravity = style.labelGravity
            label.maxLines = style.labelMaxLines
            label.ellipsize = style.labelEllipsize
        }
        val second = view.field("mSecondLabel") as? TextView
        if (second != null) {
            second.visibility = View.VISIBLE
            second.includeFontPadding = style.secondPadding
            second.setTextSize(TypedValue.COMPLEX_UNIT_PX, style.secondSize)
            second.setTextColor(style.secondColor)
            second.typeface = style.secondFace
            second.gravity = style.secondGravity
            second.maxLines = style.secondMaxLines
            second.ellipsize = style.secondEllipsize
            second.text = style.secondText
        }
        (view.field("mLabelContainer") as? View)?.visibility = View.GONE
        view.background = style.background
        val state = runCatching { view.field("mTile")?.call("getState") }.getOrNull()
        if (state != null) {
            mainHandler.post {
                Guard.run("IosTiles.restoreTile", Unit) {
                    view.call("handleStateChanged", state)
                    (view.field("mLabelContainer") as? View)?.visibility = View.GONE
                }
            }
        }
    }

    // Touch on the whole shape of a resized tile ---------------------------------------------------------------

    /**
     * The touch of a resized tile, over its whole shape. It answers like a round tile: the tile grows a little with a
     * small bounce, springs back when let go and glows while held. A swipe is not taken by the tile: the panel above it
     * is free to intercept the gesture, so the whole control center moves up or down with the finger (the tile then
     * gets a cancel and settles back). A tap or a hold inside the rounded shape goes to the tile's own click and long
     * click.
     */
    private class ResizedTouch : View.OnTouchListener {
        private var downX = 0f
        private var downY = 0f
        private var downRawX = 0f
        private var downRawY = 0f
        private var downTime = 0L
        private var moved = false

        override fun onTouch(v: View, event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.x
                    downY = event.y
                    downRawX = event.rawX
                    downRawY = event.rawY
                    downTime = SystemClock.uptimeMillis()
                    moved = false
                    IosPress.of(v).down(event.x, event.y)
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    val offsetX = event.rawX - downRawX
                    val offsetY = event.rawY - downRawY
                    if (!moved) {
                        val slop = ViewConfiguration.get(v.context).scaledTouchSlop
                        if (abs(offsetX) > slop || abs(offsetY) > slop) moved = true
                    }
                    IosPress.of(v).move(event.x, event.y)
                    return true
                }
                MotionEvent.ACTION_UP -> {
                    IosPress.of(v).up()
                    if (!moved) {
                        val radius = radii[v] ?: 0f
                        if (insideRounded(v, radius, downX, downY)) {
                            val frame = v.field("mIconFrame") as? View
                            val held = SystemClock.uptimeMillis() - downTime
                            val long = held >= ViewConfiguration.getLongPressTimeout().toLong()
                            if (!long && IosFocus.isFocusTile(v)) {
                                // The Focus tile does not toggle: it turns its mode off, or offers the four modes.
                                IosTiles.focusTap(v)
                            } else if (frame != null) {
                                if (long) frame.performLongClick() else frame.performClick()
                            }
                        }
                    }
                    return true
                }
                MotionEvent.ACTION_CANCEL -> {
                    IosPress.of(v).up()
                    return true
                }
            }
            return false
        }
    }

    private fun insideRounded(view: View, radius: Float, x: Float, y: Float): Boolean {
        val w = view.width.toFloat()
        val h = view.height.toFloat()
        if (x < 0f || y < 0f || x > w || y > h) return false
        val r = radius.coerceIn(0f, min(w, h) / 2f)
        if (r <= 0f) return true
        val cx = when {
            x < r -> r
            x > w - r -> w - r
            else -> x
        }
        val cy = when {
            y < r -> r
            y > h - r -> h - r
            else -> y
        }
        val dx = x - cx
        val dy = y - cy
        return dx * dx + dy * dy <= r * r + 1f
    }

    private fun ensureTouch(view: View) {
        if (touchViews.containsKey(view)) return
        touchViews[view] = true
        touchOrig[view] = runCatching {
            view.field("mListenerInfo")?.field("mOnTouchListener") as? View.OnTouchListener
        }.getOrNull()
        view.setOnTouchListener(ResizedTouch())
    }

    private fun removeTouch(view: View) {
        if (!touchViews.containsKey(view)) return
        touchViews.remove(view)
        val original = touchOrig.remove(view)
        view.setOnTouchListener(original)
    }

    /**
     * After a block was laid out: while the panel opens or closes the motion of [applyMotion] owns its alpha and
     * position; once it is settled the block only keeps its dim, and a block that changed shape grows from where it
     * was.
     */
    private fun settle(view: View, dim: Boolean, x: Int, y: Int, width: Int, height: Int) {
        val base = if (dim) DIM_ALPHA else 1f
        if (panelFraction < SETTLED) {
            // The panel motion owns every transform until it settles: stock animator for its views, syncMotion
            // for the folder and any block the stock animator does not cover.
            movedFrom.remove(view)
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
        growing[view] = SystemClock.uptimeMillis() + RESIZE_MS + 60L
        view.animate().translationX(0f).translationY(0f).scaleX(1f).scaleY(1f).setDuration(RESIZE_MS)
            .setInterpolator(STRETCH).start()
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
        for (view in shapes.keys.toList()) restoreResized(view)
        shapes.clear()
        looks.clear()
        radii.clear()
        stockAnimated.clear()
        touchShield = false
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
        if (panelFraction >= SETTLED && !IosPress.busy(folder)) {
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
        var cols = 2
        var rows = 2
        for (slot in plan.slots) {
            if (slot.item.id == ID_FOLDER) {
                cols = slot.item.cols
                rows = slot.item.rows
            }
        }
        folder.setWide(cols >= 3)
        folder.measure(
            View.MeasureSpec.makeMeasureSpec(cols * plan.pitchX - plan.gapX, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(rows * plan.pitchY - plan.gapY, View.MeasureSpec.EXACTLY)
        )
        folder.invalidate()
    }

    /** A tap on the Focus tile: switches the mode off when one is on, otherwise offers the four modes. */
    fun focusTap(view: View) {
        val on = (view.field("mState") as? Int) == 2
        if (on) {
            IosFocus.turnOff(view.context)
            view.invalidate()
        } else {
            openFocusDialog(view)
        }
    }

    private fun openFocusDialog(tile: View) {
        val body = IosLayout.bodyOf(tile) ?: return
        val root = controlRoot(body) ?: return
        closeDialog()
        val tileLoc = IntArray(2)
        val rootLoc = IntArray(2)
        tile.getLocationInWindow(tileLoc)
        root.getLocationInWindow(rootLoc)
        val anchor = RectF(
            (tileLoc[0] - rootLoc[0]).toFloat(),
            (tileLoc[1] - rootLoc[1]).toFloat(),
            (tileLoc[0] - rootLoc[0] + tile.width).toFloat(),
            (tileLoc[1] - rootLoc[1] + tile.height).toFloat()
        )
        val context = root.context
        val view = IosFocusDialog(context, anchor, IosFocus.selected, { mode -> IosFocus.select(context, mode) }) { removeDialog(it) }
        root.addView(view, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        dialog = view
        fadedContent = WeakReference(body.content)
        fadeContent(body.content, true, true)
    }

    private fun openDialog(header: ViewGroup) {
        val body = IosLayout.bodyOf(header) ?: return
        val folder = folders[body.tiles] ?: return
        val root = controlRoot(body) ?: return
        closeDialog()
        val refs = ArrayList<IosTileRef>()
        for (member in folder.currentMembers()) {
            if (!member.hidden) refs.add(IosTileRef(member.view, member.conn))
        }
        val folderRect = RectF()
        val folderLoc = IntArray(2)
        val rootLoc = IntArray(2)
        // Read the folder's layout box from its parent, not from the folder itself: when the folder card is pressed
        // it is scaled around its centre, and the scaled location and size made the cards start a bit to the left.
        // Pressing one of the small buttons never scales the folder, which is why that path was already right.
        ((folder.parent as? View) ?: folder).getLocationInWindow(folderLoc)
        root.getLocationInWindow(rootLoc)
        val folderLeft = folderLoc[0] + folder.left
        val folderTop = folderLoc[1] + folder.top
        if (folder.width > 0 && folder.height > 0) {
            folderRect.set(
                (folderLeft - rootLoc[0]).toFloat(),
                (folderTop - rootLoc[1]).toFloat(),
                (folderLeft - rootLoc[0] + folder.width).toFloat(),
                (folderTop - rootLoc[1] + folder.height).toFloat()
            )
        }
        // Every card of the dialog grows out of the round button of its own tile in the folder.
        val icons = HashMap<Int, RectF>()
        if (folder.width > 0 && folder.height > 0) {
            for (ref in refs) {
                val button = folder.buttonRect(ref.conn) ?: continue
                icons[ref.conn] = RectF(
                    folderRect.left + button.left,
                    folderRect.top + button.top,
                    folderRect.left + button.right,
                    folderRect.top + button.bottom
                )
            }
        }
        val view = IosFolderDialog(root.context, refs, folderRect, icons, folder, onReveal = { revealContent() }) { removeDialog(it) }
        root.addView(view, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        dialog = view
        // The folder stays where it is: the cards grow out of its buttons and the control center (with the folder)
        // fades away behind them, so there is no jump when the dialog opens or closes.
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
    private fun fadeContent(view: View, hide: Boolean, animate: Boolean, duration: Long = if (hide) FADE_OUT_MS else FADE_IN_MS) {
        view.animate().cancel()
        val target = if (hide) 0f else 1f
        if (hide) revealed = false
        if (animate && view.isAttachedToWindow && view.alpha != target) {
            view.animate().alpha(target).setDuration(duration).setInterpolator(SLIDE).start()
        } else {
            view.alpha = target
        }
    }

    /** The folder dialog is halfway through closing: starts fading the control center back in under it. */
    private fun revealContent() {
        if (revealed) return
        restoreContent(true, REVEAL_MS)
    }

    private fun restoreContent(animate: Boolean, duration: Long = FADE_IN_MS) {
        val view = fadedContent?.get() ?: return
        if (!animate) {
            fadeContent(view, false, false, duration)
            fadedContent = null
            revealed = false
            return
        }
        // Already started from the halfway point of the close: let that fade finish.
        if (revealed) return
        revealed = true
        view.animate().cancel()
        if (view.isAttachedToWindow && view.alpha != 1f) {
            view.animate().alpha(1f).setDuration(duration).setInterpolator(SLIDE).start()
        } else {
            view.alpha = 1f
        }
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
        val col = ((left - origin[0] - plan.inset) / plan.pitchX).roundToInt().coerceIn(0, plan.columns - target.cols)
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
            // Every tile inside the folder gets its own on/off badge on its button.
            val folder = IosTiles.folders[body.tiles]
            if (folder != null && folder.visibility == View.VISIBLE && folder.width > 0) {
                val location = IntArray(2)
                folder.getLocationInWindow(location)
                for (member in folder.currentMembers()) {
                    val button = folder.buttonRect(member.conn) ?: continue
                    var memberId: String? = null
                    for (slot in plan.slots) {
                        if (slot.item.view === member.view) memberId = slot.item.id
                    }
                    val id = memberId ?: continue
                    val rect = RectF(
                        location[0] + button.left,
                        location[1] + button.top,
                        location[0] + button.right,
                        location[1] + button.bottom
                    )
                    result.add(IosTilesEditor.Cell(id, rect, IosTilesStore.isHidden(id), 1, 1, true))
                }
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

        override fun resizable(id: String): Boolean = id != ID_SEEK

        /** The folder and the media card are 2x2 or the whole width; every other tile is up to 2x2. */
        override fun shapes(id: String): List<Pair<Int, Int>> =
            if (id == ID_FOLDER || id == ID_MEDIA) IosTiles.WIDE_SHAPES else IosTiles.TILE_SHAPES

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

        override fun scrollBy(dy: Int) {
            val body = IosLayout.bodyOf(header) ?: return
            var current: View? = body.content
            var depth = 0
            while (current != null && depth < 8) {
                val simple = current.javaClass.simpleName
                if (current is android.widget.ScrollView || simple.contains("ScrollView")) {
                    current.call("scrollBy", 0, dy)
                    return
                }
                current = current.parent as? View
                depth++
            }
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
