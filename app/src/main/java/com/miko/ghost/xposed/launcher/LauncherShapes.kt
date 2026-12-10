package com.miko.ghost.xposed.launcher

import android.content.Context
import android.content.ContextWrapper
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Path
import android.graphics.PathMeasure
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.os.SystemClock
import android.view.Choreographer
import com.miko.ghost.xposed.glass.GlassActivity
import com.miko.ghost.xposed.glass.GlassPerf
import com.miko.ghost.xposed.glass.RepaintGate
import android.view.View
import com.miko.ghost.data.source.PrefKeys
import com.miko.ghost.xposed.glass.ComposeLiquidGlass
import com.miko.ghost.xposed.glass.GlassLight
import com.miko.ghost.xposed.glass.LiquidGlassStyle
import com.miko.ghost.xposed.glass.OutlineRadius
import com.miko.ghost.xposed.hook.Guard
import com.miko.ghost.xposed.hook.HookEnv
import com.miko.ghost.xposed.hook.call
import com.miko.ghost.xposed.hook.field
import com.miko.ghost.xposed.systemui.GlassConfig
import java.util.WeakHashMap
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

// Replacement shapes for the launcher dock pill and the home-screen folder tiles.
//
// A shape is two passes that share one geometry:
//   body : the liquid glass (ComposeLiquidGlass.drawView) clipped to the shape. While no live backdrop frame
//          exists it falls back to a dark translucent body so the shape is never invisible.
//   edge : GlassSheet, drawn over the icons (dispatchDraw): soft shadow, bevel, specular sheen and a glint
//          on the side the light comes from.
// The hooks in LauncherGlass decide where each pass runs and skip the stock drawing.
object LauncherShapes {

    // false = the stock dock pill / folder tile is skipped and the glass shape replaces it.
    // true  = stock drawing is kept underneath (debug aid to compare both).
    @Volatile
    var stock = false

    // 0 = use the radius the launcher itself reports.
    @Volatile
    var dockCornerDp = 0f

    @Volatile
    var dockCornerPercent = 0f

    @Volatile
    var folderCornerDp = 0f

    // Own style surfaces, separate from the notification glass.
    internal const val DOCK_SURFACE = PrefKeys.DOCK
    internal const val FOLDER_SURFACE = PrefKeys.FOLDER
    internal const val FOLDER_FALLBACK_DP = 26f

    // Dock/folder tint is a 0..1 slider; the body alpha is that fraction scaled to a sensible black wash.
    internal const val TINT_SCALE = 0.35f

    // Short side (dp) at which the folder rim reaches its full width. Smaller tiles fade the rim band down so a
    // 1x1 folder does not end up with a border as thick as an expanded one.
    internal const val RIM_REFERENCE_DP = 140f
    internal const val MIN_RIM_SCALE = 0.2f

    internal fun rimScale(minSide: Float, density: Float): Float =
        (minSide / (RIM_REFERENCE_DP * density)).coerceIn(MIN_RIM_SCALE, 1f)

    // The module being off (or live glass disabled) hands the stock dock and folders back.
    // Not GlassConfig.glassAvailable: that also needs ComposeLiquidGlass.isAvailable, which looks up a Compose class
    // and stays false in a launcher that does not ship Compose. drawView itself only needs the backdrop capture and
    // falls back to the dark body while there is none, so the shapes must not wait for it.
    internal val active: Boolean
        get() = GlassConfig.enabled && GlassConfig.liveGlass

    internal fun drawBody(
        view: View,
        canvas: Canvas,
        rect: RectF,
        radius: Float,
        shape: Path?,
        state: ShapeState,
        tag: String,
        surfaceKey: String
    ): Boolean {
        val surface = GlassConfig.surface(surfaceKey)
        val tintFraction = if (surfaceKey == DOCK_SURFACE) GlassConfig.dockTint else GlassConfig.folderTint
        val tint = Color.argb((tintFraction * TINT_SCALE * 255f).roundToInt().coerceIn(0, 255), 0, 0, 0)
        // The rim band is a fixed dp width, which reads as a thick border on a 1x1 tile and looks right on an
        // expanded folder. Folder tiles scale it with their short side instead. `rect` is already the glass box
        // that matches `shape` (see FolderGlassShape.conform), so the shader's rounded box and the clip agree.
        val style = if (surfaceKey == FOLDER_SURFACE) {
            val minSide = min(rect.width(), rect.height())
            surface.style.copy(rimWidth = rimScale(minSide, view.resources.displayMetrics.density))
        } else {
            surface.style
        }
        // Launcher glass sits on the wallpaper and must keep redrawing while the screen is idle. Otherwise its
        // backdrop frame goes stale and the body falls back to the dark shape.
        ComposeLiquidGlass.keepAlive(view, true)
        val started = System.nanoTime()
        val live = Guard.run(tag, false) {
            ComposeLiquidGlass.drawView(
                view,
                canvas,
                rect.left,
                rect.top,
                rect.width(),
                rect.height(),
                // drawView wants 8 values (x and y per corner), Path.addRoundRect throws on fewer.
                FloatArray(8) { radius },
                surface.blurRadiusPx,
                tint,
                style,
                key = tag.hashCode(),
                shape = shape
            )
        }
        GlassPerf.body(System.nanoTime() - started)
        if (!live) state.sheet.drawBody(canvas, rect, radius, shape)
        return live
    }
}

internal class ShapeState {
    val sheet = GlassSheet()

    // Geometry in the coordinates of the canvas the edge pass draws on.
    val rect = RectF()
    val shape = Path()
    var hasShape = false
    var radius = 0f
    var radiusSize = 0f
    var valid = false

    // Tile box as the launcher reported it, before conform() shrinks a 1x1 tile to the app icon size. resolve()
    // compares against it to tell a still tile from one that moved or resized.
    val raw = RectF()

