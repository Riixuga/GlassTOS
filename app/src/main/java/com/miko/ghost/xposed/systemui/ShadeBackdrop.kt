package com.miko.ghost.xposed.systemui

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import com.miko.ghost.xposed.glass.ComposeLiquidGlass
import com.miko.ghost.xposed.hook.Guard
import com.miko.ghost.xposed.hook.HookEnv
import com.miko.ghost.xposed.hook.callStatic
import com.miko.ghost.xposed.hook.hookAll
import com.miko.ghost.xposed.hook.hookAllAfter
import com.miko.ghost.xposed.hook.proceedWithArgs
import com.miko.ghost.xposed.hook.setField
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap

/**
 * Makes the shade / quick settings background start from nothing every time it is opened.
 *
 * What was wrong: XOS paints the panel background (PanelBlurView) from a blurred screenshot. A request for it goes
 * through `TranBlurControllerImpl.blur(view, useCache, group, keyguard, callback)`, which with `useCache` set
 * reuses `cacheBitmap`, the screenshot taken the last time the panel opened. The screenshot for the new open is
 * taken asynchronously, so the panel first showed the app that was on screen before, and only a moment later the
 * real background. The glass backdrop frames of this module could do the same.
 *
 * Fix, applied only when the panel is being opened (its blur view is still transparent) and not for the lockscreen
 * wallpaper blur:
 *  - the cached screenshot is dropped and `useCache` is forced off, so the picture is always a new one;
 *  - the blur view draws nothing until XOS hands it the new picture (or [STALE_TIMEOUT_MS] has passed, so it can
 *    never stay hidden);
 *  - the cached glass backdrop frames are reset too ([ComposeLiquidGlass.resetBackdrop]).
 *
 * Class and method names were read from TranSystemUI (classes3.dex): TranBlurControllerImpl.blur,
 * StaticBlurHelper.enableBlur / enableTranssionBlur / disableBlur, PanelBlurView.draw.
 */
object ShadeBackdrop {

    private const val BLUR_CONTROLLER = "com.transsion.systemui.blur.TranBlurControllerImpl"
    private const val BLUR_HELPER = "com.transsion.systemui.blur.StaticBlurHelper"
    private const val PANEL_BLUR_VIEW = "com.transsion.systemui.widget.PanelBlurView"
    private const val SYSTEM_UI_DIALOG = "${SystemUiModule.PACKAGE}.statusbar.phone.SystemUIDialog"
    private const val CACHE_FIELD = "cacheBitmap"

    // The panel blur view is transparent while the panel is closed and ramps up as it opens. A request that arrives
    // while it is already clearly visible is a refresh of an open panel (a dialog, a state change) and is left alone.
    private const val OPENING_ALPHA = 0.35f
    private const val STALE_TIMEOUT_MS = 900L

    // XOS re-requests the panel blur and the shade window blur goes down and up again while a quick tiles dialog is
    // shown and when it closes. That is not the shade being opened: dropping the cached screenshot then made XOS take
    // a new one with the shade and its scrim on screen (a much darker background after the dialog opened), and hiding
    // the blur view until it arrived showed the wallpaper for a moment after the dialog closed. While a dialog is up,
    // and shortly after it is gone, none of the open handling below runs.
    private const val DIALOG_COOLDOWN_MS = 800L

    private val mainHandler = Handler(Looper.getMainLooper())
    private val stale = Collections.synchronizedMap(WeakHashMap<View, Long>())
    private val logged = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
    private val dialogs = Collections.newSetFromMap(Collections.synchronizedMap(WeakHashMap<Any, Boolean>()))

    @Volatile
    private var lastDialogEvent = 0L

    private fun dialogActive(): Boolean =
        dialogs.isNotEmpty() || SystemClock.uptimeMillis() - lastDialogEvent < DIALOG_COOLDOWN_MS

    @Volatile
    private var lastShadeRadius = 0

    private val active: Boolean
        get() = GlassConfig.enabled

