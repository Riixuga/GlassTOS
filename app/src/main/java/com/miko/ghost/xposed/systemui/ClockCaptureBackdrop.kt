package com.miko.ghost.xposed.systemui

import android.graphics.Bitmap
import android.graphics.Color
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
 * Backdrop for the lockscreen clock glass when there is no wallpaper bitmap to sample (live wallpapers).
 *
 * It takes SNAPSHOTS, not a video: one full-display capture with every SystemUI window excluded (what is left is the
 * wallpaper), kept as the backdrop, after which the client unregisters. The wallpaper behind a lockscreen clock does
 * not move, and a continuous capture next to the notification glass made the lockscreen lag.
 *
 * A snapshot is only trusted when it was taken from a calm lockscreen. Capturing at the wrong moment gave glass that
 * was black (the display was still in AOD or waking up) or that showed the home screen (the launcher is still on the
 * screen while the lockscreen comes up or goes away). So:
 *  - a capture is requested only after the clock has been on a display that is ON, fully opaque, for [STABLE_MS];
 *  - a captured frame that is (nearly) black is thrown away and retried;
 *  - a good snapshot is kept until the wallpaper changes ([reset]), XOS switched its own clock off
 *    ([refreshSoon]), or it is [REFRESH_AGE_MS] old, instead of being retaken on every wake-up.
 *
 * Threading: everything except `captureRect` and `excludeLayers` runs on the main thread.
 */
internal object ClockCaptureBackdrop : BackdropClient {

    private class Entry {
        val rect = Rect()
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val entries = WeakHashMap<View, Entry>()
    private val excluded = ArrayList<SurfaceControl>()
    private val matrix = Matrix()
    private val bounds = RectF()
    private val location = IntArray(2)

    private var registered = false
    private var excludedAt = 0L
    private var lastAsked = 0L
    private var heldAt = 0L
    private var stableSince = 0L
    private var retryAt = 0L
    private var scheduledFor = 0L
    private var attempts = 0
    private var refreshWanted = false
    private var latest: BackdropFrame? = null
    private var held: Bitmap? = null
    private var loggedRegister = false
    private var loggedUnavailable = false

    @Volatile
    private var needsFrame = false

    @Volatile
    private var displayIndex = 0

    @Volatile
    private var displayRate = DEFAULT_REFRESH_RATE

    @Volatile
    private var blurHint = 0f

    /** waiting = a capture is on its way, ready = a snapshot is held, off = nothing yet. */
    val status: String
        get() = when {
            needsFrame -> "waiting"
            held != null -> "ready"
            else -> "off"
        }

    override val displayId: Int
        get() = displayIndex

    override val preferredScale: Float
        get() = CAPTURE_SCALE

    override val preferredBlur: Float
        get() = blurHint

    // The whole display, so the snapshot stays valid while the clock moves or changes size.
    override val wantsFullDisplay: Boolean
        get() = true

    override val refreshRate: Float
        get() = min(displayRate, SNAPSHOT_FPS)

    override val allowsIdleBackoff: Boolean
        get() = true

    /**
     * Returns the held backdrop bitmap, or null while there is none yet. Called from every pre-draw of the clock, so
     * the common case (a good snapshot is held) returns at once. Call [map] before sampling the bitmap.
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
        val current = held
        if (current != null && !refreshWanted && now - heldAt < REFRESH_AGE_MS) return current
        if (needsFrame) return current

        // A long pause means the screen was off: give a snapshot that kept failing a fresh set of attempts.
        if (now - lastAsked > PAUSE_MS) attempts = 0
        lastAsked = now

        if (!isStable(view)) {
            stableSince = 0L
            wake(view, RECHECK_MS, now)
            return current
        }
        if (stableSince == 0L) stableSince = now
        val waited = now - stableSince
        if (waited < STABLE_MS) {
            wake(view, STABLE_MS - waited + 30L, now)
            return current
        }
        if (attempts >= MAX_ATTEMPTS) return current
        if (now < retryAt) {
            wake(view, retryAt - now + 30L, now)
            return current
        }
        blurHint = max(blurPx / BLUR_RATIO, 0f)
        view.display?.let {
            displayIndex = it.displayId
            displayRate = it.refreshRate
        }
        touch(view)
        requestFrame(now)
        return current
    }

    /**
     * Fills `face.wallpaperToView` for the held frame: bitmap pixels -> window -> clock view. The frame knows which
     * screen rectangle it covers and at which scale. `face.screenToLocal` must already be set.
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

    /** The view no longer needs a backdrop (a real wallpaper bitmap is available, or it was detached). */
    fun forget(view: View) {
        synchronized(entries) { entries.remove(view) }
    }

    /** The wallpaper or the user changed: drop the held snapshot so the old picture is not drawn into the glass. */
    fun reset() {
        latest = null
        held = null
        refreshWanted = false
        attempts = 0
        retryAt = 0L
        stableSince = 0L
    }

    /** Takes a new snapshot a moment from now, once XOS had time to hide its own clock. The old one stays until then. */
    fun refreshSoon() {
        mainHandler.postDelayed({ refreshWanted = true; attempts = 0 }, REFRESH_DELAY_MS)
    }

    override fun captureRect(out: Rect): Boolean {
        out.setEmpty()
        if (!needsFrame) return false
        synchronized(entries) {
            entries.values.forEach { entry ->
                if (entry.rect.isEmpty) return@forEach
                if (out.isEmpty) out.set(entry.rect) else out.union(entry.rect)
            }
        }
        return !out.isEmpty
    }

