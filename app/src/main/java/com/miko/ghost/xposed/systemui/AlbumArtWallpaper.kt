package com.miko.ghost.xposed.systemui

import android.R as AndroidR
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.DrawableContainer
import android.graphics.drawable.DrawableWrapper
import android.graphics.drawable.Icon
import android.graphics.drawable.LayerDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.animation.AccelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import com.miko.ghost.xposed.glass.ClockBlur
import com.miko.ghost.xposed.hook.Guard
import com.miko.ghost.xposed.hook.HookEnv
import com.miko.ghost.xposed.hook.call
import com.miko.ghost.xposed.hook.extra
import com.miko.ghost.xposed.hook.field
import com.miko.ghost.xposed.hook.hookAllAfter
import com.miko.ghost.xposed.hook.hookConstructorsAfter
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.WeakHashMap
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Album art wallpaper on the lockscreen media player.
 *
 * A tap on the player's album cover grows the artwork into a rounded square between the clock and the bottom
 * shortcuts, paints the screen with colours taken from the artwork and hides the player card. A second tap (on the
 * big cover) restores the card. Everything is driven by view hooks: no extra window, no SystemUI restart.
 *
 * The player itself is found through [MEDIA_PANEL]'s `mMediaViewHolder` (`player` / `albumView`), which is the same
 * holder `MediaGlass` already targets. The mode is only entered while the keyguard is showing and the media carousel
 * is attached to the keyguard host, so the quick settings player never triggers it.
 */
private const val IN_DURATION = 380L
private const val OUT_DURATION = 300L
private const val HIDE_DURATION = 260L
private const val ART_POLL_ATTEMPTS = 8
private const val ART_POLL_DELAY = 150L
private const val ART_FADE_GAP = 400L
private const val ART_MAX_SIDE = 1024
private const val COVER_WIDTH_RATIO = 0.72f
private const val COVER_HEIGHT_RATIO = 0.32f
private const val COVER_CENTER_RATIO = 0.50f
private const val COVER_CORNER_RATIO = 0.055f
private const val COVER_ENTER_SCALE = 0.84f
private const val COVER_EXIT_SCALE = 0.93f

object AlbumArtWallpaper {

    private const val MEDIA_PANEL = "${SystemUiModule.PACKAGE}.media.controls.ui.controller.MediaControlPanel"
    private const val KEYGUARD_MEDIA = "${SystemUiModule.PACKAGE}.media.controls.ui.controller.KeyguardMediaController"
    private const val KEYGUARD_STATE = "${SystemUiModule.PACKAGE}.statusbar.policy.KeyguardStateControllerImpl"
    private const val TRANSITION_LAYOUT = "${SystemUiModule.PACKAGE}.util.animation.TransitionLayout"

    private val mainHandler = Handler(Looper.getMainLooper())
    private val enforcing = ThreadLocal<Boolean>()
    private val toggles = WeakHashMap<View, View.OnClickListener>()
    private val stockClicks = WeakHashMap<View, View.OnClickListener>()
    private val keyguardContainers = ArrayList<WeakReference<View>>()
    private val retiring = Collections.newSetFromMap(WeakHashMap<AlbumSession, Boolean>())
    private val noted = Collections.newSetFromMap(WeakHashMap<Any, Boolean>())

    @Volatile
    private var active: AlbumSession? = null

    @Volatile
    private var keyguardMediaVisible = false

    fun install(): Int {
        var hooks = 0
        hooks += HookEnv.findClass(MEDIA_PANEL).hookAllAfter("bindPlayer") { chain, _ ->
            Guard.run(TAG, Unit) { onPlayerBound(chain.thisObject) }
        }
        hooks += HookEnv.findClass(MEDIA_PANEL).hookAllAfter("onDestroy") { chain, _ ->
            Guard.run(TAG, Unit) { onPanelDestroyed(chain.thisObject) }
        }
        hooks += HookEnv.findClass(KEYGUARD_MEDIA).hookConstructorsAfter { chain ->
            Guard.run(TAG, Unit) { rememberContainers(chain.thisObject) }
        }
        hooks += HookEnv.findClass(KEYGUARD_MEDIA).hookAllAfter("onMediaHostVisibilityChanged") { chain, _ ->
            Guard.run(TAG, Unit) {
                rememberContainers(chain.thisObject)
                val visible = chain.args.firstOrNull() == true
                if (keyguardMediaVisible != visible) keyguardMediaVisible = visible
                if (!visible) exit(animated = false)
            }
        }
        hooks += HookEnv.findClass(KEYGUARD_MEDIA).hookAllAfter("setVisibility") { chain, _ ->
            Guard.run(TAG, Unit) {
                rememberContainers(chain.thisObject)
                (chain.args.getOrNull(1) as? View)?.let(::rememberContainer)
                if (chain.args.firstOrNull() == View.GONE) exit(animated = false)
            }
        }
        // The carousel re-applies a view state after bindPlayer and can make the hidden card visible again. While the
        // mode is on, the media panel's own visibility changes are pushed back to hidden (guarded against re-entry).
        hooks += HookEnv.findClass(TRANSITION_LAYOUT).hookAllAfter("setVisibility") { chain, _ ->
            Guard.run(TAG, Unit) {
                val session = active ?: return@run
                val view = chain.thisObject as? View ?: return@run
                if (!session.isPlayer(view) || enforcing.get() == true) return@run
                enforcing.set(true)
                try {
                    session.forceHidden()
                } finally {
                    enforcing.set(false)
                }
            }
        }
        hooks += HookEnv.findClass(KEYGUARD_STATE).hookAllAfter("notifyKeyguardGoingAway") { _, _ ->
            Guard.run(TAG, Unit) { exit(animated = false) }
        }
        DozeTracker.addListener {
            Guard.run(TAG, Unit) { if (DozeTracker.isDozing) exit(animated = false) }
        }
        return hooks
    }

