package com.miko.ghost.xposed.systemui

import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Display
import android.view.SurfaceControl
import android.view.View
import android.view.WindowManager
import com.miko.ghost.xposed.glass.BackdropCapture
import com.miko.ghost.xposed.glass.BackdropClient
import com.miko.ghost.xposed.glass.BackdropFrame
import com.miko.ghost.xposed.glass.DEFAULT_REFRESH_RATE
import com.miko.ghost.xposed.hook.Guard
import com.miko.ghost.xposed.hook.HookEnv
import com.miko.ghost.xposed.hook.call
import com.miko.ghost.xposed.hook.callStatic
import com.miko.ghost.xposed.hook.field
import java.util.WeakHashMap
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * Backdrop for the lockscreen clock glass when there is no wallpaper bitmap to sample.
 *
 * A live wallpaper (XOS Custom Pictorial and friends) never goes through `ImageWallpaper$CanvasEngine`, and
 * `ClockWallpaper.load()` refuses it on purpose, so `LockWallpaperTracker.source` stays null and the log says
 * `no lock wallpaper bitmap yet (source=false)`. This client asks `BackdropCapture` for a screen capture taken with
 * every SystemUI window excluded (the keyguard window that holds the clock included), which leaves the wallpaper
 * layer, and hands that frame to `LockscreenClockGlass` in place of the wallpaper bitmap.
 *
 * Threading: `imageFor`, `map`, `forget`, `reset` and `onBackdrop` run on the main thread. `captureRect` and
 * `excludeLayers` are called from the capture thread and only read state that is guarded by a lock.
 */
internal object ClockCaptureBackdrop : BackdropClient {

    private class Entry {
        val rect = Rect()

        @Volatile
        var seenAt = 0L
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val entries = WeakHashMap<View, Entry>()
    private val excluded = ArrayList<SurfaceControl>()
    private val matrix = Matrix()
    private val bounds = RectF()
    private val location = IntArray(2)

    private var registered = false
    private var excludedAt = 0L
    private var latest: BackdropFrame? = null
    private var held: Bitmap? = null
    private var heldSource: Bitmap? = null
    private var loggedRegister = false
    private var loggedFrame = false
    private var loggedUnavailable = false

    @Volatile
    private var displayIndex = 0

    @Volatile
    private var displayRate = DEFAULT_REFRESH_RATE

    @Volatile
    private var blurHint = 0f

    /** off = not registered, waiting = registered but no frame yet, ready = a frame is available. */
    val status: String
        get() = when {
            !registered -> "off"
            held == null -> "waiting"
            else -> "ready"
        }

    override val displayId: Int
        get() = displayIndex

    override val preferredScale: Float
        get() = CAPTURE_SCALE

    override val preferredBlur: Float
        get() = blurHint

    override val refreshRate: Float
        get() = min(displayRate, MAX_FPS)

    // The wallpaper behind the clock hardly changes; once every client agrees, BackdropCapture slows down while the
    // captured pixels stay identical.
    override val allowsIdleBackoff: Boolean
        get() = true

    /**
     * Returns the latest backdrop bitmap, or null while there is none yet. Registers the capture client on the first
     * call and keeps it alive for as long as [view] stays visible. Call [map] with the same bitmap before sampling it.
     */
    fun imageFor(view: View, blurPx: Float): Bitmap? {
        if (!BackdropCapture.isAvailable) {
            if (!loggedUnavailable) {
                loggedUnavailable = true
                HookEnv.log("LockscreenClockGlass: capture backdrop unavailable, screen capture is not supported in this process")
            }
            return null
        }
        val now = SystemClock.uptimeMillis()
        blurHint = max(blurPx / BLUR_RATIO, 0f)
        view.display?.let {
            displayIndex = it.displayId
            displayRate = it.refreshRate
        }
        touch(view, now)
        refreshExcluded(now)
        if (!registered) {
            registered = true
            BackdropCapture.register(this)
            if (!loggedRegister) {
                loggedRegister = true
                HookEnv.log("LockscreenClockGlass: no wallpaper bitmap, using screen capture backdrop (blur hint ${blurHint}px)")
            }
        }
        return held
    }

    /**
     * Fills `face.wallpaperToView` for the current capture frame: bitmap pixels -> window -> clock view. The frame
     * knows which screen rectangle it covers and at which scale, so a cropped capture and a full-display capture
     * go through the same formula. `face.screenToLocal` must already be set.
     */
    fun map(face: ClockFace, root: View): Boolean {
        val frame = latest ?: return false
        root.getLocationOnScreen(location)
        val toWindow = face.wallpaperToScreen
        toWindow.setScale(1f / frame.scale, 1f / frame.scale)
        toWindow.postTranslate(frame.screenRect.left - location[0].toFloat(), frame.screenRect.top - location[1].toFloat())
        face.wallpaperToView.setConcat(face.screenToLocal, toWindow)
        return true
    }

    /** The view no longer needs a capture (a real wallpaper bitmap is available, or it was detached). */
    fun forget(view: View) {
        val removed = synchronized(entries) { entries.remove(view) != null }
        if (removed) mainHandler.post { Guard.run(TAG_IDLE, Unit) { stopIfIdle() } }
    }

    /** The wallpaper or the user changed: drop the held frame so the old picture is not drawn into the glass. */
    fun reset() {
        latest = null
        held = null
        heldSource = null
    }

