package com.miko.glasslayer.transsion.xposed.glass

import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.view.SurfaceControl
import com.miko.glasslayer.transsion.xposed.hook.Guard
import java.nio.ByteBuffer
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.CRC32
import kotlin.math.roundToInt

object BackdropCapture {

    private const val TAG = "BackdropCapture"
    private const val CLIENT_TAG = "BackdropCapture.client"
    private const val MIN_FRAME_INTERVAL_MS = 4L
    private const val CAPTURE_MARGIN = 96
    private const val MIN_SCALE = 0.25f
    private const val MAX_SCALE = 0.75f
    private const val CAPTURE_TIMEOUT_MS = 1000L

    // Idle backoff. After a touch, a moved glass view, a changed frame or a new capture area the full rate is kept for
    // ACTIVE_WINDOW_MS (no extra work at all). After that each capture is compared with the previous one; while the
    // screen behind the glass is identical the previous frame (and its blur) is reused and the next capture is
    // delayed a little more each time, up to MAX_IDLE_MS. That stays well under the 400 ms a glass view is considered
    // alive for, so views keep being redrawn and nothing drops out. Any change snaps back to the full rate.
    private const val ACTIVE_WINDOW_MS = 600L
    private const val IDLE_STEP_MS = 50L
    private const val MAX_IDLE_MS = 150L

    private val clients: MutableSet<BackdropClient> = Collections.newSetFromMap(WeakHashMap())
    private val mainHandler = Handler(Looper.getMainLooper())
    private val inFlight = AtomicBoolean(false)

    @Volatile
    private var inFlightSince = 0L
    private val latestCapture = AtomicReference<PendingCapture?>(null)
    private val clientRect = Rect()
    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var running = false

    @Volatile
    var maxFps = 0

    @Volatile
    private var frameIntervalMs = (1000f / DEFAULT_REFRESH_RATE).toLong()
    private val blur = BackdropBlur()
    private val tickRunnable = Runnable { safeTick() }

    @Volatile
    private var activeUntil = 0L

    @Volatile
    private var idleDelayMs = 0L

    // The fields below are only touched on the capture thread.
    private var unchangedStreak = 0
    private var hasSignature = false
    private var lastSignature = 0L
    private var lastFrame: BackdropFrame? = null
    private val lastArea = Rect()
    private val crc = CRC32()
    private var signatureBuffer: ByteBuffer? = null
    private var signatureBroken = false

    val isAvailable: Boolean
        get() = ScreenCaptureBridge.isAvailable && !Guard.isBroken(TAG)

    fun register(client: BackdropClient) {
        synchronized(clients) { clients.add(client) }
        start()
        // A client that registers while the loop is still backed off from the previous session must not wait for
        // the next slow tick before it gets its first frame.
        wake()
    }

    fun captureNow() {
        val worker = handler ?: return
        worker.post {
            Guard.run(TAG, Unit) {
                if (inFlight.get()) return@run
                val snapshot = synchronized(clients) { clients.toList() }
                if (snapshot.isNotEmpty()) captureFor(snapshot)
            }
        }
    }

    fun unregister(client: BackdropClient) {
        synchronized(clients) { clients.remove(client) }
    }

    // Something is (about to be) moving on screen: go back to the full capture rate right away.
    fun wake() {
        activeUntil = SystemClock.uptimeMillis() + ACTIVE_WINDOW_MS
        if (idleDelayMs == 0L) return
        val worker = handler ?: return
        worker.post {
            idleDelayMs = 0L
            unchangedStreak = 0
            hasSignature = false
            worker.removeCallbacks(tickRunnable)
            safeTick()
        }
    }

    private fun start() {
        if (running) return
        running = true
        val worker = thread ?: HandlerThread("GlassLayerBackdrop").also {
            it.start()
            thread = it
            handler = Handler(it.looper)
        }
        Handler(worker.looper).post {
            resetIdle()
            safeTick()
        }
    }

    private fun resetIdle() {
        idleDelayMs = 0L
        unchangedStreak = 0
        hasSignature = false
        lastFrame = null
        lastArea.setEmpty()
        activeUntil = SystemClock.uptimeMillis() + ACTIVE_WINDOW_MS
    }

