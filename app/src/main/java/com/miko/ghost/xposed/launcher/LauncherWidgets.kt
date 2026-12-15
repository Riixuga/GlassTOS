package com.miko.ghost.xposed.launcher

import android.appwidget.AppWidgetHostView
import android.graphics.Canvas
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.RectF
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import com.miko.ghost.data.source.PrefKeys
import com.miko.ghost.xposed.glass.ComposeLiquidGlass
import com.miko.ghost.xposed.glass.LiquidGlassStyle
import com.miko.ghost.xposed.hook.Guard
import com.miko.ghost.xposed.hook.HookEnv
import com.miko.ghost.xposed.hook.call
import com.miko.ghost.xposed.hook.callStatic
import com.miko.ghost.xposed.hook.field
import com.miko.ghost.xposed.hook.intercept
import com.miko.ghost.xposed.systemui.GlassConfig
import io.github.libxposed.api.XposedInterface.Chain
import java.lang.reflect.Method
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.min
import kotlin.math.roundToInt

// Glass for the home-screen widgets that the launcher draws itself. Settings: the Widget page (Launcher tab).
//
//   - the backmost panel of the AI Suggestions widget (SuggestionLauncherAppWidgetHostView / SuggestionWidgetHostViewV2),
//     the one that stays visible while the cards slide: always module glass while the launcher glass is on;
//   - every widget background, when the Widget page is on: the clock, the calendar, the Spotify card and the other
//     cards inside the Suggestions widget, and any other widget host on the home screen.
//
// All of them sit inside a com.transsion.launcher3.widgets.view.SmoothRoundWidgetLayout, which is where XOS paints the
// card:
//
//   - AI Suggestions: getContentView() builds the layout with setGaussianEnable(true) + setLiquidEffectEnable(true),
//     i.e. XOS's own union blur, its dynamic blend colour (widget_suggestion_bg_color) and its liquid rim
//     (SmoothRoundLiquidDrawable, drawn in onDrawForeground).
//   - Widgets whose rendered view paints a solid fill over the whole card (the clock's cream/black ColorDrawable, the
//     calendar's black/white rounded fill) never show the layout's own effects, so there is no glass at all.
//
// SmoothRoundWidgetLayout.dispatchDraw calls setBackgroundColor(mDefaultBgColor) on every frame while the gaussian
// feature is off, so a background drawable on the layout would be replaced right away. The glass is therefore drawn
// from a hook on SmoothRoundWidgetLayout.draw instead (the same method the dock overlay uses):
//
//   before the stock draw : liquid glass body (ComposeLiquidGlass.drawView) clipped to the layout's corner radius
//   after the stock draw  : GlassSheet edge pass (bevel, sheen, glint), over the content
//
// and the stock look is switched off on the layout once: setDefaultBgColor(0), setGaussianEnable(false) (which also
// clears the union render effect), refreshLiquidEffect(false) and the TrUnionGaussianBlurHelper disable calls. The
// hooks below the draw hook keep XOS from switching those back on while the glass owns the layout. Switching the page
// off hands everything back (default fill colour, gaussian flag, liquid rim, the stock fill).
//
// The stock fill is the widget's own background: black in dark mode, white in light mode. It is taken off the
// rendered view (solid ColorDrawable / solid GradientDrawable that covers the card) and the glass takes the same job
// with a black wash in dark mode and a white one in light mode.
//
// Which layouts are "owned" is decided once per layout, from its ancestors: inside a Suggestions host the host's own
// getSmoothRoundWidgetLayout() is the backmost panel and every other SmoothRoundWidgetLayout is a card; inside any other
// widget host it is the host's own layout. The dock overlay and everything else outside a widget host is never touched.
//
// Log lines (filter "LauncherWidgets"): which layout was taken, what was switched off, and the view tree of the first
// rendered widget, so a leftover opaque layer can be located.
object LauncherWidgets {

    private const val TAG = "LauncherWidgets"
    private const val TAG_BODY = "LauncherWidgets.body"
    private const val TAG_EDGE = "LauncherWidgets.edge"
    private const val TAG_PREPARE = "LauncherWidgets.prepare"
    private const val TAG_RESTORE = "LauncherWidgets.restore"

