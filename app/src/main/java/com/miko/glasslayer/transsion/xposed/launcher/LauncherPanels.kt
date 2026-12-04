package com.miko.glasslayer.transsion.xposed.launcher

import android.content.res.ColorStateList
import android.graphics.Color
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import com.miko.glasslayer.transsion.data.source.PrefKeys
import com.miko.glasslayer.transsion.xposed.hook.Guard
import com.miko.glasslayer.transsion.xposed.hook.HookEnv
import com.miko.glasslayer.transsion.xposed.hook.call
import com.miko.glasslayer.transsion.xposed.hook.callStatic
import com.miko.glasslayer.transsion.xposed.hook.field
import com.miko.glasslayer.transsion.xposed.hook.intercept
import com.miko.glasslayer.transsion.xposed.systemui.GlassConfig
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap

// Glass for the launcher surfaces that are not the dock or the home-screen folder tiles:
//
//   1. the home screen "Search" pill        (QsbWidgetHostView, the hotseat QSB widget)
//   2. the App Library search pill          (OSLiquidSearchBar inside AZSearchBar)
//   3. the App Library category folders     (TrCategoryFolderIconContainer cards, and the opened
//                                            TrNewAZCategoryFolder panel)
//   4. the AI Suggestions folder            (kept from the earlier version, name based)
//
// Each one gets a GlassPills shape (LauncherPills.kt): liquid glass body as the view's background plus the
// GlassSheet edge as its foreground, the same two passes the dock and the folder tiles use.
//
// The blur and the faux glass on the App Library are NOT stock XOS, they come from the `applib` mod that is
// patched into this launcher build. Switched off here (KILL_MOD_BLUR):
//   - AppLibBlur.onAnimationUpdate   RenderEffect blur animated onto the library content
//   - AppLibTop.eff                  the progressive blur strip at the top of the library (RuntimeShader)
//   - AppLibDrag.blurNow             the gaussian scene blur started while the library is dragged open
// and the mod's own pill styling is replaced: AppLibCat.bar2 sets a GradientDrawable background and an
// AppLibGlow foreground on the search pill container, and TrCategoryFolderIconContainer.<init> does the same on
// every category card. GlassPills keeps those drawables as the "stock" look and swaps them for the glass.
//
// Class names were read from the launcher dex (XOS Launcher 17.3.0.505). Nothing here hooks a draw method; the
// views are picked up when they attach to the window (a framework method) and after the mod's own setup calls.
// Every attach is logged ("LauncherPanels: ...") and the view tree of the Search pill is logged once, so a miss
// can be traced in the LSPosed log (filter "LauncherPanels").
object LauncherPanels {

    private const val TAG = "LauncherPanels"

    // Set to false to leave the mod's blur alone (glass then sits on top of it).
    private const val KILL_MOD_BLUR = true

    private val QSB_HOSTS = arrayOf(
        "com.android.launcher3.qsb.QsbWidgetHostView",
        "com.transsion.launcher3.qsb.QsbWidgetHostView",
        "com.transsion.launcher3.qsb.TrQsbWidgetHostView"
    )
    private const val LIQUID_SEARCH_BAR = "com.transsion.widgetsliquid.view.OSLiquidSearchBar"
    private const val AZ_SEARCH_BAR = "com.transsion.launcher3.allapps.AZSearchBar"
    private const val CATEGORY_CARD =
        "com.transsion.launcher3.allapps.newarch.category.TrCategoryFolderIconContainer"
    private const val CATEGORY_FOLDER = "com.transsion.launcher3.allapps.newarch.folder.TrNewAZCategoryFolder"
    private const val BLUR_HELPER = "com.transsion.launcher3.gaussian.TrUnionGaussianBlurHelper"
    private const val FOLDER_CONTENT_ROOT = "az_category_folder_content_root"
    private const val PAGE_INDICATOR_WRAPPER = "com.transsion.launcher3.pageindicators.PageIndicatorWrapper"

