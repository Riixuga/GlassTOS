package com.miko.glasslayer.transsion.xposed.launcher

import android.graphics.Color
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import com.miko.glasslayer.transsion.data.source.PrefKeys
import com.miko.glasslayer.transsion.xposed.hook.Guard
import com.miko.glasslayer.transsion.xposed.hook.HookEnv
import com.miko.glasslayer.transsion.xposed.hook.call
import com.miko.glasslayer.transsion.xposed.hook.callStatic
import com.miko.glasslayer.transsion.xposed.hook.intercept
import com.miko.glasslayer.transsion.xposed.systemui.GlassConfig
import com.miko.glasslayer.transsion.xposed.systemui.ViewGlassUnderlay
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap

// Glass for the launcher surfaces that are not the dock or the home-screen folder tiles:
//
//   1. the home screen "Search" pill        (QsbWidgetHostView, the hotseat QSB widget)
//   2. the App Library search bar           (OSLiquidSearchBar inside AZSearchBar)
//   3. the App Library category folders     (TrCategoryFolderIconContainer cards, and the opened
//                                            TrNewAZCategoryFolder panel)
//   4. the AI Suggestions folder            (kept from the earlier version, name based)
//
// The class names below were read from the launcher dex (XOS Launcher 17.3.0.505, the build that ships the
// `com.transsion.launcher3.applib` package). Nothing here hooks a draw method: the views are picked up when they
// are attached to the window (a framework method, so obfuscation cannot hide it) and ViewGlassUnderlay draws
// the glass under their stock background, replacing the stock fill.
//
// Facts taken from the dex:
//   - TrCategoryFolderIconContainer.<init> calls setBackground(GradientDrawable(cardCornerRadius, cardBgColor))
//     and setForeground(AppLibGlow). The background is exactly what ViewGlassUnderlay needs. AppLibGlow is a
//     faux rim from the App Library patch (setAlpha is a no-op and nothing reads it back), so it is removed
//     while glass is on, otherwise the card would get two rims.
//   - AZSearchBar inflates liquid_search_bar_layout when the liquid flag is on: an OSLiquidSearchBar whose pill is
//     getEditTextContainer() (OSLiquidContainerRootLayout). Child 0 of that container is the stock liquid layer
//     (class v02, a plain View with getUnionEffect()). It is hidden and its union blur is switched off.
//     AZSearchBar.enableOSLiquidSearchBarUnionBlur(true) is forced to false while glass owns the bar.
//   - The home Search pill is an AppWidgetHostView (QsbWidgetHostView). The pill itself is part of the remote
//     views, which arrive after the host is attached, so QsbWidgetHostView.updateAppWidget is hooked and the
//     host is probed again after every update.
//
// Every attach is logged ("LauncherPanels: ...") and the view tree of the Search pill is logged once, so a miss
// can be traced in the LSPosed log (filter "LauncherPanels").
object LauncherPanels {

    private const val TAG = "LauncherPanels"

    private const val QSB_HOST = "com.android.launcher3.qsb.QsbWidgetHostView"
    private const val LIQUID_SEARCH_BAR = "com.transsion.widgetsliquid.view.OSLiquidSearchBar"
    private const val AZ_SEARCH_BAR = "com.transsion.launcher3.allapps.AZSearchBar"
    private const val CATEGORY_CARD =
        "com.transsion.launcher3.allapps.newarch.category.TrCategoryFolderIconContainer"
    private const val CATEGORY_FOLDER = "com.transsion.launcher3.allapps.newarch.folder.TrNewAZCategoryFolder"
    private const val APP_LIBRARY_VIEW = "com.transsion.launcher3.applib.AppLibraryView"
    private const val APP_LIB_GLOW = "com.transsion.launcher3.applib.AppLibGlow"
    private const val BLUR_HELPER = "com.transsion.launcher3.gaussian.TrUnionGaussianBlurHelper"
    private const val FOLDER_CONTENT_ROOT = "az_category_folder_content_root"

    // The pill is drawn with a radius far above half its height; ViewGlassDrawable clamps it to half the short
    // side, which gives a full capsule for any size.
    private const val PILL_RADIUS = 10_000f

    // A view only counts as "the pill" when it covers at least this share of the remote root.
    private const val SURFACE_COVERAGE = 0.5f
    private const val SURFACE_DEPTH = 3
    private const val TREE_DEPTH = 4
    private const val MAX_ATTEMPTS = 6

