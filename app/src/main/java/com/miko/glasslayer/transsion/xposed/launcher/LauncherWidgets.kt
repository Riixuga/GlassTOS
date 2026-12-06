package com.miko.glasslayer.transsion.xposed.launcher

import android.appwidget.AppWidgetHostView
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.RectF
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import com.miko.glasslayer.transsion.data.source.PrefKeys
import com.miko.glasslayer.transsion.xposed.glass.ComposeLiquidGlass
import com.miko.glasslayer.transsion.xposed.glass.LiquidGlassStyle
import com.miko.glasslayer.transsion.xposed.hook.Guard
import com.miko.glasslayer.transsion.xposed.hook.HookEnv
import com.miko.glasslayer.transsion.xposed.hook.call
import com.miko.glasslayer.transsion.xposed.hook.callStatic
import com.miko.glasslayer.transsion.xposed.hook.field
import com.miko.glasslayer.transsion.xposed.hook.intercept
import com.miko.glasslayer.transsion.xposed.systemui.GlassConfig
import io.github.libxposed.api.XposedInterface.Chain
import java.lang.reflect.Method
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.min
import kotlin.math.roundToInt

// Glass for two home-screen widgets that the launcher draws itself:
//
//   1. the analog clock widget   (provider ...clockweather.provider.AnalogClockWeatherWidgetProvider,
//                                 AnalogClockWeatherWidget2Provider, DigitalAnalogClockWeatherWidgetProvider)
//   2. the AI Suggestions widget (SuggestionLauncherAppWidgetHostView / SuggestionWidgetHostViewV2)
//
// Both widgets sit inside one com.transsion.launcher3.widgets.view.SmoothRoundWidgetLayout (the host's
// getSmoothRoundWidgetLayout()), which is where XOS paints the card:
//
//   - AI Suggestions: getContentView() builds the layout with setGaussianEnable(true) + setLiquidEffectEnable(true),
//     i.e. XOS's own union blur, its dynamic blend colour (widget_suggestion_bg_color) and its liquid rim
//     (SmoothRoundLiquidDrawable, drawn in onDrawForeground). That is the stock "glass" the widget has today.
//   - Clock: the layout is the same, but the rendered view (AnalogClockWeatherRender / AnalogClock2WeatherRender, root
//     `clRoot`) paints an opaque cream ColorDrawable (color_analog_xos_clock_bg) over the whole card, so the
//     layout's own effects are never seen and there is no glass at all.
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
// off hands everything back (default fill colour, gaussian flag, liquid rim, the cream clock fill).
//
// Which layouts are "owned" is decided once per layout, from its ancestors: the nearest widget host must be a
// Suggestion host or a System host with one of the clock providers, and the layout must be that host's own
// getSmoothRoundWidgetLayout(). The per-card layouts inside the Suggestions RecyclerView and the dock overlay are
// SmoothRoundWidgetLayouts too and are never touched.
//
// Log lines (filter "LauncherWidgets"): which layout was taken, what was switched off, and the view tree of the first
// rendered clock, so a leftover opaque layer can be located.
object LauncherWidgets {

    private const val TAG = "LauncherWidgets"
    private const val TAG_BODY = "LauncherWidgets.body"
    private const val TAG_EDGE = "LauncherWidgets.edge"
    private const val TAG_PREPARE = "LauncherWidgets.prepare"
    private const val TAG_RESTORE = "LauncherWidgets.restore"

    private const val SMOOTH_ROUND = "com.transsion.launcher3.widgets.view.SmoothRoundWidgetLayout"
    private const val SYSTEM_HOST = "com.transsion.launcher3.widgets.systemwidget.SystemLauncherAppWidgetHostView"
    private const val SUGGESTION_HOST =
        "com.transsion.launcher3.widgets.suggestion.SuggestionLauncherAppWidgetHostView"
    private const val BLUR_HELPER = "com.transsion.launcher3.gaussian.TrUnionGaussianBlurHelper"
    private const val STOCK_FILL_COLOR = "widget_suggestion_bg_color"