    fun refresh() {
        val session = active ?: return
        if (!albumModeEnabled()) {
            exit(animated = false)
            return
        }
        Guard.run(TAG, Unit) { session.ensureHidden() }
    }

    private fun albumModeEnabled(): Boolean = GlassConfig.albumArtWallpaperActive

    private fun onPlayerBound(panel: Any?) {
        panel ?: return
        val holder = panel.field("mMediaViewHolder") ?: return
        val album = holder.field("albumView") as? View ?: return
        attachToggle(panel, album)
        val session = active ?: return
        if (!session.isFor(panel)) return
        val player = holder.field("player") as? View ?: return
        session.rebind(player, album)
        session.ensureHidden()
        refreshArtwork(session)
    }

    private fun onPanelDestroyed(panel: Any?) {
        val session = active ?: return
        panel ?: return
        if (session.isFor(panel)) exit(animated = false)
    }

    private fun attachToggle(panel: Any, album: View) {
        val current = album.extra("mListenerInfo")?.field("mOnClickListener") as? View.OnClickListener
        val ours = toggles[album]
        if (current != null && current !== ours) {
            stockClicks[album] = current
        } else if (stockClicks[album] == null) {
            // The card itself usually owns the "open player" tap; keep it for everywhere the big cover is not used
            // (the quick settings player, or the lockscreen with the Media page off).
            ancestorClick(album)?.let { stockClicks[album] = it }
        }
        val listener = View.OnClickListener { Guard.run("$TAG.click", Unit) { onAlbumClick(panel, album) } }
        toggles[album] = listener
        album.setOnClickListener(listener)
    }

    private fun ancestorClick(view: View): View.OnClickListener? {
        var parent = view.parent
        while (parent is View) {
            val listener = parent.extra("mListenerInfo")?.field("mOnClickListener") as? View.OnClickListener
            if (listener != null) return listener
            parent = parent.parent
        }
        return null
    }

    private fun onAlbumClick(panel: Any, album: View) {
        if (active != null) {
            exit(animated = true)
            return
        }
        val stock = stockClicks[album]
        if (!albumModeEnabled() || DozeTracker.isDozing) {
            tapStock(album, stock)
            return
        }
        if (!album.isShown) return
        val holder = panel.field("mMediaViewHolder") ?: return
        val player = holder.field("player") as? View ?: return
        if (!player.isShown) return
        if (!onKeyguard(panel, player)) {
            noteOnce(panel, "not on the keyguard media host, album art wallpaper stays off")
            tapStock(album, stock)
            return
        }
        val artwork = artworkOf(panel, album) ?: run {
            noteOnce(panel, "no artwork bitmap yet, album art wallpaper not opened")
            tapStock(album, stock)
            return
        }
        start(panel, player, album, artwork)
    }

    private fun tapStock(album: View, stock: View.OnClickListener?) {
        if (stock == null || stock === toggles[album]) return
        Guard.run("$TAG.stock", Unit) { stock.onClick(album) }
    }

    private fun start(panel: Any, player: View, album: View, artwork: Bitmap) {
        exit(animated = false)
        val host = resolveHost(player.rootView)
        if (host == null) {
            HookEnv.log("$TAG: no full-screen host for the album art wallpaper")
            return
        }
        val metrics = player.resources.displayMetrics
        val width = host.width.takeIf { it > 0 } ?: metrics.widthPixels
        val height = host.height.takeIf { it > 0 } ?: metrics.heightPixels
        retiring.toList().forEach { it.detach() }
        retiring.clear()
        val session = AlbumSession(panel, player, album, host, width, height) { exit(animated = true) }
        active = session
        try {
            session.open(artwork)
        } catch (throwable: Throwable) {
            active = null
            session.detach()
            throw throwable
        }
        HookEnv.log("$TAG: album art wallpaper on")
    }

