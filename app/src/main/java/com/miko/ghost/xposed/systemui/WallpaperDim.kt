package com.miko.ghost.xposed.systemui

import android.app.WallpaperManager
import com.miko.ghost.xposed.hook.Guard
import com.miko.ghost.xposed.hook.HookEnv
import com.miko.ghost.xposed.hook.HostApplication
import kotlin.math.roundToInt

/**
 * Dim for the wallpaper only.
 *
 * The whole screen stays readable, only the wallpaper gets darker. The rider is the wallpaper itself, so the home
 * screen and the lock screen are dimmed together, and every glass surface on top keeps its own brightness.
 *
 * [WallpaperManager.setWallpaperDimAmount] is the system call SystemUI already uses for the keyguard dim. It is a
 * hidden SystemApi, hence the reflection, and it needs `SET_WALLPAPER_DIM_AMOUNT`. SystemUI is privileged on XOS so
 * the call is expected to pass; when it does not, the value is logged once and everything else keeps working.
 */
object WallpaperDim {

    private const val OWNER = "WallpaperDim"
    private const val METHOD = "setWallpaperDimAmount"

    // Kept below 1 so the wallpaper can still be seen; 1 would make it fully black.
    private const val MAX_DIM = 0.85f
    private const val LEVELS = 100f

    // Last value handed to the system, in 1/100 steps. -1 means nothing was applied yet in this process.
    private var applied = -1f
    private var loggedFailure = false

    fun install(): Int {
        refresh()
        return 1
    }

    fun refresh() {
        Guard.run("$OWNER.refresh", Unit) { apply(target()) }
    }

    private fun target(): Float =
        if (!GlassConfig.wallpaperDimActive) 0f else GlassConfig.wallpaperDim.coerceIn(0f, MAX_DIM)

    private fun apply(amount: Float) {
        val value = (amount * LEVELS).roundToInt() / LEVELS
        if (value == applied) return
        val context = HostApplication.get() ?: return
        val method = try {
            WallpaperManager::class.java.getMethod(METHOD, Float::class.javaPrimitiveType)
        } catch (t: Throwable) {
            logOnce("$METHOD is missing on this build", t)
            return
        }
        try {
            method.invoke(WallpaperManager.getInstance(context), value)
            applied = value
            HookEnv.log("$OWNER: wallpaper dim $value")
        } catch (t: Throwable) {
            logOnce("cannot call $METHOD with $value, SystemUI may lack SET_WALLPAPER_DIM_AMOUNT", t)
        }
    }

    private fun logOnce(message: String, throwable: Throwable) {
        if (loggedFailure) return
        loggedFailure = true
        HookEnv.log("$OWNER: $message", throwable)
    }
}
