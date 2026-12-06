package com.miko.glasslayer.transsion.xposed.systemui

import com.miko.glasslayer.transsion.xposed.glass.BlurFocus
import com.miko.glasslayer.transsion.xposed.hook.HookEnv
import com.miko.glasslayer.transsion.xposed.hook.hookAllAfter

// Only the lockscreen keeps its glass while the keyguard covers the screen (see BlurFocus).
//
// The keyguard state comes from StatusBarStateControllerImpl.setState(int):
//   0 SHADE         unlocked
//   1 KEYGUARD      locked, the lockscreen is the top layer: only its glass stays live
//   2 SHADE_LOCKED  locked with the shade pulled down: the shade is the top layer and keeps its glass, so nothing
//                   is suspended here (suspending it would drop the QS and notification glass on the lockscreen).
//
// Only the state is written; every surface reads GlassConfig.*Active on its own draw, so an unlock hands the glass
// back without a redraw of the surfaces that are behind the lockscreen.
object KeyguardFocus {

    private const val STATE_CONTROLLER = "com.android.systemui.statusbar.StatusBarStateControllerImpl"
    private const val KEYGUARD = 1

    @Volatile
    private var seen = -1

    fun install(): Int = HookEnv.findClass(STATE_CONTROLLER).hookAllAfter("setState") { chain, _ ->
        val state = chain.args.firstOrNull() as? Int ?: return@hookAllAfter
        if (state == seen) return@hookAllAfter
        seen = state
        val locked = state == KEYGUARD
        if (BlurFocus.locked != locked) {
            BlurFocus.locked = locked
            HookEnv.log("KeyguardFocus: state=$state lockscreen-only=$locked")
        }
    }
}