    private const val SMOOTH_ROUND = "com.transsion.launcher3.widgets.view.SmoothRoundWidgetLayout"
    private const val SUGGESTION_HOST =
        "com.transsion.launcher3.widgets.suggestion.SuggestionLauncherAppWidgetHostView"
    private const val SUGGESTION_HOST_V2 = "com.transsion.launcher3.widgets.suggestion.SuggestionWidgetHostViewV2"
    private const val BLUR_HELPER = "com.transsion.launcher3.gaussian.TrUnionGaussianBlurHelper"
    private const val STOCK_FILL_COLOR = "widget_suggestion_bg_color"
    private const val HOST_SEARCH_DEPTH = 10

    // The stock fill is dark in dark mode (black wash) and light in light mode (white wash). The white wash is a bit
    // stronger than the black wash of the other launcher surfaces. The slider is still 0..100.
    private const val LIGHT_TINT_SCALE = 0.6f

    // A rendered view (or a child of it) counts as "the cream fill" when it is a ColorDrawable and covers at least this
    // share of the widget.
    private const val FILL_COVERAGE = 0.9f
    private const val FILL_DEPTH = 2
    private const val FALLBACK_RADIUS_DP = 24f
    private const val TREE_DEPTH = 4
    private const val TREE_LOG_LIMIT = 8
    private const val MIN_FILL_ALPHA = 0.08f

    private enum class Kind {
        // The panel behind the cards of the AI Suggestions widget (visible while sliding to the next widget).
        BACKMOST,

        // The background of one widget.
        WIDGET
    }

    private const val SURFACE_KEY = PrefKeys.LAUNCHER_WIDGETS

    private class Owner(val kind: Kind) {
        val sheet = GlassSheet()
        val rect = RectF()

        // True while the stock gaussian / liquid rim / fill of the layout is switched off by us.
        var prepared = false

        // What the layout had before, to hand it back.
        var wasGaussian: Boolean? = null
        var hadLiquid = false

        // The rendered children that were already looked at, and the fills taken off them.
        val stripped: MutableSet<View> = Collections.newSetFromMap(WeakHashMap<View, Boolean>())
        val stockFills = WeakHashMap<View, Drawable>()

        // Fills that stay but are made translucent (any drawable that covers the whole card: a bitmap, a vector, a
        // layered shape): drawable -> its own alpha. The stock fill is the black / white wash.
        val dimmed = WeakHashMap<Drawable, Int>()
        val dimmedImages = WeakHashMap<android.widget.ImageView, Int>()
    }

    private val owners: MutableMap<View, Owner> = Collections.synchronizedMap(WeakHashMap<View, Owner>())
    private val rejected: MutableSet<View> =
        Collections.synchronizedSet(Collections.newSetFromMap(WeakHashMap<View, Boolean>()))
    private val blurOff: MutableSet<View> = Collections.newSetFromMap(WeakHashMap<View, Boolean>())
    private val logged: MutableSet<String> = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
    private val treeLogged = java.util.concurrent.atomic.AtomicInteger(0)
    private val main = Handler(Looper.getMainLooper())

    fun install(): Int = installDraw() + installGates()

    fun refresh() {
        main.post {
            val views = synchronized(owners) { owners.keys.toList() }
            views.forEach { it.invalidate() }
        }
    }

    // ----- hooks ------------------------------------------------------------------------------------------------

    // Declared on the class itself or on a non-framework superclass, so a missing override never becomes a hook on
    // View.draw (which would run for every view in the process).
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

    private fun installDraw(): Int {
        val method = HookEnv.findClass(SMOOTH_ROUND)?.declaredIn("draw", 1) ?: return 0
        return if (method.intercept { chain -> layoutDraw(chain) } != null) 1 else 0
    }

    // XOS switches the liquid rim and the gaussian blur back on from several places (the icon liquid setting, the
    // theme, the page transitions). While the glass owns a layout those calls are forced to false.
    private fun installGates(): Int {
        val type = HookEnv.findClass(SMOOTH_ROUND) ?: return 0
        var count = 0
        for (name in arrayOf("setLiquidEffectEnable", "refreshLiquidEffect", "setGaussianEnable")) {
            val method = type.declaredMethods.firstOrNull {
                it.name == name && it.parameterTypes.size == 1 && it.parameterTypes[0] == java.lang.Boolean.TYPE
            } ?: continue
            method.isAccessible = true
            val hooked = method.intercept { chain ->
                val view = chain.thisObject as? View
                val owner = view?.let { owners[it] }
                if (owner != null && owner.prepared && enabled(owner.kind)) {
                    chain.proceed(arrayOf<Any?>(false))
                } else {
                    chain.proceed()
                }
            }
            if (hooked != null) count++
        }
        return count
    }

