package com.miko.glasslayer.transsion.xposed.glass

import com.miko.glasslayer.transsion.data.source.PrefKeys

// Only the layer that is actually on screen keeps its glass.
//
// Every glass surface captures the display, blurs it and draws a shader, and each of those is a full frame of GPU
// work. When the notification shade is pulled over the home screen nothing of the launcher is visible, and while the
// keyguard is up only the lockscreen surfaces are, yet all of them kept drawing anyway. That is where the stutter
// when the shade opens comes from: the launcher repainted its dock, its folder tiles and every icon tile per frame
// behind a shade that covers them.
//
// Two inputs, one per process:
//   launcherCovered  set by the launcher backdrop gate (ComposeLiquidGlass) when the launcher window loses the
//                    focus, i.e. the notification shade, quick settings or the keyguard are in front of it.
//                    LauncherShapes.quiet drops the launcher glass while it is set, and GlassStill keeps the last
//                    captured frame of the dock, folders, icons and pills in its place.
//   locked           set from StatusBarStateControllerImpl in SystemUI while the keyguard is showing with the
//                    shade closed (see KeyguardFocus). Only the surfaces below stay live then; everything else
//                    gets its glass back once the screen is unlocked.
//
// Not a preference: it follows the screen, and an off surface still follows its own switch.
object BlurFocus {

    // Lockscreen glass plus what is opened from the lockscreen (bouncer, volume, power menu, dialogs, toasts).
    private val LOCKSCREEN_SURFACES = setOf(
        PrefKeys.LOCKSCREEN_NOTIFICATIONS,
        PrefKeys.LOCKSCREEN_PILL,
        PrefKeys.LOCKSCREEN_SHORTCUTS,
        PrefKeys.LOCKSCREEN_CLOCK,
        PrefKeys.FINGERPRINT,
        PrefKeys.BOUNCER,
        PrefKeys.MEDIA,
        PrefKeys.HEADS_UP,
        // The status bar is drawn on the lockscreen too, so its chips stay live.
        PrefKeys.STATUS_BAR_CHIPS,
        PrefKeys.VOLUME,
        PrefKeys.VOLUME_PANEL,
        PrefKeys.POWER_MENU,
        PrefKeys.DIALOGS,
        PrefKeys.TOASTS
    )

    @Volatile
    var launcherCovered = false

    @Volatile
    var locked = false

    // false while the keyguard covers the screen, so the shade / quick settings glass does not run behind it.
    fun allowed(surface: String): Boolean = !locked || surface in LOCKSCREEN_SURFACES
}
