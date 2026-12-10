package com.miko.ghost.xposed.launcher

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Region
import android.graphics.drawable.Drawable
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.TextView
import android.os.SystemClock
import android.view.Choreographer
import com.miko.ghost.xposed.glass.GlassActivity
import com.miko.ghost.xposed.glass.GlassPerf
import com.miko.ghost.xposed.glass.RepaintGate
import com.miko.ghost.xposed.glass.ComposeLiquidGlass
import com.miko.ghost.xposed.hook.Guard
import com.miko.ghost.xposed.hook.HookEnv
import com.miko.ghost.xposed.hook.callStatic
import com.miko.ghost.xposed.hook.field
import com.miko.ghost.xposed.hook.intercept
import com.miko.ghost.xposed.systemui.GlassConfig
import com.miko.ghost.xposed.systemui.SurfaceStyle
import io.github.libxposed.api.XposedInterface.Chain
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.min
import kotlin.math.roundToInt

// XOS ships its own per-icon glass in the launcher dex, but nothing starts it: the applib IconGlass,
// IconGlassView, IconGlassPre, IconGlassRun and IconGlassOutline classes are unreferenced, and every entry point
// bails out while ZthGlow.force() is false (that flag file is only written by an XOS settings switch whose view is
// not in the shipped build). The classes themselves work:
//
//   IconGlass.update(CellLayout)   rewinds one rounded Path per icon (radius 0.175 * icon width, from the icon's
//                                  compound drawable bounds) and lays out a single IconGlassView under the icons.
//   IconGlassView                  a TrGaussianWrapper (bm3) with setClipToOutline(true) and an
//                                  IconGlassOutline path provider: XOS's union blur clipped to the icon shapes.
//   IconGlassOutline               hands that Path to the Outline, which is what shapes the blur tile.
//
// XOS's own union blur does not reliably apply to a view that is added this late on this ROM, so instead of relying
// on it the module drives IconGlass.update to build the per-icon path, then draws its own glass on that view through
// the View.draw hook below. The XOS blur is switched off on that view so it cannot double up.
//
// There are two kinds of IconGlassView and they need different glass boxes (see onIconGlassDraw):
//   selfRect = true   IconGlassView.attachSelf/attachDrag, added inside the dragged icon: the view is one icon, so
//                     one glass box over it gives the full refraction + rim (this is the one that always looked right).
//   selfRect = false  the page tile from IconGlass.update: one view as big as the CellLayout. One glass box over it
//                     measures refraction against the screen edge, so the icons at rest only got a flat blur. Each
//                     icon is therefore drawn as its own glass box (drawTiles), rect and radius as in addTile.
object LauncherIcons {

    private const val CELL_LAYOUT = "com.android.launcher3.CellLayout"

    private const val TAG_ATTACH = "LauncherIcons.attach"

    private const val TAG_DRAW = "LauncherIcons.draw"

    private const val BLUR_HELPER = "com.transsion.launcher3.gaussian.TrUnionGaussianBlurHelper"

    fun install(): Int {
        val cell = HookEnv.findClass(
            CELL_LAYOUT,
            "com.transsion.launcher3.CellLayout",
            "com.transsion.launcher3.home.CellLayout"
        )
        if (cell == null) {
            note("icons: CellLayout class not found")
            return 0
        }
        note("icons: found ${cell.name}")
        val method = cell.declaredMethods.firstOrNull { m ->
            m.name == "onLayout" && m.parameterTypes.size >= 5
        }?.apply { isAccessible = true }
        if (method == null) {
            note("icons: onLayout(5+) not found in ${cell.name}")
            return 0
        }
        note("icons: hooking ${cell.name}.onLayout(${method.parameterTypes.size})")
        var hooks = if (method.intercept { chain -> onCellLayout(chain) } != null) 1 else 0
        // Global View.draw hook, filtered to IconGlassView instances, so the module can paint its own glass on the
        // per-icon tile (XOS's union blur is switched off on that view, see onIconGlassDraw).
        val viewDraw = try {
            View::class.java.getDeclaredMethod("draw", Canvas::class.java)
        } catch (_: Throwable) {
            null
        }
        if (viewDraw != null && viewDraw.intercept { chain -> onIconGlassDraw(chain) } != null) hooks++
        // Confirm the XOS icon glass view class exists in this build.
        val iconGlassView = HookEnv.findClass(ICON_GLASS_VIEW)
        note("icons: IconGlassView ${if (iconGlassView == null) "MISSING" else "found"}")
        val iconGlass = HookEnv.findClass(ICON_GLASS)
        note("icons: IconGlass ${if (iconGlass == null) "MISSING" else "found"}")
        // Fallback: hook View.onLayout globally and filter by class name containing "CellLayout", in case the
        // concrete CellLayout class name differs from the candidates above.
        val viewOnLayout = try {
            View::class.java.getDeclaredMethod(
                "onLayout",
                Boolean::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType
            )
        } catch (_: Throwable) {
            null
        }
        if (viewOnLayout != null && viewOnLayout.intercept { chain -> onViewLayout(chain) } != null) hooks++
        // Also hook the public View.layout(int,int,int,int): more likely to be interceptable than protected onLayout.
        val viewLayout = try {
            View::class.java.getDeclaredMethod(
                "layout",
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType
            )
        } catch (_: Throwable) {
            null
        }
        if (viewLayout != null && viewLayout.intercept { chain -> onViewLayoutPublic(chain) } != null) hooks++
        return hooks
    }