    private val CLOCK_PROVIDERS = setOf(
        "com.transsion.launcher3.systemwidget.clockweather.provider.AnalogClockWeatherWidgetProvider",
        "com.transsion.launcher3.systemwidget.clockweather.provider.AnalogClockWeatherWidget2Provider",
        "com.transsion.launcher3.systemwidget.clockweather.provider.DigitalAnalogClockWeatherWidgetProvider"
    )

    // The clock face is dark (black hands and numerals), so its wash is white and a bit stronger than the black
    // wash of the other launcher surfaces. The slider is still 0..100.
    private const val CLOCK_TINT_SCALE = 0.6f

    // A rendered view (or a child of it) counts as "the cream fill" when it is a ColorDrawable and covers at least this
    // share of the widget.
    private const val FILL_COVERAGE = 0.9f
    private const val FILL_DEPTH = 2
    private const val FALLBACK_RADIUS_DP = 24f
    private const val TREE_DEPTH = 4

    private enum class Kind(val surfaceKey: String) {
        CLOCK(PrefKeys.LAUNCHER_CLOCK),
        SUGGESTIONS(PrefKeys.LAUNCHER_SUGGESTIONS)
    }

    private class Owner(val kind: Kind) {
        val sheet = GlassSheet()
        val rect = RectF()

        // True while the stock gaussian / liquid rim / fill of the layout is switched off by us.
        var prepared = false

        // What the layout had before, to hand it back.
        var wasGaussian: Boolean? = null
        var hadLiquid = false

        // Clock only: the rendered children that were already looked at, and the fills taken off them.
        val stripped: MutableSet<View> = Collections.newSetFromMap(WeakHashMap<View, Boolean>())
        val stockFills = WeakHashMap<View, Drawable>()
    }

    private val owners: MutableMap<View, Owner> = Collections.synchronizedMap(WeakHashMap<View, Owner>())
    private val rejected: MutableSet<View> =
        Collections.synchronizedSet(Collections.newSetFromMap(WeakHashMap<View, Boolean>()))
    private val blurOff: MutableSet<View> = Collections.newSetFromMap(WeakHashMap<View, Boolean>())
    private val logged: MutableSet<String> = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
    private val treeLogged = AtomicBoolean(false)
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
        if (owner.kind == Kind.CLOCK) stripClockFill(view, owner)