    // Value of LauncherShapes.folderCornerDp the cached geometry was resolved with.
    var cornerDp = Float.NaN

    // Corner radius fitted to the clip path (shape), cached for the path size it was measured at.
    var shapeRadius = 0f
    var shapeRadiusWidth = -1f
    var shapeRadiusHeight = -1f

    // Factor (<= 1) that shrinks a 1x1 folder tile from the launcher's folder preview size to the app icon
    // size. 0 = not measured yet.
    var tileScale = 0f

    // View.getDrawingTime() of the frame in which each pass last ran, so two hooks never paint one frame twice.
    var bodyFrame = Long.MIN_VALUE
    var edgeFrame = Long.MIN_VALUE
}

// ---------------------------------------------------------------------------------------------------------
// Dock
// ---------------------------------------------------------------------------------------------------------

internal object DockGlassShape {

    const val TAG = "LauncherShapes.dock"
    private const val TAG_EDGE = "LauncherShapes.dock.edge"

    private val states = WeakHashMap<View, ShapeState>()
    private val local = RectF()
    private val helperRect = RectF()

    private fun state(hotseat: View): ShapeState = states.getOrPut(hotseat) { ShapeState() }

    fun hotseatOf(overlay: View): View? {
        var parent = overlay.parent
        var depth = 0
        while (parent is View && depth < 4) {
            if (parent.javaClass.name.contains("Hotseat")) return parent
            parent = parent.parent
            depth++
        }
        return null
    }

    fun hasOverlay(hotseat: View): Boolean = hotseat.field("mHotseatBgOverlay") != null

    // Position of the overlay in the hotseat's own coordinates (overlay.left / overlay.top, summed through any
    // wrapper between them).
    fun offsetIn(hotseat: View, view: View, out: FloatArray) {
        var x = 0f
        var y = 0f
        var current: View = view
        var depth = 0
        while (current !== hotseat && depth < 5) {
            x += current.left
            y += current.top
            current = current.parent as? View ?: break
            depth++
        }
        out[0] = x
        out[1] = y
    }

    fun radius(view: View, rect: RectF, stockRadius: Float?): Float {
        val half = min(rect.width(), rect.height()) * 0.5f
        val squareness = LauncherShapes.dockCornerPercent
        // The slider's full range maps to 42% squareness: 100% on the slider is only 42% of the
        // original maximum, so the dock never becomes fully square.
        val value = when {
            squareness > 0f -> half * (1f - ((squareness / 100f) * 0.42f).coerceIn(0f, 0.42f))
            stockRadius != null && stockRadius > 0f -> stockRadius
            else -> half
        }
        return value.coerceIn(0f, half)
    }

    // DOCK_GEOMETRY: the pill as the launcher draws it, in hotseat coordinates. Written by whichever body hook
    // runs and read by the edge pass.
    fun record(hotseat: View, left: Float, top: Float, right: Float, bottom: Float, radius: Float) {
        val state = state(hotseat)
        state.rect.set(left, top, right, bottom)
        state.radius = radius
        state.valid = !state.rect.isEmpty
    }

    // `view` is whatever owns the canvas (the hotseat, or the overlay), `rect` is in that canvas' coordinates.
    fun body(view: View, hotseat: View, canvas: Canvas, rect: RectF, radius: Float) {
        val state = state(hotseat)
        LauncherShapes.drawBody(view, canvas, rect, radius, null, state, TAG, LauncherShapes.DOCK_SURFACE)
        state.bodyFrame = hotseat.drawingTime
    }

    fun bodyOnOverlay(overlay: View, hotseat: View, canvas: Canvas, stockRadius: Float?) {
        val width = overlay.width.toFloat()
        val height = overlay.height.toFloat()
        local.set(0f, 0f, width, height)
        val radius = radius(overlay, local, stockRadius)
        val at = FloatArray(2)
        offsetIn(hotseat, overlay, at)
        record(hotseat, at[0], at[1], at[0] + width, at[1] + height, radius)
        body(overlay, hotseat, canvas, local, radius)
    }

    fun edgeOnOverlay(overlay: View, hotseat: View, canvas: Canvas, stockRadius: Float?) {
        val width = overlay.width.toFloat()
        val height = overlay.height.toFloat()
        if (width < 8f || height < 8f) return
        local.set(0f, 0f, width, height)
        val radius = radius(overlay, local, stockRadius)
        val surface = GlassConfig.surface(LauncherShapes.DOCK_SURFACE)
        val st = state(hotseat)
        st.edgeFrame = hotseat.drawingTime
        Guard.run(TAG_EDGE, Unit) {
            st.sheet.drawEdge(overlay, canvas, local, radius, null, surface.style)
        }
    }

    fun bodyOnHelper(hotseat: View, canvas: Canvas, rect: RectF, stockRadius: Float?) {
        val radius = radius(hotseat, rect, stockRadius)
        record(hotseat, rect.left, rect.top, rect.right, rect.bottom, radius)
        body(hotseat, hotseat, canvas, rect, radius)
    }

    // True when a body pass already ran in the frame the hotseat is drawing now.
    fun bodyDrawnThisFrame(hotseat: View): Boolean = states[hotseat]?.bodyFrame == hotseat.drawingTime

    // TrHotseat.onDraw, after the stock draw: only for builds where neither the helper nor the overlay painted
    // the pill. The serial check keeps it from drawing twice, and it does nothing when an overlay exists.
    fun fallbackBody(hotseat: View, canvas: Canvas) {
        val state = state(hotseat)
        if (state.bodyFrame == hotseat.drawingTime) return
        val helper = hotseat.field("mHotseatBackgroundHelper")
        val supported = hotseat.field("mIsSuportBackground") as? Boolean
        val rect = (helper?.field("rectF") as? RectF)?.takeUnless { it.isEmpty }
        var drew = false
        when {
            rect != null && supported != false -> {
                helperRect.set(rect)
                // Erase the stock (round) background the view already painted so it cannot show through
                // the less-rounded glass corners at rest.
                val clear = Paint().apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.CLEAR) }
                canvas.drawRect(helperRect, clear)
                // Reuse the radius recorded by the overlay/moving path when the corner slider is at 0, so the
                // pill does not snap back to the stock capsule while it is at rest.
                val cachedRadius = state.radius.takeIf { it > 0f }
                val stockRadius = cachedRadius ?: (helper?.call("getThirdRadius") as? Number)?.toFloat()
                bodyOnHelper(hotseat, canvas, helperRect, stockRadius)
                drew = true
            }