    override fun excludeLayers(out: MutableCollection<SurfaceControl>) {
        synchronized(excluded) {
            excluded.forEach { surface -> if (surface.isValid) out.add(surface) }
        }
    }

    override fun onBackdrop(frame: BackdropFrame) {
        if (!needsFrame) return
        Guard.run(TAG_FRAME, Unit) {
            // Prefer the blurred copy. It lives in a small ring of reader buffers that gets overwritten, so it is
            // copied once, here, and the copy is what the glass keeps using.
            val source = frame.blurred?.takeUnless { it.isRecycled } ?: frame.bitmap
            if (source.isRecycled) return@run
            needsFrame = false
            val now = SystemClock.uptimeMillis()
            val views = synchronized(entries) { entries.keys.toList() }

            val lastChance = attempts >= MAX_ATTEMPTS - 1
            val calm = views.any { it.isAttachedToWindow && isStable(it) }
            val reason = when {
                !calm -> "the lockscreen was not calm"
                !lastChance && looksBlack(source) -> "black frame (AOD or wake-up)"
                else -> null
            }
            if (reason != null) {
                attempts++
                retryAt = now + RETRY_MS
                stableSince = 0L
                HookEnv.log("LockscreenClockGlass: capture backdrop rejected, $reason (attempt $attempts of $MAX_ATTEMPTS)")
                views.forEach { wake(it, RETRY_MS + 50L, now) }
                mainHandler.post { Guard.run(TAG_IDLE, Unit) { stopIfIdle() } }
                return@run
            }

            held = freeze(source)
            latest = frame
            heldAt = now
            refreshWanted = false
            attempts = 0
            HookEnv.log(
                "LockscreenClockGlass: capture backdrop snapshot ${source.width}x${source.height} " +
                    "scale=${frame.scale} area=${frame.screenRect} blur=${frame.blurRadius} blurred=${frame.blurred != null}"
            )
            views.forEach { view -> if (view.isAttachedToWindow) view.invalidate() }
            mainHandler.post { Guard.run(TAG_IDLE, Unit) { stopIfIdle() } }
        }
    }

    private fun requestFrame(now: Long) {
        needsFrame = true
        refreshExcluded(now)
        if (registered) return
        registered = true
        BackdropCapture.register(this)
        if (!loggedRegister) {
            loggedRegister = true
            HookEnv.log("LockscreenClockGlass: no wallpaper bitmap, using screen capture backdrop (blur hint ${blurHint}px)")
        }
    }

    private fun stopIfIdle() {
        if (!registered || needsFrame) return
        registered = false
        BackdropCapture.unregister(this)
    }

    // The display is on, and the clock is fully drawn (it fades in while the lockscreen comes up).
    private fun isStable(view: View): Boolean {
        if (!view.isShown || view.display?.state != Display.STATE_ON) return false
        var alpha = 1f
        var node: View? = view
        while (node != null) {
            alpha *= node.alpha
            node = node.parent as? View
        }
        return alpha >= MIN_ALPHA
    }

    // A frame with no light in it: the display was in AOD, or the wallpaper was still hidden by the wake-up.
    private fun looksBlack(bitmap: Bitmap): Boolean = try {
        val small = bitmap.copy(Bitmap.Config.ARGB_8888, false)
        if (small == null) {
            false
        } else {
            val stepX = max(1, small.width / 16)
            val stepY = max(1, small.height / 24)
            var sum = 0L
            var count = 0
            var y = stepY / 2
            while (y < small.height) {
                var x = stepX / 2
                while (x < small.width) {
                    val color = small.getPixel(x, y)
                    sum += max(Color.red(color), max(Color.green(color), Color.blue(color)))
                    count++
                    x += stepX
                }
                y += stepY
            }
            small.recycle()
            count > 0 && sum / count < MIN_BRIGHTNESS
        }
    } catch (_: Throwable) {
        false
    }

    // The clock only draws when the keyguard window does, and a calm lockscreen does not: ask for another frame.
    private fun wake(view: View, delay: Long, now: Long) {
        val at = now + delay
        if (scheduledFor > now && scheduledFor <= at) return
        scheduledFor = at
        view.postInvalidateDelayed(delay)
    }

    private fun touch(view: View) {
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
    }

    private fun freeze(source: Bitmap): Bitmap = try {
        source.copy(Bitmap.Config.HARDWARE, false) ?: source
    } catch (_: Throwable) {
        source
    }

    // Every SystemUI window is excluded from the capture: the keyguard window with the clock itself (so the glass
    // never samples its own output) and the notification shade. The wallpaper service lives in another process and
    // is not in WindowManagerGlobal.mRoots, so the wallpaper stays in the picture.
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

    // Same ratio as ClockBlur: the static wallpaper path blurs with blurPx / 3.
    private const val BLUR_RATIO = 3f
    private const val CAPTURE_SCALE = 0.5f
    private const val SNAPSHOT_FPS = 10f

    private const val MIN_ALPHA = 0.98f
    private const val MIN_BRIGHTNESS = 8
    private const val STABLE_MS = 700L
    private const val RECHECK_MS = 250L
    private const val RETRY_MS = 700L
    private const val MAX_ATTEMPTS = 6
    private const val PAUSE_MS = 4000L
    private const val REFRESH_AGE_MS = 30 * 60 * 1000L
    private const val REFRESH_DELAY_MS = 700L
    private const val LAYER_REFRESH_MS = 250L
}

private const val TAG_FRAME = "ClockCaptureBackdrop.frame"
private const val TAG_IDLE = "ClockCaptureBackdrop.idle"
