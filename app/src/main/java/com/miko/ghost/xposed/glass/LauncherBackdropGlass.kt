package com.miko.ghost.xposed.glass

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import java.util.concurrent.CopyOnWriteArrayList
import java.util.WeakHashMap

internal sealed interface GateVerdict {

    // Clean frame: the caller stores it as the live backdrop of the root.
    object Accept : GateVerdict

    // Covered: the frame is dropped, the backdrop of the root stays where Cover put it.
    object Reject : GateVerdict

    // First covered frame. The caller replaces the live backdrop of the root with `rollback` (a frozen wallpaper
    // frame older than the cover) or, when there is none yet, removes it so the glass draws its dark fallback.
    class Cover(val rollback: BackdropFrame?) : GateVerdict
}

// Launcher glass must sample the wallpaper only.
//
// The launcher process captures the display and excludes its own windows, but the notification shade and quick
// settings are SystemUI windows, so every frame captured while they are on screen contains them (QS tiles, their
// labels, the shade blur). Folders and the dock then glass-sampled the shade instead of the wallpaper.
//
// The old gate (skip frames while the launcher window has no focus) was not enough, for two reasons:
//  * Focus is late at both ends. It leaves the launcher a few frames after the shade is already visible, and it
//    comes back well after the shade has left the screen. Frames captured in between were accepted.
//  * A frame that is merely kept is not safe. BackdropBlur renders into a small ring of ImageReader buffers and
//    the blurred bitmap of a frame wraps one of them, so a kept frame is overwritten by later captures. The "last
//    clean frame" turned into the shade a few frames after the cover started, which is why folders showed QS
//    tiles and their labels even though the frames themselves were being skipped.
//
// So while a root is covered no frame is accepted, and its backdrop is a frozen copy (see `freeze`) of a frame that
// is older than LOOKBACK_MS, which cannot contain the shade even when the focus loss is noticed late. After the
// focus is back, frames captured within FOCUS_SETTLE_MS are still dropped (the shade is often still animating away
// and a frame in flight was captured before the focus came back).
//
// Everything here runs on the main thread (onBackdrop is posted there).
internal class LauncherBackdropGate(private val freeze: (BackdropFrame) -> BackdropFrame) {

    private class State {
        var wasUnfocused = false
        var covered = false
        var settleUntil = 0L
        var pending: BackdropFrame? = null
        var pendingAt = 0L
        var stable: BackdropFrame? = null
    }

    private val states = WeakHashMap<View, State>()

    fun admit(root: View, frame: BackdropFrame, now: Long): GateVerdict {
        val state = states.getOrPut(root) { State() }
        val focused = root.hasWindowFocus()
        if (!focused) {
            state.wasUnfocused = true
        } else if (state.wasUnfocused) {
            state.wasUnfocused = false
            state.settleUntil = now + FOCUS_SETTLE_MS
        }

        if (!focused || frame.capturedAt < state.settleUntil) {
            if (state.covered) return GateVerdict.Reject
            state.covered = true
            // Anything accepted in the last LOOKBACK_MS may already show the first pixels of the shade.
            state.pending = null
            return GateVerdict.Cover(state.stable)
        }

        state.covered = false
        keepStable(state, frame, now)
        return GateVerdict.Accept
    }

    // `pending` is a frozen copy taken at pendingAt. Once it is LOOKBACK_MS old without a cover it becomes `stable`,
    // so `stable` is always at least LOOKBACK_MS older than any cover that has not been seen yet. One copy per
    // LOOKBACK_MS, nothing per frame.
    private fun keepStable(state: State, frame: BackdropFrame, now: Long) {
        val pending = state.pending
        if (pending == null) {
            state.pending = freeze(frame)
            state.pendingAt = now
            return
        }
        if (now - state.pendingAt < LOOKBACK_MS) return
        state.stable = pending
        state.pending = freeze(frame)
        state.pendingAt = now
    }

    private companion object {
        // The focus loss can trail the shade's first pixels by a few frames.
        const val LOOKBACK_MS = 350L

        // After the launcher window got focus back: the shade is often still animating away.
        const val FOCUS_SETTLE_MS = 400L
    }
}

// Whether the home screen is being used.
//
// The launcher is at rest most of the time: nothing moves and the wallpaper behind the glass is the picture it was a
// second ago. It was still redrawn on every vsync: one frame loop invalidates the folder tiles, another the icon
// pages (and runs IconGlass.update through reflection in every pre-draw), and every backdrop capture invalidates all
// glass views again. At 90/120 Hz that kept the GPU busy all the time, and opening the shade over the home screen
// (dock, folders, icons, widgets and suggestions all glass) dropped the frame rate to about 15.
//
// At rest the loops now tick every REST_INTERVAL_MS and the capture runs at REST_FPS. A touch, a glass view that
// moves, a new glass surface or the launcher getting uncovered switch back to the full rate at once (wake), so
// scrolling, dragging and the folder animation are drawn exactly as before. The launcher counts as at rest while the
// shade covers it. Without the touch hook (enabled = false) nothing is slowed down.
internal object GlassActivity {

    const val REST_INTERVAL_MS = 100L
    const val REST_FPS = 10f
    private const val ACTIVE_MS = 1_500L

    // True once something feeds poke(): the launcher's input hook. Until then every call to isActive() says "active".
    @Volatile
    var enabled = false

    // The launcher is covered by the shade or another app: whatever it draws is not seen.
    @Volatile
    var covered = false

    @Volatile
    private var lastActiveAt = 0L

    private val listeners = CopyOnWriteArrayList<Runnable>()
    private val main = Handler(Looper.getMainLooper())

    fun isActive(now: Long = SystemClock.uptimeMillis()): Boolean =
        !enabled || (!covered && now - lastActiveAt < ACTIVE_MS)

    fun poke() {
        val now = SystemClock.uptimeMillis()
        val wasActive = isActive(now)
        lastActiveAt = now
        if (wasActive) return
        if (Looper.myLooper() === Looper.getMainLooper()) wake() else main.post { wake() }
    }

    fun addWakeListener(listener: Runnable) {
        if (!listeners.contains(listener)) listeners.add(listener)
    }

    fun removeWakeListener(listener: Runnable) {
        listeners.remove(listener)
    }

    // Rest -> active: the loops would otherwise wait out their rest interval, and the capture its slow tick.
    private fun wake() {
        listeners.forEach { listener ->
            try {
                listener.run()
            } catch (_: Throwable) {
            }
        }
        BackdropCapture.captureNow()
    }
}