            helper == null && supported == true -> {
                helperRect.set(0f, 0f, hotseat.width.toFloat(), hotseat.height.toFloat())
                val clear = Paint().apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.CLEAR) }
                canvas.drawRect(helperRect, clear)
                val cachedRadius = state.radius.takeIf { it > 0f }
                bodyOnHelper(hotseat, canvas, helperRect, cachedRadius)
                drew = true
            }

            // Not an error on builds where the overlay paints the pill (it is a child, so it has not drawn yet at
            // this point of the frame). If the dock still shows the stock shape at rest, this line says which path
            // the build offers.
            else -> LauncherGlass.note(
                "dock: onDraw fallback idle (helper=${helper != null} supported=$supported " +
                    "rect=${rect != null} overlay=${DockGlassShape.hasOverlay(hotseat)})"
            )
        }
        // The stock (round) blur on the hotseat would otherwise stay visible behind / over the glass at rest.
        if (drew) LauncherGlass.disableStockBlur(hotseat)
    }

    fun edge(hotseat: View, canvas: Canvas) {
        val state = states[hotseat]?.takeIf { it.valid } ?: return
        if (state.edgeFrame == hotseat.drawingTime) return
        state.edgeFrame = hotseat.drawingTime
        val surface = GlassConfig.surface(LauncherShapes.DOCK_SURFACE)
        Guard.run(TAG_EDGE, Unit) {
            state.sheet.drawEdge(hotseat, canvas, state.rect, state.radius, null, surface.style)
        }
    }
}

// ---------------------------------------------------------------------------------------------------------
// Folder tile
// ---------------------------------------------------------------------------------------------------------

internal object FolderGlassShape {

    const val TAG = "LauncherShapes.folder"
    private const val TAG_EDGE = "LauncherShapes.folder.edge"

    private val states = WeakHashMap<View, ShapeState>()
    private val bounds = Rect()
    private val box = RectF()
    private val next = RectF()

    // At-rest repaint. A tile that is not animating is not redrawn by the launcher, so the module glass stayed on
    // screen only while something else moved (recents opening or closing, a page scroll) and the stock XOS blur was
    // back once the home screen settled. Icon tiles had the same problem and solved it with their own frame loop;
    // folder tiles do the same: invalidate each tracked tile and reassert the stock blur switch-off every frame.
    private val tiles = WeakHashMap<View, Boolean>()
    private val gates = WeakHashMap<View, RepaintGate>()
    private var frameCallback: Choreographer.FrameCallback? = null
    private val measure = PathMeasure()
    private val fitMatrix = Matrix()
    private val point = FloatArray(2)

    private const val RADIUS_SAMPLES = 96

    // Used only when the launcher's icon size cannot be read: icon size / folder preview size on XOS (60dp
    // icon, 68dp folder preview).
    private const val FALLBACK_TILE_SCALE = 0.88f
    private const val MIN_TILE_SCALE = 0.5f

    // |x| + |y| reach of a circular corner arc at 45 degrees: half-width + half-height - r * (2 - sqrt(2)).
    private const val CORNER_REACH = 2f - 1.4142135f

    private fun Any?.number(name: String): Float? = (field(name) as? Number)?.toFloat()

    // Reads the tile the preview background actually paints. The hook runs before FolderIcon translates the
    // canvas to the preview offset, so these are coordinates in the view's own canvas.
    fun resolve(view: View): ShapeState? {
        val width = view.width
        val height = view.height
        if (width < 4 || height < 4) return null
        val state = states.getOrPut(view) { ShapeState() }
        track(view)
        val background = view.field("mBackground")
        val rect = state.rect

        val offsetX = background.number("mPreviewOffsetX")
        val offsetY = background.number("mPreviewOffsetY")
        val previewWidth = background.number("mPreviewWidth")
        val previewHeight = background.number("mPreviewHeight")
        val baseX = background.number("basePreviewOffsetX")
        val baseY = background.number("basePreviewOffsetY")

        if (offsetX != null && offsetY != null && previewWidth != null && previewHeight != null &&
            previewWidth >= 4f && previewHeight >= 4f
        ) {
            next.set(offsetX, offsetY, offsetX + previewWidth, offsetY + previewHeight)
        } else {
            bounds.setEmpty()
            if (background != null) background.call("getBounds", bounds)
            val size = background.number("previewSize")
            when {
                bounds.width() >= 4 && bounds.height() >= 4 -> next.set(bounds)
                baseX != null && baseY != null && size != null && size >= 4f ->
                    next.set(baseX, baseY, baseX + size, baseY + size)

                else -> next.set(0f, 0f, width.toFloat(), height.toFloat())
            }
        }
        if (next.width() < 4f || next.height() < 4f) return null

        val density = view.resources.displayMetrics.density
        val half = min(next.width(), next.height()) * 0.5f
        val cornerDp = LauncherShapes.folderCornerDp
        // Still tile: nothing since the last resolve moved or resized it, so the clip path, its fitted radius and the
        // conforming matrix would come out exactly the same. Rebuilding them costs a Path copy, a matrix transform
        // and (whenever the box changes) 96 PathMeasure samples, per folder icon and frame. Doing that on every
        // frame of a page scroll or of a folder open animation is what made the home screen stutter.
        if (state.valid && state.cornerDp == cornerDp && state.radiusSize == half &&
            state.raw.left == next.left && state.raw.top == next.top &&
            state.raw.right == next.right && state.raw.bottom == next.bottom
        ) {
            return state
        }
        state.raw.set(next)
        rect.set(next)
        state.cornerDp = cornerDp
        state.radius = stockRadius(background, half, density)
        state.radiusSize = half

        state.hasShape = false
        val clip = background.call("getClipPath") as? Path
        if (clip != null && !clip.isEmpty) state.hasShape = fitShape(state, clip, baseX, baseY)
        if (state.hasShape) conform(state, view, background)
        state.valid = true
        return state
    }