    // ----- draw -------------------------------------------------------------------------------------------------

    private fun layoutDraw(chain: Chain): Any? {
        val view = chain.thisObject as? View ?: return chain.proceed()
        val canvas = chain.args.firstOrNull() as? Canvas ?: return chain.proceed()
        val owner = ownerOf(view) ?: return chain.proceed()
        if (!enabled(owner.kind)) {
            restore(view, owner)
            return chain.proceed()
        }
        if (view.width < 8 || view.height < 8) return chain.proceed()

        prepare(view, owner)
        if (owner.kind == Kind.WIDGET) stripWidgetFills(view, owner)

        val rect = owner.rect
        rect.set(0f, 0f, view.width.toFloat(), view.height.toFloat())
        val radius = radiusOf(view, rect)
        val style = styleOf(view, owner, rect)
        val drawn = Guard.run(TAG_BODY, false) {
            drawBody(view, canvas, owner, rect, radius, style)
            true
        }
        // The glass shader already draws the rim, the glare and the shade. The extra GlassSheet edge pass that used to
        // follow here drew a second rim over it, which read as a doubled, heavy border next to the tiles and the dock.
        if (!drawn) note("widget body not drawn yet (no backdrop frame)")
        return chain.proceed()
    }

    private fun drawBody(
        view: View,
        canvas: Canvas,
        owner: Owner,
        rect: RectF,
        radius: Float,
        style: LiquidGlassStyle
    ) {
        val surface = GlassConfig.surface(SURFACE_KEY)
        val tint = if (owner.dimmed.isEmpty()) washOf(view) else Color.TRANSPARENT
        // The launcher is drawn straight over the wallpaper, so the backdrop has to keep refreshing while it is idle.
        ComposeLiquidGlass.keepAlive(view, true)
        val live = ComposeLiquidGlass.drawView(
            view,
            canvas,
            rect.left,
            rect.top,
            rect.width(),
            rect.height(),
            // drawView wants 8 values (x and y per corner).
            FloatArray(8) { radius },
            surface.blurRadiusPx,
            tint,
            style,
            key = "$TAG.${owner.kind.name}".hashCode(),
            shape = null
        )
        if (!live) owner.sheet.drawBody(canvas, rect, radius, null)
    }

    private fun alphaOf(fraction: Float): Int = (fraction * 255f).roundToInt().coerceIn(0, 255)