    private fun exit(animated: Boolean) {
        val session = active ?: return
        active = null
        session.close(animated) { retiring.remove(session) }
        if (animated) retiring.add(session)
        HookEnv.log("$TAG: album art wallpaper off")
    }

    private fun refreshArtwork(session: AlbumSession) {
        val token = session.newArtToken()
        fun attempt(left: Int) {
            if (!session.active || session.artToken != token) return
            val keepGoing = Guard.run(TAG, true) { session.pullArtwork(animated = true) }
            if (keepGoing && left > 0) mainHandler.postDelayed({ Guard.run(TAG, Unit) { attempt(left - 1) } }, ART_POLL_DELAY)
        }
        attempt(ART_POLL_ATTEMPTS)
    }

    private fun onKeyguard(panel: Any, player: View): Boolean {
        val controller = panel.field("keyguardStateController") ?: return false
        if (controller.call("isShowing") != true) return false
        if (keyguardMediaVisible) return true
        val containers = keyguardContainers.mapNotNull { it.get() }
        if (containers.isEmpty()) return false
        var current: View? = player
        while (current != null) {
            if (containers.any { it === current }) return true
            current = current.parent as? View
        }
        return false
    }

    private fun rememberContainers(controller: Any?) {
        controller ?: return
        (controller.field("singlePaneContainer") as? View)?.let(::rememberContainer)
        (controller.field("splitShadeContainer") as? View)?.let(::rememberContainer)
    }

    private fun rememberContainer(view: View) {
        keyguardContainers.removeAll { it.get() == null }
        if (keyguardContainers.any { it.get() === view }) return
        keyguardContainers.add(WeakReference(view))
    }

    private fun noteOnce(key: Any, message: String) {
        if (noted.add(key)) HookEnv.log("$TAG: $message")
    }

    private const val TAG = "AlbumArtWallpaper"
}

/**
 * One album art wallpaper session: the backdrop, the big cover and the hidden player card. Views are re-attached
 * when the media panel is re-inflated (a song change or a widget refresh can hand over a new player).
 */
