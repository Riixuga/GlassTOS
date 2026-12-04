package com.miko.glasslayer.transsion.xposed.ioslock

import android.view.View
import com.miko.glasslayer.transsion.data.source.PrefKeys
import com.miko.glasslayer.transsion.xposed.hook.Guard
import com.miko.glasslayer.transsion.xposed.hook.HookEnv
import com.miko.glasslayer.transsion.xposed.hook.intercept
import com.miko.glasslayer.transsion.xposed.systemui.GlassConfig
import com.miko.glasslayer.transsion.xposed.systemui.ViewGlassUnderlay

object IosLockGlass {

    private const val PILL_VIEW = "com.miko.ioslock.ui.PillView"

    fun install(): Int {
        val method = try {
            View::class.java.getDeclaredMethod("onAttachedToWindow").apply { isAccessible = true }
        } catch (_: Throwable) {
            null
        } ?: return 0
        return if (method.intercept { chain ->
            val result = chain.proceed()
            val view = chain.thisObject as? View
            if (view != null && view.javaClass.name == PILL_VIEW && GlassConfig.enabled) {
                Guard.run("IosLockGlass.pill", Unit) {
                    // Drop the stock blur so it cannot show through / over the glass.
                    view.setRenderEffect(null)
                    ViewGlassUnderlay.attach(
                        view,
                        PrefKeys.NOTIFICATIONS,
                        { GlassConfig.notifications },
                        { GlassConfig.notificationTint },
                        tintInGlass = true
                    )
                }
            }
            result
        } != null) 1 else 0
    }
}