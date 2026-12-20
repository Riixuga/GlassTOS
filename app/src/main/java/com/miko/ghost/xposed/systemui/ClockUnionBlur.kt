package com.miko.ghost.xposed.systemui

import com.miko.ghost.xposed.hook.Guard
import com.miko.ghost.xposed.hook.HookEnv
import com.miko.ghost.xposed.hook.call
import com.miko.ghost.xposed.hook.field
import com.miko.ghost.xposed.hook.hookAll
import com.miko.ghost.xposed.hook.hookAllAfter
import com.miko.ghost.xposed.hook.proceedWithArgs
import io.github.libxposed.api.XposedInterface.Chain
import java.lang.ref.WeakReference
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
 *
 * The date and the weekday above the clock are `TimeTextView`s too (`viewType` 1 and 2, the digits are 0) and draw
 * their text only through the same union effect. They are far too small for glass and are drawn stock, so their
 * proxies must keep the XOS blur: dropping it left the date invisible. `TimeTextView.initRenderEffect` runs once in
 * the constructor, before `setViewType`, so [onViewType] rebuilds the effect when a view turns out to be the date.
 */
object ClockUnionBlur {

    private const val TIME_TEXT_VIEW = "com.transsion.keyguard.clock.widget.TimeTextView"
    private const val UNION_PROXY = "com.transsion.hubsdk.api.view.TranUnionRenderEffectProxy"
    private const val CLOCK_CALLER = "TimeTextView"
    private const val VIEW_TYPE_DIGITS = 0
    private const val GLOBAL = 1
    private const val LOCAL = 2
    private const val CROSS = 4
    private const val BACKDROP = 8
    private const val TAG_REFRESH = "ClockUnionBlur.refresh"

    /** Clock proxies still alive, with the kinds they use and the XOS values they were created with. */
    private val proxies = WeakHashMap<Any, ProxyState>()

    /** The `TimeTextView` whose `initRenderEffect()` is running on this thread, so its proxy can be traced to it. */
    private val creating = ThreadLocal<Any?>()

    @Volatile
    private var loggedDate = false

    @Volatile
    private var loggedGlobal = false

    @Volatile
    private var loggedLocal = false

    @Volatile
    private var loggedCross = false

    @Volatile
    private var loggedBackdrop = false

    @Volatile
    private var loggedNotClock = false

    /**
     * Module switch plus the Lockscreen clock page. This also drives the stock XOS blur when our own glass cannot
     * draw (no capture bridge), where a Glass Layer sized radius is still the intended look.
     */
    private val active: Boolean
        get() = GlassConfig.enabled && GlassConfig.lockscreenClock

    fun install(): Int {
        val proxy = HookEnv.findClass(UNION_PROXY) ?: return 0
        val text = HookEnv.findClass(TIME_TEXT_VIEW)
        // Remember which view is building its effect, so the proxy is classified by the view's type and not only by
        // the stack, and re-run the effect once a view is known to be the date or the weekday.
        var hooks = text.hookAll("initRenderEffect") { chain ->
            val previous = creating.get()
            creating.set(chain.thisObject)
            try {
                chain.proceed()
            } finally {
                creating.set(previous)
            }
        }
        hooks += text.hookAllAfter("setViewType") { chain, _ ->
            onViewType(chain.thisObject, chain.args.firstOrNull() as? Int)
        }
        hooks += proxy.hookAll("enableGlobalBlurRadius") { chain -> onRadius(chain, GLOBAL) }
        hooks += proxy.hookAll("enableLocalBlurRadius") { chain -> onRadius(chain, LOCAL) }
        // Drop XOS's own union blur on clock proxies when our glass is active; the radius hook alone leaves a
        // second blur behind the glass.
        hooks += proxy.hookAll("enableCrossWindowBlur") { chain -> onUnionBlur(chain, CROSS) }
        hooks += proxy.hookAll("enableBackdropBlur") { chain -> onUnionBlur(chain, BACKDROP) }
        return hooks
    }

    /**
     * Pushes the current Glass Layer radius into clock proxies that already exist (blur slider / page switch).
     * With the clock page off the XOS values recorded at init are put back, so the stock look returns without a
     * SystemUI restart.
     */
    fun refresh() {
        if (proxies.isEmpty()) return
        // When our glass is active the XOS union blur is disabled; otherwise the stock blur is restored (including
        // after a glass failure).
        val glassOn = active && !LockscreenClockGlass.glassFailed
        proxies.entries.toList().forEach { (proxy, state) ->
            Guard.run(TAG_REFRESH, Unit) {
                if (state.isClock != true) return@run
                val useCross = state.crossRequested || (state.kinds and GLOBAL != 0)
                val useBackdrop = state.backdropRequested || (state.kinds and LOCAL != 0)
                if (useCross) {
                    if (glassOn) disableBlur(proxy, "disableCrossWindowBlur")
                    else enableBlur(proxy, "enableCrossWindowBlur")
                }
                if (useBackdrop) {
                    if (glassOn) disableBlur(proxy, "disableBackdropBlur")
                    else enableBlur(proxy, "enableBackdropBlur")
                }
                if (state.kinds and GLOBAL != 0) {
                    // Glass is on: keep the stock XOS blur radius at 0 so no stock blur remains behind the glass.
                    // Glass is off/failed: restore the XOS value recorded at init.
                    val value = if (glassOn) 0f else state.globalStock
                    if (value >= 0f) setRadius(proxy, "enableGlobalBlurRadius", value)
                }
                if (state.kinds and LOCAL != 0) {
                    val value = if (glassOn) 0f else state.localStock
                    if (value >= 0f) setRadius(proxy, "enableLocalBlurRadius", value)
                }
            }
        }
    }