    private fun onViewLayoutPublic(chain: Chain): Any? {
        val result = chain.proceed()
        val view = chain.thisObject as? View ?: return result
        if (!view.javaClass.name.contains("CellLayout")) return result
        if (view.javaClass.name.contains("Hotseat")) return result
        if (!GlassConfig.launcherIconsActive) {
            detach(view as? ViewGroup ?: return result)
            return result
        }
        note("icons: onViewLayoutPublic ${view.javaClass.name} ${view.width}x${view.height}")
        attach(view as? ViewGroup ?: return result)
        return result
    }

    private fun onViewLayout(chain: Chain): Any? {
        val result = chain.proceed()
        val view = chain.thisObject as? View ?: return result
        if (!view.javaClass.name.contains("CellLayout")) return result
        if (view.javaClass.name.contains("Hotseat")) return result
        if (!GlassConfig.launcherIconsActive) {
            detach(view as? ViewGroup ?: return result)
            return result
        }
        note("icons: onViewLayout ${view.javaClass.name} ${view.width}x${view.height}")
        attach(view as? ViewGroup ?: return result)
        return result
    }

    // Stops and removes the tiles when the page is switched off, and re-attaches them when it comes back.
    fun refresh() {
        // The icon shape can be changed in the launcher settings: look it up again.
        shapes.clear()
        shapeResolved = false
        iconShape = null
        iconShapeGetter = null
        val attached = synchronized(pages) { pages.keys.toList() }
        attached.forEach { page ->
            if (GlassConfig.launcherIconsActive) attach(page) else detach(page)
        }
    }

    private fun onCellLayout(chain: Chain): Any? {
        val result = chain.proceed()
        val page = chain.thisObject as? ViewGroup ?: return result
        // The dock is a CellLayout inside a Hotseat; the module draws that pill itself, so no icon tiles there.
        if (page.javaClass.name.contains("Hotseat")) return result
        if (!GlassConfig.launcherIconsActive) {
            detach(page)
            return result
        }
        note("icons: onCellLayout ${page.javaClass.name} ${page.width}x${page.height}")
        attach(page)
        return result
    }

    private fun attach(page: ViewGroup) {
        Guard.run(TAG_ATTACH, Unit) {
            val tiles = synchronized(pages) { pages.getOrPut(page) { IconTiles(page) } }
            if (!tiles.listening) {
                val observer = page.viewTreeObserver
                if (observer.isAlive) {
                    observer.addOnPreDrawListener(tiles)
                    tiles.listening = true
                }
            }
            tiles.startFrameLoop()
            tiles.update()
        }
    }

    private fun detach(page: ViewGroup) {
        val tiles = synchronized(pages) { pages.remove(page) }
        tiles?.detach()
    }

