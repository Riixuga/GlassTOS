package com.miko.glasslayer.transsion.xposed.launcher

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.View
import com.miko.glasslayer.transsion.xposed.hook.Guard
import com.miko.glasslayer.transsion.xposed.hook.HookEnv
import com.miko.glasslayer.transsion.xposed.hook.call
import com.miko.glasslayer.transsion.xposed.hook.callStatic
import com.miko.glasslayer.transsion.xposed.hook.field
import com.miko.glasslayer.transsion.xposed.hook.intercept
import com.miko.glasslayer.transsion.xposed.systemui.GlassConfig
import com.miko.glasslayer.transsion.xposed.systemui.ViewGlassUnderlay
import io.github.libxposed.api.XposedInterface.Chain
import java.lang.reflect.Method
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.roundToInt

// Hooks that swap the launcher's own dock pill and folder tiles for the glass shapes in LauncherShapes.
//
// Dock (com.android.launcher3.TrHotseat and helpers)
//   1. TrHotseatBackgroundHelper.drawRoundRect  records the pill geometry, draws the body (when there is no
//      overlay) and skips the stock fillPaint + borderPaint.
//   2. SmoothRoundWidgetLayout.draw              the pill the phone really shows (mHotseatBgOverlay): body drawn
//      from the overlay's own canvas, stock blur switched off, stock draw skipped. Hotseat children only.
//   3. TrHotseat.onDraw (after)                  fallback body for builds with neither overlay nor helper.
//   4. TrHotseat.dispatchDraw (after)            edge pass over the icons, from the recorded geometry.
//
// Folder tile (com.android.launcher3.folder.TrFolderIcon / FolderIcon)
//   1. drawBackground                            body on the tile bounds / IconShape clip, stock shape skipped.
//   2. TrFolderIcon.isUnionEnable                forced to false so XOS never builds its union blur child.
//   3. dispatchDraw (after)                      edge pass over the tile.
//
// Every stock skip is conditional on LauncherShapes.active (module on, live glass on) and LauncherShapes.stock.
object LauncherGlass {

    private const val DOCK_HELPER = "com.android.launcher3.TrHotseatBackgroundHelper"
    private const val HOTSEAT = "com.android.launcher3.TrHotseat"
    private const val FOLDER = "com.android.launcher3.folder.Folder"
    private const val FOLDER_ICON = "com.android.launcher3.folder.FolderIcon"
    private const val FOLDER_ICON_XOS = "com.android.launcher3.folder.TrFolderIcon"
    private const val OVERLAY_LAYOUT = "com.transsion.launcher3.widgets.view.SmoothRoundWidgetLayout"
    private const val BLUR_HELPER = "com.transsion.launcher3.gaussian.TrUnionGaussianBlurHelper"
    private const val ROOT_VIEW = "com.android.launcher3.LauncherRootView"

    // Outer guards of the body passes. The inner drawView guards use the tags in DockGlassShape / FolderGlassShape.
    // When an outer guard trips, the stock drawing is handed back instead of leaving the dock or tile empty.
    private const val TAG_DOCK_BODY = "LauncherGlass.dock.body"
    private const val TAG_DOCK_EDGE = "LauncherGlass.dock.edge"
    private const val TAG_FOLDER_BODY = "LauncherGlass.folder.body"
    private const val TAG_HOTSEAT = "LauncherGlass.hotseat"
    private const val TAG_BLUR = "LauncherGlass.blur"
    private const val TAG_PANEL = "LauncherGlass.panel"
    private const val TAG_SHADE = "LauncherGlass.shade"

    private const val OPAQUE = 255

    private val logged = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
    private val stockBlurOff = Collections.newSetFromMap(WeakHashMap<View, Boolean>())

    fun install(): Int = installDockHelper() + installDockOverlay() + installHotseatBody() + installHotseatEdge() +
        installFolderBackground() + installUnionOff() + installFolderEdge() + installFolderPanel() +
        installShadeDim()

    // Declared on the class itself or on a non-framework superclass, so a missing override never turns into a
    // hook on View.draw / ViewGroup.dispatchDraw (which would run for every view in the process).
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