    private fun safeTick() {
        val worker = handler ?: return
        val delay = Guard.run(TAG, frameIntervalMs) { tick() }
        if (delay >= 0L && !Guard.isBroken(TAG)) {
            worker.removeCallbacks(tickRunnable)
            worker.postDelayed(tickRunnable, delay)
        } else {
            running = false
            lastFrame = null
            hasSignature = false
            Guard.run(TAG, Unit) { blur.release() }
        }
    }

    private fun tick(): Long {
        val snapshot = synchronized(clients) { clients.toList() }

        if (snapshot.isEmpty()) {
            return -1L
        }

        val startedAt = SystemClock.uptimeMillis()
        if (inFlight.get() && startedAt - inFlightSince > CAPTURE_TIMEOUT_MS) {
            ScreenCaptureBridge.reset()
            inFlight.set(false)
        }
        if (!inFlight.get()) captureFor(snapshot)
        val base = (frameIntervalMs - (SystemClock.uptimeMillis() - startedAt)).coerceAtLeast(1L)
        return maxOf(base, idleDelayMs)
    }


    private fun safeProcessLatest() {
        Guard.run(TAG, Unit) { processLatest() }
    }

    private fun processLatest() {
        val pending = latestCapture.getAndSet(null) ?: return
        val bitmap = pending.bitmap
        val screenRect = if (pending.fullDisplay) {
            Rect(
                0,
                0,
                (bitmap.width / pending.scale).roundToInt(),
                (bitmap.height / pending.scale).roundToInt()
            )
        } else {
            pending.captureRect
        }

        val now = SystemClock.uptimeMillis()
        val previous = lastFrame
        if (previous != null && now >= activeUntil && idleAllowed()) {
            val signature = signatureOf(bitmap)
            if (signature != null) {
                val sameScreen = hasSignature && signature == lastSignature &&
                    previous.scale == pending.scale &&
                    previous.blurRadius == pending.blurRadius &&
                    previous.screenRect == screenRect
                val firstLook = !hasSignature
                lastSignature = signature
                hasSignature = true
                if (sameScreen) {
                    unchangedStreak++
                    idleDelayMs = minOf(unchangedStreak * IDLE_STEP_MS, MAX_IDLE_MS)
                    publish(previous.copy(capturedAt = pending.startedAt, token = pending.token), pending.exclusive)
                    return
                }
                if (!firstLook) {
                    // The screen behind the glass changed: stay on the full rate for a while.
                    hasSignature = false
                    activeUntil = now + ACTIVE_WINDOW_MS
                }
            }
        } else {
            hasSignature = false
        }
        unchangedStreak = 0
        idleDelayMs = 0L

        val blurred = blur.blur(bitmap, pending.blurRadius * pending.scale)
        val frame = BackdropFrame(bitmap, screenRect, pending.scale, blurred, pending.blurRadius, pending.startedAt, pending.token)
        lastFrame = frame
        publish(frame, pending.exclusive)
    }

    private fun publish(frame: BackdropFrame, exclusive: Boolean) {
        mainHandler.post {
            val targets = synchronized(clients) { clients.toList() }.filter { !exclusive || it.wantsDisplayCapture }
            targets.forEach { client -> Guard.run(CLIENT_TAG, Unit) { client.onBackdrop(frame) } }
        }
    }

    private fun idleAllowed(): Boolean = !signatureBroken && synchronized(clients) {
        clients.isNotEmpty() && clients.all { it.allowsIdleBackoff }
    }

    // Checksum of the captured pixels. It reads the frame back, which is why it is only done once the screen has
    // been quiet for ACTIVE_WINDOW_MS, never on the full-rate path. If the read-back is not possible the backoff
    // switches itself off and everything behaves as before.
    private fun signatureOf(source: Bitmap): Long? {
        if (source.isRecycled) return null
        return try {
            val copy = source.copy(Bitmap.Config.ARGB_8888, false) ?: return null
            val size = copy.byteCount
            val buffer = signatureBuffer?.takeIf { it.capacity() >= size }
                ?: ByteBuffer.allocateDirect(size).also { signatureBuffer = it }
            buffer.clear()
            copy.copyPixelsToBuffer(buffer)
            copy.recycle()
            buffer.flip()
            crc.reset()
            crc.update(buffer)
            crc.value
        } catch (_: Throwable) {
            signatureBroken = true
            null
        }
    }