    private val tintPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)

    // Reused every frame by drawTiles (main thread only).
    private val tileRects = ArrayList<RectF>()
    private val captureBounds = Rect()
    private var containerMethod: Method? = null

    // recordLauncherContent state (UI thread only).
    private var recordingOver = false
    private var diagnosed = false
    private val contentPath = ArrayList<View>()

    // IconShape outline per tile side (px), the IconShape instance and its getShape() accessor.
    private class TileShape(val path: Path, val radius: Float)

    private val shapes = ConcurrentHashMap<Int, TileShape>()
    private var shapeResolved = false
    private var iconShape: Any? = null
    private var iconShapeGetter: Method? = null

    // FastBitmapDrawable.mScale of the icon drawable class seen last.
    private var scaleFieldType: Class<*>? = null
    private var scaleField: Field? = null

    private fun onIconGlassDraw(chain: Chain): Any? {
        val view = chain.thisObject as? View ?: return chain.proceed()
        if (view.javaClass.name != ICON_GLASS_VIEW) return chain.proceed()
        if (!GlassConfig.launcherIconsActive) return chain.proceed()
        val canvas = chain.args.firstOrNull() as? Canvas ?: return chain.proceed()
        if (view.width <= 0 || view.height <= 0) return chain.proceed()
        val path = try {
            val f = view.javaClass.getDeclaredField("path")
            f.isAccessible = true
            f.get(view) as? Path
        } catch (_: Throwable) {
            null
        }
        // No per-icon path yet (icons not laid out / no icons): hand back to XOS instead of painting an empty tile.
        if (path == null || path.isEmpty) return chain.proceed()
        // true  = the tile attached to the dragged icon (IconGlassView.attachSelf): the view IS one icon tile.
        // false = the page tile (IconGlass.update): one view as big as the CellLayout, holding every icon's path.
        val selfRect = try {
            val f = view.javaClass.getDeclaredField("selfRect")
            f.isAccessible = true
            f.getBoolean(view)
        } catch (_: Throwable) {
            false
        }
        // A drag tile met while the launcher content is being recorded (another drag view): draw nothing for it
        // instead of recursing into another recording.
        if (selfRect && recordingOver) return null
        // Drop XOS's outline clip so the RenderNode does not clip our manual drawing.
        if (view.clipToOutline) view.clipToOutline = false
        // Keep the tile repainting while the screen is idle, otherwise the backdrop frame goes stale and the
        // glass drops out at rest (it only stayed visible while something moved, e.g. during a drag).
        ComposeLiquidGlass.keepAlive(view, true)
        val surface = GlassConfig.surface(ICONS_SURFACE_KEY)
        val alpha = (GlassConfig.launcherIconsTint * TINT_SCALE * OPAQUE).roundToInt().coerceIn(0, OPAQUE)
        var drawn = false
        Guard.run(TAG_DRAW, false) {
            // Switch off XOS's own union blur so it cannot double up with the module glass.
            val helper = HookEnv.findClass(BLUR_HELPER)
            helper?.callStatic("disableCrossWindowBlur", view)
            helper?.callStatic("disableUnionBlur", view)
            helper?.callStatic("clearUnionRenderEffect", view)
            drawn = if (selfRect) {
                drawSelf(view, canvas, path, surface, alpha)
            } else {
                drawTiles(view, canvas, surface, alpha)
            }
            drawn
        }
        // Skip the stock draw only when the module glass actually painted; otherwise hand back to XOS so the tile
        // is not left blank while there is no backdrop frame yet.
        return if (drawn) null else chain.proceed()
    }

    // The tile of the dragged icon: the view is exactly one icon, so one glass box over it is right. The backdrop
    // is the wallpaper frame plus the launcher's own content under the drag (the other icons and folders), which
    // the capture leaves out; only this tile gets that, the page tiles and the rest of the launcher glass keep the
    // plain wallpaper backdrop.
    private fun drawSelf(view: View, canvas: Canvas, path: Path, surface: SurfaceStyle, alpha: Int): Boolean {
        canvas.save()
        canvas.clipPath(path)
        val layer = dragLayerOf(view)
        val content: ((Canvas) -> Unit)? = if (layer != null) {
            { target -> recordLauncherContent(view, layer.second, target) }
        } else {
            note("icons: no DragLayer above the drag tile, backdrop stays wallpaper only")
            null
        }
        val drawn = ComposeLiquidGlass.drawView(
            view,
            canvas,
            0f,
            0f,
            view.width.toFloat(),
            view.height.toFloat(),
            FloatArray(8),
            surface.blurRadiusPx,
            Color.TRANSPARENT,
            surface.style,
            shape = path,
            content = content
        )
        if (drawn && alpha > 0) {
            tintPaint.color = Color.argb(alpha, WHITE, WHITE, WHITE)
            canvas.drawRect(0f, 0f, view.width.toFloat(), view.height.toFloat(), tintPaint)
        }
        canvas.restore()
        return drawn
    }

    // The DragLayer above the drag tile and the direct child of it that holds the tile (the DragView).
    private fun dragLayerOf(view: View): Pair<ViewGroup, View>? {
        var child: View = view
        var parent = view.parent
        var depth = 0
        while (parent is ViewGroup && depth < MAX_DRAG_DEPTH) {
            if (parent.javaClass.name.contains("DragLayer")) return Pair(parent, child)
            child = parent
            parent = parent.parent
            depth++
        }
        return null
    }

    // Records everything the launcher shows under the dragged icon, in window coordinates: the whole view tree
    // from the window root down, in z order, except the drag view itself (so the glass never sees its own icon).
    // Going through the whole tree and not just the DragLayer matters: XOS can draw some children (widgets, in the
    // depth-wallpaper mode) from a different view than the one that holds them, and that view may sit outside the
    // DragLayer.
    //
    // Each level is placed the way ViewGroup.dispatchDraw / drawChild place it: the parent's scroll, the child's
    // left/top and the child's own matrix. View.draw(Canvas) draws the content of a view but does NOT apply the
    // view's own scroll (updateDisplayListIfDirty does that before it calls draw), so it is applied here. Without
    // it a scrolled Workspace always paints page 1, whichever page is showing.
    //
    // Hidden or fully transparent children are skipped, which also drops the original icon that stays behind
    // while it is dragged. The views draw through their normal hooks, so folders and icon tiles show up with
    // their glass.
    private fun recordLauncherContent(glass: View, skip: View, canvas: Canvas) {
        if (recordingOver) return
        recordingOver = true
        try {
            contentPath.clear()
            var current: View? = glass
            while (current != null && contentPath.size < MAX_CONTENT_DEPTH) {
                contentPath.add(current)
                current = current.parent as? View
            }
            val root = contentPath.lastOrNull() as? ViewGroup ?: return
            recordLevel(root, contentPath.size - 1, skip, canvas)
            if (!diagnosed) {
                diagnosed = true
                note(describeLevels())
            }
        } finally {
            contentPath.clear()
            recordingOver = false
        }
    }

    // contentPath[depth] == group; contentPath[depth - 1] is the child on the way down to the drag tile.
    private fun recordLevel(group: ViewGroup, depth: Int, skip: View, canvas: Canvas) {
        val onPath = if (depth > 0) contentPath[depth - 1] else null
        canvas.save()
        canvas.translate(-group.scrollX.toFloat(), -group.scrollY.toFloat())
        for (index in 0 until group.childCount) {
            val child = group.getChildAt(index)
            if (child === skip || child.visibility != View.VISIBLE || child.alpha <= MIN_CONTENT_ALPHA) continue
            if (child.javaClass.name.endsWith("DragView")) continue
            canvas.save()
            canvas.translate(child.left.toFloat(), child.top.toFloat())
            val matrix = child.matrix
            if (!matrix.isIdentity) canvas.concat(matrix)
            if (child === onPath && child is ViewGroup) {
                recordLevel(child, depth - 1, skip, canvas)
            } else {
                canvas.translate(-child.scrollX.toFloat(), -child.scrollY.toFloat())
                child.draw(canvas)
            }
            canvas.restore()
        }
        canvas.restore()
    }

    // One line per level from the window root down: what each group holds, the child on the drag tile's path
    // marked with *, hidden children with -. Logged once, to see what ends up under the glass.
    private fun describeLevels(): String {
        val out = StringBuilder("icons: backdrop content under the drag tile")
        for (depth in contentPath.size - 1 downTo 1) {
            val group = contentPath[depth] as? ViewGroup ?: continue
            out.append("\n  ").append(group.javaClass.simpleName).append(" -> ")
            for (index in 0 until minOf(group.childCount, MAX_DESCRIBED_CHILDREN)) {
                val child = group.getChildAt(index)
                out.append(child.javaClass.simpleName)
                if (child === contentPath[depth - 1]) out.append('*')
                out.append(if (child.visibility == View.VISIBLE) "" else "-").append(' ')
            }
        }
        return out.toString()
    }

    // The page tile is one view as big as the whole CellLayout. Handing that to the glass shader as ONE box is why
    // the icons at rest only got a flat blur: refraction, rim and sheen are measured against the box edge, which
    // here is the screen edge, not the icon. So every icon gets its own glass box, exactly like the dragged icon,
    // which is why that one looked right. Each box follows the icon's real outline (the launcher's IconShape) and
    // its press scale, because the icon bitmap carries its own plate and that plate shrinks when pressed.
    private fun drawTiles(view: View, canvas: Canvas, surface: SurfaceStyle, alpha: Int): Boolean {
        val page = view.parent as? ViewGroup ?: return false
        val count = collectTiles(page)
        if (count == 0) return false
        // The capture area must cover every tile, not just the one drawn last (see drawView's captureBounds).
        var left = Float.MAX_VALUE
        var top = Float.MAX_VALUE
        var right = -Float.MAX_VALUE
        var bottom = -Float.MAX_VALUE
        for (index in 0 until count) {
            val r = tileRects[index]
            if (r.left < left) left = r.left
            if (r.top < top) top = r.top
            if (r.right > right) right = r.right
            if (r.bottom > bottom) bottom = r.bottom
        }
        captureBounds.set(
            floor(left).toInt().coerceAtLeast(0),
            floor(top).toInt().coerceAtLeast(0),
            ceil(right).toInt().coerceAtMost(view.width),
            ceil(bottom).toInt().coerceAtMost(view.height)
        )
        var any = false
        for (index in 0 until count) {
            val rect = tileRects[index]
            val tile = shapeFor(view.context, min(rect.width(), rect.height()))
            val live = ComposeLiquidGlass.drawView(
                view,
                canvas,
                rect.left,
                rect.top,
                rect.width(),
                rect.height(),
                FloatArray(8) { tile.radius },
                surface.blurRadiusPx,
                Color.TRANSPARENT,
                surface.style,
                key = TILE_KEY + index,
                shape = tile.path,
                captureBounds = captureBounds
            )
            if (live) {
                any = true
                if (alpha > 0) {
                    tintPaint.color = Color.argb(alpha, WHITE, WHITE, WHITE)
                    val saved = canvas.save()
                    canvas.translate(rect.left, rect.top)
                    canvas.drawPath(tile.path, tintPaint)
                    canvas.restoreToCount(saved)
                }
            }
        }
        return any
    }

    // Same rule as IconGlass.addTile: visible, alpha >= 0.1, a BubbleTextView whose top compound drawable has a
    // size. The position is where TextView.onDraw puts that drawable (centred in the space left by the compound
    // paddings, below the top padding), then the tile is scaled about the drawable's centre by the same scale
    // FastBitmapDrawable.draw applies, so the glass shrinks together with the icon when it is pressed.
    private fun collectTiles(page: ViewGroup): Int {
        val container = containerOf(page) ?: return 0
        var count = 0
        for (index in 0 until container.childCount) {
            if (count >= MAX_TILES) break
            val child = container.getChildAt(index)
            if (child.visibility != View.VISIBLE || child.alpha < MIN_ALPHA) continue
            if (child !is TextView || !isBubble(child.javaClass)) continue
            val icon = child.compoundDrawables.getOrNull(1) ?: continue
            val bounds = icon.bounds
            val w = bounds.width()
            val h = bounds.height()
            if (w <= 0 || h <= 0) continue
            val space = child.width - child.compoundPaddingLeft - child.compoundPaddingRight
            val x = container.left + child.left + child.compoundPaddingLeft + (space - w) / 2 + bounds.left +
                child.translationX
            val y = container.top + child.top + child.paddingTop + bounds.top + child.translationY
            val scale = scaleOf(icon)
            val halfW = w * scale / 2f
            val halfH = h * scale / 2f
            val cx = x + w / 2f
            val cy = y + h / 2f
            while (tileRects.size <= count) tileRects.add(RectF())
            tileRects[count].set(cx - halfW, cy - halfH, cx + halfW, cy + halfH)
            count++
        }
        return count
    }

    // FastBitmapDrawable.draw scales the icon (and its baked-in plate) about the bounds' centre by mScale, which the
    // press animation drives. Read the same field so the tile follows. 1 when the drawable has no such field.
    private fun scaleOf(icon: Drawable): Float {
        val type = icon.javaClass
        if (scaleFieldType !== type) {
            scaleFieldType = type
            scaleField = findScaleField(type)
            note("icons: icon scale field ${if (scaleField == null) "MISSING" else "found"} in ${type.name}")
        }
        val field = scaleField ?: return 1f
        val value = try {
            field.getFloat(icon)
        } catch (_: Throwable) {
            1f
        }
        return if (value.isFinite() && value > MIN_SCALE && value < MAX_SCALE) value else 1f
    }

    private fun findScaleField(type: Class<*>): Field? {
        var current: Class<*>? = type
        while (current != null && !current.name.startsWith("android.")) {
            try {
                val field = current.getDeclaredField("mScale")
                if (field.type == Float::class.javaPrimitiveType) {
                    field.isAccessible = true
                    return field
                }
            } catch (_: NoSuchFieldException) {
                // keep walking up
            }
            current = current.superclass
        }
        return null
    }

    // The outline of one icon tile of the given side (px), local to its own top-left, plus the corner radius of the
    // rounded box that has the same outline at 45 degrees (what the glass shader measures refraction against).
    // The outline is the launcher's IconShape (the mask its icon plates are cut with); the old fixed 0.175 rounded
    // rect is only the fallback when IconShape cannot be read.
    private fun shapeFor(context: Context, side: Float): TileShape {
        val key = side.roundToInt().coerceAtLeast(1)
        shapes[key]?.let { return it }
        if (shapes.size >= MAX_SHAPES) shapes.clear()
        val size = key.toFloat()
        val path = Path()
        var source = "fallback"
        if (buildIconShape(context, size, path)) {
            source = "IconShape"
        } else {
            path.rewind()
            val r = size * RADIUS_FRACTION
            path.addRoundRect(0f, 0f, size, size, r, r, Path.Direction.CW)
        }
        val measured = cornerRadius(path, key)
        val radius = if (measured > 0f) measured else size * RADIUS_FRACTION
        val tile = TileShape(path, radius.coerceIn(size * MIN_RADIUS_FRACTION, size / 2f))
        shapes[key] = tile
        note("icons: tile shape source=$source radius=${(tile.radius / size * 100f).roundToInt()}% of side")
        return tile
    }

    private fun buildIconShape(context: Context, size: Float, out: Path): Boolean {
        if (!shapeResolved) {
            shapeResolved = true
            try {
                val shapeClass = HookEnv.findClass("com.android.launcher3.graphics.IconShape")
                val holder = shapeClass?.getDeclaredField("INSTANCE")?.apply { isAccessible = true }?.get(null)
                val getter = holder?.javaClass?.methods?.firstOrNull { m ->
                    m.name == "get" && m.parameterTypes.size == 1 &&
                        Context::class.java.isAssignableFrom(m.parameterTypes[0])
                }
                val instance = if (holder != null && getter != null) getter.invoke(holder, context) else null
                if (instance != null) {
                    iconShape = instance
                    iconShapeGetter = instance.javaClass.getMethod("getShape").apply { isAccessible = true }
                } else {
                    note("icons: IconShape instance not available")
                }
            } catch (t: Throwable) {
                note("icons: IconShape lookup failed: $t")
            }
        }
        val instance = iconShape ?: return false
        val getter = iconShapeGetter ?: return false
        return try {
            val delegate = getter.invoke(instance) ?: return false
            val add = delegate.javaClass.methods.firstOrNull { it.name == "addToPath" && it.parameterTypes.size == 4 }
                ?: return false
            add.isAccessible = true
            // ShapeDelegate.addToPath(offsetX, offsetY, radius, path): a shape inscribed in a square of 2 * radius.
            val numbers = floatArrayOf(0f, 0f, size / 2f)
            var next = 0
            val args = arrayOfNulls<Any>(add.parameterTypes.size)
            for (position in add.parameterTypes.indices) {
                if (add.parameterTypes[position] == Path::class.java) {
                    args[position] = out
                } else {
                    args[position] = numbers[next.coerceAtMost(numbers.size - 1)]
                    next++
                }
            }
            add.invoke(delegate, *args)
            !out.isEmpty
        } catch (t: Throwable) {
            note("icons: IconShape.addToPath failed: $t")
            false
        }
    }

    // Distance from the corner to the outline along the 45 degree diagonal, turned into the radius of a rounded
    // corner that crosses the diagonal at the same point (a rounded corner of radius r does so at r * 0.2929).
    private fun cornerRadius(path: Path, side: Int): Float {
        return try {
            val region = Region()
            if (!region.setPath(path, Region(0, 0, side, side))) return 0f
            var low = 0f
            var high = side / 2f
            repeat(12) {
                val mid = (low + high) / 2f
                val point = mid.roundToInt()
                if (region.contains(point, point)) high = mid else low = mid
            }
            high / DIAGONAL_INSET
        } catch (_: Throwable) {
            0f
        }
    }

    private fun isBubble(type: Class<*>): Boolean {
        var current: Class<*>? = type
        while (current != null && !current.name.startsWith("android.")) {
            if (current.name.endsWith("BubbleTextView")) return true
            current = current.superclass
        }
        return false
    }

    // CellLayout.getShortcutsAndWidgets(): the group that holds the icons. Falls back to the child whose class is
    // the ShortcutAndWidgetContainer in case the accessor is renamed.
    private fun containerOf(page: ViewGroup): ViewGroup? {
        val viaMethod = try {
            val method = containerMethod?.takeIf { it.declaringClass.isInstance(page) }
                ?: page.javaClass.getMethod("getShortcutsAndWidgets").also { containerMethod = it }
            method.invoke(page) as? ViewGroup
        } catch (_: Throwable) {
            null
        }
        if (viaMethod != null) return viaMethod
        for (index in 0 until page.childCount) {
            val child = page.getChildAt(index)
            if (child is ViewGroup && child.javaClass.name.contains("ShortcutAndWidgetContainer")) return child
        }
        return null
    }

    // Declared on the class itself or on a non-framework superclass, so a missing override can never turn into a
    // hook on ViewGroup.onLayout (which every custom group in the process would run).
    private fun Class<*>.declaredIn(name: String, params: Int): Method? {
        var current: Class<*>? = this
        while (current != null && !current.name.startsWith("android.") && !current.name.startsWith("java.")) {
            current.declaredMethods.firstOrNull { it.name == name && it.parameterTypes.size == params }?.let {
                it.isAccessible = true
                return it
            }
            current = current.superclass
        }
        return null
    }

    private fun note(message: String) {
        if (logged.add(message)) HookEnv.log("LauncherIcons $message")
    }
}