    private fun hook(method: Method?, hooker: (Chain) -> Any?): Int =
        if (method != null && method.intercept(hooker) != null) 1 else 0

    // ----- dock ---------------------------------------------------------------------------------------------

    private fun installDockHelper(): Int =
        hook(HookEnv.findClass(DOCK_HELPER)?.declaredIn("drawRoundRect", 4)) { dockHelperDraw(it) }

    private fun dockHelperDraw(chain: Chain): Any? {
        if (!LauncherShapes.active || !GlassConfig.launcherDock) return chain.proceed()
        val helper = chain.thisObject
        val canvas = chain.args.getOrNull(0) as? Canvas ?: return chain.proceed()
        val hotseat = helper.field("hotSeat") as? View ?: return chain.proceed()
        val rect = helper.field("rectF") as? RectF ?: return chain.proceed()
        if (rect.isEmpty) return chain.proceed()
        val stockRadius = (helper.call("getThirdRadius") as? Number)?.toFloat()
        val radius = DockGlassShape.radius(hotseat, rect, stockRadius)
        if (DockGlassShape.hasOverlay(hotseat)) {
            // The overlay draws the body; the helper only supplies geometry for the edge pass.
            DockGlassShape.record(hotseat, rect.left, rect.top, rect.right, rect.bottom, radius)
            disableStockBlur(hotseat)
        } else {
            val drawn = Guard.run(TAG_DOCK_BODY, false) {
                DockGlassShape.bodyOnHelper(hotseat, canvas, rect, stockRadius)
                true
            }
            if (drawn) disableStockBlur(hotseat)
            if (!drawn) return chain.proceed()
            note("dock: glass body drawn from the helper")
        }
        // Stock pill = fillPaint + borderPaint inside this call.
        return if (LauncherShapes.stock) chain.proceed() else null
    }

    private fun installDockOverlay(): Int =
        hook(HookEnv.findClass(OVERLAY_LAYOUT)?.declaredIn("draw", 1)) { overlayDraw(it) }

    private fun overlayDraw(chain: Chain): Any? {
        val view = chain.thisObject as? View ?: return chain.proceed()
        // Only SmoothRoundWidgetLayout instances; other widgets keep their stock look.
        if (!view.javaClass.name.contains("SmoothRoundWidgetLayout")) return chain.proceed()
        val canvas = chain.args.firstOrNull() as? Canvas ?: return chain.proceed()
        if (!LauncherShapes.active || !GlassConfig.launcherDock) return chain.proceed()
        val hotseat = DockGlassShape.hotseatOf(view) ?: return chain.proceed()
        if (view.width < 8 || view.height < 8) return chain.proceed()
        val stockRadius = (view.field("mCornerRadius") as? Number)?.toFloat()
        val drawn = Guard.run(TAG_DOCK_BODY, false) {
            DockGlassShape.bodyOnOverlay(view, hotseat, canvas, stockRadius)
            true
        }
        if (!drawn) return chain.proceed()
        disableStockBlur(view)
        disableStockBlur(hotseat)
        Guard.run(TAG_DOCK_EDGE, Unit) { DockGlassShape.edgeOnOverlay(view, hotseat, canvas, stockRadius) }
        note("dock: glass drawn on the hotseat overlay")
        // The stock draw is the blur + liquid effect + mDefaultBgColor fill, nothing else.
        return if (LauncherShapes.stock) chain.proceed() else null
    }

    private fun installHotseatBody(): Int =
        hook(HookEnv.findClass(HOTSEAT)?.declaredIn("onDraw", 1)) { chain ->
            val result = chain.proceed()
            val view = chain.thisObject as? View
            val canvas = chain.args.firstOrNull() as? Canvas
            if (view != null && canvas != null && LauncherShapes.active && GlassConfig.launcherDock && view.javaClass.name.contains("Hotseat")) {
                Guard.run(TAG_HOTSEAT, Unit) { DockGlassShape.fallbackBody(view, canvas) }
            }
            result
        }

