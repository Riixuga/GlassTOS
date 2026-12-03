package com.miko.glasslayer.transsion.xposed.systemui

import com.miko.glasslayer.transsion.data.source.PrefKeys
import com.miko.glasslayer.transsion.xposed.hook.Guard
import com.miko.glasslayer.transsion.xposed.hook.HookEnv
import com.miko.glasslayer.transsion.xposed.hook.hookAll
import com.miko.glasslayer.transsion.xposed.hook.proceedWithArgs
import io.github.libxposed.api.XposedInterface.Chain
import java.util.WeakHashMap

/**
 * Frosted backdrop of the lockscreen clock.
 *
 * XOS sets it up inside `TimeTextView.initRenderEffect()` (classes3.dex): the method builds a
 * `TranUnionRenderEffectProxy`, calls `setApiMode(1)` and then, when `isUnionRenderEffectSupport` is true and the
 * view is not high-contrast:
 *
 *  - `KeyguardClockConfig.environment == EDIT`: `enableBackdropBlur()` + `enableLocalBlurRadius(240f)`
 *  - any other environment:                    `enableCrossWindowBlur()` + `enableGlobalBlurRadius(80f)`
 *
 * (0x43700000 = 240.0, 0x42A00000 = 80.0.) The `enableBlendColorDark/Light` colours of the same proxy are what the
 * clock text is drawn with, so they are not touched here: only the radius moves, and it moves to the Glass Layer
 * "Lockscreen clock" blur radius. That is the part of the XOS glass pipeline this module can drive.
 *
 * `setBlurRadius` (the Keyboard/installer blur helper) is a different pipeline and never reaches this view, which is
 * why the clock needs its own hook.
 *
 * The proxy is recognised by the `TimeTextView` frame on the stack. Its package differs between builds and hooking a
 * guessed class name would silently miss it. The setters run once per render-effect init, not per frame.
 */
object ClockUnionBlur {

    private const val UNION_PROXY = "com.transsion.hubsdk.api.view.TranUnionRenderEffectProxy"
    private const val CLOCK_CALLER = "TimeTextView"
    private const val GLOBAL = 1
    private const val LOCAL = 2
    private const val TAG_REFRESH = "ClockUnionBlur.refresh"

    /** Clock proxies still alive, with the kinds they use and the XOS values they were created with. */
    private val proxies = WeakHashMap<Any, ProxyState>()

    @Volatile
    private var loggedGlobal = false

    @Volatile
    private var loggedLocal = false

    /**
     * Module switch plus the Lockscreen clock page. This also drives the stock XOS blur when our own glass cannot
     * draw (no capture bridge), where a Glass Layer sized radius is still the intended look.
     */
    private val active: Boolean
        get() = GlassConfig.enabled && GlassConfig.lockscreenClock

    private val radiusPx: Float
        get() = GlassConfig.surface(PrefKeys.LOCKSCREEN_CLOCK).blurRadiusPx

    fun install(): Int {
        val proxy = HookEnv.findClass(UNION_PROXY) ?: return 0
        var hooks = proxy.hookAll("enableGlobalBlurRadius") { chain -> onRadius(chain, GLOBAL) }
        hooks += proxy.hookAll("enableLocalBlurRadius") { chain -> onRadius(chain, LOCAL) }
        return hooks
    }

    /**
     * Pushes the current Glass Layer radius into clock proxies that already exist (blur slider / page switch).
     * With the clock page off the XOS values recorded at init are put back, so the stock look returns without a
     * SystemUI restart.
     */
    fun refresh() {
        if (proxies.isEmpty()) return
        val target = radiusPx.takeIf { active && it > 0f }
        proxies.entries.toList().forEach { (proxy, state) ->
            Guard.run(TAG_REFRESH, Unit) {
                if (state.kinds and GLOBAL != 0) {
                    val value = target ?: state.globalStock
                    if (value > 0f) setRadius(proxy, "enableGlobalBlurRadius", value)
                }
                if (state.kinds and LOCAL != 0) {
                    val value = target ?: state.localStock
                    if (value > 0f) setRadius(proxy, "enableLocalBlurRadius", value)
                }
            }
        }
    }

    private fun onRadius(chain: Chain, kind: Int): Any? {
        if (!active || !fromClock()) return chain.proceed()
        val stock = chain.args.getOrNull(0) as? Float ?: return chain.proceed()
        val proxy = chain.thisObject
        if (proxy != null) {
            val state = proxies.getOrPut(proxy) { ProxyState() }
            state.kinds = state.kinds or kind
            if (kind == GLOBAL) state.globalStock = stock else state.localStock = stock
        }
        val radius = radiusPx
        if (radius <= 0f) return chain.proceed()
        if (kind == GLOBAL) logGlobal(stock, radius) else logLocal(stock, radius)
        val result = chain.proceedWithArgs { args -> args[0] = radius }
        // initRenderEffect writes the XOS effect on the clock view; if the same view also carries our shader, this
        // redraws it and our glass is what stays under the text.
        LockscreenClockGlass.reapply()
        return result
    }

    private fun setRadius(proxy: Any, method: String, radius: Float) {
        proxy.javaClass.getMethod(method, Float::class.javaPrimitiveType).invoke(proxy, radius)
    }

    private fun fromClock(): Boolean = Throwable().stackTrace.any { it.className.contains(CLOCK_CALLER) }

    private fun logGlobal(stock: Float, radius: Float) {
        if (loggedGlobal) return
        loggedGlobal = true
        HookEnv.log("ClockUnionBlur: clock cross-window blur radius $stock -> $radius")
    }

    private fun logLocal(stock: Float, radius: Float) {
        if (loggedLocal) return
        loggedLocal = true
        HookEnv.log("ClockUnionBlur: clock backdrop blur radius $stock -> $radius")
    }

    private class ProxyState {
        var kinds = 0
        var globalStock = 0f
        var localStock = 0f
    }
}
