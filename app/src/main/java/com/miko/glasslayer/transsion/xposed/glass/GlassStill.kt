package com.miko.glasslayer.transsion.xposed.glass

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.view.SurfaceControl
import android.view.View
import com.miko.glasslayer.transsion.xposed.hook.Guard
import com.miko.glasslayer.transsion.xposed.hook.HookEnv
import java.util.WeakHashMap

// The last glass frame, kept as a picture.
//
// While the launcher is covered (LauncherShapes.quiet) it stops drawing its glass, which is what drops the cost
// behind the notification shade. Dropping the draw alone left a gap: the launcher repaints its window while the
// shade animates, so the dock, the folder tiles, the icon page and the search / AI pills were painted blank for
// a moment and the glass snapped back in once the shade closed.
//
// So the launcher's own window layer is captured once, at the moment the cover starts: its composited frame,
// glass included (the same ScreenCapture path the backdrop uses, but of the window itself instead of the display,
// which keeps the shade out of the picture). Every glass view then draws its crop of that bitmap as a still while
// the glass is off. On the first live frame after the shade closes the still is dropped and the glass takes over
// (`cover(false)` -> clear).
//
// Only while the capture is in flight is the glass still drawn (`pending`), a handful of frames, so the still
// really holds what was on screen. A capture that never arrives leaves no still, which is the old behaviour.
object GlassStill {

    private const val TAG = "GlassStill"
    private const val TAG_DRAW = "GlassStill.draw"
    private const val TAG_DISCARD = "GlassStill.discard"
    private const val TAG_RECYCLE = "GlassStill.recycle"
    private const val MIN_SIZE = 4

    private class Still(val bitmap: Bitmap, val src: Rect, val dst: RectF)

    private class Crop(val view: View, val x: Int, val y: Int, val width: Int, val height: Int)

    private val main = Handler(Looper.getMainLooper())
    private val stills = WeakHashMap<View, Still>()
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)

    @Volatile
    private var picture: Bitmap? = null

    // A capture is in flight: the glass keeps drawing until it lands (LauncherShapes.quiet).
    @Volatile
    var pending = false
        private set

    val frozen: Boolean
        get() = synchronized(stills) { stills.isNotEmpty() }

    // Captures the window layer once for the given views. `onReady` runs on the main thread with the still in
    // place, so the caller can redraw the views that already painted a frame without the glass.
    fun start(surface: SurfaceControl, views: Collection<View>, onReady: () -> Unit) {
        if (pending || frozen) return
        pending = true
        val crops = ArrayList<Crop>()
        val location = IntArray(2)
        views.forEach { view ->
            val width = view.width
            val height = view.height
            if (!view.isAttachedToWindow || width < MIN_SIZE || height < MIN_SIZE) return@forEach
            view.getLocationInWindow(location)
            crops.add(Crop(view, location[0], location[1], width, height))
        }
        if (crops.isEmpty()) {
            pending = false
            return
        }
        val started = Guard.run(TAG, false) {
            ScreenCaptureBridge.captureLayer(surface, 1f) { captured -> onCaptured(captured, crops, onReady) }
        }
        if (!started) {
            pending = false
            HookEnv.log("$TAG: window capture unavailable, no still")
        }
    }

    private fun onCaptured(captured: Bitmap?, crops: List<Crop>, onReady: () -> Unit) {
        main.post {
            Guard.run(TAG, Unit) {
                pending = false
                if (captured == null) {
                    HookEnv.log("$TAG: window capture failed, no still")
                    return@run
                }
                val width = captured.width
                val height = captured.height
                if (width < MIN_SIZE || height < MIN_SIZE) return@run
                // The launcher was shown again while the capture was in flight: the glass is live, so the still
                // is not needed and the bitmap is released.
                if (!BlurFocus.launcherCovered) {
                    Guard.run(TAG_DISCARD, Unit) { if (!captured.isRecycled) captured.recycle() }
                    return@run
                }
                val ready = ArrayList<View>()
                synchronized(stills) {
                    crops.forEach { crop ->
                        val left = crop.x.coerceAtLeast(0)
                        val top = crop.y.coerceAtLeast(0)
                        val right = (crop.x + crop.width).coerceAtMost(width)
                        val bottom = (crop.y + crop.height).coerceAtMost(height)
                        if (right - left < MIN_SIZE || bottom - top < MIN_SIZE) return@forEach
                        stills[crop.view] = Still(
                            captured,
                            Rect(left, top, right, bottom),
                            RectF(0f, 0f, (right - left).toFloat(), (bottom - top).toFloat())
                        )
                        ready.add(crop.view)
                    }
                }
                if (ready.isEmpty()) {
                    Guard.run(TAG_DISCARD, Unit) { if (!captured.isRecycled) captured.recycle() }
                    return@run
                }
                picture = captured
                HookEnv.log("$TAG: ${ready.size} still(s) from a ${width}x$height window capture")
                onReady()
            }
        }
    }

    // Draws the still of `view` at its own origin, in the coordinates of `canvas`. False when there is none.
    fun draw(view: View, canvas: Canvas): Boolean {
        if (!BlurFocus.launcherCovered) return false
        val still = synchronized(stills) { stills[view] } ?: return false
        val bitmap = still.bitmap
        if (bitmap.isRecycled) return false
        Guard.run(TAG_DRAW, Unit) { canvas.drawBitmap(bitmap, still.src, still.dst, paint) }
        return true
    }

    // The glass is back: the picture is dropped and the next cover captures a fresh frame.
    fun clear() {
        pending = false
        val removed = synchronized(stills) {
            val had = stills.isNotEmpty()
            stills.clear()
            had
        }
        val released = picture
        picture = null
        if (removed || released != null) {
            released?.let { Guard.run(TAG_RECYCLE, Unit) { if (!it.isRecycled) it.recycle() } }
            HookEnv.log("$TAG: still dropped")
        }
    }
}