    override fun captureRect(out: Rect): Boolean {
        val now = SystemClock.uptimeMillis()
        out.setEmpty()
        synchronized(entries) {
            entries.values.forEach { entry ->
                if (now - entry.seenAt > KEEP_MS || entry.rect.isEmpty) return@forEach
                if (out.isEmpty) out.set(entry.rect) else out.union(entry.rect)
            }
        }
        if (out.isEmpty) mainHandler.post { Guard.run(TAG_IDLE, Unit) { stopIfIdle() } }
        return !out.isEmpty
    }

    override fun excludeLayers(out: MutableCollection<SurfaceControl>) {
        synchronized(excluded) {
            excluded.forEach { surface -> if (surface.isValid) out.add(surface) }
        }
    }

    override fun onBackdrop(frame: BackdropFrame) {
        Guard.run(TAG_FRAME, Unit) {
            val now = SystemClock.uptimeMillis()
            // Prefer the blurred copy: it matches what ClockBlur gave the static wallpaper path. It lives in a small
            // ring of reader buffers that gets overwritten, so the frame is copied once per new picture.
            val source = frame.blurred?.takeUnless { it.isRecycled } ?: frame.bitmap
            var changed = false
            if (!source.isRecycled) {
                if (source !== heldSource) {
                    heldSource = source
                    held = freeze(source)
                    changed = true
                }
                latest = frame
                if (!loggedFrame) {
                    loggedFrame = true
                    HookEnv.log(
                        "LockscreenClockGlass: capture backdrop frame ${source.width}x${source.height} " +
                            "scale=${frame.scale} area=${frame.screenRect} blur=${frame.blurRadius} blurred=${frame.blurred != null}"
                    )
                }
            }
            refreshExcluded(now)
            val views = synchronized(entries) { entries.keys.toList() }
            views.forEach { view ->
                // A view that is gone, hidden or on a dark display stops refreshing its timestamp and expires.
                if (!view.isAttachedToWindow || !view.isShown || view.display?.state != Display.STATE_ON) return@forEach
                touch(view, now)
                if (changed) view.invalidate()
            }
        }
    }

    private fun touch(view: View, now: Long) {
        val entry = synchronized(entries) { entries.getOrPut(view) { Entry() } }
        view.rootView.getLocationOnScreen(location)
        matrix.reset()
        view.transformMatrixToGlobal(matrix)
        bounds.set(0f, 0f, view.width.toFloat(), view.height.toFloat())
        matrix.mapRect(bounds)
        bounds.offset(location[0].toFloat(), location[1].toFloat())
        synchronized(entries) {
            entry.rect.set(
                floor(bounds.left).toInt(),
                floor(bounds.top).toInt(),
                ceil(bounds.right).toInt(),
                ceil(bounds.bottom).toInt()
            )
        }
        entry.seenAt = now
    }

    private fun freeze(source: Bitmap): Bitmap = try {
        source.copy(Bitmap.Config.HARDWARE, false) ?: source
    } catch (_: Throwable) {
        source
    }

    private fun stopIfIdle() {
        if (!registered) return
        val now = SystemClock.uptimeMillis()
        val busy = synchronized(entries) { entries.values.any { now - it.seenAt <= KEEP_MS } }
        if (busy) return
        registered = false
        BackdropCapture.unregister(this)
        synchronized(entries) { entries.clear() }
    }

    // Every SystemUI window is excluded from the capture: the keyguard window with the clock itself (so the glass
    // never samples its own output) and the notification shade. Windows of the wallpaper service live in another
    // process and are not in WindowManagerGlobal.mRoots, so the wallpaper stays in the picture.
    private fun refreshExcluded(now: Long) {
        if (now - excludedAt < LAYER_REFRESH_MS) return
        excludedAt = now
        val roots = try {
            val global = HookEnv.findClass("android.view.WindowManagerGlobal").callStatic("getInstance")
            (global.field("mRoots") as? List<*>)?.toList()
        } catch (_: Throwable) {
            null
        } ?: return
        val next = ArrayList<SurfaceControl>()
        roots.forEach { root ->
            val view = root.call("getView") as? View ?: return@forEach
            if (!view.isAttachedToWindow) return@forEach
            val type = (root.field("mWindowAttributes") as? WindowManager.LayoutParams)?.type ?: return@forEach
            if (type < WindowManager.LayoutParams.FIRST_SYSTEM_WINDOW) return@forEach
            val surface = root.call("getSurfaceControl") as? SurfaceControl ?: return@forEach
            if (surface.isValid) next.add(surface)
        }
        synchronized(excluded) {
            excluded.clear()
            excluded.addAll(next)
        }
    }

    // Same ratio as ClockBlur: the static wallpaper path blurs with blurPx / 3, so the captured backdrop is asked
    // for the same amount. BackdropCapture uses the largest blur any client wants, so another glass surface that
    // asks for more also blurs the clock backdrop more.
    private const val BLUR_RATIO = 3f
    private const val CAPTURE_SCALE = 0.5f
    private const val MAX_FPS = 30f
    private const val KEEP_MS = 1500L
    private const val LAYER_REFRESH_MS = 250L
}

private const val TAG_FRAME = "ClockCaptureBackdrop.frame"
private const val TAG_IDLE = "ClockCaptureBackdrop.idle"
