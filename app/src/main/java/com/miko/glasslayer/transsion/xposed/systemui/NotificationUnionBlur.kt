package com.miko.glasslayer.transsion.xposed.systemui

import com.miko.glasslayer.transsion.xposed.hook.Guard
import com.miko.glasslayer.transsion.xposed.hook.HookEnv
import com.miko.glasslayer.transsion.xposed.hook.hookAll
import com.miko.glasslayer.transsion.xposed.hook.proceedWithArgs
import io.github.libxposed.api.XposedInterface.Chain
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap

/**
 * Frosted backdrop of notification rows.
 *
 * XOS gives a row its own union render effect through `TranUnionRenderEffectProxy`, the same proxy the keyguard
 * clock uses: `enableGlobalBlurRadius(F)` sets the cross-window radius and `enableLocalBlurRadius(F)` the backdrop
 * one. Rows set it from `TrNotificationBackgroundView` / `SystemNotificationRow` when they are created.
 *
 * A collapsed stack (one app's notifications) draws its children offset behind each other, so that stock blur stays
 * visible between the glass cards and on the lockscreen reads as the built-in blur: the glass is drawn on each card,
 * but the blur under the stack is not ours. With the notification glass on, the row radius is set to 0 so no stock
 * blur is left behind the glass, and the value recorded at init is put back when the notifications page is switched
 * off, without a SystemUI restart.
 *
 * Only the radius calls are hooked: `enableCrossWindowBlur` / `enableBackdropBlur` are left alone so the shade panel
 * blur itself is untouched, and the colours (`enableBlendColor*`) are what the rows draw their text with. The panel
 * blur is scaled by [XosShadeTweaks], the keyguard clock is left to [ClockUnionBlur].
 */
object NotificationUnionBlur {

    private const val UNION_PROXY = "com.transsion.hubsdk.api.view.TranUnionRenderEffectProxy"
    private const val CLOCK_CALLER = "TimeTextView"
    private const val GLOBAL = 1
    private const val LOCAL = 2
    private const val TAG_REFRESH = "NotificationUnionBlur.refresh"

    /** Classes that own the row blur. The panel blur is set up from other XOS classes and is not matched. */
    private val ROW_CALLERS = arrayOf(
        "NotificationBackgroundView",
        "SystemNotificationRow",
        "ExpandableNotificationRow",
        "NotificationChildrenContainer"
    )

    /** Row proxies seen so far, with the kinds they use and the XOS radius they were created with. */
    private val proxies = WeakHashMap<Any, ProxyState>()
    private val logged = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())

    /**
     * Module switch plus the Notifications page. The stock blur is only switched off where our glass is drawn: with
     * the page off the rows keep the XOS look, and a build without the capture bridge keeps it through [GlassConfig].
     */
    private val active: Boolean
        get() = GlassConfig.enabled && GlassConfig.notifications

    fun install(): Int {
        val proxy = HookEnv.findClass(UNION_PROXY) ?: return 0
        var hooks = proxy.hookAll("enableGlobalBlurRadius") { chain -> onRadius(chain, GLOBAL) }
        hooks += proxy.hookAll("enableLocalBlurRadius") { chain -> onRadius(chain, LOCAL) }
        return hooks
    }

    /**
     * Pushes the current state into row proxies that already exist (page switch or blur slider). With the page off
     * the XOS values recorded at init are put back, so the stock blur returns without a SystemUI restart.
     */
    fun refresh() {
        if (proxies.isEmpty()) return
        proxies.entries.toList().forEach { (proxy, state) ->
            Guard.run(TAG_REFRESH, Unit) {
                if (state.isRow != true) return@run
                if (state.kinds and GLOBAL != 0 && state.globalStock >= 0f) {
                    setRadius(proxy, "enableGlobalBlurRadius", if (active) 0f else state.globalStock)
                }
                if (state.kinds and LOCAL != 0 && state.localStock >= 0f) {
                    setRadius(proxy, "enableLocalBlurRadius", if (active) 0f else state.localStock)
                }
            }
        }
    }

    private fun onRadius(chain: Chain, kind: Int): Any? {
        val proxy = chain.thisObject
        if (!active || proxy == null) return chain.proceed()
        val stock = chain.args.getOrNull(0) as? Float ?: return chain.proceed()
        if (!isRowProxy(proxy)) return chain.proceed()
        val state = proxies.getOrPut(proxy) { ProxyState() }
        state.kinds = state.kinds or kind
        if (kind == GLOBAL) state.globalStock = stock else state.localStock = stock
        note(
            "radius-$kind",
            "row union blur radius $stock -> 0 (${if (kind == GLOBAL) "cross-window" else "backdrop"})"
        )
        return chain.proceedWithArgs { args -> args[0] = 0f }
    }

    private fun isRowProxy(proxy: Any): Boolean {
        val state = proxies.getOrPut(proxy) { ProxyState() }
        state.isRow?.let { return it }
        // The proxy class is shared by every XOS view that uses a union render effect, so the caller has to be
        // identified from the stack. This runs once per proxy instance.
        val stack = Throwable().stackTrace
        val clock = stack.any { it.className.contains(CLOCK_CALLER) }
        val row = !clock && stack.any { frame -> ROW_CALLERS.any { frame.className.contains(it) } }
        state.isRow = row
        if (!row) {
            note("not-row", "union proxy not recognised as a notification row, stock row blur kept")
        }
        return row
    }

    private fun setRadius(proxy: Any, method: String, radius: Float) {
        runCatching { proxy.javaClass.getMethod(method, Float::class.javaPrimitiveType).invoke(proxy, radius) }
    }

    private fun note(key: String, message: String) {
        if (logged.add(key)) HookEnv.log("NotificationUnionBlur: $message")
    }

    private class ProxyState {
        var isRow: Boolean? = null
        var kinds = 0
        var globalStock = -1f
        var localStock = -1f
    }
}
