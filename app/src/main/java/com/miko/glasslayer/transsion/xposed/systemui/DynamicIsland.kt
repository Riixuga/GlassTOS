package com.miko.glasslayer.transsion.xposed.systemui

import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import android.graphics.Point
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.WindowManager
import com.miko.glasslayer.transsion.xposed.hook.Guard
import com.miko.glasslayer.transsion.xposed.hook.HookEnv
import com.miko.glasslayer.transsion.xposed.hook.call
import com.miko.glasslayer.transsion.xposed.hook.field
import com.miko.glasslayer.transsion.xposed.hook.hookAll
import com.miko.glasslayer.transsion.xposed.hook.hookAllAfter
import com.miko.glasslayer.transsion.xposed.hook.intercept
import com.miko.glasslayer.transsion.xposed.hook.proceedWithArgs
import com.miko.glasslayer.transsion.xposed.report.HookReporter
import dalvik.system.BaseDexClassLoader
import io.github.libxposed.api.XposedInterface.Chain
import java.util.WeakHashMap
import kotlin.math.roundToInt

/**
 * Dynamic Island (Transsion `TranSystemUIPlugin`), the code of the reference "moded" plugin APK applied as hooks.
 *
 * The island is not part of SystemUI itself. It lives in a separate plugin APK that SystemUI loads through its own
 * class loader, so `HookEnv.findClass` cannot see it. [install] therefore hooks the constructors of
 * `BaseDexClassLoader` and, after each new loader is built, asks it for the island controller. The first loader that
 * knows the class is the plugin loader and the real hooks go on then.
 *
 * What the modded APK changes compared with the original (found by a method level diff of both `classes.dex`):
 *
 *  1. `IslandWindowControllerImpl.getWindowLayoutParams()`: `params.y += (int) (density * 4.7f)`. Here the 4.7 dp is
 *     the "Vertical position" slider.
 *  2. `a.a.e0(...)`: the helper that returns the island's vertical anchor next to the camera cut-out also gets
 *     `+ density * 2.0f` on the paths that return the raw cut-out y. Kept in the same 2 : 4.7 ratio as the slider.
 *  3. Landscape. The mod removes four checks so the island keeps showing in landscape:
 *     - `attachIslandWindow()` skips `addWindow()` when the orientation is landscape;
 *     - `DisplayHandler.processActiveInfos` and `d7.b.invokeSuspend` read `ScreenStatus.b` (the landscape flag);
 *     - `d7.b.invokeSuspend` also reads a Boolean (`g`) handed in by `ActiveStatusFilter`;
 *     - `m7.m.emit` (kind 1) resets the display when its Boolean flow turns true.
 *     The hooks below give those places the value the patched branch would have taken.
 *
 * Not ported: the animation timing constants in `b7.x.s()` (600 -> 450 ms and friends) and the `CoverFade` effect that
 * the mod injects into `LaunchableView`. Both are bytecode edits inside long methods, with no method boundary to hook.
 *
 * `a.a`, `d7.a`, `d7.b` and `m7.m` are R8 names of the plugin build the mod was made from. They are looked up by
 * signature and skipped with a log line when a build calls them something else. The position hooks only need the
 * unobfuscated controller class and keep working.
 */
object DynamicIsland {

    private const val CONTROLLER = "com.transsion.systemui.plugins.island.plugin.ui.window.IslandWindowControllerImpl"
    private const val CUTOUT_OWNER = "a.a"
    private const val CUTOUT_METHOD = "e0"
    private const val SCREEN_STATUS = "d7.a"
    private const val STATUS_FILTER = "d7.b"
    private const val FLOW_COLLECTOR = "m7.m"
    private const val SCREEN_STATUS_LANDSCAPE = 1
    private const val FILTER_FLAG = 1
    private const val RESIDENT_KIND = 1
    private const val CUTOUT_PARAMS = 3
    private const val FILTER_PARAMS = 5
    private const val MOD_OFFSET_DP = 4.7f
    private const val MOD_CUTOUT_DP = 2.0f
    private const val TAG_PROBE = "DynamicIsland.probe"
    private const val TAG_REFRESH = "DynamicIsland.refresh"

    private val mainHandler = Handler(Looper.getMainLooper())

    /** Plugin classes already hooked, so a second loader that resolves the same class does nothing. */
    private val hooked = WeakHashMap<Class<*>, Boolean>()

    /** Live controllers, for moving the window when the slider changes. */
    private val controllers = WeakHashMap<Any, Boolean>()

    @Volatile
    private var loggedPosition = false

