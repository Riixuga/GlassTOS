package com.miko.ghost.xposed.systemui

import android.app.WallpaperManager
import android.content.Context
import android.os.IBinder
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
 * the call is expected to pass; when it does not, the value is logged and the call is retried on the next refresh.
 */
object WallpaperDim {

    private const val OWNER = "WallpaperDim"
    private const val METHOD = "setWallpaperDimAmount"
    private const val GET_METHOD = "getWallpaperDimAmount"

    // Kept below 1 so the wallpaper can still be seen; 1 would make it fully black.
    private const val MAX_DIM = 0.85f
    private const val LEVELS = 100f

    // Last value handed to the system, in 1/100 steps. -1 means nothing was applied yet in this process.
    @Volatile
    private var applied = -1f
    private var loggedFailure = false
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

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
        val context = HostApplication.get()
        if (context == null) {
            HookEnv.log("$OWNER: host application not ready yet, retrying")
            mainHandler.postDelayed({ Guard.run("$OWNER.retry", Unit) { refresh() } }, 1000L)
            return
        }
        var success = false
        var readBack: Float? = null
        var lastError: Throwable? = null

        // 1. Direct IWallpaperManager binder: avoids WallpaperManager's static globals.
        try {
            val iwm = wallpaperServiceBinder(context)
            if (iwm != null) {
                val method = iwm.javaClass.getMethod(METHOD, Float::class.javaPrimitiveType)
                method.invoke(iwm, value)
                success = true
                readBack = runCatching {
                    iwm.javaClass.getMethod(GET_METHOD).invoke(iwm) as? Float
                }.getOrNull()
            }
        } catch (t: Throwable) {
            lastError = t
        }

        // 2. WallpaperManager reflection, including a display-id variant some ROMs use.
        if (!success) {
            try {
                val wmClass = WallpaperManager::class.java
                val getInstance = wmClass.getMethod("getInstance", Context::class.java)
                val wm = getInstance.invoke(null, context)
                val candidates = listOf(
                    arrayOf(Float::class.javaPrimitiveType),
                    arrayOf(Float::class.javaPrimitiveType, Int::class.javaPrimitiveType)
                )
                for (params in candidates) {
                    val method = try {
                        wmClass.getMethod(METHOD, *params)
                    } catch (_: Throwable) {
                        null
                    } ?: continue
                    try {
                        if (params.size == 1) {
                            method.invoke(wm, value)
                        } else {
                            method.invoke(wm, value, 0)
                        }
                        success = true
                        readBack = runCatching {
                            wmClass.getMethod(GET_METHOD).invoke(wm) as? Float
                        }.getOrNull()
                        break
                    } catch (t: Throwable) {
                        lastError = t
                    }
                }
            } catch (t: Throwable) {
                lastError = t
            }
        }

        if (success) {
            applied = value
            HookEnv.log("$OWNER: wallpaper dim $value (read-back=${readBack ?: "n/a"})")
        } else {
            if (!loggedFailure) {
                loggedFailure = true
                HookEnv.log("$OWNER: cannot call $METHOD with $value", lastError)
            }
        }
    }

    private fun wallpaperServiceBinder(context: Context): Any? {
        return try {
            val smClass = Class.forName("android.os.ServiceManager")
            val getService = smClass.getMethod("getService", String::class.java)
            val binder = getService.invoke(null, "wallpaper") as? IBinder ?: return null
            val stubClass = Class.forName("android.app.IWallpaperManager\$Stub")
            val asInterface = stubClass.getMethod("asInterface", IBinder::class.java)
            asInterface.invoke(null, binder)
        } catch (_: Throwable) {
            null
        }
    }
}