    // The shader measures refraction and the rim band against a rounded box, while the clip path only decides
    // which pixels get painted. When the two disagree the pixels between them are treated as "outside the
    // glass" by the shader and get a full-strength rim highlight, which reads as a thick border around a 1x1
    // tile. So the path is scaled to fill the glass box exactly: box, clip and the fitted corner radius agree.
    //
    // A 1x1 folder is also drawn at the launcher's folder preview size, which is larger than an app icon and
    // taller than the row its 2x1 / 2x2 neighbours sit in. The box is shrunk around its own centre to the app
    // icon size so the tile lines up with the icons and the other folders.
    private fun conform(state: ShapeState, view: View, background: Any?) {
        val shape = state.shape
        val rect = state.rect
        if (state.tileScale <= 0f) {
            state.tileScale = tileScale(view, background, min(rect.width(), rect.height()))
        }
        val scale = state.tileScale
        if (scale < 0.999f) {
            val halfWidth = rect.width() * scale / 2f
            val halfHeight = rect.height() * scale / 2f
            val centerX = rect.centerX()
            val centerY = rect.centerY()
            rect.set(centerX - halfWidth, centerY - halfHeight, centerX + halfWidth, centerY + halfHeight)
        }
        val width = rect.width()
        val height = rect.height()
        shape.computeBounds(box, true)
        if (box.width() < 4f || box.height() < 4f || width < 4f || height < 4f) {
            state.hasShape = false
            return
        }
        fitMatrix.setTranslate(-box.left, -box.top)
        fitMatrix.postScale(width / box.width(), height / box.height())
        shape.transform(fitMatrix)
        if (abs(state.shapeRadiusWidth - width) > 0.5f || abs(state.shapeRadiusHeight - height) > 0.5f) {
            box.set(0f, 0f, width, height)
            state.shapeRadius = fitRadius(shape, box)
            state.shapeRadiusWidth = width
            state.shapeRadiusHeight = height
        }
    }

    // icon size / current preview size, from DeviceProfile.iconSizePx when the launcher exposes it.
    private fun tileScale(view: View, background: Any?, minSide: Float): Float {
        val declared = background.number("previewSize")?.takeIf { it >= 16f }
        val base = declared?.takeIf { it >= minSide * 0.8f && it <= minSide * 1.25f } ?: minSide
        val icon = (deviceProfile(view).field("iconSizePx") as? Number)?.toFloat()?.takeIf { it >= 16f }
        val scale = (if (icon != null) icon / base else FALLBACK_TILE_SCALE).coerceIn(MIN_TILE_SCALE, 1f)
        HookEnv.log("LauncherShapes folder tile scale=$scale icon=$icon base=$base rect=$minSide")
        return scale
    }

    private fun deviceProfile(view: View): Any? {
        var context: Context? = view.context
        var depth = 0
        while (context != null && depth < 6) {
            (context.call("getDeviceProfile") ?: context.field("mDeviceProfile"))?.let { return it }
            context = (context as? ContextWrapper)?.baseContext
            depth++
        }
        return null
    }

    // Corner radius of the rounded box that best matches the path: the farthest |x| + |y| of the outline sits on
    // the 45 degree point of the corner arc, which gives the radius in closed form.
    private fun fitRadius(path: Path, area: RectF): Float {
        val halfWidth = area.width() / 2f
        val halfHeight = area.height() / 2f
        val limit = min(halfWidth, halfHeight)
        measure.setPath(path, true)
        val length = measure.length
        if (length <= 0f) return limit
        val centerX = area.centerX()
        val centerY = area.centerY()
        var reach = 0f
        for (i in 0 until RADIUS_SAMPLES) {
            if (!measure.getPosTan(length * i / RADIUS_SAMPLES, point, null)) continue
            reach = max(reach, abs(point[0] - centerX) + abs(point[1] - centerY))
        }
        if (reach <= 0f) return limit
        return ((halfWidth + halfHeight - reach) / CORNER_REACH).coerceIn(0f, limit)
    }

    // Corner radius of the stock tile: the drawable's outline when it has one, then the IconShape radius field
    // (obfuscated as `i`), then the density default. The field is validated against the tile size because an
    // obfuscated int field can just as well be a colour.
    private fun stockRadius(background: Any?, half: Float, density: Float): Float {
        val configured = LauncherShapes.folderCornerDp * density
        if (configured > 0f) return min(configured, half)
        val drawable = background.call("getBackground") as? Drawable
        OutlineRadius.of(drawable)?.takeIf { it > 0.5f && it <= half }?.let { return it }
        drawable.number("i")?.takeIf { it > 0.5f && it <= half }?.let { return it }
        return min(LauncherShapes.FOLDER_FALLBACK_DP * density, half)
    }

