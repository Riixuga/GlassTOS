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
```

But wait: `IWallpaperManager$Stub` is an inner class; `Class.forName("android.app.IWallpaperManager$Stub")` with $ works. Good.

Also `WallpaperManager.getInstance(context)` may return manager; method invoke. Good.

Now, the clock shrink gating: The user wants confirm only shrinks in scroll state. Our gating blocks SMALL when setting "0". But direct system calls for notification scroll? The system calls switchClockGear(SMALL) when notifications scrolled? According to ClockGearSync comment, XOS shrinks clock when notifications scrolled, arriving as normal call. Our gating blocks those if setting still "0"! Wait, that's a problem: If system calls SMALL while setting "0", we block it, preventing shrink in scroll state? Let's re-read.

The user: "jam mengecil saat ada notifikasi (salah) harusnya jam mengecil saat ioslock berada di state 3 ... (untuk notifikasi biasa jam tanpa ioslock sudah bisa mengecil dan membesar)". So for normal notifications (without ioslock), clock already shrinks/grows. With ioslock installed, the premature shrink happened because ioslock's call arrived while setting 0. The gating blocks SMALL when setting 0, which may also block legitimate system scroll shrink? But the system's notification scroll shrink might set the setting to "1" first? Or maybe the setting flips to "1" during scroll. Let's examine.

ioslock states: 1 pil, 2 expand, 3 scroll. The setting `key_switch_gear_to_small`: "1" small, "0" large. ioslock writes setting on applyState via ensureGear; desiredGear returns "0" when expand (progress <1.3) and "1" when scroll/album art. So during scroll, setting becomes "1". Then system calls switchClockGear(SMALL) with setting "1", passes. Good. During expand, setting "0", any SMALL call blocked. But normal notification scroll (without ioslock?) uses system's own shrink which may call switchClockGear(SMALL) with setting? The system might not use this setting; setting is ioslock's. Hmm.

The gating as implemented may be too aggressive: it blocks all SMALL calls while setting "0", including system's notification scroll shrink before ioslock sets setting. But maybe the system's shrink occurs after setting flips. Hard to know.

The memory says the fix is accepted: "hook switchClockGear sekarang memblokir panggilan SMALL saat setting ioslock masih 0". So keep.

But user now asks "confirm the clock only shrinks in scroll state." We can't confirm on device. We can improve logging? Already logs. Maybe no code change needed. But user wants confirmation. We can state not verified on device.

Now, the user also wants push to main. We need commit and push. But first build CI. Let's make changes, commit, push. But we need also maybe adjust default? Let's think if we should make dim appear by default. The user is angry that default 40 had no effect. If we keep toggle default false, dim won't appear until toggled. They say they ensured toggle on. The real issue is system API. Our robust code may help. But if it still doesn't appear, user will be angry. Could we add a fallback UI dim? That would guarantee appearance (at least lockscreen/home via views). But complex and risky. Let's evaluate.

Implementing a view-based dim:
- Home screen: launcher process. Add a full-screen black view with alpha at the bottom of the launcher's root view hierarchy, behind icons? The launcher root contains workspace; adding a view at index 0 with MATCH_PARENT and background black alpha would dim wallpaper but also dim icons? Icons are child views above, so they stay bright if the dim view is below them. But the dim view would also dim the dock? Dock is above. Good. But it might dim app icons' shadows? Fine.
- Lockscreen: SystemUI keyguard. Add a dim view in keyguard root behind content but above wallpaper. Could hook keyguard view attach.

But this duplicates system dim and may conflict. Also requires launcher module changes. The user asked "push to main" and fix dim. We could attempt, but risk. Given token budget large, but "build only what asked" and "do not polish". Adding view fallback is beyond? It might be necessary to make dim appear. But could break. Let's first try robust API + logging, push, and see CI. The user can test. If still not, iterate.

But the user explicitly: "Fix WallpaperDim so the dim actually appears on the device". They want it to appear. If system API fails on their device, robust API won't help. We need a fallback that doesn't depend on wallpaper engine. Let's implement a view-based dim as fallback or primary? The system API approach is elegant and affects both home/lock with one call, but if engine ignores, no effect. A view-based approach affects home (launcher) and lock (systemui) separately, but guarantees effect. We can do both: call system API (for wallpaper surfaces) AND add a dim overlay in launcher and SystemUI. But the overlay might be too much and could dim glass? Need z-order carefully.

Let's think about XOS/Transsion. The wallpaper on home is drawn by system in a window behind launcher. Launcher window is transparent. If we add a black View at the bottom of launcher's content view, it will be above the wallpaper window and below icons (if added at index 0 in the root ViewGroup). That dims wallpaper. Glass in launcher? The module's glass is drawn on dock/folder views, which are above the dim view, so they stay bright. Good.

On lockscreen, SystemUI's keyguard view is above wallpaper. Adding a black View at bottom of keyguard root dims wallpaper but stays below clock/glass. Good.

This fallback would make dim appear regardless of wallpaper engine. But it requires modifying launcher and systemui modules. The project already has launcher module and systemui module. We can add a simple installer that adds a dim view to the root window.

But when to add? Need find root view. In launcher, `Launcher` activity's content view. We can hook `Launcher.onCreate` or `onAttachedToWindow` of root view. In SystemUI, keyguard root.

This is significant. But maybe overkill. The user wants dim to appear; system API should appear on stock wallpaper. Let's not assume failure. However, user already tested system API (previous build) and said no effect. So system API didn't work on their device. Therefore we need a different mechanism. The fallback view approach is likely needed.

Let's implement a robust, minimal view-based dim that works on both home and lockscreen, independent of system API. We can keep system API call too (doesn't hurt). But if system API also dims, double dim. To avoid double, maybe skip system API and use views only. But system API dims the wallpaper bitmap for color extraction etc. Views are simpler and guaranteed.

Let's design:

1. Launcher (com.transsion.launcher3): Add a full-screen view (black with alpha) to the launcher's root content, behind everything. Need hook a method that gives root view. Could hook `Launcher.onCreate` after super, or `Launcher.onAttachedToWindow`? Better hook `com.android.launcher3.Launcher` class `onCreate` and add view to `findViewById(android.R.id.content)`? In launcher, content view is a ViewGroup. We can add a view with `LayoutParams(MATCH_PARENT, MATCH_PARENT)` at index 0. Set background color black with alpha based on pref. Need update alpha when pref changes. Also respect toggle.

But launcher module runs in launcher process, separate prefs? ModulePrefs in launcher? Let's check LauncherModule.<|end|><|start|>assist to=glob<|channel|>analysis <|constrain|>xml<|message|><rfl:parameter name="pattern">
**/LauncherModule.kt