    private enum class Kind { SEARCH_PILL, LIBRARY_BAR, LIBRARY_CARD, LIBRARY_PANEL, SUGGESTIONS }

    private val SUGGESTIONS = arrayOf(
        "AiSuggestion",
        "SuggestionWidget",
        "SuggestionChildWidgetHostView",
        "SuggestionFolder"
    )

    private val attempts = WeakHashMap<View, Int>()
    private val pills = WeakHashMap<View, GradientDrawable>()
    private val blurOff = Collections.newSetFromMap(WeakHashMap<View, Boolean>())
    private val ownedBars = Collections.newSetFromMap(WeakHashMap<View, Boolean>())
    private val dumped = Collections.newSetFromMap(WeakHashMap<View, Boolean>())
    private val logged = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())

    fun install(): Int = installAttach() + installWidgetUpdate() + installUnionGate() + installLibraryTiles()

    // ----- hooks ------------------------------------------------------------------------------------------------

    // onAttachedToWindow is a framework method, so it can be hooked without knowing any obfuscated name. It runs
    // for every view the launcher attaches; classify() is a cheap class-name walk.
    private fun installAttach(): Int {
        val method = try {
            View::class.java.getDeclaredMethod("onAttachedToWindow").apply { isAccessible = true }
        } catch (_: Throwable) {
            null
        } ?: return 0
        return if (method.intercept { chain ->
                (chain.thisObject as? View)?.let { probe(it) }
                chain.proceed()
            } != null
        ) 1 else 0
    }

    // The Search pill lives in the widget's remote views. They are inflated after the host is attached and replaced
    // on every widget update, so the host is probed again once each update has finished.
    private fun installWidgetUpdate(): Int {
        val host = HookEnv.findClass(QSB_HOST) ?: return 0
        val method = host.declaredMethods.firstOrNull { it.name == "updateAppWidget" && it.parameterTypes.size == 1 }
            ?: return 0
        return if (method.intercept { chain ->
                val result = chain.proceed()
                (chain.thisObject as? View)?.let { view -> view.post { probe(view) } }
                result
            } != null
        ) 1 else 0
    }

    // XOS turns the union blur of the liquid search bar back on whenever the bar is shown. While glass owns the
    // bar that would put a second blur layer under the glass, so the argument is forced to false.
    private fun installUnionGate(): Int {
        val bar = HookEnv.findClass(AZ_SEARCH_BAR) ?: return 0
        val method = bar.declaredMethods.firstOrNull {
            it.name == "enableOSLiquidSearchBarUnionBlur" && it.parameterTypes.size == 1
        } ?: return 0
        return if (method.intercept { chain ->
                val view = chain.thisObject as? View
                if (GlassConfig.enabled && view != null && ownedBars.contains(view)) {
                    chain.proceed(arrayOf<Any?>(false))
                } else {
                    chain.proceed()
                }
            } != null
        ) 1 else 0
    }

    // The standalone App Library view (AppLibraryView, the patch's own screen) builds its category tiles in code.
    // Each tile gets a GradientDrawable background, which is what ViewGlassUnderlay needs.
    private fun installLibraryTiles(): Int {
        val type = HookEnv.findClass(APP_LIBRARY_VIEW) ?: return 0
        val method = type.declaredMethods.firstOrNull { it.name == "makeTile" && it.parameterTypes.size == 1 }
            ?: return 0
        return if (method.intercept { chain ->
                val tile = chain.proceed()
                (tile as? View)?.let { view ->
                    Guard.run("$TAG.tile", Unit) {
                        dropStockGlow(view)
                        glassOn(view, PrefKeys.LAUNCHER_APP_LIBRARY, { GlassConfig.launcherAppLibraryTint }, false)
                    }
                }
                tile
            } != null
        ) 1 else 0
    }

    // ----- probing ----------------------------------------------------------------------------------------------

    private fun probe(view: View) {
        if (!GlassConfig.enabled) return
        val kind = classify(view) ?: return
        if (view.width <= 0 || view.height <= 0) {
            // Still zero-sized right after attach; retry a few times once the layout pass is done.
            retry(view) { probe(view) }
            return
        }
        attempts.remove(view)
        Guard.run("$TAG.${kind.name}", Unit) { apply(kind, view) }
    }

    private fun classify(view: View): Kind? {
        val type = view.javaClass
        return when {
            type.isOrExtends(QSB_HOST) -> Kind.SEARCH_PILL
            type.isOrExtends(CATEGORY_CARD) -> Kind.LIBRARY_CARD
            type.isOrExtends(CATEGORY_FOLDER) -> Kind.LIBRARY_PANEL
            type.isOrExtends(LIQUID_SEARCH_BAR) && azBarOf(view) != null -> Kind.LIBRARY_BAR
            SUGGESTIONS.any { type.simpleName.contains(it) } -> Kind.SUGGESTIONS
            else -> null
        }
    }

    private fun Class<*>.isOrExtends(name: String): Boolean {
        var current: Class<*>? = this
        while (current != null && current != View::class.java) {
            if (current.name == name) return true
            current = current.superclass
        }
        return false
    }

    // The liquid search bar is also used by other screens (widget picker, settings); only the one under the
    // App Library's AZSearchBar is touched.
    private fun azBarOf(view: View): View? {
        var parent = view.parent
        var depth = 0
        while (parent is View && depth < 5) {
            if (parent.javaClass.isOrExtends(AZ_SEARCH_BAR)) return parent
            parent = parent.parent
            depth++
        }
        return null
    }

    private fun apply(kind: Kind, view: View) {
        when (kind) {
            Kind.SEARCH_PILL -> applySearchPill(view)
            Kind.LIBRARY_BAR -> applyLibraryBar(view)
            Kind.LIBRARY_CARD -> {
                dropStockGlow(view)
                glassOn(view, PrefKeys.LAUNCHER_APP_LIBRARY, { GlassConfig.launcherAppLibraryTint }, false)
            }

            Kind.LIBRARY_PANEL -> applyLibraryPanel(view)
            Kind.SUGGESTIONS -> {
                val target = view.takeIf { it.background != null } ?: backgroundChild(view, 2) ?: return
                glassOn(target, PrefKeys.LAUNCHER_SUGGESTIONS, { GlassConfig.launcherSuggestionsTint }, false)
            }
        }
    }

    // ----- home screen Search pill --------------------------------------------------------------------------------

    private fun applySearchPill(host: View) {
        val group = host as? ViewGroup ?: return
        val root = group.getChildAt(0)
        if (root == null || root.width <= 0 || root.height <= 0) {
            // The remote views have not been inflated or laid out yet; updateAppWidget probes again.
            retry(host) { probe(host) }
            return
        }
        dumpOnce(host)
        // The pill is whichever view of the remote tree carries the background and covers most of the root. When
        // none does (the pill is an ImageView or a custom drawn view) the root itself gets a capsule instead.
        val surface = surfaceIn(root)
        val tint = { GlassConfig.launcherSearchTint }
        if (surface != null) {
            glassOn(surface, PrefKeys.LAUNCHER_SEARCH, tint, false)
        } else {
            glassOn(root, PrefKeys.LAUNCHER_SEARCH, tint, true)
        }
    }

    private fun surfaceIn(root: View): View? {
        val minArea = root.width.toFloat() * root.height.toFloat() * SURFACE_COVERAGE
        var level: List<View> = listOf(root)
        var depth = 0
        while (level.isNotEmpty() && depth <= SURFACE_DEPTH) {
            val next = ArrayList<View>()
            for (view in level) {
                if (view.background != null && view.width.toFloat() * view.height.toFloat() >= minArea) return view
                if (view is ViewGroup) {
                    for (index in 0 until view.childCount) view.getChildAt(index)?.let { next.add(it) }
                }
            }
            level = next
            depth++
        }
        return null
    }

    private fun dumpOnce(root: View) {
        if (!dumped.add(root)) return
        val out = StringBuilder("$TAG: view tree of ${root.javaClass.name} ${root.width}x${root.height}")
        fun walk(view: View, depth: Int) {
            if (depth > TREE_DEPTH) return
            out.append('\n').append("  ".repeat(depth + 1))
                .append(view.javaClass.name).append(' ')
                .append(view.width).append('x').append(view.height)
                .append(" bg=").append(view.background?.javaClass?.simpleName)
            if (view is ViewGroup) {
                for (index in 0 until view.childCount) view.getChildAt(index)?.let { walk(it, depth + 1) }
            }
        }
        walk(root, 0)
        HookEnv.log(out.toString())
    }

    // ----- App Library search bar -------------------------------------------------------------------------------

    private fun applyLibraryBar(bar: View) {
        val container = bar.call("getEditTextContainer") as? View ?: bar
        if (container.width <= 0 || container.height <= 0) {
            retry(bar) { probe(bar) }
            return
        }
        azBarOf(bar)?.let { ownedBars.add(it) }
        hideLiquidFill(container)
        dropStockGlow(container)
        glassOn(container, PrefKeys.LAUNCHER_APP_LIBRARY, { GlassConfig.launcherAppLibraryTint }, true)
    }

    // Child 0 of the container is the stock liquid layer (a plain View with its own default fill and union blur).
    // Content (the EditText, icons) is a ViewGroup or TextView and is left alone.
    private fun hideLiquidFill(container: View) {
        container.call("setDefaultBgColor", Color.TRANSPARENT)
        val group = container as? ViewGroup ?: return
        val fill = group.getChildAt(0) ?: return
        if (fill is ViewGroup || fill is TextView) return
        fill.call("setDefaultBgColor", Color.TRANSPARENT)
        stockBlurOff(fill)
        stockBlurOff(container)
        if (fill.alpha != 0f) fill.alpha = 0f
    }

    // ----- App Library category folders ---------------------------------------------------------------------------

    // The opened category folder. Its panel is the FrameLayout with the id az_category_folder_content_root; the
    // first child (az_category_folder_scrim) is the full screen dim and must not get glass.
    private fun applyLibraryPanel(folder: View) {
        val id = folder.resources.getIdentifier(FOLDER_CONTENT_ROOT, "id", folder.context.packageName)
        if (id == 0) return
        val panel = folder.findViewById<View>(id) ?: return
        if (panel.background == null) return
        stockBlurOff(folder)
        stockBlurOff(panel)
        glassOn(panel, PrefKeys.LAUNCHER_APP_LIBRARY, { GlassConfig.launcherAppLibraryTint }, false)
    }

    // ----- shared -------------------------------------------------------------------------------------------------

    // pill = true: the view has no usable background, so a black capsule drawable (never attached to the view)
    // supplies the shape and the tint, and ViewGlassUnderlay draws the glass in that shape.
    private fun glassOn(target: View, surfaceKey: String, tint: () -> Float, pill: Boolean): Boolean {
        if (ViewGlassUnderlay.isAttached(target)) return true
        if (!pill && target.background == null) return false
        if (target.width <= 0 || target.height <= 0) {
            retry(target) { glassOn(target, surfaceKey, tint, pill) }
            return false
        }
        ViewGlassUnderlay.attach(
            target,
            surfaceKey,
            { GlassConfig.enabled },
            tint,
            openEdges = false,
            tintInGlass = true,
            source = if (pill) ::pillFor else null
        )
        attempts.remove(target)
        note("$surfaceKey glass attached to ${target.javaClass.name}${if (pill) " (capsule)" else ""}")
        return true
    }

    private fun pillFor(view: View): Drawable = pills.getOrPut(view) {
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = PILL_RADIUS
            setColor(Color.BLACK)
        }
    }

    // AppLibGlow is the patch's own rim/glow foreground. The glass draws its own rim, so the faux one goes.
    private fun dropStockGlow(view: View) {
        val foreground = view.foreground ?: return
        if (foreground.javaClass.name == APP_LIB_GLOW) {
            view.foreground = null
            note("stock AppLibGlow removed from ${view.javaClass.simpleName}")
        }
    }

    // XOS's union blur is a RenderEffect / cross-window blur on the view itself. It would sit behind the glass
    // and read as a second, grey panel. Once per view.
    private fun stockBlurOff(view: View) {
        if (!blurOff.add(view)) return
        Guard.run("$TAG.blur", Unit) {
            val helper = HookEnv.findClass(BLUR_HELPER) ?: return@run
            helper.callStatic("disableCrossWindowBlur", view)
            helper.callStatic("disableUnionBlur", view)
            helper.callStatic("clearUnionRenderEffect", view)
            note("stock blur switched off on ${view.javaClass.simpleName}")
        }
    }

    private fun retry(view: View, block: () -> Unit) {
        val count = attempts[view] ?: 0
        if (count >= MAX_ATTEMPTS) return
        attempts[view] = count + 1
        view.post(block)
    }

    private fun backgroundChild(view: View, depth: Int): View? {
        if (depth <= 0 || view !is ViewGroup) return null
        for (index in 0 until view.childCount) {
            val child = view.getChildAt(index) ?: continue
            if (child.background != null) return child
            backgroundChild(child, depth - 1)?.let { return it }
        }
        return null
    }

    private fun note(message: String) {
        if (logged.add(message)) HookEnv.log("$TAG: $message")
    }
}