    @Volatile
    private var loggedLandscape = false

    @Volatile
    private var probeHooks = 0

    @Volatile
    private var pluginHooks = 0

    fun install(): Int {
        probeHooks = BaseDexClassLoader::class.java.declaredConstructors.count { constructor ->
            constructor.intercept { chain -> onLoaderCreated(chain) } != null
        }
        // The plugin may already be visible (same loader as SystemUI on some builds).
        probe(HookEnv.classLoader)
        return probeHooks + pluginHooks
    }

    /** Moves the live island window after the position slider or the switch changed. */
    fun refresh() {
        val targets = synchronized(controllers) { controllers.keys.toList() }
        if (targets.isEmpty()) return
        mainHandler.post {
            targets.forEach { controller -> Guard.run(TAG_REFRESH, Unit) { applyPosition(controller) } }
        }
    }

    private fun onLoaderCreated(chain: Chain): Any? {
        val result = chain.proceed()
        (chain.thisObject as? ClassLoader)?.let(::probe)
        return result
    }

    private fun probe(loader: ClassLoader) {
        Guard.run(TAG_PROBE, Unit) {
            val controller = load(CONTROLLER, loader) ?: return@run
            synchronized(hooked) {
                if (hooked.put(controller, true) != null) return@run
            }
            installPlugin(controller)
        }
    }

    private fun installPlugin(controller: Class<*>) {
        val loader = controller.classLoader ?: HookEnv.classLoader
        val previousOwner = HookEnv.owner
        HookEnv.owner = "DynamicIsland"
        try {
            var hooks = 0
            hooks += controller.hookAllAfter("getWindowLayoutParams") { chain, result -> onWindowParams(chain, result) }
            hooks += controller.hookAll("attachIslandWindow") { chain -> onAttach(chain) }
            hooks += hookCutout(loader)
            hooks += hookScreenStatus(loader)
            hooks += hookStatusFilter(loader)
            hooks += hookCollector(loader)
            pluginHooks += hooks
            HookReporter.mod("DynamicIsland", probeHooks + pluginHooks)
            HookEnv.log("DynamicIsland: plugin found in ${loader.javaClass.simpleName}, $hooks hooks installed")
        } finally {
            HookEnv.owner = previousOwner
        }
    }

    // Window position ------------------------------------------------------------------------------------------

    private fun onWindowParams(chain: Chain, result: Any?) {
        chain.thisObject?.let { controller -> synchronized(controllers) { controllers[controller] = true } }
        if (!GlassConfig.islandActive) return
        val params = result as? WindowManager.LayoutParams ?: return
        val shift = px(GlassConfig.islandOffsetDp).roundToInt()
        params.y += shift
        if (!loggedPosition) {
            loggedPosition = true
            HookEnv.log("DynamicIsland: window y shifted by $shift px (${GlassConfig.islandOffsetDp} dp)")
        }
    }

    private fun hookCutout(loader: ClassLoader): Int {
        val owner = load(CUTOUT_OWNER, loader) ?: return skipped(CUTOUT_OWNER)
        val floatType = Float::class.javaPrimitiveType
        val methods = owner.declaredMethods.filter { method ->
            method.name == CUTOUT_METHOD &&
                method.returnType == floatType &&
                method.parameterCount == CUTOUT_PARAMS &&
                method.parameterTypes[0] == Boolean::class.javaPrimitiveType
        }
        if (methods.isEmpty()) return skipped("$CUTOUT_OWNER.$CUTOUT_METHOD")
        return methods.count { method -> method.intercept { chain -> onCutout(chain) } != null }
    }

    private fun onCutout(chain: Chain): Any? {
        val result = chain.proceed()
        if (!GlassConfig.islandActive || result !is Float) return result
        // Argument 1 is the cut-out helper whose field `b` is the camera Point. The mod only adds its extra offset on
        // the paths that return that Point's y unchanged; the view-relative path stays as it is.
        val point = chain.args.getOrNull(1).field("b") as? Point ?: return result
        if (result != point.y.toFloat()) return result
        return result + px(GlassConfig.islandOffsetDp * (MOD_CUTOUT_DP / MOD_OFFSET_DP))
    }

    private fun applyPosition(controller: Any) {
        if (controller.field("isAttached") != true) return
        val view = controller.call("getRootView") as? View ?: return
        val manager = controller.call("getWindowManger") as? WindowManager ?: return
        if (!view.isAttachedToWindow) return
        val current = view.layoutParams as? WindowManager.LayoutParams ?: return
        // getWindowLayoutParams() goes through the hook above, so its y already carries the slider value (or none).
        val fresh = controller.call("getWindowLayoutParams") as? WindowManager.LayoutParams ?: return
        if (current.y == fresh.y) return
        current.y = fresh.y
        manager.updateViewLayout(view, current)
    }