    // PreviewBackground.getClipPath() is the IconShape outline. Depending on the build it is expressed at the
    // base preview offset, at the live (dragged) offset, or from the origin, so the translation that centres it
    // on the tile is picked from those candidates. Anything that does not fit the tile falls back to the
    // rounded rect instead of clipping the glass to a wrong place.
    private fun fitShape(state: ShapeState, clip: Path, baseX: Float?, baseY: Float?): Boolean {
        val rect = state.rect
        val width = rect.width()
        val height = rect.height()
        clip.computeBounds(box, true)
        if (box.isEmpty) return false
        if (box.width() < width * 0.6f || box.width() > width * 1.4f) return false
        if (box.height() < height * 0.6f || box.height() > height * 1.4f) return false

        val centerX = box.centerX()
        val centerY = box.centerY()
        var bestDx = 0f
        var bestDy = 0f
        var best = hypot(centerX - width / 2f, centerY - height / 2f)

        fun consider(dx: Float, dy: Float) {
            val distance = hypot(centerX + dx - width / 2f, centerY + dy - height / 2f)
            if (distance < best) {
                best = distance
                bestDx = dx
                bestDy = dy
            }
        }
        // Base-offset path: moved by (offset - base) to follow the tile, then made tile-local: net -base.
        if (baseX != null && baseY != null) consider(-baseX, -baseY)
        // Live-offset path: tile-local by removing the tile's own origin.
        consider(-rect.left, -rect.top)

        if (best > min(width, height) * 0.2f) return false
        state.shape.set(clip)
        state.shape.offset(bestDx, bestDy)
        return true
    }

    private fun track(view: View) {
        if (tiles.put(view, true) == null) startFrameLoop()
    }

    private fun startFrameLoop() {
        if (frameCallback != null) return
        val callback = object : Choreographer.FrameCallback {
            override fun doFrame(frameTimeNanos: Long) {
                if (!LauncherShapes.active || !GlassConfig.launcherFolder) {
                    stopFrameLoop()
                    return
                }
                var live = false
                var count = 0
                val now = SystemClock.uptimeMillis()
                tiles.keys.toList().forEach { tile ->
                    if (!tile.isAttachedToWindow || !tile.isShown) return@forEach
                    live = true
                    count++
                    LauncherGlass.disableStockBlur(tile)
                    // Only a tile that moved, resized or changed transform since its last repaint, or one that is
                    // due for the heartbeat (see RepaintGate); the others would draw the same glass again.
                    val due = gates.getOrPut(tile) { RepaintGate() }.due(tile, now)
                    GlassPerf.repaint(due)
                    if (due) tile.invalidate()
                }
                GlassPerf.folders = count
                GlassPerf.frame(frameTimeNanos)
                if (!live) {
                    stopFrameLoop()
                    return
                }
                // Every vsync while the launcher is used, a slow tick while it is at rest (see GlassActivity).
                if (GlassActivity.isActive()) {
                    Choreographer.getInstance().postFrameCallback(this)
                } else {
                    Choreographer.getInstance().postFrameCallbackDelayed(this, GlassActivity.REST_INTERVAL_MS)
                }
            }
        }
        frameCallback = callback
        GlassActivity.addWakeListener(wakeFrameLoop)
        Choreographer.getInstance().postFrameCallback(callback)
    }

    private val wakeFrameLoop = Runnable {
        frameCallback?.let {
            Choreographer.getInstance().removeFrameCallback(it)
            Choreographer.getInstance().postFrameCallback(it)
        }
    }

    private fun stopFrameLoop() {
        frameCallback?.let { Choreographer.getInstance().removeFrameCallback(it) }
        frameCallback = null
        GlassActivity.removeWakeListener(wakeFrameLoop)
        // The tile only registers again when it draws, which is exactly when the loop has to run again (the folder
        // glass was switched off and back on, or the tile is reused by another page).
        tiles.clear()
    }

    // True once this tile has resolved its geometry. The stock preview background is skipped from that point on, so
    // a tile whose offsets cannot be read keeps its stock background instead of going empty.
    fun prepared(view: View): Boolean = states[view]?.valid == true

    fun body(view: View, canvas: Canvas): Boolean {
        val state = resolve(view) ?: return false
        if (state.bodyFrame != view.drawingTime) {
            LauncherShapes.drawBody(
                view,
                canvas,
                state.rect,
                if (state.hasShape) state.shapeRadius else state.radius,
                if (state.hasShape) state.shape else null,
                state,
                TAG,
                LauncherShapes.FOLDER_SURFACE
            )
            state.bodyFrame = view.drawingTime
        }
        return true
    }

    fun edge(view: View, canvas: Canvas) {
        if (!view.javaClass.name.contains("FolderIcon")) return
        val state = states[view]?.takeIf { it.valid } ?: return
        if (state.edgeFrame == view.drawingTime) return
        state.edgeFrame = view.drawingTime
        // The body pass (drawBackground) already resolved this tile for the frame being drawn, so reuse that
        // geometry instead of copying and transforming the clip path a second time. Only a tile that did not draw a
        // body this frame has to be resolved here.
        val fresh = if (state.bodyFrame == view.drawingTime) state else (resolve(view) ?: return)
        val surface = GlassConfig.surface(LauncherShapes.FOLDER_SURFACE)
        Guard.run(TAG_EDGE, Unit) {
            fresh.sheet.drawEdge(
                view,
                canvas,
                fresh.rect,
                fresh.radius,
                if (fresh.hasShape) fresh.shape else null,
                surface.style,
                thin = true
            )
        }
    }
}

// ---------------------------------------------------------------------------------------------------------
// GlassSheet: everything that is not the backdrop itself
// ---------------------------------------------------------------------------------------------------------

internal class GlassSheet {

