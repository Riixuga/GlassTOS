package com.miko.ghost.xposed.launcher

import android.content.pm.ApplicationInfo
import android.view.MotionEvent
import com.miko.ghost.xposed.glass.ComposeLiquidGlass
import com.miko.ghost.xposed.glass.GlassActivity
import com.miko.ghost.xposed.hook.HookEnv
import com.miko.ghost.xposed.hook.hookAll
import com.miko.ghost.xposed.prefs.ModulePrefs
import com.miko.ghost.xposed.systemui.ButtonGlass
import com.miko.ghost.xposed.systemui.CapturePacing
import com.miko.ghost.xposed.systemui.GlassConfig
import com.miko.ghost.xposed.systemui.SliderGlass
import com.miko.ghost.xposed.systemui.SwitchGlass
import com.miko.ghost.xposed.systemui.ViewGlassUnderlay
import java.util.concurrent.atomic.AtomicBoolean

// XOS keeps the launcher (dock, folders) in its own APK, so nothing hooked inside SystemUI ever
// reaches it. The lockscreen clock itself lives in SystemUI (com.transsion.keyguard.clock), the
// live-wallpaper APKs only ship the wallpaper catalogue. This module runs the launcher hooks plus
// the class-agnostic installers in that process; SurfaceProbe reports unknown glass surfaces.
object LauncherModule {

    val PACKAGES = setOf(
        "com.transsion.launcher3",
        "com.android.launcher3"
    )

    private val started = AtomicBoolean(false)

    private val installers: List<Pair<String, () -> Int>> = listOf(
        "ViewGlassUnderlay" to ViewGlassUnderlay::install,
        "ButtonGlass" to ButtonGlass::install,
        "SliderGlass" to SliderGlass::install,
        "SwitchGlass" to SwitchGlass::install,
        "LauncherGlass" to LauncherGlass::install,
        "LauncherIcons" to LauncherIcons::install,
        "LauncherPanels" to LauncherPanels::install,
        "LauncherWidgets" to LauncherWidgets::install,
        "LauncherFontOpacity" to LauncherFontOpacity::install,
        "SurfaceProbe" to SurfaceProbe::install,
        "InputActivity" to ::installInputActivity
    )

    fun claim(): Boolean = started.compareAndSet(false, true)

    // Every touch tells GlassActivity that the home screen is in use (full redraw rate); see GlassActivity. If the hook
    // cannot be installed the throttling stays off, so the glass can never be left slow by a missing signal.
    private fun installInputActivity(): Int {
        val hooks = HookEnv.findClass("android.view.ViewRootImpl").hookAll("enqueueInputEvent") { chain ->
            if (chain.args.firstOrNull() is MotionEvent) GlassActivity.poke()
            chain.proceed()
        }
        GlassActivity.enabled = hooks > 0
        return hooks
    }

    fun start(info: ApplicationInfo?) {
        // Live backdrop stays on here: unlike Settings, the launcher is drawn straight over the
        // wallpaper, so its dock and folder glass needs the real-time capture path.
        ModulePrefs.init(HookEnv.module, info?.deviceProtectedDataDir)
        // The launcher's own window holds the icons and folder content. Keep it out of the backdrop capture so the
        // glass blurs only what is behind the launcher (wallpaper), not its own drawing.
        ComposeLiquidGlass.excludeOwnWindows = true
        GlassConfig.reload()
        LauncherShapes.dockCornerPercent = GlassConfig.launcherDockCorner
        ModulePrefs.addListener {
            GlassConfig.reload()
            LauncherShapes.dockCornerPercent = GlassConfig.launcherDockCorner
            refresh()
        }
        installers.forEach { (name, install) ->
            try {
                HookEnv.owner = name
                val hooks = install()
                HookEnv.log(if (hooks > 0) "Launcher $name: $hooks hooks" else "Launcher $name: no hooks matched")
            } catch (throwable: Throwable) {
                HookEnv.log("Launcher $name install failed", throwable)
            }
        }
        HookEnv.owner = ""
        // The launcher captured at the panel rate (90/120 Hz); SystemUI has always been held to the Full-rate cap and
        // the performance / battery saver / thermal settings by this. Same pacing here.
        try {
            CapturePacing.start(::refresh)
        } catch (throwable: Throwable) {
            HookEnv.log("Launcher pacing failed", throwable)
        }
    }

    private fun refresh() {
        try {
            ViewGlassUnderlay.refresh()
            LauncherIcons.refresh()
            LauncherPanels.refresh()
            LauncherWidgets.refresh()
            LauncherFontOpacity.refresh()
            ButtonGlass.refresh()
            SliderGlass.refresh()
            SwitchGlass.refresh()
        } catch (throwable: Throwable) {
            HookEnv.log("Launcher refresh failed", throwable)
        }
    }
}