    // Black wash in dark mode, white wash in light mode: the colour of the stock widget background it replaces.
    private fun washOf(view: View): Int {
        val night = (view.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        return if (night) {
            Color.argb(alphaOf(GlassConfig.launcherWidgetsTint * LauncherShapes.TINT_SCALE), 0, 0, 0)
        } else {
            Color.argb(alphaOf(GlassConfig.launcherWidgetsTint * LIGHT_TINT_SCALE), 255, 255, 255)
        }
    }

    private fun styleOf(view: View, owner: Owner, rect: RectF): LiquidGlassStyle {
        // Same rim as the tiles and the dock: the surface style, untouched.
        return GlassConfig.surface(SURFACE_KEY).style
    }

    // SmoothRoundWidgetLayout.getCornerRadius() is the radius the launcher clips the card to.
    private fun radiusOf(view: View, rect: RectF): Float {
        val stock = (view.call("getCornerRadius") as? Number)?.toFloat() ?: 0f
        val half = min(rect.width(), rect.height()) * 0.5f
        val value = if (stock > 0f) stock else FALLBACK_RADIUS_DP * view.resources.displayMetrics.density
        return value.coerceIn(0f, half)
    }

    // The backmost Suggestions panel is always glass while the launcher glass is on (it is what the user sees while
    // sliding between widgets, with the Widget page off as well). The widget backgrounds follow the Widget page.
    private fun enabled(kind: Kind): Boolean = LauncherShapes.active && when (kind) {
        Kind.BACKMOST -> true
        Kind.WIDGET -> GlassConfig.launcherWidgets
    }

    // ----- ownership --------------------------------------------------------------------------------------------

    private fun ownerOf(view: View): Owner? {
        owners[view]?.let { return it }
        if (rejected.contains(view)) return null
        val owner = classify(view)
        if (owner == null) {
            rejected.add(view)
        } else {
            owners[view] = owner
            note("${owner.kind} widget: glass owns ${view.javaClass.name} ${view.width}x${view.height}")
        }
        return owner
    }

    private fun classify(view: View): Owner? {
        var suggestion: View? = null
        var host: View? = null
        var parent = view.parent
        var depth = 0
        while (parent is View && depth < HOST_SEARCH_DEPTH) {
            val ancestor: View = parent
            val type = ancestor.javaClass
            if (suggestion == null && (type.isOrExtends(SUGGESTION_HOST) || type.isOrExtends(SUGGESTION_HOST_V2))) {
                suggestion = ancestor
            }
            if (host == null && ancestor is AppWidgetHostView) host = ancestor
            parent = ancestor.parent
            depth++
        }
        if (suggestion != null) {
            return if (suggestion.call("getSmoothRoundWidgetLayout") === view) Owner(Kind.BACKMOST) else Owner(Kind.WIDGET)
        }
        val own = host ?: return null
        return if (own.call("getSmoothRoundWidgetLayout") === view || view.parent === own) Owner(Kind.WIDGET) else null
    }

    private fun Class<*>.isOrExtends(name: String): Boolean {
        var current: Class<*>? = this
        while (current != null && current != View::class.java) {
            if (current.name == name) return true
            current = current.superclass
        }
        return false
    }

    // ----- stock look off / on ----------------------------------------------------------------------------------

    private fun prepare(view: View, owner: Owner) {
        if (!owner.prepared) {
            owner.prepared = true
            owner.wasGaussian = view.field("mEnableGaussian") as? Boolean
            owner.hadLiquid = view.field("mLiquidDrawable") != null
            Guard.run(TAG_PREPARE, Unit) {
                view.call("setDefaultBgColor", Color.TRANSPARENT)
                // Also clears the union render effect when the gaussian flag was on.
                view.call("setGaussianEnable", false)
                view.call("refreshLiquidEffect", false)
                stockBlurOff(view)
                note("${owner.kind} widget: stock gaussian, liquid rim and fill switched off on ${view.javaClass.simpleName}")
            }
        }
        // SmoothRoundWidgetLayout.Companion.onResume paints widget_suggestion_bg_color back on the layout. It is
        // cleared before the stock draw so the same frame already starts without it.
        val fill = view.background
        if (fill is ColorDrawable && fill.color != Color.TRANSPARENT) view.setBackgroundColor(Color.TRANSPARENT)
    }

    private fun restore(view: View, owner: Owner) {
        if (!owner.prepared && owner.stockFills.isEmpty() && owner.dimmed.isEmpty() && owner.dimmedImages.isEmpty()) return
        Guard.run(TAG_RESTORE, Unit) {
            if (owner.prepared) {
                owner.prepared = false
                val id = view.resources.getIdentifier(STOCK_FILL_COLOR, "color", view.context.packageName)
                if (id != 0) view.call("setDefaultBgColor", view.context.getColor(id))
                if (owner.wasGaussian == true) view.call("setGaussianEnable", true)
                if (owner.hadLiquid) view.call("refreshLiquidEffect", true)
                blurOff.remove(view)
                note("${owner.kind} widget: stock look handed back on ${view.javaClass.simpleName}")
            }
            for (child in owner.stockFills.keys.toList()) {
                owner.stockFills[child]?.let { child.background = it }
            }
            owner.stockFills.clear()
            for ((drawable, alpha) in owner.dimmed.entries.toList()) drawable.alpha = alpha
            for ((image, alpha) in owner.dimmedImages.entries.toList()) image.imageAlpha = alpha
            owner.dimmed.clear()
            owner.dimmedImages.clear()
            owner.stripped.clear()
        }
    }

    // XOS's union blur is a RenderEffect / cross-window blur on the view itself. It would sit behind the glass and
    // read as a second, grey panel. Once per view.
    private fun stockBlurOff(view: View) {
        if (!blurOff.add(view)) return
        Guard.run("$TAG.blur", Unit) {
            val helper = HookEnv.findClass(BLUR_HELPER) ?: return@run
            helper.callStatic("disableCrossWindowBlur", view)
            helper.callStatic("disableUnionBlur", view)
            helper.callStatic("clearUnionRenderEffect", view)
            view.setRenderEffect(null)
        }
    }

    // ----- widget fill ------------------------------------------------------------------------------------------

    // The rendered widget (a new view on every refresh: date, weather, theme) is added after the layout was drawn for
    // the first time, so it is checked on every draw of the layout. A child that was already looked at costs one set
    // lookup. Only solid fills are removed (ColorDrawable, solid GradientDrawable); a dial or an image drawn as a
    // drawable resource is artwork and stays. The rendered view is a child of the layout, or a sibling of it inside the
    // widget host.
    private fun stripWidgetFills(layout: View, owner: Owner) {
        val area = layout.width.toFloat() * layout.height.toFloat()
        stripChildren(layout as? ViewGroup, layout, area, owner)
        val host = layout.parent as? AppWidgetHostView
        if (host != null) stripChildren(host, layout, area, owner)
    }

    private fun stripChildren(group: ViewGroup?, layout: View, area: Float, owner: Owner) {
        group ?: return
        for (index in 0 until group.childCount) {
            val child = group.getChildAt(index) ?: continue
            if (child === layout || child.width <= 0 || child.height <= 0) continue
            if (!owner.stripped.add(child)) continue
            logTreeOnce(child)
            stripFill(child, 0, area, owner)
        }
        applyFillAlpha(owner)
    }

    private fun isSolidFill(fill: Drawable?): Boolean = when (fill) {
        is ColorDrawable -> Color.alpha(fill.color) > 0
        is GradientDrawable -> fill.color?.let { Color.alpha(it.defaultColor) > 0 } == true
        else -> false
    }

    private fun covers(view: View, area: Float): Boolean =
        view.width.toFloat() * view.height.toFloat() >= area * FILL_COVERAGE

    // Solid fills are taken off. The first level (the rendered widget root) is the widget background whatever it is
    // made of (the square clock sets a drawable resource there, the others a colour), so what is left on it is kept
    // and made translucent instead: it is the black / white the widget has in dark / light mode.
    private fun stripFill(view: View, depth: Int, area: Float, owner: Owner) {
        val fill = view.background
        if (fill != null && covers(view, area)) {
            if (isSolidFill(fill)) {
                owner.stockFills[view] = fill
                view.background = null
                note("widget: stock fill ${fill.javaClass.simpleName} removed from ${view.javaClass.name}")
            } else if (depth == 0) {
                val own = fill.mutate()
                owner.dimmed[own] = own.alpha
                view.background = own
                note("widget: background ${own.javaClass.simpleName} of ${view.javaClass.name} made translucent")
            }
        }
        if (view is android.widget.ImageView && depth <= 1 && covers(view, area) && isSolidFill(view.drawable)) {
            owner.dimmedImages[view] = view.imageAlpha
            note("widget: solid image fill of ${view.javaClass.name} made translucent")
        }
        if (depth >= FILL_DEPTH || view !is ViewGroup) return
        for (index in 0 until view.childCount) {
            view.getChildAt(index)?.let { stripFill(it, depth + 1, area, owner) }
        }
    }

    // The slider can change while the widget is on screen, so the alpha is applied on every draw of the layout.
    private fun applyFillAlpha(owner: Owner) {
        if (owner.dimmed.isEmpty() && owner.dimmedImages.isEmpty()) return
        val target = alphaOf(GlassConfig.launcherWidgetsTint.coerceIn(MIN_FILL_ALPHA, 1f))
        for (drawable in owner.dimmed.keys.toList()) if (drawable.alpha != target) drawable.alpha = target
        for (image in owner.dimmedImages.keys.toList()) if (image.imageAlpha != target) image.imageAlpha = target
    }

    private fun logTreeOnce(root: View) {
        if (treeLogged.incrementAndGet() > TREE_LOG_LIMIT) return
        val out = StringBuilder("$TAG: widget view tree of ${root.javaClass.name} ${root.width}x${root.height}")
        fun walk(view: View, depth: Int) {
            if (depth > TREE_DEPTH) return
            out.append('\n').append("  ".repeat(depth + 1))
                .append(view.javaClass.name).append(' ')
                .append(view.width).append('x').append(view.height)
            val background = view.background
            out.append(" bg=").append(background?.javaClass?.simpleName)
            if (background is ColorDrawable) out.append(" #").append(Integer.toHexString(background.color))
            if (view is ViewGroup) {
                for (index in 0 until view.childCount) view.getChildAt(index)?.let { walk(it, depth + 1) }
            }
        }
        walk(root, 0)
        HookEnv.log(out.toString())
    }

    private fun note(message: String) {
        if (logged.add(message)) HookEnv.log("$TAG: $message")
    }
}