private const val ICON_GLASS = "com.transsion.launcher3.applib.IconGlass"
private const val ICON_GLASS_VIEW = "com.transsion.launcher3.applib.IconGlassView"

// Same value as PrefKeys.ICONS (the "Launcher icons" surface). Written out here so this file does not depend on the
// package PrefKeys lives in, which moved with the rename.
private const val ICONS_SURFACE_KEY = "launcher_icons"

private const val TAG_FRAME = "LauncherIcons.frame"

private const val TINT_SCALE = 0.35f

// IconGlass.addTile: radius = 0.175 * tile width, skips views below alpha 0.1.
private const val RADIUS_FRACTION = 0.175f
private const val MIN_ALPHA = 0.1f

// Each tile gets its own glass renderer, keyed from here; a page holds at most this many icons.
private const val TILE_KEY = 0x1C0A0000
private const val MAX_TILES = 40
private const val MAX_SHAPES = 96

// How far up from the drag tile to look for the DragLayer, and the alpha under which a child is not drawn.
private const val MAX_DRAG_DEPTH = 8
private const val MAX_CONTENT_DEPTH = 24
private const val MAX_DESCRIBED_CHILDREN = 16
private const val MIN_CONTENT_ALPHA = 0.01f

// Press scale bounds that are believable (FastBitmapDrawable presses to ~0.92); anything else is ignored.
private const val MIN_SCALE = 0.2f
private const val MAX_SCALE = 3f