    private fun captureFor(snapshot: List<BackdropClient>) {
        val crop = Rect()
        val exclude = LinkedHashSet<SurfaceControl>()
        var displayId = 0
        var scale = 0f
        var blurRadius = 0f
        var fullDisplay = false
        var displayCapture = false
        var refreshRate = 0f
        var token: Any? = null
        val exclusiveClients = snapshot.filter { it.wantsDisplayCapture }
        val exclusive = exclusiveClients.isNotEmpty()
        val participants = if (exclusive) exclusiveClients else snapshot

        participants.forEach { client ->
            if (!client.captureRect(clientRect)) return@forEach
            if (crop.isEmpty) crop.set(clientRect) else crop.union(clientRect)
            client.excludeLayers(exclude)
            token = client.captureToken ?: token
            scale = maxOf(scale, client.preferredScale)
            blurRadius = maxOf(blurRadius, client.preferredBlur)
            fullDisplay = fullDisplay || client.wantsFullDisplay
            displayCapture = displayCapture || client.wantsDisplayCapture
            refreshRate = maxOf(refreshRate, client.refreshRate)
            displayId = client.displayId
        }

        val cap = maxFps
        if (cap > 0) refreshRate = if (refreshRate > 0f) minOf(refreshRate, cap.toFloat()) else cap.toFloat()
        if (refreshRate > 0f) {
            frameIntervalMs = (1000f / refreshRate).toLong().coerceAtLeast(MIN_FRAME_INTERVAL_MS)
        }
        if (crop.isEmpty) return
        crop.inset(-CAPTURE_MARGIN, -CAPTURE_MARGIN)
        if (!fullDisplay) {
            // A cropped frame is a real source crop for the capture: past the display edge it is either rejected or
            // filled with black, so the union is clamped to the display. Full-display captures ignore the crop.
            ScreenCaptureBridge.displayBounds(displayId)?.let { crop.intersect(it) }
            if (crop.isEmpty) return
        }
        if (crop.left < 0) crop.left = 0
        if (crop.top < 0) crop.top = 0

        val startedAt = SystemClock.uptimeMillis()
        inFlightSince = startedAt
        inFlight.set(true)
        val captureScale = scale.coerceIn(MIN_SCALE, MAX_SCALE)
        val captureRect = if (fullDisplay) Rect() else Rect(crop)
        if (captureRect != lastArea) {
            lastArea.set(captureRect)
            idleDelayMs = 0L
            unchangedStreak = 0
            hasSignature = false
            activeUntil = maxOf(activeUntil, startedAt + ACTIVE_WINDOW_MS)
        }
        val started = ScreenCaptureBridge.capture(
            displayId,
            captureRect,
            captureScale,
            exclude.toTypedArray(),
            displayCapture
        ) { bitmap ->
            if (bitmap == null) {
                inFlight.set(false)
                return@capture
            }
            val worker = handler
            if (worker == null) {
                inFlight.set(false)
                return@capture
            }
            inFlight.set(false)
            if (exclusive) {
                val screenRect = if (fullDisplay) {
                    Rect(0, 0, (bitmap.width / captureScale).roundToInt(), (bitmap.height / captureScale).roundToInt())
                } else {
                    Rect(captureRect)
                }
                val frame = BackdropFrame(bitmap, screenRect, captureScale, null, 0f, startedAt, token)
                mainHandler.post {
                    val targets = synchronized(clients) { clients.toList() }.filter { it.wantsDisplayCapture }
                    targets.forEach { client -> Guard.run(CLIENT_TAG, Unit) { client.onBackdrop(frame) } }
                }
                return@capture
            }
            val pending = PendingCapture(bitmap, captureRect, captureScale, blurRadius, fullDisplay, startedAt, token, exclusive)
            if (latestCapture.getAndSet(pending) == null) worker.post(::safeProcessLatest)
        }
        if (!started) inFlight.set(false)
    }
}
