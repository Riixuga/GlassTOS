package com.miko.glasslayer.transsion.xposed.ioslock

import android.graphics.Color
import android.graphics.RenderEffect
import android.graphics.drawable.GradientDrawable
import android.view.View
import com.miko.glasslayer.transsion.data.source.PrefKeys
import com.miko.glasslayer.transsion.xposed.hook.Guard
import com.miko.glasslayer.transsion.xposed.hook.HookEnv
import com.miko.glasslayer.transsion.xposed.hook.intercept
import com.miko.glasslayer.transsion.xposed.systemui.GlassConfig
import com.miko.glasslayer.transsion.xposed.systemui.ViewGlassUnderlay

object IosLockGlass {

    private const val PILL_VIEW = "com.miko.ioslock.ui.PillView"

    private val savedRenderEffects = java.util.WeakHashMap<View, RenderEffect?>()

    private fun renderEffectOf(view: View): RenderEffect? =
        try { view.javaClass.getMethod("getRenderEffect").invoke(view) as? RenderEffect } catch (_: Throwable) { null }

    private fun setRenderEffectOf(view: View, effect: RenderEffect?) {
        try { view.javaClass.getMethod("setRenderEffect", RenderEffect::class.java).invoke(view, effect) } catch (_: Throwable) { }
    }

    private fun isPill(view: View?): Boolean {
        val name = view?.javaClass?.name ?: return false
        return name == PILL_VIEW || name.endsWith(".PillView") || name.endsWith("PillView")
    }

    private fun pillShape(view: View): GradientDrawable {
        val half = (view.height.takeIf { it > 0 } ?: view.width.takeIf { it > 0 } ?: 1).toFloat() / 2f
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = half
            setColor(Color.TRANSPARENT)
        }
    }

    private fun attachGlass(view: View) {
        // Keep the view's own render effect (XOS pill blur) so it can be restored when glass is turned off.
        if (!savedRenderEffects.containsKey(view)) savedRenderEffects[view] = renderEffectOf(view)
        setRenderEffectOf(view, null)
        ViewGlassUnderlay.attach(
            view,
            PrefKeys.LOCKSCREEN_PILL,
            { GlassConfig.lockscreenPillActive },
            { GlassConfig.lockscreenPillTint },
            tintInGlass = true,
            source = { pillShape(it) }
        )
    }

    fun install(): Int {
        var hooks = 0

        // Disable XOS Transsion blur specifically for the IOSLock pill, so it
        // cannot override the GlassLayer glass.
        try {
            val depthUtil = HookEnv.findClass("com.transsion.systemui.blur.DepthUtil")
            val method = depthUtil?.getDeclaredMethod("enableEffectRowBlur", View::class.java, View::class.java)
            if (method != null) {
                method.isAccessible = true
                method.intercept { chain ->
                    val pill = chain.args.getOrNull(0) as? View
                    // Only suppress XOS's own blur while our glass is actually active. When the lockscreen pill glass
                    // is disabled, let XOS keep its built-in blur so the pill is not left blank.
                    if (isPill(pill) && GlassConfig.lockscreenPillActive) {
                        if (method.returnType == Boolean::class.javaPrimitiveType || method.returnType == Boolean::class.java) {
                            false
                        } else {
                            null
                        }
                    } else {
                        chain.proceed()
                    }
                }
                hooks++
            }
        } catch (_: Throwable) {
        }

        // Attach glass whenever a PillView is attached.
        try {
            val attached = View::class.java.getDeclaredMethod("onAttachedToWindow").apply { isAccessible = true }
            attached.intercept { chain ->
                val result = chain.proceed()
                val view = chain.thisObject as? View
                if (isPill(view) && GlassConfig.lockscreenPillActive) {
                    Guard.run("IosLockGlass.pill", Unit) { attachGlass(view!!) }
                }
                result
            }
            hooks++
        } catch (_: Throwable) {
        }

        // Re-apply on every draw: IOSLock may re-run ensurePillBlur/updatePill.
        try {
            val draw = View::class.java.getDeclaredMethod("draw", android.graphics.Canvas::class.java).apply { isAccessible = true }
            draw.intercept { chain ->
                val view = chain.thisObject as? View
                if (isPill(view)) {
                    if (GlassConfig.lockscreenPillActive) {
                        Guard.run("IosLockGlass.pill", Unit) { attachGlass(view!!) }
                    } else {
                        // Glass off: restore XOS's built-in pill blur instead of leaving it nulled.
                        val nonNullView = view!!
                        val original = savedRenderEffects[nonNullView]
                        if (original !== renderEffectOf(nonNullView)) setRenderEffectOf(nonNullView, original)
                        if (ViewGlassUnderlay.isAttached(nonNullView)) ViewGlassUnderlay.detach(nonNullView)
                    }
                }
                chain.proceed()
            }
            hooks++
        } catch (_: Throwable) {
        }

        return hooks
    }
}