// A rounded corner of radius r crosses the 45 degree diagonal at r * (1 - 1/sqrt(2)) from the corner.
private const val DIAGONAL_INSET = 0.29289322f
private const val MIN_RADIUS_FRACTION = 0.05f
private const val OPAQUE = 255
private const val WHITE = 255

// Pages whose CellLayout has been attached (their icons are being tiled).
private val pages = WeakHashMap<ViewGroup, IconTiles>()

// Tint alpha last written onto an IconGlassView, so the background drawable is not replaced every frame.
private val tints = WeakHashMap<View, Int>()

private val logged = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())

private fun note(message: String) {
    if (logged.add(message)) HookEnv.log("LauncherIcons $message")
}

// IconGlass.update / ensure, resolved once. The instance is cached when XOS exposes one (static method, getInstance(),
// INSTANCE or instance); a class that has to be constructed keeps getting a fresh instance per call, as before.
private object IconGlassBridge {

    class Bridge(
        val update: java.lang.reflect.Method,
        val ensure: java.lang.reflect.Method?,
        val isStatic: Boolean,
        private val fixed: Any?,
        private val create: java.lang.reflect.Constructor<*>?
    ) {
        fun target(): Any? = if (create != null) create.newInstance() else fixed
    }

    private const val RETRY_MS = 1_000L