    // Landscape ------------------------------------------------------------------------------------------------

    /**
     * Stock: `isAttached = true`, then `addWindow()` only when the orientation is not landscape. In landscape the
     * flag is set and the window never appears, so the hook calls `addWindow()` itself after the original returned.
     */
    private fun onAttach(chain: Chain): Any? {
        val controller = chain.thisObject
        val fresh = controller.field("isAttached") == false && ((controller.field("requestCount") as? Int) ?: 0) <= 0
        val result = chain.proceed()
        if (controller != null && fresh && GlassConfig.islandLandscapeActive &&
            controller.field("isAttached") == true && isLandscape(controller)
        ) {
            synchronized(controller) { controller.call("addWindow") }
            logLandscape("attach")
        }
        return result
    }

    private fun isLandscape(controller: Any): Boolean {
        val context = controller.field("sysuiContext") as? Context ?: return false
        return context.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
    }

    /** `ScreenStatus(a, b, c, d, e)`: `b` is "the screen is landscape". The mod makes every reader see false. */
    private fun hookScreenStatus(loader: ClassLoader): Int {
        val type = load(SCREEN_STATUS, loader) ?: return skipped(SCREEN_STATUS)
        val boolean = Boolean::class.javaPrimitiveType
        val int = Int::class.javaPrimitiveType
        val constructors = type.declaredConstructors.filter { constructor ->
            val types = constructor.parameterTypes
            types.size == 5 && types[0] == boolean && types[1] == boolean && types[2] == int &&
                types[3] == boolean && types[4] == boolean
        }
        if (constructors.isEmpty()) return skipped("$SCREEN_STATUS.<init>")
        return constructors.count { constructor ->
            constructor.intercept { chain ->
                if (GlassConfig.islandLandscapeActive && chain.args.getOrNull(SCREEN_STATUS_LANDSCAPE) == true) {
                    logLandscape("screen status")
                    chain.proceedWithArgs { it[SCREEN_STATUS_LANDSCAPE] = false }
                } else {
                    chain.proceed()
                }
            } != null
        }
    }

    /** `ActiveStatusFilter` combine step `a(list, Boolean g, ScreenStatus, String, continuation)`: `g` is forced off. */
    private fun hookStatusFilter(loader: ClassLoader): Int {
        val type = load(STATUS_FILTER, loader) ?: return skipped(STATUS_FILTER)
        val methods = type.declaredMethods.filter { method ->
            method.name == "a" &&
                method.parameterCount == FILTER_PARAMS &&
                List::class.java.isAssignableFrom(method.returnType)
        }
        if (methods.isEmpty()) return skipped("$STATUS_FILTER.a")
        return methods.count { method ->
            method.intercept { chain ->
                if (GlassConfig.islandLandscapeActive && chain.args.getOrNull(FILTER_FLAG) == true) {
                    chain.proceedWithArgs { it[FILTER_FLAG] = false }
                } else {
                    chain.proceed()
                }
            } != null
        }
    }

    /** Kind 1 of the flow collector resets the display when its Boolean turns true; the mod never lets it be true. */
    private fun hookCollector(loader: ClassLoader): Int {
        val type = load(FLOW_COLLECTOR, loader) ?: return skipped(FLOW_COLLECTOR)
        return type.hookAll("emit") { chain ->
            val value = chain.args.getOrNull(0)
            val kind = chain.thisObject.field("e") as? Int
            if (GlassConfig.islandLandscapeActive && kind == RESIDENT_KIND && value == true) {
                chain.proceedWithArgs { it[0] = false }
            } else {
                chain.proceed()
            }
        }
    }

    // Helpers ---------------------------------------------------------------------------------------------------

    private fun px(dp: Float): Float = Resources.getSystem().displayMetrics.density * dp

    private fun load(name: String, loader: ClassLoader): Class<*>? = try {
        Class.forName(name, false, loader)
    } catch (_: Throwable) {
        null
    }

    private fun skipped(name: String): Int {
        HookEnv.log("DynamicIsland: $name not found in this plugin build, that part of the mod is skipped")
        return 0
    }

    private fun logLandscape(what: String) {
        if (loggedLandscape) return
        loggedLandscape = true
        HookEnv.log("DynamicIsland: landscape allowed ($what)")
    }
}