private class AlbumSession(
    panel: Any,
    player: View,
    album: View,
    host: FrameLayout,
    width: Int,
    height: Int,
    private val onToggle: () -> Unit
) {
    private val panelRef = WeakReference(panel)
    private var playerRef = WeakReference(player)
    private var albumRef = WeakReference(album)
    private var hostRef = WeakReference(host)
    private var layoutAttached = false
    private var hostWidth = width
    private var hostHeight = height
    private val backdrop = AlbumBackdropView(host.context)
    private val cover = AlbumCoverView(host.context)
    private val density = host.resources.displayMetrics.density
    private var originalAlpha = player.alpha.takeIf { it > 0f } ?: 1f
    private var originalVisibility = View.VISIBLE
    private var artwork: Bitmap? = null
    private var sourceArtwork: Bitmap? = null
    private var stableArtReads = 0
    private var lastArtAt = 0L
    private var generation = 0

    val active: Boolean get() = !closed
    private var closed = false

    var artToken: Int = 0
        private set

    private val layoutListener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
        val current = hostRef.get() ?: return@OnLayoutChangeListener
        positionCover(current)
    }

    fun isFor(panel: Any): Boolean = panelRef.get() === panel

    fun isPlayer(view: View): Boolean = playerRef.get() === view

    fun forceHidden() {
        val player = playerRef.get() ?: return
        if (player.visibility != View.INVISIBLE) player.visibility = View.INVISIBLE
        if (player.alpha != 0f) player.alpha = 0f
    }

    fun open(artwork: Bitmap) {
        setArtwork(artwork, animated = false)
        attach(hostRef.get(), animate = true)
        hidePlayer(animated = true)
    }

    fun close(animated: Boolean, onClosed: () -> Unit) {
        closed = true
        artToken++
        generation++
        val token = generation
        restorePlayer(animated)
        hostRef.get()?.removeOnLayoutChangeListener(layoutListener)
        layoutAttached = false
        if (!animated) {
            detach()
            onClosed()
            return
        }
        cover.animate().cancel()
        backdrop.animate().cancel()
        cover.animate()
            .alpha(0f)
            .scaleX(COVER_EXIT_SCALE)
            .scaleY(COVER_EXIT_SCALE)
            .setDuration(OUT_DURATION)
            .setInterpolator(AccelerateInterpolator())
            .withEndAction {
                if (generation == token) {
                    detach()
                    onClosed()
                }
            }
            .start()
        backdrop.animate().alpha(0f).setDuration(OUT_DURATION).start()
    }

    fun detach() {
        hostRef.get()?.removeOnLayoutChangeListener(layoutListener)
        layoutAttached = false
        cover.animate().cancel()
        backdrop.animate().cancel()
        (cover.parent as? ViewGroup)?.removeView(cover)
        (backdrop.parent as? ViewGroup)?.removeView(backdrop)
        cover.release()
        backdrop.release()
        artwork = null
        sourceArtwork = null
    }

    fun rebind(newPlayer: View, newAlbum: View) {
        val oldPlayer = playerRef.get()
        if (oldPlayer !== newPlayer) {
            restorePlayerQuietly()
            playerRef = WeakReference(newPlayer)
            originalAlpha = newPlayer.alpha.takeIf { it > 0f } ?: 1f
            originalVisibility = View.VISIBLE
            hidePlayer(animated = false)
        }
        albumRef = WeakReference(newAlbum)
        val newHost = resolveHost(newPlayer.rootView)
        val oldHost = hostRef.get()
        if (newHost != null && newHost !== oldHost) {
            detach()
            hostRef = WeakReference(newHost)
            hostWidth = newHost.width.coerceAtLeast(hostWidth)
            hostHeight = newHost.height.coerceAtLeast(hostHeight)
            attach(newHost, animate = false)
        } else if (newHost != null) {
            hostWidth = newHost.width.takeIf { it > 0 } ?: hostWidth
            hostHeight = newHost.height.takeIf { it > 0 } ?: hostHeight
            positionCover(newHost)
        }
    }

    fun ensureHidden() {
        val player = playerRef.get() ?: return
        if (player.visibility == View.INVISIBLE && player.alpha == 0f) return
        hidePlayer(animated = false)
    }

    fun newArtToken(): Int {
        artToken++
        return artToken
    }

    fun pullArtwork(animated: Boolean): Boolean {
        val album = albumRef.get() ?: return false
        val panel = panelRef.get() ?: return false
        val bitmap = artworkOf(panel, album) ?: return true
        if (bitmap === sourceArtwork) {
            stableArtReads++
            return stableArtReads < 3
        }
        stableArtReads = 0
        setArtwork(bitmap, animated)
        return true
    }

    private fun setArtwork(source: Bitmap, animated: Boolean) {
        val now = SystemClock.uptimeMillis()
        val crossfade = animated && now - lastArtAt > ART_FADE_GAP
        lastArtAt = now
        stableArtReads = 0
        sourceArtwork = source
        // The album drawable belongs to the player and can be recycled on the next bind; the cover keeps its own
        // copy so a crossfade (and the frame after the song changes) can never draw a recycled bitmap.
        val owned = ownArtwork(source)
        artwork = owned
        cover.setArtwork(owned, crossfade)
        backdrop.setAlbum(owned)
    }

    private fun attach(host: FrameLayout?, animate: Boolean) {
        host ?: return
        hostWidth = host.width.takeIf { it > 0 } ?: hostWidth
        hostHeight = host.height.takeIf { it > 0 } ?: hostHeight
        if (backdrop.parent == null) {
            backdrop.alpha = if (animate) 0f else 1f
            host.addView(backdrop, 0, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        }
        if (cover.parent == null) {
            cover.setOnClickListener { onToggle() }
            host.addView(cover, coverParams(host))
        }
        if (!layoutAttached) {
            host.addOnLayoutChangeListener(layoutListener)
            layoutAttached = true
        }
        positionCover(host)
        if (animate) {
            val flight = albumFlight(host)
            backdrop.animate().alpha(1f).setDuration(IN_DURATION).setInterpolator(DecelerateInterpolator()).start()
            cover.animate().cancel()
            cover.alpha = 0.25f
            cover.scaleX = flight?.third ?: COVER_ENTER_SCALE
            cover.scaleY = flight?.third ?: COVER_ENTER_SCALE
            cover.translationX = flight?.first ?: 0f
            cover.translationY = flight?.second ?: (18f * density)
            cover.animate()
                .alpha(1f)
                .scaleX(1f)
                .scaleY(1f)
                .translationX(0f)
                .translationY(0f)
                .setDuration(IN_DURATION)
                .setInterpolator(DecelerateInterpolator())
                .start()
        } else {
            backdrop.animate().cancel()
            cover.animate().cancel()
            backdrop.alpha = 1f
            cover.alpha = 1f
            cover.scaleX = 1f
            cover.scaleY = 1f
            cover.translationX = 0f
            cover.translationY = 0f
        }
    }

    /** Where the small album cover sits right now, so the big cover can grow out of it instead of popping in. */
    private fun albumFlight(host: FrameLayout): Triple<Float, Float, Float>? {
        val album = albumRef.get() ?: return null
        if (!album.isShown || album.width <= 0 || album.height <= 0) return null
        val params = cover.layoutParams as? FrameLayout.LayoutParams ?: return null
        if (host.width <= 0 || params.height <= 0) return null
        val albumPoint = IntArray(2)
        val hostPoint = IntArray(2)
        album.getLocationOnScreen(albumPoint)
        host.getLocationOnScreen(hostPoint)
        val albumCenterX = albumPoint[0] - hostPoint[0] + album.width / 2f
        val albumCenterY = albumPoint[1] - hostPoint[1] + album.height / 2f
        val coverCenterX = host.width / 2f
        val coverCenterY = params.topMargin + params.height / 2f
        val scale = min(album.width, album.height).toFloat() / params.height
        return Triple(albumCenterX - coverCenterX, albumCenterY - coverCenterY, scale.coerceIn(0.2f, 1f))
    }

    private fun coverParams(host: FrameLayout): FrameLayout.LayoutParams {
        val size = coverSize(host)
        return FrameLayout.LayoutParams(size, size, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
            topMargin = coverTop(host, size)
        }
    }

    private fun positionCover(host: FrameLayout) {
        val width = host.width.takeIf { it > 0 } ?: hostWidth
        val height = host.height.takeIf { it > 0 } ?: hostHeight
        if (width <= 0 || height <= 0) return
        hostWidth = width
        hostHeight = height
        val size = min(width * COVER_WIDTH_RATIO, height * COVER_HEIGHT_RATIO).roundToInt().coerceAtLeast(1)
        val top = (height * COVER_CENTER_RATIO - size / 2f).roundToInt().coerceAtLeast(0)
        cover.cornerRadius = size * COVER_CORNER_RATIO
        val params = cover.layoutParams as? FrameLayout.LayoutParams
        if (params == null || params.width != size || params.height != size || params.topMargin != top) {
            cover.layoutParams = FrameLayout.LayoutParams(size, size, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
                topMargin = top
            }
        }
    }

    private fun coverSize(host: FrameLayout): Int {
        val width = host.width.takeIf { it > 0 } ?: hostWidth
        val height = host.height.takeIf { it > 0 } ?: hostHeight
        return min(width * COVER_WIDTH_RATIO, height * COVER_HEIGHT_RATIO).roundToInt().coerceAtLeast(1)
    }

    private fun coverTop(host: FrameLayout, size: Int): Int {
        val height = host.height.takeIf { it > 0 } ?: hostHeight
        return (height * COVER_CENTER_RATIO - size / 2f).roundToInt().coerceAtLeast(0)
    }

    private fun hidePlayer(animated: Boolean) {
        val player = playerRef.get() ?: return
        player.animate().cancel()
        if (!animated) {
            player.alpha = 0f
            player.visibility = View.INVISIBLE
            return
        }
        player.animate()
            .alpha(0f)
            .setDuration(HIDE_DURATION)
            .setInterpolator(DecelerateInterpolator())
            .withEndAction {
                if (!closed) player.visibility = View.INVISIBLE
            }
            .start()
    }

    private fun restorePlayer(animated: Boolean) {
        val player = playerRef.get() ?: return
        player.animate().cancel()
        player.visibility = originalVisibility
        if (animated && originalVisibility == View.VISIBLE) {
            player.alpha = 0f
            player.animate().alpha(originalAlpha).setDuration(OUT_DURATION).setInterpolator(DecelerateInterpolator()).start()
        } else {
            player.alpha = originalAlpha
        }
    }

    private fun restorePlayerQuietly() {
        val player = playerRef.get() ?: return
        player.animate().cancel()
        player.visibility = originalVisibility
        player.alpha = originalAlpha
    }
}