    private var bridge: Bridge? = null
    private var triedAt = 0L

    fun get(): Bridge? {
        bridge?.let { return it }
        val now = android.os.SystemClock.uptimeMillis()
        if (triedAt != 0L && now - triedAt < RETRY_MS) return null
        triedAt = now
        val type = HookEnv.findClass(ICON_GLASS) ?: return null
        val update = type.declaredMethods.firstOrNull { it.name == "update" && it.parameterTypes.size == 1 } ?: return null
        update.isAccessible = true
        val isStatic = java.lang.reflect.Modifier.isStatic(update.modifiers)
        var fixed: Any? = null
        var create: java.lang.reflect.Constructor<*>? = null
        if (!isStatic) {
            fixed = try {
                type.getDeclaredMethod("getInstance").invoke(null)
            } catch (_: Throwable) {
                try {
                    type.getDeclaredField("INSTANCE").get(null)
                } catch (_: Throwable) {
                    try {
                        type.getDeclaredField("instance").get(null)
                    } catch (_: Throwable) {
                        null
                    }
                }
            }
            if (fixed == null) create = type.getDeclaredConstructor()
        }
        val ensure = type.declaredMethods.firstOrNull { it.name == "ensure" && it.parameterTypes.size == 1 }
            ?.also { it.isAccessible = true }
        return Bridge(update, ensure, isStatic, fixed, create).also { bridge = it }
    }
}