    private fun onRadius(chain: Chain, kind: Int): Any? {
        // Fallback to stock (radius and blur) when our glass is off or has failed.
        if (!active || LockscreenClockGlass.glassFailed) return chain.proceed()
        val proxy = chain.thisObject
        if (proxy == null || !isClockProxy(proxy)) return chain.proceed()
        val stock = chain.args.getOrNull(0) as? Float ?: return chain.proceed()
        val state = proxies.getOrPut(proxy) { ProxyState() }
        state.isClock = true
        state.kinds = state.kinds or kind
        if (kind == GLOBAL) state.globalStock = stock else state.localStock = stock
        // Glass is on: write a zero radius so the stock XOS blur is off; the Glass Layer blur comes from the
        // clock surface shader, not from this proxy.
        val radius = 0f
        if (kind == GLOBAL) logGlobal(stock, radius) else logLocal(stock, radius)
        val result = chain.proceedWithArgs { args -> args[0] = radius }
        // initRenderEffect writes the XOS effect on the clock view; if the same view also carries our shader, this
        // redraws it and our glass is what stays under the text.
        if (!LockscreenClockGlass.glassFailed) LockscreenClockGlass.reapply()
        return result
    }

    private fun setRadius(proxy: Any, method: String, radius: Float) {
        proxy.javaClass.getMethod(method, Float::class.javaPrimitiveType).invoke(proxy, radius)
    }

    /**
     * `TimeTextView.setViewType` runs after the constructor already built the effect with the default type 0. A date
     * or weekday view (type 1 or 2) therefore got a proxy that was treated as a clock one and lost its blur; build it
     * again, now recognised as not a clock, so XOS draws the date as it does on a stock lockscreen.
     */
    private fun onViewType(view: Any?, type: Int?) {
        if (view == null || type == null || type == VIEW_TYPE_DIGITS || !active) return
        proxies.entries.removeAll { it.value.owner?.get() === view }
        view.call("initRenderEffect")
        if (!loggedDate) {
            loggedDate = true
            HookEnv.log("ClockUnionBlur: TimeTextView viewType=$type is the date/weekday, kept the stock XOS blur")
        }
    }

    private fun isClockProxy(proxy: Any?): Boolean {
        if (proxy == null) return false
        val state = proxies.getOrPut(proxy) { ProxyState() }
        state.isClock?.let { return it }
        val owner = creating.get()
        if (owner != null) {
            // Digits (hour, minute, colon) are type 0; the date and the weekday share the proxy class but not the look.
            val digits = (owner.field("viewType") as? Int ?: VIEW_TYPE_DIGITS) == VIEW_TYPE_DIGITS
            state.isClock = digits
            state.owner = WeakReference(owner)
            return digits
        }
        // The proxy class is shared by every XOS view that uses a union render effect, so the caller has to be
        // identified from the stack. Do this only once per proxy instance.
        val stack = Throwable().stackTrace
        val clock = stack.any { it.className.contains(CLOCK_CALLER) }
        state.isClock = clock
        if (!clock && !loggedNotClock) {
            loggedNotClock = true
            val frames = stack.take(30).joinToString(" <- ") { "${it.className.substringAfterLast('.')}.${it.methodName}(${it.lineNumber})" }
            HookEnv.log("ClockUnionBlur: proxy not recognised as clock (no $CLOCK_CALLER on stack). Stack: $frames")
        }
        return clock
    }

    private fun onUnionBlur(chain: Chain, kind: Int): Any? {
        val proxy = chain.thisObject
        if (proxy == null || !isClockProxy(proxy)) return chain.proceed()
        val state = proxies.getOrPut(proxy) { ProxyState() }
        if (kind == CROSS) state.crossRequested = true else state.backdropRequested = true
        // Glass active: do not let XOS enable its own union blur on the clock. Glass failed/off: keep stock blur.
        if (!active || LockscreenClockGlass.glassFailed) return chain.proceed()
        if (kind == CROSS) logCross() else logBackdrop()
        return null
    }

    private fun enableBlur(proxy: Any, method: String) {
        runCatching { proxy.javaClass.getMethod(method).invoke(proxy) }
    }

    private fun disableBlur(proxy: Any, method: String) {
        runCatching { proxy.javaClass.getMethod(method).invoke(proxy) }
    }

    private fun logCross() {
        if (loggedCross) return
        loggedCross = true
        HookEnv.log("ClockUnionBlur: clock cross-window blur disabled for glass")
    }

    private fun logBackdrop() {
        if (loggedBackdrop) return
        loggedBackdrop = true
        HookEnv.log("ClockUnionBlur: clock backdrop blur disabled for glass")
    }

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
        var isClock: Boolean? = null
        var owner: WeakReference<Any>? = null
        var kinds = 0
        var globalStock = 0f
        var localStock = 0f
        var crossRequested = false
        var backdropRequested = false
    }
}
