package com.miko.ghost.xposed.ioslock

import android.content.pm.ApplicationInfo
import com.miko.ghost.xposed.hook.HookEnv
import com.miko.ghost.xposed.prefs.ModulePrefs
import com.miko.ghost.xposed.systemui.GlassConfig
import com.miko.ghost.xposed.systemui.ViewGlassUnderlay
import java.util.concurrent.atomic.AtomicBoolean

object IOSLockModule {

    // PillView IOSLock dibuat oleh MainHook IOSLock di dalam proses SystemUI (handleLoadPackage hanya aktif
    // untuk com.android.systemui), bukan di proses aplikasi com.miko.ioslock. Hook harus dipasang di SystemUI.
    val PACKAGES = setOf("com.android.systemui")

    private val started = AtomicBoolean(false)

    private val installers: List<Pair<String, () -> Int>> = listOf(
        // Hapus baris ini jika modul SystemUI Ghost sudah memanggil ViewGlassUnderlay.install() (hindari hook ganda).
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
                // Saklar glass pill diubah saat pill sudah tampil: terapkan/lepas langsung.
                IosLockGlass.resync()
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