private fun glassOf(page: ViewGroup): View? {
    for (index in 0 until page.childCount) {
        val child = page.getChildAt(index)
        if (child.javaClass.name == ICON_GLASS_VIEW) return child
    }
    return null
}

private class IconTiles(private val page: ViewGroup) : ViewTreeObserver.OnPreDrawListener {

    var listening = false

    // At-rest frame loop: keep the tile invalidated every frame so the per-icon path is rebuilt and the module glass
    // is repainted while the screen is idle. Relying on the backdrop keep-alive alone leaves the tile undrawn at rest
    // (it only repainted while something moved, e.g. during a drag).
    private var frameCallback: Choreographer.FrameCallback? = null

    fun startFrameLoop() {
        if (frameCallback != null) return
        val cb = object : Choreographer.FrameCallback {
            override fun doFrame(frameTimeNanos: Long) {
                if (!GlassConfig.launcherIconsActive || !page.isShown) {
                    stopFrameLoop()
                    return
                }
                // Only invalidate: the page's onPreDraw listener rebuilds the per-icon path before the draw pass. A page
                // that has not moved, resized or changed transform since its last repaint is left until the heartbeat.
                val due = gate.due(page, SystemClock.uptimeMillis())
                GlassPerf.repaint(due)
                if (due) {
                    glassOf(page)?.invalidate()
                    page.invalidate()
                }
                GlassPerf.frame(frameTimeNanos)
                // Every vsync while the launcher is used, a slow tick while it is at rest (see GlassActivity).
                if (GlassActivity.isActive()) {
                    Choreographer.getInstance().postFrameCallback(this)
                } else {
                    Choreographer.getInstance().postFrameCallbackDelayed(this, GlassActivity.REST_INTERVAL_MS)
                }
            }
        }
        frameCallback = cb
        GlassActivity.addWakeListener(wakeFrameLoop)
        Choreographer.getInstance().postFrameCallback(cb)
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
    }