    private fun note(message: String) {
        if (logged.add(message)) HookEnv.log("ShadeBackdrop: $message")
    }

    fun install(): Int {
        var hooks = 0
        val panel = HookEnv.findClass(PANEL_BLUR_VIEW)
        val helper = HookEnv.findClass(BLUR_HELPER)

        hooks += HookEnv.findClass(BLUR_CONTROLLER).hookAll("blur") { chain ->
            val view = chain.args.firstOrNull() as? View
            if (!active || view == null || panel?.isInstance(view) != true) return@hookAll chain.proceed()
            // A dialog over the shade: XOS asks for the panel blur again (and, once the dialog is gone, it can pick the
            // wallpaper blur because the foreground task looks like the launcher for a moment). Nothing about the
            // background changed, so the request is dropped and the picture it already has stays.
            if (dialogActive()) {
                note("panel blur request skipped while a dialog is up")
                return@hookAll null
            }
            // Closed panel: invisible or still (almost) transparent. An open one is just being refreshed.
            if (view.visibility == View.VISIBLE && view.alpha >= OPENING_ALPHA) return@hookAll chain.proceed()
            onShadeOpened()
            val keyguard = chain.args.getOrNull(3) as? Boolean ?: false
            if (keyguard || helper.callStatic("canTranBlur") != true) return@hookAll chain.proceed()

            markStale(view)
            chain.thisObject.setField(CACHE_FIELD, null)
            note("panel blur reset on open, cached screenshot dropped")
            chain.proceedWithArgs { args -> args[1] = false }
        }

        hooks += HookEnv.findClass(SYSTEM_UI_DIALOG).hookAllAfter("onStart") { chain, _ ->
            chain.thisObject?.let { dialogs.add(it) }
            lastDialogEvent = SystemClock.uptimeMillis()
            clearAllStale()
        }
        hooks += HookEnv.findClass(SYSTEM_UI_DIALOG).hookAllAfter("onStop") { chain, _ ->
            chain.thisObject?.let { dialogs.remove(it) }
            lastDialogEvent = SystemClock.uptimeMillis()
        }

        // The panel blur view draws nothing while it still holds the previous picture.
        hooks += panel.hookAll("draw") { chain ->
            val view = chain.thisObject as? View
            if (view != null && isStale(view)) null else chain.proceed()
        }

        // The new picture arrived (or the blur was switched off): show the view again.
        listOf("enableTranssionBlur", "enableBlur", "disableBlur").forEach { name ->
            hooks += helper.hookAllAfter(name) { chain, _ -> clearStale(chain.args.firstOrNull() as? View) }
        }
        return hooks
    }

    /** The shade window blur went from 0 to something: the shade is opening. */
    fun onShadeBlurRadius(radius: Int) {
        val opening = lastShadeRadius <= 0 && radius > 0
        lastShadeRadius = radius
        if (opening && !dialogActive()) onShadeOpened()
    }

    /** Called for every way the shade can be seen opening. The reset itself is debounced. */
    fun onShadeOpened() {
        if (!active || dialogActive()) return
        mainHandler.post { Guard.run("ShadeBackdrop.reset", Unit) { ComposeLiquidGlass.resetBackdrop() } }
    }

    private fun markStale(view: View) {
        val first = synchronized(stale) {
            if (stale.containsKey(view)) {
                false
            } else {
                stale[view] = System.nanoTime()
                true
            }
        }
        // The timer belongs to the first mark of an open, so repeated requests cannot keep the view hidden.
        if (first) mainHandler.postDelayed({ clearStale(view) }, STALE_TIMEOUT_MS)
    }

    private fun isStale(view: View): Boolean = stale.containsKey(view)

    private fun clearAllStale() {
        val views = synchronized(stale) { stale.keys.toList().also { stale.clear() } }
        views.forEach { it.postInvalidate() }
    }

    private fun clearStale(view: View?) {
        view ?: return
        if (stale.remove(view) != null) view.postInvalidate()
    }
}