    private fun installHotseatEdge(): Int =
        hook(HookEnv.findClass(HOTSEAT)?.declaredIn("dispatchDraw", 1)) { chain ->
            val result = chain.proceed()
            val view = chain.thisObject as? View
            val canvas = chain.args.firstOrNull() as? Canvas
            if (view != null && canvas != null && LauncherShapes.active && GlassConfig.launcherDock && view.javaClass.name.contains("Hotseat")) {
                DockGlassShape.edge(view, canvas)
            }
            result
        }

    // ----- folder tile --------------------------------------------------------------------------------------

    // Both classes are hooked when both declare the method: TrFolderIcon overrides it, so hooking only the base
    // class never runs. The per-frame serial in the shape state keeps a super call from painting twice.
    private fun installFolderBackground(): Int {
        val methods = listOfNotNull(HookEnv.findClass(FOLDER_ICON_XOS), HookEnv.findClass(FOLDER_ICON))
            .mapNotNull { it.declaredIn("drawBackground", 1) }
            .distinct()
        note("folder: drawBackground hooks=${methods.size} classes=${methods.map { it.declaringClass.name }}")
        return methods.sumOf { hook(it) { chain -> folderBackground(chain) } }
    }

    private fun folderBackground(chain: Chain): Any? {
        val view = chain.thisObject as? View ?: return chain.proceed()
        val canvas = chain.args.firstOrNull() as? Canvas ?: return chain.proceed()
        if (!LauncherShapes.active || !GlassConfig.launcherFolder || !view.javaClass.name.contains("FolderIcon")) {
            FolderRimTrace.skip(
                view,
                "active=${LauncherShapes.active} live=${GlassConfig.liveGlass} " +
                    "folderIcon=${view.javaClass.name.contains("FolderIcon")} class=${view.javaClass.name}"
            )
            return chain.proceed()
        }
        FolderRimTrace.config(view)
        val handled = Guard.run(TAG_FOLDER_BODY, false) { FolderGlassShape.body(view, canvas) }
        FolderRimTrace.stock(view, handled)
        if (!handled) return chain.proceed()
        disableStockBlur(view)
        note("folder: glass drawn on the folder tile")
        return if (LauncherShapes.stock) chain.proceed() else null
    }

    // Without this XOS adds a TrUnionGaussianBlurHelper child that paints over the body and blurs the wallpaper a
    // second time.
    private fun installUnionOff(): Int =
        hook(HookEnv.findClass(FOLDER_ICON_XOS)?.declaredIn("isUnionEnable", 0)) { chain ->
            if (LauncherShapes.active && GlassConfig.launcherFolder && !LauncherShapes.stock) {
                note("folder: stock union effect disabled")
                false
            } else {
                chain.proceed()
            }
        }

    private fun installFolderEdge(): Int {
        val methods = listOfNotNull(HookEnv.findClass(FOLDER_ICON_XOS), HookEnv.findClass(FOLDER_ICON))
            .mapNotNull { it.declaredIn("dispatchDraw", 1) }
            .distinct()
        return methods.sumOf {
            hook(it) { chain ->
                val result = chain.proceed()
                val view = chain.thisObject as? View
                val canvas = chain.args.firstOrNull() as? Canvas
                if (view != null && canvas != null && LauncherShapes.active && GlassConfig.launcherFolder) FolderGlassShape.edge(view, canvas)
                result
            }
        }
    }

    // ----- shared -------------------------------------------------------------------------------------------

    // XOS's union blur is a RenderEffect / cross-window blur on the view itself, not something the skipped draw
    // call paints, so it has to be switched off explicitly for each replaced view (once per view).
    internal fun disableStockBlur(view: View) {
        if (LauncherShapes.stock || !stockBlurOff.add(view)) return
        Guard.run(TAG_BLUR, Unit) {
            val helper = HookEnv.findClass(BLUR_HELPER) ?: return@run
            helper.callStatic("disableCrossWindowBlur", view)
            helper.callStatic("disableUnionBlur", view)
            helper.callStatic("clearUnionRenderEffect", view)
            // Hide the stock (round) background drawable so it cannot show through the glass corners.
            view.background?.let { if (it.alpha != 0) it.alpha = 0 }
            note("stock blur switched off on ${view.javaClass.simpleName}")
        }
    }