/** Full-screen wash: dominant colours of the artwork, its blurred ambient image and a readability scrim. */
private class AlbumBackdropView(context: Context) : View(context) {

    private val layerPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val artPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val scrimPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val artMatrix = Matrix()

    private var palette = fallbackPalette()
    private var wash: Bitmap? = null
    private var glowPrimary: Shader? = null
    private var glowSecondary: Shader? = null
    private var topScrim: Shader? = null
    private var bottomScrim: Shader? = null

    init {
        setWillNotDraw(false)
        artPaint.alpha = 86
    }

    fun setAlbum(bitmap: Bitmap?) {
        wash = bitmap?.let { blur(it) }
        palette = bitmap?.let { paletteOf(it) } ?: fallbackPalette()
        rebuildShaders()
        invalidate()
    }

    fun release() {
        wash = null
    }

    override fun onSizeChanged(width: Int, height: Int, oldWidth: Int, oldHeight: Int) {
        super.onSizeChanged(width, height, oldWidth, oldHeight)
        rebuildShaders()
    }

    override fun onDraw(canvas: Canvas) {
        val width = width.toFloat()
        val height = height.toFloat()
        if (width <= 0f || height <= 0f) return
        canvas.drawColor(palette.base)
        glowPrimary?.let {
            layerPaint.shader = it
            canvas.drawRect(0f, 0f, width, height, layerPaint)
        }
        glowSecondary?.let {
            layerPaint.shader = it
            canvas.drawRect(0f, 0f, width, height, layerPaint)
        }
        wash?.takeUnless { it.isRecycled }?.let { bitmap ->
            val scale = max(width / bitmap.width, height / bitmap.height)
            artMatrix.setScale(scale, scale)
            artMatrix.postTranslate((width - bitmap.width * scale) / 2f, (height - bitmap.height * scale) / 2f)
            canvas.drawBitmap(bitmap, artMatrix, artPaint)
        }
        topScrim?.let {
            scrimPaint.shader = it
            canvas.drawRect(0f, 0f, width, height * 0.5f, scrimPaint)
        }
        bottomScrim?.let {
            scrimPaint.shader = it
            canvas.drawRect(0f, height * 0.5f, width, height, scrimPaint)
        }
    }

