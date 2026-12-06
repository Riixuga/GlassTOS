package com.miko.glasslayer.transsion.xposed.ioslock

import android.graphics.Color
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

    private val attachedOnce = java.util.concurrent.atomic.AtomicBoolean(false)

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
        view.setRenderEffect(null)
        ViewGlassUnderlay.attach(
            view,
            PrefKeys.LOCKSCREEN_PILL,
            { GlassConfig.lockscreenPillActive },
            { GlassConfig.lockscreenPillTint },
            tintInGlass = true,
            source = { pillShape(it) }
        )
        if (attachedOnce.compareAndSet(false, true)) {
            HookEnv.log("IosLockGlass: pill glass attached (${view.javaClass.name})")
        }
    }

    private fun hookPillLifecycle(targetClass: Class<*>): Int {
        var hooks = 0
        try {
            val attached = targetClass.getDeclaredMethod("onAttachedToWindow").apply { isAccessible = true }
            attached.intercept { chain ->
                val result = chain.proceed()
                val view = chain.thisObject as? View
                if (isPill(view) && GlassConfig.lockscreenPill) {
                    Guard.run("IosLockGlass.pill", Unit) { attachGlass(view!!) }
                }
                result
            }
            hooks++
        } catch (_: Throwable) {
        }
        try {
            val draw = targetClass.getDeclaredMethod("draw", android.graphics.Canvas::class.java).apply { isAccessible = true }
            draw.intercept { chain ->
                val view = chain.thisObject as? View
                if (isPill(view) && GlassConfig.lockscreenPill) {
                    Guard.run("IosLockGlass.pill", Unit) { attachGlass(view!!) }
                }
                chain.proceed()
            }
            hooks++
        } catch (_: Throwable) {
        }
        return hooks
    }

    fun install(): Int {
        var hooks = 0

        try {
            val depthUtil = HookEnv.findClass("com.transsion.systemui.blur.DepthUtil")
            val method = depthUtil?.getDeclaredMethod("enableEffectRowBlur", View::class.java, View::class.java)
            if (method != null) {
                method.isAccessible = true
                method.intercept { chain ->
                    val pill = chain.args.getOrNull(0) as? View
                    if (isPill(pill)) {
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

        val pillClass = HookEnv.findClass(PILL_VIEW)
        if (pillClass != null) {
            hooks += hookPillLifecycle(pillClass)
        }
        hooks += hookPillLifecycle(View::class.java)

        return hooks
    }
}