    // The opened folder (the panel, not the home-screen tile) keeps the underlay attachment.
    private fun installFolderPanel(): Int {
        val attached = try {
            View::class.java.getDeclaredMethod("onAttachedToWindow").apply { isAccessible = true }
        } catch (_: Throwable) {
            null
        } ?: return 0
        return hook(attached) { chain ->
            val view = chain.thisObject as? View
            if (view != null && view.javaClass.name == FOLDER) attachFolderPanel(view)
            chain.proceed()
        }
    }

    private fun attachFolderPanel(view: View) {
        if (!GlassConfig.launcherFolder) return
        Guard.run(TAG_PANEL, Unit) {
            val panel = view.field("mBackground") as? View
            // The opened folder must blur the wallpaper only. XOS's union blur blurs whatever is behind the
            // panel (the home screen icons), so it is switched off here too and the glass underlay replaces it.
            listOfNotNull(view, panel).forEach { disableStockBlur(it) }
            listOfNotNull(view, panel).forEach { target ->
                if (ViewGlassUnderlay.isAttached(target)) return@forEach
                ViewGlassUnderlay.attach(
                    target,
                    LauncherShapes.FOLDER_SURFACE,
                    { GlassConfig.glassAvailable },
                    { GlassConfig.folderTint },
                    openEdges = false,
                    tintInGlass = true
                )
                note("folder panel: glass attached on ${target.javaClass.name}")
            }
        }
    }

    // ----- notification shade dim --------------------------------------------------------------------------

    // The launcher draws its own scrim under the notification shade, but it is a colour wash over the
    // workspace; a plain black layer on top of the launcher content dims everything, including white icons and
    // text, so the home screen stays readable behind the shade. The lockscreen is a SystemUI window stream, so
    // this never reaches it.
    private fun installShadeDim(): Int =
        hook(HookEnv.findClass(ROOT_VIEW)?.declaredIn("dispatchDraw", 1)) { chain ->
            val result = chain.proceed()
            val view = chain.thisObject as? View
            val canvas = chain.args.firstOrNull() as? Canvas
            if (view != null && canvas != null && GlassConfig.enabled) {
                Guard.run(TAG_SHADE, Unit) { drawShadeDim(view, canvas) }
            }
            result
        }

    private val shadePaint = Paint(Paint.ANTI_ALIAS_FLAG)

    private fun drawShadeDim(view: View, canvas: Canvas) {
        val strength = GlassConfig.launcherShadeDim
        if (strength <= 0f || view.width <= 0 || view.height <= 0) return
        val progress = shadeProgress(view)
        if (progress <= 0f) return
        val alpha = (progress * strength * OPAQUE).roundToInt().coerceIn(0, OPAQUE)
        if (alpha <= 0) return
        shadePaint.color = Color.argb(alpha, 0, 0, 0)
        canvas.drawRect(0f, 0f, view.width.toFloat(), view.height.toFloat(), shadePaint)
    }

    // Progress of the launcher's own shade scrim (0 closed .. 1 open). Read from the scrim paint when it is
    // reachable, then from the animated multiplier that drives it.
    private fun shadeProgress(root: View): Float {
        val scrim = root.field("mSysUiScrim") ?: root.field("mSysuiScrim")
        if (scrim != null) {
            (scrim.field("mSysuiScrimPaint") as? Paint)?.let { return it.alpha / OPAQUE.toFloat() }
            (scrim.call("getSysUIMultiplier")?.field("value") as? Number)?.let { return it.toFloat() }
        }
        (root.field("mSysuiScrimPaint") as? Paint)?.let { return it.alpha / OPAQUE.toFloat() }
        return 0f
    }

    private fun note(message: String) {
        if (logged.add(message)) HookEnv.log("LauncherGlass $message")
    }
}