    private fun rebuildShaders() {
        val width = width.toFloat()
        val height = height.toFloat()
        if (width <= 0f || height <= 0f) return
        val reach = max(width, height)
        glowPrimary = RadialGradient(
            width * 0.16f,
            height * 0.24f,
            reach * 0.82f,
            palette.glow,
            Color.TRANSPARENT,
            Shader.TileMode.CLAMP
        )
        glowSecondary = RadialGradient(
            width * 0.88f,
            height * 0.76f,
            reach * 0.68f,
            palette.accent,
            Color.TRANSPARENT,
            Shader.TileMode.CLAMP
        )
        topScrim = LinearGradient(
            0f,
            0f,
            0f,
            height * 0.5f,
            intArrayOf(SCRIM_TOP, Color.TRANSPARENT),
            floatArrayOf(0f, 1f),
            Shader.TileMode.CLAMP
        )
        bottomScrim = LinearGradient(
            0f,
            height * 0.5f,
            0f,
            height,
            intArrayOf(Color.TRANSPARENT, SCRIM_BOTTOM),
            floatArrayOf(0f, 1f),
            Shader.TileMode.CLAMP
        )
    }

    private fun blur(bitmap: Bitmap): Bitmap? = try {
        if (bitmap.isRecycled) null else ClockBlur.apply(bitmap, 240f, width.coerceAtLeast(1080).toFloat())
    } catch (_: Throwable) {
        null
    }

    private companion object {
        val SCRIM_TOP = 0x7A000000.toInt()
        const val SCRIM_BOTTOM = 0x66000000
    }
}