    override fun onPreDraw(): Boolean {
        if (!GlassConfig.launcherIconsActive) {
            detach()
            return true
        }
        Guard.run(TAG_FRAME, Unit) { update() }
        return true
    }

    private var lastUpdateResult: Any? = null
    private val gate = RepaintGate()

    fun update() {
        val started = System.nanoTime()
        try {
            updateNow()
        } finally {
            GlassPerf.icons(System.nanoTime() - started)
        }
    }

    private fun updateNow() {
        if (page.width <= 0 || page.height <= 0) return
        // Builds the per-icon paths and the IconGlassView; a changed geometry invalidates the tile itself.
        // The reflective lookups are done once (IconGlassBridge): this runs in every pre-draw, and scanning
        // declaredMethods and building log strings per frame was a cost of its own on the main thread.
        val bridge = IconGlassBridge.get()
        if (bridge == null) {
            note("icons: IconGlass missing in update")
        } else {
            try {
                val r = bridge.update.invoke(bridge.target(), page)
                if (r != lastUpdateResult) {
                    lastUpdateResult = r
                    note("icons: IconGlass.update param=${bridge.update.parameterTypes[0].name} static=${bridge.isStatic} -> $r")
                }
            } catch (t: Throwable) {
                note("icons: IconGlass.update failed: ${t}")
                HookEnv.log("LauncherIcons update failed", t)
            }
            try {
                bridge.ensure?.invoke(null, page)
            } catch (t: Throwable) {
                note("icons: IconGlass.ensure failed: ${t}")
            }
        }
        tint()
        // Force a draw pass so the module glass is painted even when XOS reports an unchanged tile (acc == sig),
        // which otherwise skips invalidate() and leaves the tile undrawn at rest.
        glassOf(page)?.invalidate()
    }

    fun detach() {
        stopFrameLoop()
        if (listening) {
            listening = false
            val observer = page.viewTreeObserver
            if (observer.isAlive) observer.removeOnPreDrawListener(this)
        }
        // The tile is added by IconGlass.update; without taking it out it would stay on screen after the page is
        // switched off (update() is only re-run from this listener, so it would just stop refreshing).
        glassOf(page)?.let { glass ->
            page.removeView(glass)
            tints.remove(glass)
        }
    }

    // The tint is a translucent white wash inside the icon path; the blur and the path itself stay XOS's.
    fun tint() {
        val glass = glassOf(page) ?: return
        val alpha = (GlassConfig.launcherIconsTint * TINT_SCALE * OPAQUE).roundToInt().coerceIn(0, OPAQUE)
        if (tints[glass] == alpha) return
        tints[glass] = alpha
        glass.setBackgroundColor(if (alpha <= 0) Color.TRANSPARENT else Color.argb(alpha, WHITE, WHITE, WHITE))
    }
}