    // The App Library mod (com.transsion.launcher3.applib)
    private const val MOD_CAT = "com.transsion.launcher3.applib.AppLibCat"
    private const val MOD_BLUR = "com.transsion.launcher3.applib.AppLibBlur"
    private const val MOD_TOP = "com.transsion.launcher3.applib.AppLibTop"
    private const val MOD_DRAG = "com.transsion.launcher3.applib.AppLibDrag"
    private const val MOD_LIBRARY_VIEW = "com.transsion.launcher3.applib.AppLibraryView"

    // A view only counts as "the pill" when it covers at least this share of the remote root.
    private const val SURFACE_COVERAGE = 0.5f
    private const val SURFACE_DEPTH = 3
    private const val TREE_DEPTH = 4
    private const val MAX_ATTEMPTS = 6

    private enum class Kind { SEARCH_PILL, PAGE_INDICATOR, LIBRARY_BAR, LIBRARY_CARD, LIBRARY_PANEL, MOD_TOP, SUGGESTIONS }

    private val SUGGESTIONS = arrayOf(
        "AiSuggestion",
        "SuggestionWidget",
        "SuggestionChildWidgetHostView",
        "SuggestionFolder"
    )

    private val attempts = WeakHashMap<View, Int>()
    private val blurOff = Collections.newSetFromMap(WeakHashMap<View, Boolean>())
    private val ownedBars = Collections.newSetFromMap(WeakHashMap<View, Boolean>())
    private val pageIndicatorTextColors = WeakHashMap<TextView, ColorStateList>()
    private val dumped = Collections.newSetFromMap(WeakHashMap<View, Boolean>())
    private val logged = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())

    fun install(): Int = installAttach() +
            installWidgetUpdate() +
            installUnionGate() +
            installBarSetup() +
            installLibraryTiles() +
            installModBlurOff() +
            installPageIndicator()

    fun refresh() = GlassPills.refresh()

    private fun modBlurOff(): Boolean = KILL_MOD_BLUR && GlassConfig.enabled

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
        val host = QSB_HOSTS.firstNotNullOfOrNull { HookEnv.findClass(it) } ?: return 0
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

    // AppLibCat.bar2(bar) is where the mod restyles the search pill (its own GradientDrawable background and
    // AppLibGlow foreground, shadow off). It can run after the bar is attached, so the glass is applied again
    // right after it.
    private fun installBarSetup(): Int {
        val cat = HookEnv.findClass(MOD_CAT) ?: return 0
        val method = cat.declaredMethods.firstOrNull { it.name == "bar2" && it.parameterTypes.size == 1 }
            ?: return 0
        return if (method.intercept { chain ->
                val result = chain.proceed()
                (chain.args.firstOrNull() as? View)?.let { bar -> bar.post { probe(bar) } }
                result
            } != null
        ) 1 else 0
    }

    // The standalone App Library view (AppLibraryView, the mod's own screen) builds its category tiles in code and
    // gives each one a GradientDrawable background.
    private fun installLibraryTiles(): Int {
        val type = HookEnv.findClass(MOD_LIBRARY_VIEW) ?: return 0
        val method = type.declaredMethods.firstOrNull { it.name == "makeTile" && it.parameterTypes.size == 1 }
            ?: return 0
        return if (method.intercept { chain ->
                val tile = chain.proceed()
                (tile as? View)?.let { view ->
                    Guard.run("$TAG.tile", Unit) {
                        glassOn(view, PrefKeys.LAUNCHER_APP_LIBRARY, { GlassConfig.launcherAppLibraryTint }, false, true)
                    }
                }
                tile
            } != null
        ) 1 else 0
    }

    // The mod's blur. Each hook skips the original while the module is on, so nothing blurs the library and the
    // glass reads the real backdrop.
    private fun installModBlurOff(): Int {
        var count = 0

        // RenderEffect blur animated onto a view (AppLibBlur.v) when the library opens or search is used.
        // Kept alive (not killed) so the blur fades in on enter and fades out on exit instead of popping.
        // Only the top strip and the drag scene blur are dropped, which are the ones that fight the glass.
        HookEnv.findClass(MOD_BLUR)
            ?.declaredMethods
            ?.firstOrNull { it.name == "onAnimationUpdate" }
            ?.let { method ->
                if (method.intercept { chain ->
                        chain.proceed()
                    } != null
                ) count++
            }

        // Progressive blur strip at the top of the library (two RuntimeShader passes chained as a RenderEffect).
        // Kept (not killed) so the built-in top blur / fade remains; glass sits on top of it.
        HookEnv.findClass(MOD_TOP)
            ?.declaredMethods
            ?.firstOrNull { it.name == "eff" && it.parameterTypes.size == 2 }
            ?.let { method ->
                if (method.intercept { chain ->
                        chain.proceed()
                    } != null
                ) count++
            }

        // Gaussian scene blur started while the library is dragged open.
        HookEnv.findClass(MOD_DRAG)
            ?.declaredMethods
            ?.firstOrNull { it.name == "blurNow" && it.parameterTypes.isEmpty() }
            ?.let { method ->
                if (method.intercept { chain ->
                        chain.proceed()
                    } != null
                ) count++
            }
        return count
    }

    // The home-screen page indicator (PageIndicatorWrapper, a FrameLayout) paints its own stock blur bitmap
    // (pillRebuildBlur / blurBitmap) behind the pill. Disable that rebuild while glass is on and apply the
    // GlassTOS glass to the real pill background (mPillBg) instead of the whole wrapper.
    private fun installPageIndicator(): Int {
        val cls = HookEnv.findClass(PAGE_INDICATOR_WRAPPER) ?: return 0
        var count = 0

        // makePillBg(ctx) creates the pill background view that is later stored in mPillBg.
        cls.declaredMethods.firstOrNull { it.name == "makePillBg" && it.parameterTypes.size == 1 }
            ?.let { method ->
                if (method.intercept { chain ->
                        val result = chain.proceed()
                        (result as? View)?.let { view ->
                            Guard.run("$TAG.pageIndicator", Unit) {
                                stockBlurOff(view)
                                glassOn(view, PrefKeys.LAUNCHER_SEARCH, { GlassConfig.launcherSearchTint }, true)
                            }
                        }
                        result
                    } != null
                ) count++
            }

        // initGlassPill() is the launcher's own glass setup; run our glass right after it so mPillBg exists.
        cls.declaredMethods.firstOrNull { it.name == "initGlassPill" && it.parameterTypes.isEmpty() }
            ?.let { method ->
                if (method.intercept { chain ->
                        val result = chain.proceed()
                        val wrapper = chain.thisObject as? View
                        wrapper?.let { w ->
                            Guard.run("$TAG.pageIndicator", Unit) {
                                stockBlurOff(w)
                                val pillBg = try { w.field("mPillBg") as? View } catch (_: Throwable) { null }
                                if (pillBg != null) {
                                    stockBlurOff(pillBg)
                                    glassOn(pillBg, PrefKeys.LAUNCHER_SEARCH, { GlassConfig.launcherSearchTint }, true)
                                }
                            }
                        }
                        result
                    } != null
                ) count++
            }

        // pillRebuildBlur() rebuilds the stock blur bitmap; skip it while glass is on so the stock blur never
        // shows behind / over the glass.
        cls.declaredMethods.firstOrNull { it.name == "pillRebuildBlur" && it.parameterTypes.isEmpty() }
            ?.let { method ->
                if (method.intercept { chain ->
                        if (GlassConfig.enabled) {
                            // skip stock blur rebuild entirely
                        } else {
                            chain.proceed()
                        }
                    } != null
                ) count++
            }

        return count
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
            QSB_HOSTS.any { name -> type.isOrExtends(name) } ||
                type.simpleName.contains("Qsb", ignoreCase = true) ||
                type.simpleName.contains("SearchPill", ignoreCase = true) -> Kind.SEARCH_PILL
            type.simpleName.contains("PageIndicator", ignoreCase = true) ||
                type.simpleName.contains("WorkspaceIndicator", ignoreCase = true) ||
                type.simpleName.contains("DotsIndicator", ignoreCase = true) ||
                (type.simpleName.contains("Indicator", ignoreCase = true) && type.simpleName.contains("Page", ignoreCase = true)) ||
                type.simpleName.contains("SpringPage", ignoreCase = true) -> Kind.PAGE_INDICATOR
            type.isOrExtends(CATEGORY_CARD) -> Kind.LIBRARY_CARD
            type.isOrExtends(CATEGORY_FOLDER) -> Kind.LIBRARY_PANEL
            type.isOrExtends(LIQUID_SEARCH_BAR) && azBarOf(view) != null -> Kind.LIBRARY_BAR
            type.isOrExtends(MOD_TOP) -> Kind.MOD_TOP
            SUGGESTIONS.any { type.simpleName.contains(it) } -> Kind.SUGGESTIONS
            run {
                val resName = try { view.resources.getResourceEntryName(view.id) } catch (_: Throwable) { null }
                resName != null && (resName.contains("indicator", ignoreCase = true))
            } -> Kind.PAGE_INDICATOR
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
            Kind.SEARCH_PILL -> if (!GlassConfig.launcherSearch) return
            Kind.LIBRARY_BAR, Kind.LIBRARY_CARD, Kind.LIBRARY_PANEL -> if (!GlassConfig.launcherAppLibrary) return
            Kind.SUGGESTIONS -> if (!GlassConfig.launcherSuggestions) return
            else -> Unit
        }
        when (kind) {
            Kind.SEARCH_PILL -> applySearchPill(view)
            Kind.PAGE_INDICATOR -> applyPageIndicator(view)
            Kind.LIBRARY_BAR -> applyLibraryBar(view)
            Kind.LIBRARY_CARD -> applyLibraryCard(view)
            Kind.LIBRARY_PANEL -> applyLibraryPanel(view)
            Kind.MOD_TOP -> { /* keep the built-in top blur strip; glass draws over it */ }
            Kind.SUGGESTIONS -> {
                // The AI Suggestions widget paints on a child that is smaller than its host; resolve the real
                // surface instead of glassing the whole host (which made the shape too big).
                // Lock the stock blur off on the host (and its ancestors) so the original background blur can no
                // longer pop in behind the glass; the content blur is gated by the user toggle below.
                stockBlurOff(view)
                var parent = view.parent
                repeat(3) {
                    (parent as? View)?.let { stockBlurOff(it) }
                    parent = (parent as? View)?.parent
                }
                val root = if (view is ViewGroup && view.childCount > 0) view.getChildAt(0) else null
                val surface = root?.let { surfaceIn(it) }
                    ?: (view.takeIf { it.background != null } ?: backgroundChild(view, 3))
                    ?: return
                stockBlurOff(surface)
                if (!GlassConfig.launcherSuggestionsContentBlur) stockBlurOff(surface)
                glassOn(surface, PrefKeys.LAUNCHER_SUGGESTIONS, { GlassConfig.launcherSuggestionsTint }, false)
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
        // none does (the pill is an ImageView or a custom drawn view) the root itself becomes the pill.
        val surface = surfaceIn(root) ?: root
        stockBlurOff(host)
        stockBlurOff(root)
        stockBlurOff(surface)
        glassOn(surface, PrefKeys.LAUNCHER_SEARCH, { GlassConfig.launcherSearchTint }, true)
    }

    private fun brightenPageIndicatorText(view: View) {
        fun walk(v: View) {
            if (v is TextView) {
                if (!pageIndicatorTextColors.containsKey(v)) pageIndicatorTextColors[v] = v.textColors
                // Slightly dimmed white so the search label matches the (still dark) magnifier icon beside it.
                v.setTextColor(Color.argb(200, 255, 255, 255))
            } else if (v is ViewGroup) {
                for (index in 0 until v.childCount) v.getChildAt(index)?.let(::walk)
            }
        }
        walk(view)
    }

    private fun applyPageIndicator(view: View) {
        stockBlurOff(view)
        var parent = view.parent
        repeat(3) {
            (parent as? View)?.let { stockBlurOff(it) }
            parent = (parent as? View)?.parent
        }
        // PageIndicatorWrapper carries its own stock blur bitmap (pillRebuildBlur) and a separate pill
        // background view (mPillBg). Glass goes on the pill background, not the whole wrapper; the stock
        // blur rebuild is disabled by installPageIndicator() above.
        if (view.javaClass.name == PAGE_INDICATOR_WRAPPER) {
            val pillBg = try { view.field("mPillBg") as? View } catch (_: Throwable) { null }
            if (pillBg != null) {
                stockBlurOff(pillBg)
                glassOn(pillBg, PrefKeys.LAUNCHER_SEARCH, { GlassConfig.launcherSearchTint }, true)
                if (GlassConfig.enabled) brightenPageIndicatorText(pillBg)
            }
            if (GlassConfig.enabled) brightenPageIndicatorText(view)
            return
        }
        // Only the large main pill gets glass. Small indicator pills that appear while swiping are left stock.
        if (view.width < 120 || view.height < 24) return
        // Page indicator is a small pill; always draw the glass as a capsule so it shows even when the
        // view carries its own (opaque) stock background.
        glassOn(view, PrefKeys.LAUNCHER_SEARCH, { GlassConfig.launcherSearchTint }, true)
        if (GlassConfig.enabled) brightenPageIndicatorText(view)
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

    // ----- App Library search pill --------------------------------------------------------------------------------

    // The pill is OSLiquidSearchBar.getEditTextContainer(); the mod resizes it (AppLibPill) between the full width
    // bar and the short pill with the Cancel button, the glass follows because it is drawn from the view's size.
    private fun applyLibraryBar(bar: View) {
        // App Library search pill stays stock (no glass).
    }

    // Child 0 of the container is the stock liquid layer (a plain View with its own default fill and union blur).
    // Content (the EditText, icons) is a ViewGroup or TextView and is left alone.
    private fun hideLiquidFill(container: View) {
        container.call("setDefaultBgColor", Color.TRANSPARENT)
        container.call("setShowShadow", false)
        stockBlurOff(container)
        val group = container as? ViewGroup ?: return
        val fill = group.getChildAt(0) ?: return
        if (fill is ViewGroup || fill is TextView) return
        fill.call("setDefaultBgColor", Color.TRANSPARENT)
        stockBlurOff(fill)
        if (fill.alpha != 0f) fill.alpha = 0f
    }

    // ----- App Library category folders ---------------------------------------------------------------------------

    // Category card: the mod sets a GradientDrawable (cardCornerRadius, cardBgColor) and an AppLibGlow foreground.
    private fun applyLibraryCard(card: View) {
        stockBlurOff(card)
        val radius = (card.field("cardCornerRadius") as? Number)?.toFloat()
        glassOn(card, PrefKeys.LAUNCHER_APP_LIBRARY, { GlassConfig.launcherAppLibraryTint }, false, true, radius)
    }

    // The opened category folder. Its panel is the FrameLayout with the id az_category_folder_content_root; the
    // first child (az_category_folder_scrim) is the full screen dim and must not get glass.
    private fun applyLibraryPanel(folder: View) {
        val id = folder.resources.getIdentifier(FOLDER_CONTENT_ROOT, "id", folder.context.packageName)
        if (id == 0) return
        val panel = folder.findViewById<View>(id) ?: return
        stockBlurOff(folder)
        stockBlurOff(panel)
        glassOn(panel, PrefKeys.LAUNCHER_APP_LIBRARY, { GlassConfig.launcherAppLibraryTint }, false)
    }

    // ----- shared -------------------------------------------------------------------------------------------------

    private fun glassOn(
        target: View,
        surfaceKey: String,
        tint: () -> Float,
        capsule: Boolean,
        thin: Boolean = false,
        radiusPx: Float? = null
    ): Boolean {
        if (target.width <= 0 || target.height <= 0) {
            retry(target) { glassOn(target, surfaceKey, tint, capsule, thin, radiusPx) }
            return false
        }
        GlassPills.attach(target, surfaceKey, tint, capsule, thin, radiusPx)
        attempts.remove(target)
        note("$surfaceKey glass on ${target.javaClass.name}${if (capsule) " (capsule)" else ""}")
        return true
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
            view.setRenderEffect(null)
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
