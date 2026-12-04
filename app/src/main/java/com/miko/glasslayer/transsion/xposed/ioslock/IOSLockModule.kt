package com.miko.glasslayer.transsion.xposed.ioslock

import android.content.pm.ApplicationInfo
import com.miko.glasslayer.transsion.xposed.hook.HookEnv
import com.miko.glasslayer.transsion.xposed.prefs.ModulePrefs
import com.miko.glasslayer.transsion.xposed.systemui.GlassConfig
import com.miko.glasslayer.transsion.xposed.systemui.ViewGlassUnderlay
import java.util.concurrent.atomic.AtomicBoolean

object IOSLockModule {

    val PACKAGES = setOf("com.miko.ioslock")

    private val started = AtomicBoolean(false)

    private val installers: List<Pair<String, () -> Int>> = listOf(
        "ViewGlassUnderlay" to ViewGlassUnderlay::install,
        "IosLockGlass" to IosLockGlass::install
    )

    fun claim(): Boolean = started.compareAndSet(false, true)

    fun start(info: ApplicationInfo?) {
        GlassConfig.liveGlass = true
        ModulePrefs.init(HookEnv.module, info?.deviceProtectedDataDir)
        GlassConfig.reload()
        ModulePrefs.addListener {
            GlassConfig.reload()
            try {
                ViewGlassUnderlay.refresh()
            } catch (throwable: Throwable) {
                HookEnv.log("IOSLock refresh failed", throwable)
            }
        }
        installers.forEach { (name, install) ->
            try {
                HookEnv.owner = name
                val hooks = install()
                HookEnv.log(if (hooks > 0) "IOSLock $name: $hooks hooks" else "IOSLock $name: no hooks matched")
            } catch (throwable: Throwable) {
                HookEnv.log("IOSLock $name install failed", throwable)
            }
        }
        HookEnv.owner = ""
    }
}