/** The enlarged artwork: a rounded square, centre-cropped, with a hairline rim and a press wash. */
private class AlbumCoverView(context: Context) : View(context) {

    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = 0x33FFFFFF
    }
    private val pressPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x1AFFFFFF }
    private val path = Path()
    private val rect = RectF()

    private var currentBitmap: Bitmap? = null
    private var previousBitmap: Bitmap? = null
    private var currentShader: BitmapShader? = null
    private var previousShader: BitmapShader? = null
    private var fade = 1f
    private var fadeAnimator: ValueAnimator? = null

    var cornerRadius: Float = 0f
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }

    init {
        isClickable = true
        isFocusable = true
        contentDescription = "Album art wallpaper"
        rimPaint.strokeWidth = 1.2f * resources.displayMetrics.density
    }

    fun setArtwork(bitmap: Bitmap, animated: Boolean) {
        if (bitmap === currentBitmap) return
        val next = try {
            BitmapShader(bitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        } catch (_: Throwable) {
            return
        }
        val hadArtwork = currentBitmap != null
        previousBitmap = currentBitmap
        previousShader = currentShader
        currentBitmap = bitmap
        currentShader = next
        applyMatrix(previousBitmap, previousShader)
        applyMatrix(currentBitmap, next)
        fadeAnimator?.cancel()
        if (animated && hadArtwork) {
            fade = 0f
            fadeAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 360L
                interpolator = DecelerateInterpolator()
                addUpdateListener {
                    fade = it.animatedValue as Float
                    invalidate()
                }
                start()
            }
        } else {
            fade = 1f
            previousShader = null
        }
        invalidate()
    }

    fun release() {
        fadeAnimator?.cancel()
        fadeAnimator = null
        currentBitmap = null
        previousBitmap = null
        currentShader = null
        previousShader = null
    }

    override fun onSizeChanged(width: Int, height: Int, oldWidth: Int, oldHeight: Int) {
        super.onSizeChanged(width, height, oldWidth, oldHeight)
        applyMatrix(currentBitmap, currentShader)
        applyMatrix(previousBitmap, previousShader)
    }

    override fun onDraw(canvas: Canvas) {
        val width = width.toFloat()
        val height = height.toFloat()
        val shader = currentShader ?: return
        if (width <= 0f || height <= 0f) return
        path.rewind()
        rect.set(0f, 0f, width, height)
        path.addRoundRect(rect, cornerRadius, cornerRadius, Path.Direction.CW)
        val save = canvas.save()
        canvas.clipPath(path)
        if (previousBitmap?.isRecycled != true) {
            previousShader?.let {
                bitmapPaint.shader = it
                bitmapPaint.alpha = ((1f - fade).coerceIn(0f, 1f) * 255f).roundToInt()
                canvas.drawRect(rect, bitmapPaint)
            }
        }
        bitmapPaint.shader = shader
        bitmapPaint.alpha = (fade.coerceIn(0f, 1f) * 255f).roundToInt()
        canvas.drawRect(rect, bitmapPaint)
        bitmapPaint.alpha = 255
        if (isPressed) canvas.drawRect(rect, pressPaint)
        canvas.restoreToCount(save)
        canvas.drawPath(path, rimPaint)
    }

    private fun applyMatrix(bitmap: Bitmap?, shader: BitmapShader?) {
        if (bitmap == null || shader == null || bitmap.isRecycled) return
        val width = width.toFloat()
        val height = height.toFloat()
        if (width <= 0f || height <= 0f || bitmap.width == 0 || bitmap.height == 0) return
        val scale = max(width / bitmap.width, height / bitmap.height)
        val matrix = Matrix()
        matrix.setScale(scale, scale)
        matrix.postTranslate((width - bitmap.width * scale) / 2f, (height - bitmap.height * scale) / 2f)
        shader.setLocalMatrix(matrix)
    }
}

/** Dominant colours of an album cover, weighted towards saturated pixels so a grey border cannot win. */
private class AlbumPalette(val base: Int, val glow: Int, val accent: Int)

private fun paletteOf(bitmap: Bitmap): AlbumPalette {
    val size = 24
    val scaled = try {
        Bitmap.createScaledBitmap(bitmap, size, size, true)
    } catch (_: Throwable) {
        return fallbackPalette()
    }
    val pixels = IntArray(size * size)
    try {
        scaled.getPixels(pixels, 0, size, 0, 0, size, size)
    } catch (_: Throwable) {
        return fallbackPalette()
    } finally {
        if (scaled !== bitmap) scaled.recycle()
    }

    val buckets = HashMap<Int, ColourBucket>()
    pixels.forEach { pixel ->
        val alpha = pixel ushr 24
        if (alpha < 48) return@forEach
        val red = pixel shr 16 and 0xFF
        val green = pixel shr 8 and 0xFF
        val blue = pixel and 0xFF
        val high = max(red, max(green, blue))
        val low = min(red, min(green, blue))
        val luminance = (red * 0.2126f + green * 0.7152f + blue * 0.0722f) / 255f
        if (luminance < 0.04f) return@forEach
        val weight = 1f + (high - low) / 255f * 4f
        val key = ((red shr 4) shl 8) or ((green shr 4) shl 4) or (blue shr 4)
        val bucket = buckets.getOrPut(key) { ColourBucket() }
        bucket.add(red, green, blue, weight)
    }

    val ranked = buckets.values.sortedByDescending { it.weight }
    val main = ranked.firstOrNull() ?: return fallbackPalette()
    val mainColour = main.average()
    val secondary = ranked.drop(1)
        .map { it.average() }
        .firstOrNull { colourDistance(it, mainColour) > 42 }
        ?: lighten(mainColour, 0.28f)
    var base = darken(mainColour, 0.42f)
    if (luminanceOf(base) < 0.09f) base = blend(base, mainColour, 0.5f)
    return AlbumPalette(
        base,
        withAlpha(secondary, 0x99),
        withAlpha(lighten(mainColour, 0.16f), 0x77)
    )
}

