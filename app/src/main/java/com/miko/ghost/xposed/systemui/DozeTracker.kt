package com.miko.ghost.xposed.systemui

import com.miko.ghost.xposed.hook.HookEnv
import com.miko.ghost.xposed.hook.call
import com.miko.ghost.xposed.hook.hookAllAfter
import java.util.concurrent.CopyOnWriteArrayList

object DozeTracker {

    private const val STATE_CONTROLLER = "com.android.systemui.statusbar.StatusBarStateControllerImpl"
    private const val STATE_KEYGUARD = 1

    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    private val amountListeners = CopyOnWriteArrayList<() -> Unit>()

    @Volatile
    var dozeAmount = 0f
        private set

    @Volatile
    var isDozing = false
        private set

    // StatusBarState: 0 = shade, 1 = keyguard (lockscreen), 2 = shade locked (shade pulled down on the lockscreen).
    @Volatile
    var statusBarState = 0
        private set

    /** True once setState has run, so a stale 0 (hook installed after the first setState) is told apart. */
    @Volatile
    var stateKnown = false
        private set

    val onLockscreen: Boolean
        get() = statusBarState == STATE_KEYGUARD

    fun install(): Int {
        var hooks = 0
        hooks += HookEnv.findClass(STATE_CONTROLLER).hookAllAfter("setDozeAmountInternal") { chain, _ ->
            val amount = chain.args.firstOrNull() as? Float ?: return@hookAllAfter
            if (amount != dozeAmount) {
                dozeAmount = amount
                amountListeners.forEach { it() }
            }
            val dozing = amount > 0f
            if (dozing == isDozing) return@hookAllAfter
            isDozing = dozing
            listeners.forEach { it() }
        }
        hooks += HookEnv.findClass(STATE_CONTROLLER).hookAllAfter("setState") { chain, _ ->
            val state = chain.thisObject.call("getState") as? Int ?: return@hookAllAfter
            if (state == statusBarState && stateKnown) return@hookAllAfter
            statusBarState = state
            stateKnown = true
            // Lockscreen show / hide (keyguard <-> shade) must wake listeners (depth clock, lockscreen media).
            listeners.forEach { it() }
        }
        return hooks
    }

    fun addListener(listener: () -> Unit) {
        listeners += listener
    }

    fun addAmountListener(listener: () -> Unit) {
        amountListeners += listener
    }
}