        val rect = owner.rect
        rect.set(0f, 0f, view.width.toFloat(), view.height.toFloat())
        val radius = radiusOf(view, rect)
        val style = styleOf(view, owner, rect)
        val drawn = Guard.run(TAG_BODY, false) {
            drawBody(view, canvas, owner, rect, radius, style)
            true
        }
        val result = chain.proceed()
        if (drawn) {
            // Thin edge like the folder tiles: no bevel ring, so a 2x2 widget does not get a heavier border than the
            // folders next to it.
            Guard.run(TAG_EDGE, Unit) {
                owner.sheet.drawEdge(view, canvas, rect, radius, null, style, thin = true)
            }
        }
        return result
    }

    private fun drawBody(
        view: View,
        canvas: Canvas,
        owner: Owner,
        rect: RectF,
        radius: Float,
        style: LiquidGlassStyle
    ) {
        val surface = GlassConfig.surface(owner.kind.surfaceKey)
        val tint = when (owner.kind) {
            Kind.CLOCK -> Color.argb(alphaOf(GlassConfig.launcherClockTint * CLOCK_TINT_SCALE), 255, 255, 255)
            Kind.SUGGESTIONS ->
                Color.argb(alphaOf(GlassConfig.launcherSuggestionsTint * LauncherShapes.TINT_SCALE), 0, 0, 0)
        }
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

    private fun styleOf(view: View, owner: Owner, rect: RectF): LiquidGlassStyle {
        val surface = GlassConfig.surface(owner.kind.surfaceKey)
        val minSide = min(rect.width(), rect.height())
        return surface.style.copy(rimWidth = LauncherShapes.rimScale(minSide, view.resources.displayMetrics.density))
    }

    // SmoothRoundWidgetLayout.getCornerRadius() is the radius the launcher clips the card to.
    private fun radiusOf(view: View, rect: RectF): Float {
        val stock = (view.call("getCornerRadius") as? Number)?.toFloat() ?: 0f
        val half = min(rect.width(), rect.height()) * 0.5f
        val value = if (stock > 0f) stock else FALLBACK_RADIUS_DP * view.resources.displayMetrics.density
        return value.coerceIn(0f, half)
    }

    // AI Suggestions: the on/off meaning is inverted on purpose. The stock widget already has its own glass
    // (gaussian blur + liquid rim), so "on" keeps that original content glass, while "off" swaps in the
    // module's background glass (the look that used to be "on").
    private fun enabled(kind: Kind): Boolean = LauncherShapes.active && when (kind) {
        Kind.CLOCK -> GlassConfig.launcherClock
        Kind.SUGGESTIONS -> !GlassConfig.launcherSuggestions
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
        var parent = view.parent
        var depth = 0
        while (parent is View && depth < 8) {
            val host: View = parent
            val type = host.javaClass
            if (type.isOrExtends(SUGGESTION_HOST)) {
                return if (host.call("getSmoothRoundWidgetLayout") === view) Owner(Kind.SUGGESTIONS) else null
            }
            if (type.isOrExtends(SYSTEM_HOST)) {
                if (host.call("getSmoothRoundWidgetLayout") !== view) return null
                val provider = (host as? AppWidgetHostView)?.appWidgetInfo?.provider?.className
                return if (provider != null && provider in CLOCK_PROVIDERS) Owner(Kind.CLOCK) else null
            }
            parent = host.parent
            depth++
        }
        return null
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
        if (!owner.prepared && owner.stockFills.isEmpty()) return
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

    // ----- clock fill -------------------------------------------------------------------------------------------

    // The rendered clock (a new view on every refresh: date, weather, theme) is added to the layout after the layout
    // was drawn for the first time, so it is checked on every draw of the layout. A child that was already looked at
    // costs one set lookup. Only solid ColorDrawable fills are removed; a dial drawn as a drawable resource (the themed
    // clocks) is artwork and stays.
    private fun stripClockFill(layout: View, owner: Owner) {
        val group = layout as? ViewGroup ?: return
        val area = layout.width.toFloat() * layout.height.toFloat()
        for (index in 0 until group.childCount) {
            val child = group.getChildAt(index) ?: continue
            if (child.width <= 0 || child.height <= 0) continue
            if (!owner.stripped.add(child)) continue
            logTreeOnce(child)
            stripFill(child, 0, area, owner)
        }
    }

    private fun stripFill(view: View, depth: Int, area: Float, owner: Owner) {
        val fill = view.background
        if (fill is ColorDrawable &&
            Color.alpha(fill.color) > 0 &&
            view.width.toFloat() * view.height.toFloat() >= area * FILL_COVERAGE
        ) {
            owner.stockFills[view] = fill
            view.background = null
            note("clock: stock fill #${Integer.toHexString(fill.color)} removed from ${view.javaClass.name}")
        }
        if (depth >= FILL_DEPTH || view !is ViewGroup) return
        for (index in 0 until view.childCount) {
            view.getChildAt(index)?.let { stripFill(it, depth + 1, area, owner) }
        }
    }

    private fun logTreeOnce(root: View) {
        if (!treeLogged.compareAndSet(false, true)) return
        val out = StringBuilder("$TAG: clock view tree of ${root.javaClass.name} ${root.width}x${root.height}")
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
