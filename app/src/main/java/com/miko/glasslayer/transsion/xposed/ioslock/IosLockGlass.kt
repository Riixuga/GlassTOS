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
        val cls = HookEnv.findClass(PILL_VIEW) ?: return 0
        val method = try {
            cls.getDeclaredMethod("onAttachedToWindow").apply { isAccessible = true }
        } catch (_: Throwable) {
            null
        } ?: return 0
        return if (method.intercept { chain ->
            val result = chain.proceed()
            val view = chain.thisObject as? View
            if (view != null && GlassConfig.enabled) {
                Guard.run("IosLockGlass.pill", Unit) {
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