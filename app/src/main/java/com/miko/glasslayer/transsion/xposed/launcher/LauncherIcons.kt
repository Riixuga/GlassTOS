package com.miko.glasslayer.transsion.xposed.launcher

import android.graphics.Color
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import com.miko.glasslayer.transsion.xposed.hook.Guard
import com.miko.glasslayer.transsion.xposed.hook.HookEnv
import com.miko.glasslayer.transsion.xposed.hook.callStatic
import com.miko.glasslayer.transsion.xposed.hook.intercept
import com.miko.glasslayer.transsion.xposed.systemui.GlassConfig
import io.github.libxposed.api.XposedInterface.Chain
import java.lang.reflect.Method
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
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
//   IconGlassPre                   the OnPreDrawListener XOS would use to re-run update() every frame.
//   IconGlassRun                   posts update() + ensure() after a layout change.
//
// So this drives that path from the module: CellLayout.onLayout attaches our own pre-draw listener, the listener
// calls IconGlass.update for its page (which also creates the IconGlassView on the first frame), and the tile tint
// is written onto the IconGlassView it creates. update() is the one entry point that does not consult ZthGlow, so
// nothing is written into the launcher's data dir; the classes are called directly instead of through
// IconGlass.schedule / ensure.
object LauncherIcons {

    private const val CELL_LAYOUT = "com.android.launcher3.CellLayout"

    private const val TAG_ATTACH = "LauncherIcons.attach"

    fun install(): Int {
        val cell = HookEnv.findClass(CELL_LAYOUT) ?: return 0
        // onLayout is the 5-argument override (changed, l, t, r, b) the launcher itself declares.
        val method = cell.declaredIn("onLayout", 5) ?: return 0
        note("icons: hooking ${cell.simpleName}.onLayout")
        return if (method.intercept { chain -> onCellLayout(chain) } != null) 1 else 0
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
            tiles.update()
        }
    }

    private fun detach(page: ViewGroup) {
        val tiles = synchronized(pages) { pages.remove(page) }
        tiles?.detach()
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
}

private const val ICON_GLASS = "com.transsion.launcher3.applib.IconGlass"
private const val ICON_GLASS_VIEW = "com.transsion.launcher3.applib.IconGlassView"

private const val TAG_FRAME = "LauncherIcons.frame"

// Same wash strength as the dock and folder tint, so one tint level looks alike on every launcher surface.
private const val TINT_SCALE = 0.35f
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

    override fun onPreDraw(): Boolean {
        if (!GlassConfig.launcherIconsActive) {
            detach()
            return true
        }
        Guard.run(TAG_FRAME, Unit) { update() }
        return true
    }

    fun update() {
        if (page.width <= 0 || page.height <= 0 || !page.isShown) return
        // Builds the per-icon paths and the IconGlassView; a changed geometry invalidates the tile itself.
        HookEnv.findClass(ICON_GLASS)?.callStatic("update", page)
        tint()
    }

    fun detach() {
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