private fun ownArtwork(source: Bitmap): Bitmap {
    if (source.isRecycled) return source
    return try {
        val largest = max(source.width, source.height)
        if (largest <= ART_MAX_SIDE) {
            source.copy(Bitmap.Config.ARGB_8888, false) ?: source
        } else {
            val ratio = ART_MAX_SIDE.toFloat() / largest
            Bitmap.createScaledBitmap(
                source,
                (source.width * ratio).roundToInt().coerceAtLeast(1),
                (source.height * ratio).roundToInt().coerceAtLeast(1),
                true
            )
        }
    } catch (_: Throwable) {
        source
    }
}

private fun fallbackPalette(): AlbumPalette = AlbumPalette(
    Color.rgb(28, 25, 42),
    withAlpha(Color.rgb(86, 66, 128), 0x99),
    withAlpha(Color.rgb(52, 74, 120), 0x77)
)

private class ColourBucket {
    var weight = 0f
        private set
    private var red = 0f
    private var green = 0f
    private var blue = 0f

    fun add(r: Int, g: Int, b: Int, amount: Float) {
        weight += amount
        red += r * amount
        green += g * amount
        blue += b * amount
    }

    fun average(): Int {
        if (weight <= 0f) return Color.BLACK
        return Color.rgb(
            (red / weight).roundToInt().coerceIn(0, 255),
            (green / weight).roundToInt().coerceIn(0, 255),
            (blue / weight).roundToInt().coerceIn(0, 255)
        )
    }
}

private fun withAlpha(color: Int, alpha: Int): Int =
    Color.argb(alpha, Color.red(color), Color.green(color), Color.blue(color))

private fun lighten(color: Int, amount: Float): Int = blend(color, Color.WHITE, amount)

private fun darken(color: Int, amount: Float): Int = blend(color, Color.BLACK, amount)

private fun blend(from: Int, to: Int, amount: Float): Int {
    val t = amount.coerceIn(0f, 1f)
    return Color.rgb(
        (Color.red(from) + (Color.red(to) - Color.red(from)) * t).roundToInt(),
        (Color.green(from) + (Color.green(to) - Color.green(from)) * t).roundToInt(),
        (Color.blue(from) + (Color.blue(to) - Color.blue(from)) * t).roundToInt()
    )
}

private fun luminanceOf(color: Int): Float =
    (Color.red(color) * 0.2126f + Color.green(color) * 0.7152f + Color.blue(color) * 0.0722f) / 255f

private fun colourDistance(first: Int, second: Int): Int {
    val red = Color.red(first) - Color.red(second)
    val green = Color.green(first) - Color.green(second)
    val blue = Color.blue(first) - Color.blue(second)
    return kotlin.math.sqrt((red * red + green * green + blue * blue).toFloat()).roundToInt()
}

/** Finds the artwork bitmap wherever this XOS build keeps it: album drawable, background, previous drawable or Icon. */
private fun artworkOf(panel: Any, album: View): Bitmap? {
    val direct = bitmapOf(album.background) ?: bitmapOf((album as? ImageView)?.drawable)
    if (direct != null) return direct
    val previous = panel.field("mPrevArtwork") as? Drawable
    bitmapOf(previous)?.let { return it }
    val icon = panel.field("mMediaData")?.field("artwork") as? Icon ?: return null
    return try {
        bitmapOf(icon.loadDrawable(album.context))
    } catch (_: Throwable) {
        null
    }
}

private fun bitmapOf(drawable: Drawable?, depth: Int = 0): Bitmap? {
    if (drawable == null || depth > 6) return null
    return when (drawable) {
        is BitmapDrawable -> drawable.bitmap?.takeUnless { it.isRecycled }
        is LayerDrawable -> (drawable.numberOfLayers - 1 downTo 0)
            .firstNotNullOfOrNull { index -> bitmapOf(drawable.getDrawable(index), depth + 1) }
        is DrawableContainer -> bitmapOf(drawable.current, depth + 1)
        is DrawableWrapper -> bitmapOf(drawable.drawable, depth + 1)
        else -> null
    }
}

/** The window content root (FrameLayout) the overlay lives in: the keyguard content, never a sibling window. */
private fun resolveHost(root: View): FrameLayout? {
    val group = root as? ViewGroup ?: return null
    (group.findViewById<ViewGroup>(AndroidR.id.content) as? FrameLayout)?.let { return it }
    // SystemUI windows are added straight to the window manager, so the inflated root view *is* the window
    // content: the clock, the media carousel and the shortcuts all live under it.
    (group as? FrameLayout)?.let { if (it.width > 0 && it.height > 0) return it }
    for (index in 0 until group.childCount) {
        val child = group.getChildAt(index) as? FrameLayout ?: continue
        if (group.width <= 0 || group.height <= 0) break
        if (child.width >= group.width * 9 / 10 && child.height >= group.height * 9 / 10) return child
    }
    return null
}
