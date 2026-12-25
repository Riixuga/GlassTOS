package com.miko.ghost.xposed.launcher

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.graphics.BlendMode
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.SystemClock
import android.view.View
import android.view.animation.AccelerateInterpolator
import android.view.animation.DecelerateInterpolator
import com.miko.ghost.xposed.glass.ComposeLiquidGlass
import com.miko.ghost.xposed.hook.Guard
import com.miko.ghost.xposed.hook.HookEnv
import com.miko.ghost.xposed.hook.call
import com.miko.ghost.xposed.hook.callStatic
import com.miko.ghost.xposed.hook.field
import com.miko.ghost.xposed.hook.hookAll
import com.miko.ghost.xposed.hook.intercept
import com.miko.ghost.xposed.hook.proceedWithArgs
import com.miko.ghost.xposed.systemui.GlassConfig
import com.miko.ghost.xposed.systemui.ViewGlassUnderlay
import io.github.libxposed.api.XposedInterface.Chain
import java.lang.ref.Reference
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.roundToInt

// Hooks that swap the launcher's own dock pill and folder tiles for the glass shapes in LauncherShapes.
//
// Dock (com.android.launcher3.TrHotseat and helpers)
//   1. TrHotseatBackgroundHelper.drawRoundRect  records the pill radius, draws the body (when there is no
//      overlay) and skips the stock fillPaint + borderPaint.
//   2. SmoothRoundWidgetLayout.draw              the pill the phone really shows (mHotseatBgOverlay): body drawn
//      from the overlay's own canvas, stock blur switched off, stock draw skipped. Hotseat children only.
//   3. TrHotseat.onDraw (after)                  fallback body for builds with neither overlay nor helper.
//   4. blur guard                                XOS switches its union blur (a stock capsule) back on whenever the
//                                                launcher settles on the home page, so the switch-off is repeated
//                                                while the dock draws and the enable calls are vetoed for dock views.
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
    private const val TR_FOLDER = "com.transsion.xlauncher.folder.TrFolder"
    private const val FOLDER_XOS = "com.transsion.launcher3.allapps.newarch.folder.TrNewAZCategoryFolder"
    private const val FOLDER_ICON = "com.android.launcher3.folder.FolderIcon"
    private const val FOLDER_ICON_XOS = "com.android.launcher3.folder.TrFolderIcon"
    private const val PREVIEW_BACKGROUND = "com.android.launcher3.folder.PreviewBackground"
    private const val PREVIEW_BACKGROUND_XOS = "com.android.launcher3.folder.TrFolderPreviewBackground"
    private const val OVERLAY_LAYOUT = "com.transsion.launcher3.widgets.view.SmoothRoundWidgetLayout"
    private const val BLUR_HELPER = "com.transsion.launcher3.gaussian.TrUnionGaussianBlurHelper"
    private const val ROOT_VIEW = "com.android.launcher3.LauncherRootView"
    private const val UNION_PROXY = "com.transsion.hubsdk.api.view.TranUnionRenderEffectProxy"
    private const val DOCK_OVERLAY_TAG = "dock_blur_overlay"
    private const val TAG_BLUR_GUARD = "LauncherGlass.blurGuard"

    // Outer guards of the body passes. The inner drawView guards use the tags in DockGlassShape / FolderGlassShape.
    // When an outer guard trips, the stock drawing is handed back instead of leaving the dock or tile empty.
    private const val TAG_DOCK_BODY = "LauncherGlass.dock.body"
    private const val TAG_FOLDER_BODY = "LauncherGlass.folder.body"
    private const val TAG_FOLDER_EDGE = "LauncherGlass.folder.edge"
    private const val TAG_HOTSEAT = "LauncherGlass.hotseat"
    private const val TAG_BLUR = "LauncherGlass.blur"
    private const val TAG_PANEL = "LauncherGlass.panel"

    // The opened folder: a glass panel behind the icons, as big as the icon grid plus a margin. XOS opens its folders
    // in com.transsion.xlauncher.folder.TrFolder (a Folder through TrFolderStub), whose dispatchDraw calls
    // Folder.dispatchDraw, so one hook on Folder.dispatchDraw covers it. The panel is the transformed bounds of the
    // grid (mContent), so it grows with the open animation (the folder view or the grid is scaled / moved from the
    // folder icon), and it fades with it.
    private const val FOLDER_PANEL_PAD_DP = 14f
    private const val FOLDER_PANEL_RADIUS_DP = 32f
    private const val FOLDER_PANEL_KEY = 0x464f4c44
    // The glass panel grows in when the folder opens and shrinks out when it closes, from its own centre.
    private const val FOLDER_PANEL_OPEN_MS = 280L
    private const val FOLDER_PANEL_CLOSE_MS = 200L
    private const val FOLDER_PANEL_GROW_FROM = 0.55f
    private const val TAG_SHADE = "LauncherGlass.shade"

    private const val OPAQUE = 255

    // The stock blur is switched off again at most this often per view while the view keeps drawing.
    private const val BLUR_REASSERT_MS = 250L

    private val logged = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())

    // When the stock blur switch-off last ran for a view (uptimeMillis). UI thread only.
    private val blurOffAt = WeakHashMap<View, Long>()

    // Union render effect proxies: true = owned by a dock view. Shared with hook threads, so guarded.
    private val dockProxies = WeakHashMap<Any, Boolean>()

    fun install(): Int = installDockHelper() + installDockOverlay() + installHotseatBody() +
        installFolderBackground() + installUnionOff() + installFolderEdge() + installFolderPanel() + installFolderBody() +
        installShadeDim() + installBlurGuard() + installOverlayInit()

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

    // The 4-argument overload is the one TrHotseat.onDraw calls, but every drawRoundRect(Canvas, ...) on the helper
    // paints the same stock pill (fill + border), so they are all replaced. The per-frame serial in the shape state
    // keeps two overloads that call each other from painting the glass twice.
    private fun installDockHelper(): Int {
        val helper = HookEnv.findClass(DOCK_HELPER) ?: return 0
        val methods = (
            listOfNotNull(helper.declaredIn("drawRoundRect", 4)) +
                helper.declaredMethods.filter {
                    it.name == "drawRoundRect" && it.parameterTypes.firstOrNull() == Canvas::class.java
                }.onEach { it.isAccessible = true }
            ).distinct()
        note("dock: drawRoundRect hooks=${methods.size} params=${methods.map { it.parameterTypes.size }}")
        return methods.sumOf { method -> hook(method) { dockHelperDraw(it) } }
    }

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
            // The overlay draws the body; the helper only supplies the radius.
            DockGlassShape.record(hotseat, radius)
            disableStockBlur(hotseat)
        } else {
            val drawn = Guard.run(TAG_DOCK_BODY, false) {
                if (!DockGlassShape.bodyDrawnThisFrame(hotseat)) {
                    DockGlassShape.bodyOnHelper(hotseat, canvas, rect, stockRadius)
                }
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
        if (!LauncherShapes.active || !GlassConfig.launcherDock) {
            // The dock was kept alive while the glass was on. Without clearing it the launcher keeps repainting the
            // overlay (and capturing the display) at full rate for a pill that is no longer glass.
            ComposeLiquidGlass.keepAlive(view, false)
            return chain.proceed()
        }
        val hotseat = DockGlassShape.hotseatOf(view) ?: run {
            note("dock: overlay outside a hotseat (parent=${view.parent?.javaClass?.name}), stock kept")
            return chain.proceed()
        }
        if (view.width < 8 || view.height < 8) return chain.proceed()
        val stockRadius = (view.field("mCornerRadius") as? Number)?.toFloat()
        val drawn = Guard.run(TAG_DOCK_BODY, false) {
            DockGlassShape.bodyOnOverlay(view, hotseat, canvas, stockRadius)
            true
        }
        if (!drawn) {
            note("dock: overlay body failed, stock kept")
            return chain.proceed()
        }
        disableStockBlur(view)
        disableStockBlur(hotseat)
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

    // ----- folder tile --------------------------------------------------------------------------------------

    // Both classes are hooked when both declare the method: TrFolderIcon overrides it, so hooking only the base
    // class never runs. The per-frame serial in the shape state keeps a super call from painting twice.
    //
    // On XOS 17.3 nothing calls FolderIcon.drawBackground: the tile is registered as a delegated cell drawing
    // (PreviewBackground.delegateDrawing -> CellLayout.addDelegatedCellDrawing) and CellLayout.onDraw paints it
    // through PreviewBackground.drawUnderItem. That is why the folder count stayed at 0. drawBackground is kept for
    // builds that still call it, and the under-item pass both skips the stock tile and hands the body to
    // FolderIcon.dispatchDraw (see installFolderEdge).
    private fun installFolderBackground(): Int {
        val methods = listOfNotNull(HookEnv.findClass(FOLDER_ICON_XOS), HookEnv.findClass(FOLDER_ICON))
            .mapNotNull { it.declaredIn("drawBackground", 1) }
            .distinct()
        val underItem = listOfNotNull(HookEnv.findClass(PREVIEW_BACKGROUND_XOS), HookEnv.findClass(PREVIEW_BACKGROUND))
            .mapNotNull { it.declaredIn("drawUnderItem", 1) }
            .distinct()
        note(
            "folder: drawBackground hooks=${methods.size} classes=${methods.map { it.declaringClass.name }} " +
                "drawUnderItem hooks=${underItem.size} classes=${underItem.map { it.declaringClass.name }}"
        )
        return methods.sumOf { hook(it) { chain -> folderBackground(chain) } } +
            underItem.sumOf { hook(it) { chain -> folderUnderItem(chain) } }
    }

    // The stock preview background is painted by CellLayout before the folder icon itself draws. It is skipped while
    // the glass owns the tile, so the glass body drawn in dispatchDraw is the only background. `this` is the
    // PreviewBackground, not the view: the tile is mInvalidateDelegate (AOSP) or mInvalidateView (XOS).
    private fun folderUnderItem(chain: Chain): Any? {
        val background = chain.thisObject ?: return chain.proceed()
        if (!LauncherShapes.active || !GlassConfig.launcherFolder || LauncherShapes.stock) return chain.proceed()
        val owner = background.field("mInvalidateDelegate") ?: background.field("mInvalidateView")
        val view = owner as? View ?: return chain.proceed()
        if (!view.javaClass.name.contains("FolderIcon")) return chain.proceed()
        // Only once the tile knows its geometry: on the first frame the stock tile is drawn and the body pass paints
        // over it, which cannot leave an empty tile when the geometry cannot be read.
        if (!FolderGlassShape.prepared(view)) return chain.proceed()
        note("folder: stock preview background skipped")
        return null
    }

    private fun folderBackground(chain: Chain): Any? {
        val view = chain.thisObject as? View ?: return chain.proceed()
        val canvas = chain.args.firstOrNull() as? Canvas ?: return chain.proceed()
        if (!LauncherShapes.active || !GlassConfig.launcherFolder || !view.javaClass.name.contains("FolderIcon")) {
            // A tile that was kept alive by the glass path must be released when the folders page is switched off,
            // otherwise it keeps the launcher repainting (and the backdrop capture running) at full rate for nothing.
            ComposeLiquidGlass.keepAlive(view, false)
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

    // The body is drawn here, before the stock dispatchDraw runs the preview icons, because this is the only folder
    // entry point the home screen still calls (FolderIcon.drawBackground is dead on XOS 17.3) and the canvas is the
    // tile's own, which is the space PreviewBackground reports its offsets in. The edge pass stays after the icons.
    private fun installFolderEdge(): Int {
        val methods = listOfNotNull(HookEnv.findClass(FOLDER_ICON_XOS), HookEnv.findClass(FOLDER_ICON))
            .mapNotNull { it.declaredIn("dispatchDraw", 1) }
            .distinct()
        return methods.sumOf {
            hook(it) { chain ->
                val view = chain.thisObject as? View
                val canvas = chain.args.firstOrNull() as? Canvas
                if (view == null || canvas == null || !LauncherShapes.active || !GlassConfig.launcherFolder) {
                    return@hook chain.proceed()
                }
                val handled = Guard.run(TAG_FOLDER_BODY, false) { FolderGlassShape.body(view, canvas) }
                FolderRimTrace.stock(view, handled)
                if (handled) disableStockBlur(view) else FolderRimTrace.skip(view, "dispatchDraw body not resolved class=${view.javaClass.name}")
                val result = chain.proceed()
                Guard.run(TAG_FOLDER_EDGE, Unit) { FolderGlassShape.edge(view, canvas) }
                result
            }
        }
    }

    // ----- shared -------------------------------------------------------------------------------------------

    // XOS's union blur is a RenderEffect / cross-window blur on the view itself, not something the skipped draw
    // call paints, so it has to be switched off explicitly for each replaced view.
    //
    // It is not enough to do that once per view: XOS switches the union blur back on when the launcher settles (the
    // dock sitting still on the home page). That stock blur is a capsule, so at rest it showed through and the pill
    // snapped back from the glass corner shape to the capsule, while it kept following the corner slider whenever the
    // blur was paused (page scroll, dock shifted). The switch-off is therefore repeated while the view keeps
    // drawing, at most every BLUR_REASSERT_MS; installBlurGuard stops most re-enables before they happen.
    internal fun disableStockBlur(view: View) {
        if (LauncherShapes.stock) return
        val now = SystemClock.uptimeMillis()
        val last = blurOffAt[view]
        if (last != null && now - last < BLUR_REASSERT_MS) return
        blurOffAt[view] = now
        Guard.run(TAG_BLUR, Unit) {
            val helper = HookEnv.findClass(BLUR_HELPER) ?: return@run
            helper.callStatic("disableCrossWindowBlur", view)
            helper.callStatic("disableUnionBlur", view)
            helper.callStatic("clearUnionRenderEffect", view)
            // Hide the stock (round) background drawable so it cannot show through the glass corners.
            view.background?.let { if (it.alpha != 0) it.alpha = 0 }
            // The stock overlay can clip itself to its own rounded outline, which would cut the glass back to the
            // stock capsule. The glass draws its own shape, so the outline clip is dropped.
            if (view.javaClass.name.contains("SmoothRoundWidgetLayout") && view.clipToOutline) {
                view.clipToOutline = false
            }
            note("stock blur switched off on ${view.javaClass.simpleName}")
        }
    }

    // ----- blur guard ---------------------------------------------------------------------------------------

    // Veto for XOS re-enabling its own union blur on a dock view after we switched it off. Two entry points are
    // covered: the proxy the effect lives in (names taken from ClockUnionBlur) and the static enable-style methods of
    // the blur helper (found by shape, since only the disable names are known). Anything that is not a dock view
    // passes through untouched.
    private fun installBlurGuard(): Int {
        var hooks = 0
        HookEnv.findClass(UNION_PROXY)?.let { proxy ->
            hooks += proxy.hookAll("enableCrossWindowBlur") { proxyEnable(it, "enableCrossWindowBlur", false) }
            hooks += proxy.hookAll("enableBackdropBlur") { proxyEnable(it, "enableBackdropBlur", false) }
            hooks += proxy.hookAll("enableGlobalBlurRadius") { proxyEnable(it, "enableGlobalBlurRadius", true) }
            hooks += proxy.hookAll("enableLocalBlurRadius") { proxyEnable(it, "enableLocalBlurRadius", true) }
        }
        HookEnv.findClass(BLUR_HELPER)?.let { helper ->
            helper.declaredMethods.filter { isHelperEnable(it) }.forEach { method ->
                method.isAccessible = true
                val name = method.name
                val returnType = method.returnType
                hooks += hook(method) { helperEnable(it, name, returnType) }
                note("blur guard: hooked $name(${method.parameterTypes.joinToString { type -> type.simpleName }})")
            }
        }
        note("blur guard: $hooks hooks (proxy=${HookEnv.findClass(UNION_PROXY) != null})")
        return hooks
    }

    private val blurGuardOn: Boolean
        get() = LauncherShapes.active && GlassConfig.launcherDock && !LauncherShapes.stock

    private val enablePrefixes = listOf("enable", "set", "apply", "update", "start", "open", "show", "add", "attach", "init", "refresh")
    private val disableWords = listOf("disable", "clear", "remove", "release", "stop", "detach", "reset", "cancel", "destroy")

    private fun isHelperEnable(method: Method): Boolean {
        if (!Modifier.isStatic(method.modifiers)) return false
        val first = method.parameterTypes.firstOrNull() ?: return false
        if (!View::class.java.isAssignableFrom(first)) return false
        val name = method.name.lowercase()
        return enablePrefixes.any { name.startsWith(it) } && disableWords.none { name.contains(it) }
    }

    // TrHotseat.initHotseatOverlay tags the pill it adds "dock_blur_overlay" right after creating it, before the
    // overlay has a parent, so the tag is the reliable way to recognise it at any time.
    private fun isDockView(view: View): Boolean =
        view.tag == DOCK_OVERLAY_TAG || view.javaClass.name.contains("Hotseat") || DockGlassShape.hotseatOf(view) != null

    // SmoothRoundWidgetLayout.initializeBackground (run from the constructor and from every setGaussianEnable change)
    // calls setOutlineProvider(smooth round rect of mCornerRadius) + setClipToOutline(true). The RenderThread then
    // clips everything the overlay draws, our glass included, to the stock capsule, so a squarer corner is cut back
    // to the capsule. It runs again after the tag is set, so the dock overlay is fixed up here right after it.
    private fun installOverlayInit(): Int =
        hook(HookEnv.findClass(OVERLAY_LAYOUT)?.declaredIn("initializeBackground", 0)) { chain ->
            val result = chain.proceed()
            val view = chain.thisObject as? View
            if (view != null && view.tag == DOCK_OVERLAY_TAG && blurGuardOn) {
                Guard.run(TAG_BLUR_GUARD, Unit) {
                    if (view.clipToOutline) view.clipToOutline = false
                    blurOffAt.remove(view)
                    disableStockBlur(view)
                    note("dock: overlay outline clip dropped after initializeBackground")
                }
            }
            result
        }

    private fun helperEnable(chain: Chain, name: String, returnType: Class<*>): Any? {
        if (!blurGuardOn) return chain.proceed()
        val view = chain.args.firstOrNull() as? View ?: return chain.proceed()
        if (!isDockView(view)) return chain.proceed()
        note("dock: stock blur $name skipped on ${view.javaClass.simpleName}")
        return when (returnType) {
            Boolean::class.javaPrimitiveType -> false
            Int::class.javaPrimitiveType -> 0
            Long::class.javaPrimitiveType -> 0L
            Float::class.javaPrimitiveType -> 0f
            Double::class.javaPrimitiveType -> 0.0
            else -> null
        }
    }

    // `radius` calls keep the effect object but get a zero radius (the same thing ClockUnionBlur does); the plain
    // enable calls are dropped.
    private fun proxyEnable(chain: Chain, name: String, radius: Boolean): Any? {
        if (!blurGuardOn) return chain.proceed()
        val proxy = chain.thisObject ?: return chain.proceed()
        if (!isDockProxy(proxy)) return chain.proceed()
        note("dock: stock union blur $name vetoed")
        if (!radius) return null
        return chain.proceedWithArgs { args -> if (args.isNotEmpty() && args[0] is Float) args[0] = 0f }
    }

    // The proxy class is shared by every XOS view that uses a union render effect (widgets use
    // SmoothRoundWidgetLayout too, so that class name says nothing). The owner is read from the proxy's own fields
    // (the view it was built for); when that cannot be found only a Hotseat frame on the stack counts. This is the
    // secondary net: the helper-level hooks above see the view directly. Decided once per proxy instance.
    private fun isDockProxy(proxy: Any): Boolean {
        synchronized(dockProxies) { dockProxies[proxy] }?.let { return it }
        val owner = ownerView(proxy, 0)
        val dock = if (owner != null) {
            isDockView(owner)
        } else {
            Throwable().stackTrace.any { it.className.contains("Hotseat") }
        }
        synchronized(dockProxies) { dockProxies[proxy] = dock }
        note("blur guard: proxy ${proxy.javaClass.simpleName} owner=${owner?.javaClass?.simpleName ?: "unknown"} dock=$dock")
        return dock
    }

    // Looks for a View held by `target` (directly, through a Reference, or one object further down).
    private fun ownerView(target: Any, depth: Int): View? {
        var type: Class<*>? = target.javaClass
        while (type != null && type != Any::class.java) {
            for (field in type.declaredFields) {
                if (Modifier.isStatic(field.modifiers) || field.type.isPrimitive) continue
                val value = try {
                    field.isAccessible = true
                    field.get(target)
                } catch (_: Throwable) {
                    null
                } ?: continue
                if (value is View) return value
                if (value is Reference<*>) {
                    (value.get() as? View)?.let { return it }
                    continue
                }
                val name = value.javaClass.name
                if (depth < 1 && !name.startsWith("java.") && !name.startsWith("kotlin.")) {
                    ownerView(value, depth + 1)?.let { return it }
                }
            }
            type = type.superclass
        }
        return null
    }

    private class FolderPanelState {
        // Panel bounds in folder coordinates, captured once per open so scrolling or swiping the folder content
        // (scroll offsets, page slides, item scale animations) never moves the glass panel.
        val rect = RectF()
        var hasRect = false
        var progress = 0f
        var open = false
        var animator: ValueAnimator? = null
    }

    private val folderPanels = WeakHashMap<View, FolderPanelState>()
    private var folderPanelLogged = false

    // Grow in on open, shrink out on close. Called from the hooks on the launcher's open / close entry points.
    private fun startFolderPanelOpen(folder: View) {
        val state = folderPanels[folder] ?: FolderPanelState().also { folderPanels[folder] = it }
        if (state.open && (state.animator?.isRunning == true || state.progress > 0.99f)) return
        state.open = true
        // Measure again on the next draw so the panel uses the settled layout of this open.
        state.rect.setEmpty()
        state.hasRect = false
        animateFolderPanel(folder, state, 1f, FOLDER_PANEL_OPEN_MS, true)
    }

    private fun startFolderPanelClose(folder: View) {
        val state = folderPanels[folder] ?: return
        if (!state.open && state.animator?.isRunning == true) return
        state.open = false
        animateFolderPanel(folder, state, 0f, FOLDER_PANEL_CLOSE_MS, false)
    }

    private fun animateFolderPanel(folder: View, state: FolderPanelState, target: Float, durationMs: Long, opening: Boolean) {
        state.animator?.cancel()
        val start = state.progress.coerceIn(0f, 1f)
        val distance = kotlin.math.abs(target - start)
        if (distance < 0.001f) {
            state.progress = target
            if (target <= 0f) {
                state.hasRect = false
                state.rect.setEmpty()
            }
            if (folder.isAttachedToWindow) folder.invalidate()
            return
        }
        val anim = ValueAnimator.ofFloat(start, target)
        anim.duration = (durationMs * distance).toLong().coerceAtLeast(1L)
        anim.interpolator = if (opening) DecelerateInterpolator(1.8f) else AccelerateInterpolator(1.6f)
        anim.addUpdateListener { animation ->
            state.progress = (animation.animatedValue as? Float) ?: target
            if (folder.isAttachedToWindow) folder.invalidate()
        }
        anim.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) {
                if (state.animator !== animation) return
                state.animator = null
                state.progress = target
                if (target <= 0f) {
                    state.hasRect = false
                    state.rect.setEmpty()
                }
                if (folder.isAttachedToWindow) folder.invalidate()
            }
        })
        state.animator = anim
        anim.start()
    }

    private fun installFolderBody(): Int {
        var hooks = 0
        hooks += hook(HookEnv.findClass(FOLDER)?.declaredIn("dispatchDraw", 1)) { chain ->
            val view = chain.thisObject as? View
            val canvas = chain.args.firstOrNull() as? Canvas
            if (view != null && canvas != null && LauncherShapes.active && GlassConfig.launcherFolder) {
                Guard.run(TAG_PANEL, Unit) { drawFolderPanel(view, canvas) }
            }
            chain.proceed()
        }
        // Open / close entry points of the launcher folder (XOS TrFolder and plain AOSP Folder).
        val folderClasses = listOfNotNull(HookEnv.findClass(FOLDER), HookEnv.findClass(TR_FOLDER)).distinct()
        val openMethods = (
            folderClasses.mapNotNull { it.declaredIn("animateOpen", 0) } +
                listOfNotNull(HookEnv.findClass(TR_FOLDER)?.declaredIn("openFolder", 1)) +
                listOfNotNull(HookEnv.findClass(FOLDER)?.declaredIn("animateOpen", 2))
            ).distinct()
        hooks += openMethods.sumOf { method ->
            hook(method) { chain ->
                (chain.thisObject as? View)?.let { folder ->
                    if (!isCategoryFolder(folder)) Guard.run(TAG_PANEL, Unit) { startFolderPanelOpen(folder) }
                }
                chain.proceed()
            }
        }
        val closeMethods = folderClasses.flatMap { cls ->
            listOfNotNull(
                cls.declaredIn("onCloseBefore", 0),
                cls.declaredIn("handleClose", 1),
                cls.declaredIn("doCloseFolder", 0)
            )
        }.distinct()
        hooks += closeMethods.sumOf { method ->
            hook(method) { chain ->
                (chain.thisObject as? View)?.let { folder ->
                    if (!isCategoryFolder(folder)) Guard.run(TAG_PANEL, Unit) { startFolderPanelClose(folder) }
                }
                chain.proceed()
            }
        }
        note("folder panel: open hooks=${openMethods.size} close hooks=${closeMethods.size}")
        // Folder.onDispatchDraw paints the stock rounded panel (Folder.mBackground, a GradientDrawable) over the
        // folder before the icons. The glass panel is drawn in dispatchDraw, so while the folder page is active the
        // stock panel is skipped: it would both cover the glass and leave the system background behind the icons.
        val onDraw = listOfNotNull(HookEnv.findClass(FOLDER), HookEnv.findClass(FOLDER_XOS))
            .mapNotNull { it.declaredIn("onDispatchDraw", 1) }
            .distinct()
        hooks += onDraw.sumOf { method ->
            hook(method) { chain ->
                val view = chain.thisObject as? View
                val canvas = chain.args.firstOrNull() as? Canvas
                if (view != null && canvas != null && LauncherShapes.active && GlassConfig.launcherFolder &&
                    !LauncherShapes.stock && !isCategoryFolder(view)
                ) {
                    // Return the canvas itself: Folder.dispatchDraw passes this result to super.dispatchDraw, so
                    // returning null makes the children (the icons) fail to draw. Skipping the call only drops the
                    // stock rounded background.
                    canvas
                } else {
                    chain.proceed()
                }
            }
        }
        return hooks
    }

    private fun isCategoryFolder(folder: View): Boolean =
        folder.javaClass.name.endsWith("TrNewAZCategoryFolder")

    // Bounds of `child` in `folder`'s own coordinates, walking every view between them. XOS opens folders in
    // TrFolder, where mContent (CellLayout) sits inside a ScrollView and a FrameLayout, so its own left/top is
    // relative to the wrong parent and put the glass panel too high. Scroll offsets and the open/close transform
    // of each level are followed too.
    private fun boundsInFolder(folder: View, child: View, out: RectF): Boolean {
        if (child.width <= 0 || child.height <= 0 || child.visibility != View.VISIBLE) return false
        out.set(0f, 0f, child.width.toFloat(), child.height.toFloat())
        var current: View = child
        while (current !== folder) {
            val parent = current.parent as? View ?: return false
            // Layout position only: the child matrices (page slide, item scale) are ignored so the panel keeps the
            // same resting bounds. Scroll offsets are read only at capture time, before any swipe changes them.
            out.offset(current.left - parent.scrollX.toFloat(), current.top - parent.scrollY.toFloat())
            current = parent
        }
        return true
    }

    private fun folderContentBounds(folder: View, out: RectF): Boolean {
        // The stock background is a GradientDrawable (not a View), so the panel is built from the content views.
        // Regular folders expose mContent (the icon grid; on TrFolder the CellLayout grid). Category folders
        // (TrNewAZCategoryFolder) have no mContent; the page view spans the whole opened folder.
        var first = true
        fun include(view: View?) {
            if (view == null || !boundsInFolder(folder, view, folderPanelPart)) return
            if (first) {
                out.set(folderPanelPart)
                first = false
            } else {
                out.union(folderPanelPart)
            }
        }
        include(folder.field("mContent") as? View)
        include(folder.field("categoryPagedView") as? View)
        if (first) include(folder.field("contentRoot") as? View)
        return !first
    }

    private val folderPanelPart = RectF()

    private fun drawFolderPanel(folder: View, canvas: Canvas) {
        if (!LauncherShapes.active || !GlassConfig.launcherFolder) return
        // Only the home-screen folder (TrFolder / Folder) gets the glass panel. The App Library category folder
        // (TrNewAZCategoryFolder) keeps its stock panel and all of its icons.
        if (isCategoryFolder(folder)) return
        val state = folderPanels[folder] ?: FolderPanelState().also {
            // No open hook seen (other build): show the panel as before, without an entry animation.
            it.open = true
            it.progress = 1f
            folderPanels[folder] = it
        }
        if (!state.open && state.progress <= 0.001f) return
        disableStockBlur(folder)
        val rect = state.rect
        // Capture the resting bounds once per open. Later scrolls, page swipes and item animations change the
        // content transforms, but the cached rect keeps the panel still.
        if (!state.hasRect) {
            if (!folderContentBounds(folder, rect)) return
            val captureDensity = folder.resources.displayMetrics.density
            val capturePad = FOLDER_PANEL_PAD_DP * captureDensity
            rect.inset(-capturePad, -capturePad)
            if (folder.width > 0 && folder.height > 0) {
                rect.intersect(0f, 0f, folder.width.toFloat(), folder.height.toFloat())
            }
            if (rect.width() < 8f || rect.height() < 8f) {
                rect.setEmpty()
                return
            }
            state.hasRect = true
        }
        val progress = state.progress.coerceIn(0f, 1f)
        if (progress <= 0.001f) return
        val alpha = folder.alpha.coerceIn(0f, 1f) * progress
        if (alpha <= 0.01f) return
        val density = folder.resources.displayMetrics.density
        val radius = minOf(FOLDER_PANEL_RADIUS_DP * density, rect.width() / 2f, rect.height() / 2f)
        val surface = GlassConfig.surface(LauncherShapes.FOLDER_SURFACE)
        val tint = Color.argb(
            (GlassConfig.folderTint * LauncherShapes.TINT_SCALE * OPAQUE).roundToInt().coerceIn(0, OPAQUE),
            0,
            0,
            0
        )
        ComposeLiquidGlass.keepAlive(folder, true)
        // drawView takes view-local coordinates: it adds the folder's screen position itself, and the canvas of a
        // view's dispatchDraw already carries the folder's open/close scale and translation. So the rect from
        // folderContentBounds is used as-is; the glass then sits exactly behind the icons.
        val scale = FOLDER_PANEL_GROW_FROM + (1f - FOLDER_PANEL_GROW_FROM) * progress
        val centerX = rect.centerX()
        val centerY = rect.centerY()
        val layer = canvas.save()
        if (scale != 1f) {
            canvas.translate(centerX, centerY)
            canvas.scale(scale, scale)
            canvas.translate(-centerX, -centerY)
        }
        val drawn = try {
            ComposeLiquidGlass.drawView(
                folder,
                canvas,
                rect.left,
                rect.top,
                rect.width(),
                rect.height(),
                FloatArray(8) { radius },
                surface.blurRadiusPx,
                tint,
                surface.style,
                alpha,
                key = FOLDER_PANEL_KEY
            )
        } finally {
            canvas.restoreToCount(layer)
        }
        if (!folderPanelLogged) {
            folderPanelLogged = true
            HookEnv.log("LauncherGlass: folder panel on ${folder.javaClass.name} ${rect.width().roundToInt()}x${rect.height().roundToInt()} drawn=$drawn anim=${state.progress}")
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

    // Two dims are drawn from the launcher root's dispatchDraw.
    //  - Launcher dim (Glass style page): always on while above 0, darkens only what the launcher paints.
    //  - Shade dim (Launcher page): the launcher draws its own scrim under the notification shade, but it is a colour
    //    wash over the workspace; a plain black layer on top of the launcher content dims everything, including white
    //    icons and text, so the home screen stays readable behind the shade. The lockscreen is a SystemUI window
    //    stream, so this never reaches it.
    private fun installShadeDim(): Int =
        hook(HookEnv.findClass(ROOT_VIEW)?.declaredIn("dispatchDraw", 1)) { chain ->
            val view = chain.thisObject as? View
            val canvas = chain.args.firstOrNull() as? Canvas
            if (view == null || canvas == null || !GlassConfig.enabled) return@hook chain.proceed()

            // Launcher dim: everything the launcher draws (icons, folders, dock, widgets, search, all of it) goes
            // through one layer, and a black layer is laid over it with SRC_ATOP, which only touches pixels the
            // launcher actually painted. The wallpaper behind the launcher window is not part of it and keeps its
            // brightness (it has its own Wallpaper dim page). A plain black rect over the whole root, as before, dimmed
            // the wallpaper too.
            val dim = GlassConfig.launcherDim
            var layer = -1
            if (dim > 0f && view.width > 0 && view.height > 0) {
                layer = Guard.run(TAG_SHADE, -1) {
                    canvas.saveLayer(0f, 0f, view.width.toFloat(), view.height.toFloat(), null)
                }
            }
            val result = try {
                chain.proceed()
            } finally {
                if (layer >= 0) {
                    Guard.run(TAG_SHADE, Unit) { drawLauncherDim(view, canvas, dim) }
                    canvas.restoreToCount(layer)
                }
            }
            Guard.run(TAG_SHADE, Unit) { drawShadeDim(view, canvas) }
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

    private val launcherDimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { blendMode = BlendMode.SRC_ATOP }

    private fun drawLauncherDim(view: View, canvas: Canvas, strength: Float) {
        val alpha = (strength * OPAQUE).roundToInt().coerceIn(0, OPAQUE)
        if (alpha <= 0) return
        launcherDimPaint.color = Color.argb(alpha, 0, 0, 0)
        canvas.drawRect(0f, 0f, view.width.toFloat(), view.height.toFloat(), launcherDimPaint)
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

    internal fun note(message: String) {
        if (logged.add(message)) HookEnv.log("LauncherGlass $message")
    }
}
