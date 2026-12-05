package com.miko.glasslayer.transsion.xposed.launcher

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.TextView
import android.view.Choreographer
import com.miko.glasslayer.transsion.xposed.glass.ComposeLiquidGlass
import com.miko.glasslayer.transsion.xposed.hook.Guard
import com.miko.glasslayer.transsion.xposed.hook.HookEnv
import com.miko.glasslayer.transsion.xposed.hook.callStatic
import com.miko.glasslayer.transsion.xposed.hook.field
import com.miko.glasslayer.transsion.xposed.hook.intercept
import com.miko.glasslayer.transsion.xposed.systemui.GlassConfig
import com.miko.glasslayer.transsion.xposed.systemui.SurfaceStyle
import com.miko.glasslayer.transsion.data.source.PrefKeys
import io.github.libxposed.api.XposedInterface.Chain
import java.lang.reflect.Method
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.ceil
import kotlin.math.floor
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
        // Drop XOS's outline clip so the RenderNode does not clip our manual drawing.
        if (view.clipToOutline) view.clipToOutline = false
        // Keep the tile repainting while the screen is idle, otherwise the backdrop frame goes stale and the
        // glass drops out at rest (it only stayed visible while something moved, e.g. during a drag).
        ComposeLiquidGlass.keepAlive(view, true)
        val surface = GlassConfig.surface(PrefKeys.ICONS)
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

    // The tile of the dragged icon: the view is exactly one icon, so one glass box over it is right.
    private fun drawSelf(view: View, canvas: Canvas, path: Path, surface: SurfaceStyle, alpha: Int): Boolean {
        canvas.save()
        canvas.clipPath(path)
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
            shape = path
        )
        if (drawn && alpha > 0) {
            tintPaint.color = Color.argb(alpha, WHITE, WHITE, WHITE)
            canvas.drawRect(0f, 0f, view.width.toFloat(), view.height.toFloat(), tintPaint)
        }
        canvas.restore()
        return drawn
    }

    // The page tile is one view as big as the whole CellLayout. Handing that to the glass shader as ONE box is why
    // the icons at rest only got a flat blur: refraction, rim and sheen are measured against the box edge, which
    // here is the screen edge, not the icon. So every icon gets its own glass box (the same rect and radius that
    // IconGlass.addTile puts into the path), exactly like the dragged icon, which is why that one looked right.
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
            val radius = rect.width() * RADIUS_FRACTION
            val live = ComposeLiquidGlass.drawView(
                view,
                canvas,
                rect.left,
                rect.top,
                rect.width(),
                rect.height(),
                FloatArray(8) { radius },
                surface.blurRadiusPx,
                Color.TRANSPARENT,
                surface.style,
                key = TILE_KEY + index,
                captureBounds = captureBounds
            )
            if (live) {
                any = true
                if (alpha > 0) {
                    tintPaint.color = Color.argb(alpha, WHITE, WHITE, WHITE)
                    canvas.drawRoundRect(rect, radius, radius, tintPaint)
                }
            }
        }
        return any
    }

    // Same rule as IconGlass.addTile: visible, alpha >= 0.1, a BubbleTextView whose top compound drawable has a
    // size. The tile is that drawable's bounds, centred horizontally in the cell, in CellLayout coordinates.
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
            val x = container.left + child.left + (child.width - w) / 2 + child.translationX
            val y = container.top + child.top + child.paddingTop + child.translationY
            while (tileRects.size <= count) tileRects.add(RectF())
            tileRects[count].set(x, y, x + w, y + h)
            count++
        }
        return count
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

private const val TAG_FRAME = "LauncherIcons.frame"

private const val TINT_SCALE = 0.35f

// IconGlass.addTile: radius = 0.175 * tile width, skips views below alpha 0.1.
private const val RADIUS_FRACTION = 0.175f
private const val MIN_ALPHA = 0.1f

// Each tile gets its own glass renderer, keyed from here; a page holds at most this many icons.
private const val TILE_KEY = 0x1C0A0000
private const val MAX_TILES = 40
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
                // Only invalidate: the page's onPreDraw listener rebuilds the per-icon path before the draw pass.
                glassOf(page)?.invalidate()
                page.invalidate()
                Choreographer.getInstance().postFrameCallback(this)
            }
        }
        frameCallback = cb
        Choreographer.getInstance().postFrameCallback(cb)
    }

    private fun stopFrameLoop() {
        frameCallback?.let { Choreographer.getInstance().removeFrameCallback(it) }
        frameCallback = null
    }

    override fun onPreDraw(): Boolean {
        if (!GlassConfig.launcherIconsActive) {
            detach()
            return true
        }
        Guard.run(TAG_FRAME, Unit) { update() }
        return true
    }

    fun update() {
        if (page.width <= 0 || page.height <= 0) return
        // Builds the per-icon paths and the IconGlassView; a changed geometry invalidates the tile itself.
        val iconGlass = HookEnv.findClass(ICON_GLASS)
        if (iconGlass == null) {
            note("icons: IconGlass missing in update")
        } else {
            try {
                val m = iconGlass.declaredMethods.firstOrNull { it.name == "update" && it.parameterTypes.size == 1 }
                    ?: throw NoSuchMethodException("update")
                m.isAccessible = true
                val target = if (java.lang.reflect.Modifier.isStatic(m.modifiers)) {
                    null
                } else {
                    // Not a static entry point: try common instance accessors.
                    try {
                        iconGlass.getDeclaredMethod("getInstance").invoke(null)
                    } catch (_: Throwable) {
                        try {
                            iconGlass.getDeclaredField("INSTANCE").get(null)
                        } catch (_: Throwable) {
                            try {
                                iconGlass.getDeclaredField("instance").get(null)
                            } catch (_: Throwable) {
                                iconGlass.getDeclaredConstructor().newInstance()
                            }
                        }
                    }
                }
                val r = m.invoke(target, page)
                note("icons: IconGlass.update param=${m.parameterTypes[0].name} static=${java.lang.reflect.Modifier.isStatic(m.modifiers)} -> $r")
            } catch (t: Throwable) {
                note("icons: IconGlass.update failed: ${t}")
                HookEnv.log("LauncherIcons update failed", t)
            }
            try {
                val m = iconGlass.declaredMethods.firstOrNull { it.name == "ensure" && it.parameterTypes.size == 1 }
                if (m != null) {
                    m.isAccessible = true
                    m.invoke(null, page)
                }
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