    private val outline = Path()
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
    }
    // Separate paint for the rim: the shadow loop below rewrites `line` every pass.
    private val rim = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }
    private val light = FloatArray(2)

    // Rim geometry: the outline cut into open arcs with a break at the top-right and bottom-left corner.
    private val measure = PathMeasure()
    private val point = FloatArray(2)
    private val rimSegs = Array(3) { Path() }
    private var rimSegCount = 0
    private var sampleX = FloatArray(0)
    private var sampleY = FloatArray(0)
    private var builtSegWidth = -1f
    private var builtSegHeight = -1f
    private var builtSegRadius = -1f
    private var builtSegShaped = false

    // One cached vertical shade per shadow layer (ambient, contact).
    private val shadowShades = arrayOfNulls<Shader>(2)
    private val shadowShadeHeight = FloatArray(2) { -1f }
    private val shadowShadeSpread = FloatArray(2) { -1f }
    private val shadowShadeDy = FloatArray(2) { -1f }

    private var bodyShade: Shader? = null
    private var bodyHeight = -1f

    private var sheen: Shader? = null
    private var glint: Shader? = null
    private var rimLine: Shader? = null
    private var rimGlow: Shader? = null
    private var depth: Shader? = null
    private var builtWidth = -1f
    private var builtHeight = -1f
    private var builtLightX = Float.NaN
    private var builtLightY = Float.NaN
    private var builtDensity = -1f
    private var builtAlpha = -1f
    private var builtRim = -1f
    private var builtReflection = -1f
    private var builtShadow = -1f

    private fun buildOutline(width: Float, height: Float, radius: Float, shape: Path?) {
        outline.rewind()
        if (shape != null) {
            outline.addPath(shape)
        } else {
            val r = radius.coerceIn(0f, min(width, height) / 2f)
            outline.addRoundRect(0f, 0f, width, height, r, r, Path.Direction.CW)
        }
    }

    // Body used while there is no live backdrop frame: dark translucent base plus a faint top-down sheen.
    fun drawBody(canvas: Canvas, rect: RectF, radius: Float, shape: Path?, alpha: Float = 1f) {
        val width = rect.width()
        val height = rect.height()
        if (width < 4f || height < 4f) return
        buildOutline(width, height, radius, shape)
        if (bodyShade == null || bodyHeight != height) {
            bodyShade = LinearGradient(
                0f,
                0f,
                0f,
                height,
                intArrayOf(white(BODY_SHEEN), white(0f), black(BODY_FOOT)),
                floatArrayOf(0f, 0.55f, 1f),
                Shader.TileMode.CLAMP
            )
            bodyHeight = height
        }
        val count = canvas.save()
        try {
            canvas.translate(rect.left, rect.top)
            fill.shader = null
            fill.color = Color.argb((BODY_ALPHA * alpha).toInt().coerceIn(0, 255), 22, 24, 30)
            canvas.drawPath(outline, fill)
            fill.shader = bodyShade
            fill.alpha = (alpha * 255f).toInt().coerceIn(0, 255)
            canvas.drawPath(outline, fill)
            fill.shader = null
        } finally {
            canvas.restoreToCount(count)
        }
    }

    // Edge pass, meant to run over the icons: two-layer shadow outside the shape, then inside it the sheen, the
    // glint, the rim (crisp line + inner glow) and the far-side depth. The light direction comes from the view's
    // own transform (GlassLight), the same vector the liquid glass shader uses, so the highlights agree.
    fun drawEdge(
        view: View,
        canvas: Canvas,
        rect: RectF,
        radius: Float,
        shape: Path?,
        style: LiquidGlassStyle,
        alpha: Float = 1f,
        thin: Boolean = false
    ) {
        val width = rect.width()
        val height = rect.height()
        if (width < 8f || height < 8f || alpha <= 0f) return
        val density = view.resources.displayMetrics.density
        GlassLight.forView(view, light)
        buildOutline(width, height, radius, shape)
        ensureShaders(width, height, density, style, alpha)

        // Folder tiles get the same rim and shadow as the rest, just with the shadow capped to the short side so
        // it stays inside the little space the launcher gives a tile.
        val minSide = min(width, height)

        val count = canvas.save()
        try {
            canvas.translate(rect.left, rect.top)
            drawShadow(canvas, density, style, alpha, height, if (thin) minSide * THIN_SHADOW_FRACTION else null)
            canvas.clipPath(outline)
            if (style.reflection > 0f) {
                fill.shader = sheen
                fill.alpha = 255
                canvas.drawRect(0f, 0f, width, height, fill)
                fill.shader = glint
                canvas.drawRect(0f, 0f, width, height, fill)
                fill.shader = null
            }
            if (style.rim > 0f) drawRim(canvas, density, width, height, radius, shape != null)
            if (!thin) {
                line.alpha = 255
                line.shader = depth
                line.strokeWidth = 2f * DEPTH_DP * density
                canvas.drawPath(outline, line)
                line.shader = null
            }
        } finally {
            canvas.restoreToCount(count)
        }
    }

    // iOS-style rim: one crisp light line on the outline plus a narrow inner glow that falls off fast. Both are
    // stroked centred on the path and clipped to the shape, so only the inner half is visible and the line never
    // spills outside the tile. The gradient runs along the light vector, so the lit corner is the brightest point
    // and the opposite corner keeps a faint bounce light instead of going fully dark.
    //
    // The outline is not one closed ring: it is cut into open arcs with a small break at the top-right and
    // bottom-left corner, so the rim reads as two separate highlights instead of a connected border.
    private fun drawRim(canvas: Canvas, density: Float, width: Float, height: Float, radius: Float, shaped: Boolean) {
        buildRimSegments(width, height, radius, shaped)
        val split = rimSegCount > 0
        rim.shader = rimGlow
        rim.strokeWidth = 2f * RIM_GLOW_DP * density
        if (split) for (i in 0 until rimSegCount) canvas.drawPath(rimSegs[i], rim) else canvas.drawPath(outline, rim)
        rim.shader = rimLine
        rim.strokeWidth = 2f * RIM_DP * density
        if (split) for (i in 0 until rimSegCount) canvas.drawPath(rimSegs[i], rim) else canvas.drawPath(outline, rim)
        rim.shader = null
    }

    // Cuts the outline where it passes the top-right and bottom-left corner. Those two points are found on the
    // sampled outline itself (the sample that reaches furthest along each diagonal), so this needs no corner
    // radius and works for the folder clip path as well as for a rounded rect. The result is cached per geometry.
    private fun buildRimSegments(width: Float, height: Float, radius: Float, shaped: Boolean) {
        if (builtSegWidth == width && builtSegHeight == height && builtSegRadius == radius && builtSegShaped == shaped) return
        builtSegWidth = width
        builtSegHeight = height
        builtSegRadius = radius
        builtSegShaped = shaped
        rimSegCount = 0
        rimSegs.forEach { it.rewind() }
        val reach = min(width, height) * RIM_GAP_FRACTION
        if (reach < 1f) return
        measure.setPath(outline, true)
        val length = measure.length
        if (length < 16f) return
        val count = (length / RIM_SAMPLE_STEP).toInt().coerceIn(RIM_MIN_SAMPLES, RIM_MAX_SAMPLES)
        if (sampleX.size < count) {
            sampleX = FloatArray(count)
            sampleY = FloatArray(count)
        }
        var minX = Float.MAX_VALUE
        var minY = Float.MAX_VALUE
        var maxX = -Float.MAX_VALUE
        var maxY = -Float.MAX_VALUE
        for (i in 0 until count) {
            if (!measure.getPosTan(length * i / count, point, null)) return
            sampleX[i] = point[0]
            sampleY[i] = point[1]
            minX = min(minX, point[0])
            maxX = max(maxX, point[0])
            minY = min(minY, point[1])
            maxY = max(maxY, point[1])
        }
        val centerX = (minX + maxX) / 2f
        val centerY = (minY + maxY) / 2f
        var topRight = -1
        var bottomLeft = -1
        var bestTopRight = -Float.MAX_VALUE
        var bestBottomLeft = -Float.MAX_VALUE
        for (i in 0 until count) {
            val x = sampleX[i]
            val y = sampleY[i]
            if (x > centerX && y < centerY && x - y > bestTopRight) {
                bestTopRight = x - y
                topRight = i
            }
            if (x < centerX && y > centerY && y - x > bestBottomLeft) {
                bestBottomLeft = y - x
                bottomLeft = i
            }
        }
        if (topRight < 0 || bottomLeft < 0) return
        val reachSq = reach * reach

        fun inGap(i: Int): Boolean {
            val dx = sampleX[i] - sampleX[topRight]
            val dy = sampleY[i] - sampleY[topRight]
            if (dx * dx + dy * dy <= reachSq) return true
            val ex = sampleX[i] - sampleX[bottomLeft]
            val ey = sampleY[i] - sampleY[bottomLeft]
            return ex * ex + ey * ey <= reachSq
        }

        var start = -1
        for (i in 0 until count) {
            if (!inGap(i)) {
                start = i
                break
            }
        }
        if (start < 0) return
        var target = 0
        var drawing = false
        for (k in 0..count) {
            val i = (start + k) % count
            if (inGap(i)) {
                drawing = false
                continue
            }
            if (drawing) {
                rimSegs[target].lineTo(sampleX[i], sampleY[i])
            } else {
                if (target >= rimSegs.size) break
                rimSegs[target].moveTo(sampleX[i], sampleY[i])
                rimSegCount = target + 1
                drawing = true
            }
            if (inGap((start + k + 1) % count)) {
                drawing = false
                target++
            }
        }
    }

    // Shadow in two layers, like iOS material: a wide ambient shadow that lifts the shape off the page and a
    // tight contact shadow that keeps the edge from looking detached. Each layer is clipped out of the shape and
    // stacked from thin to thick strokes; the alphas are chosen so the stack adds up to the wanted peak right at
    // the edge and decays smoothly outward. The strokes fade out toward the top of the shape, so the shadow
    // sits under the bottom edge only and never shows as a dark ring around the sides.
    private fun drawShadow(
        canvas: Canvas,
        density: Float,
        style: LiquidGlassStyle,
        alpha: Float,
        height: Float,
        maxSpread: Float? = null
    ) {
        if (style.shadow <= 0f) return
        val cap = maxSpread ?: Float.MAX_VALUE
        val count = canvas.save()
        canvas.clipOutPath(outline)
        drawShadowLayer(
            canvas, 0, height, min(SHADOW_AMBIENT_DP * density, cap), SHADOW_AMBIENT_DY_DP * density,
            SHADOW_AMBIENT_ALPHA * style.shadow * alpha
        )
        drawShadowLayer(
            canvas, 1, height, min(SHADOW_CONTACT_DP * density, cap), SHADOW_CONTACT_DY_DP * density,
            SHADOW_CONTACT_ALPHA * style.shadow * alpha
        )
        canvas.restoreToCount(count)
    }

    private fun drawShadowLayer(canvas: Canvas, slot: Int, height: Float, spread: Float, dy: Float, peak: Float) {
        val strength = peak.coerceIn(0f, 1f)
        if (strength <= 0f || spread <= 0f) return
        val count = canvas.save()
        canvas.translate(0f, dy)
        line.shader = shadowShade(slot, height, spread, dy)
        // One stroke of every step must not add up past `peak` at the edge. Paint alpha scales the shader too.
        val stepAlpha = 1f - (1f - strength).pow(1f / SHADOW_STEPS)
        line.alpha = (stepAlpha * 255f).toInt().coerceIn(1, 255)
        for (step in SHADOW_STEPS downTo 1) {
            line.strokeWidth = 2f * spread * step / SHADOW_STEPS
            canvas.drawPath(outline, line)
        }
        line.shader = null
        canvas.restoreToCount(count)
    }

    // Vertical shade that holds the shadow below the shape: transparent down to most of the height, strongest
    // just under the bottom edge. The canvas is already moved down by dy, so the shape spans dy..height+dy.
    private fun shadowShade(slot: Int, height: Float, spread: Float, dy: Float): Shader {
        val cached = shadowShades[slot]
        if (cached != null && shadowShadeHeight[slot] == height && shadowShadeSpread[slot] == spread &&
            shadowShadeDy[slot] == dy
        ) {
            return cached
        }
        val gradient = LinearGradient(
            0f,
            height * SHADOW_FADE_TOP + dy,
            0f,
            height + dy + spread,
            intArrayOf(black(0f), black(SHADOW_FADE_EDGE), black(1f)),
            floatArrayOf(0f, 0.55f, 1f),
            Shader.TileMode.CLAMP
        )
        shadowShades[slot] = gradient
        shadowShadeHeight[slot] = height
        shadowShadeSpread[slot] = spread
        shadowShadeDy[slot] = dy
        return gradient
    }

    private fun ensureShaders(width: Float, height: Float, density: Float, style: LiquidGlassStyle, alpha: Float) {
        val lx = light[0]
        val ly = light[1]
        if (sheen != null && rimLine != null && builtWidth == width && builtHeight == height && builtLightX == lx && builtLightY == ly &&
            builtDensity == density && builtAlpha == alpha && builtRim == style.rim &&
            builtReflection == style.reflection && builtShadow == style.shadow
        ) {
            return
        }
        builtWidth = width
        builtHeight = height
        builtLightX = lx
        builtLightY = ly
        builtDensity = density
        builtAlpha = alpha
        builtRim = style.rim
        builtReflection = style.reflection
        builtShadow = style.shadow

        val centerX = width / 2f
        val centerY = height / 2f
        // The light vector points at the light; the lit side is the one facing it.
        val half = (abs(lx) * width + abs(ly) * height) / 2f
        val litX = centerX + lx * half
        val litY = centerY + ly * half
        val farX = centerX - lx * half
        val farY = centerY - ly * half

        sheen = LinearGradient(
            0f,
            0f,
            0f,
            min(height * SHEEN_SPAN, SHEEN_MAX_DP * density),
            white(SHEEN_ALPHA * alpha * style.reflection),
            white(0f),
            Shader.TileMode.CLAMP
        )
        glint = RadialGradient(
            centerX + lx * (width / 2f) * GLINT_REACH,
            centerY + ly * (height / 2f) * GLINT_REACH,
            (min(width, height) * GLINT_RADIUS).coerceAtLeast(1f),
            intArrayOf(white(GLINT_ALPHA * alpha * style.reflection), white(0f)),
            null,
            Shader.TileMode.CLAMP
        )
        rimLine = LinearGradient(
            litX,
            litY,
            farX,
            farY,
            intArrayOf(
                white(RIM_LIT * alpha * style.rim),
                white(RIM_MID * alpha * style.rim),
                white(RIM_FAR * alpha * style.rim)
            ),
            floatArrayOf(0f, 0.5f, 1f),
            Shader.TileMode.CLAMP
        )
        rimGlow = LinearGradient(
            litX,
            litY,
            farX,
            farY,
            intArrayOf(
                white(RIM_LIT * RIM_GLOW_SCALE * alpha * style.rim),
                white(RIM_MID * RIM_GLOW_SCALE * alpha * style.rim),
                white(RIM_FAR * RIM_GLOW_SCALE * alpha * style.rim)
            ),
            floatArrayOf(0f, 0.5f, 1f),
            Shader.TileMode.CLAMP
        )
        depth = LinearGradient(
            litX,
            litY,
            farX,
            farY,
            intArrayOf(black(0f), black(0f), black(DEPTH_ALPHA * alpha * style.shadow)),
            floatArrayOf(0f, 0.55f, 1f),
            Shader.TileMode.CLAMP
        )
    }

    private fun white(alpha: Float): Int = Color.argb((alpha.coerceIn(0f, 1f) * 255f).toInt(), 255, 255, 255)

    private fun black(alpha: Float): Int = Color.argb((alpha.coerceIn(0f, 1f) * 255f).toInt(), 0, 0, 0)

    private companion object {
        const val BODY_ALPHA = 112
        const val BODY_SHEEN = 0.10f
        const val BODY_FOOT = 0.18f

        // Ambient layer: wide, low, mostly downward. Contact layer: narrow, tight to the edge.
        const val SHADOW_AMBIENT_DP = 11f
        const val SHADOW_AMBIENT_DY_DP = 2.5f
        const val SHADOW_AMBIENT_ALPHA = 0.16f
        const val SHADOW_CONTACT_DP = 2f
        const val SHADOW_CONTACT_DY_DP = 0.5f
        const val SHADOW_CONTACT_ALPHA = 0.12f
        const val SHADOW_STEPS = 8

        // The shadow starts at this fraction of the shape height and never shows above it.
        const val SHADOW_FADE_TOP = 0.72f
        const val SHADOW_FADE_EDGE = 0.45f

        const val SHEEN_ALPHA = 0.14f
        const val SHEEN_SPAN = 0.55f
        const val SHEEN_MAX_DP = 32f

        const val GLINT_ALPHA = 0.20f
        const val GLINT_REACH = 0.8f
        const val GLINT_RADIUS = 0.6f

        // Rim: 0.9dp line, brightest where the light hits, faint on the far side, plus a 2.2dp inner glow.
        const val RIM_DP = 0.9f
        const val RIM_GLOW_DP = 2.2f
        const val RIM_LIT = 0.62f
        const val RIM_MID = 0.20f
        const val RIM_FAR = 0.12f
        const val RIM_GLOW_SCALE = 0.16f

        // Break in the rim at the top-right and bottom-left corner: reach of the gap along the outline, as a
        // fraction of the short side.
        const val RIM_GAP_FRACTION = 0.085f
        const val RIM_SAMPLE_STEP = 1.5f
        const val RIM_MIN_SAMPLES = 48
        const val RIM_MAX_SAMPLES = 720

        const val DEPTH_DP = 2.5f
        const val DEPTH_ALPHA = 0.16f

        // Thin mode (folder tiles) draws no border; only the contact shadow is capped to the tile's short side.
        const val THIN_SHADOW_FRACTION = 0.06f
    }
}
