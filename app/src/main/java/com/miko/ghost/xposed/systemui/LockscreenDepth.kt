package com.miko.ghost.xposed.systemui

import android.app.ActivityManager
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import com.miko.ghost.xposed.hook.Guard
import com.miko.ghost.xposed.hook.HookEnv
import com.miko.ghost.xposed.hook.HostApplication
import com.miko.ghost.xposed.hook.callStatic
import com.miko.ghost.xposed.hook.hookAllAfter
import com.miko.ghost.xposed.hook.hookConstructorsAfter
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.math.max

/**
 * Keeps the depth effect of the Custom Pictorial lockscreen wallpaper while the glass clock is on.
 *
 * XOS hides the SystemUI clock and lets the live wallpaper draw the depth clock between the wallpaper background
 * and its foreground layer. The glass clock needs the SystemUI clock, so ClockDepthGuard turns that off and the
 * foreground (depth) layer is missing. This loads the foreground picture Custom Pictorial saves for the depth
 * wallpaper and draws it in a transparent overlay above the clock, so the subject stands in front of the clock again.
 *
 * The picture is fetched from Custom Pictorial's provider with the extra method `ghost_depth_fg` (implemented by
 * CustomPictorialModule), with file paths as fallback (the app dex keeps the foreground in its device-protected
 * files folder; `wallpaper_data_<user>.json` names the final file), and from the provider's normal wallpaper info.
 */
object LockscreenDepth {

    private const val TAG = "LockscreenDepth"
    private const val CLOCK_VIEW = "com.transsion.keyguard.clock.ui.KeyguardClockView"
    private const val PKG = "com.transsion.livewallpaper.custompictorial"
    private const val METHOD_DEPTH = "ghost_depth_fg"
    private const val OUT_NAME = "ghost_depth_fg.png"
    private const val RETRY_MS = 2000L
    private const val DEFAULT_MAX_ZOOM = 1.1f
    // Real provider authorities read from Custom Pictorial's dex (CustomWallpaperProvider UriMatcher) and the launcher.
    // The short guesses are kept last in case another build registers them.
    private val AUTHORITIES = listOf(
        "com.transsion.livewallpaper.custompictorial.provider.WallpaperProvider",
        "com.transsion.livewallpaper.custom.provider.WallpaperProvider",
        "com.transsion.livewallpaper.custompictorial.provider",
        "com.transsion.livewallpaper.custom.provider"
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "GhostDepth").apply { isDaemon = true } }
    private val overlays = WeakHashMap<View, DepthOverlay>()
    private val watched = WeakHashMap<View, Boolean>()
    private val clocks = WeakHashMap<View, Boolean>()
    private val noted: MutableSet<String> = Collections.newSetFromMap(ConcurrentHashMap())
    private var foreground: Bitmap? = null
    private var loading = false
    private var reload = false
    private var generation = 0
    private var lastAttempt = 0L
    private var retryScheduled = false
    private var logged = false
    private var shownLogged = false
    private var noImageLogged = false

    private fun note(message: String) {
        if (noted.add(message)) HookEnv.log("$TAG: $message")
    }

    private val retry = Runnable {
        retryScheduled = false
        Guard.run(TAG, Unit) {
            if (GlassConfig.lockscreenClockActive && foreground == null && clocks.keys.any { it.isAttachedToWindow }) {
                loadForeground(force = true)
                apply()
            }
        }
    }

    /** Keeps trying while the depth foreground is missing, e.g. the wallpaper app writes it a moment later. */
    private fun ensureRetry() {
        if (foreground != null || loading || retryScheduled) return
        if (!GlassConfig.lockscreenClockActive) return
        if (clocks.keys.none { it.isAttachedToWindow }) return
        retryScheduled = true
        mainHandler.removeCallbacks(retry)
        mainHandler.postDelayed(retry, RETRY_MS)
    }

    /** Every provider authority of Custom Pictorial, plus the known ones. */
    private fun authorities(context: Context): List<String> {
        val out = LinkedHashSet(AUTHORITIES)
        try {
            val info = context.packageManager.getPackageInfo(PKG, PackageManager.GET_PROVIDERS)
            info.providers?.forEach { provider -> provider.authority?.let { out.add(it) } }
        } catch (_: Throwable) {
        }
        return out.toList()
    }

    fun install(): Int {
        val clock = HookEnv.findClass(CLOCK_VIEW) ?: return 0
        var hooks = 0
        // The clock can already exist when the module loads, so constructors and onAttachedToWindow are both hooked
        // (same two entry points LockscreenClockGlass uses).
        hooks += clock.hookConstructorsAfter { chain ->
            (chain.thisObject as? View)?.let { view -> mainHandler.post { Guard.run(TAG, Unit) { attach(view) } } }
        }
        hooks += clock.hookAllAfter("onAttachedToWindow") { chain, _ ->
            (chain.thisObject as? View)?.let { view -> mainHandler.post { Guard.run(TAG, Unit) { attach(view) } } }
        }
        DozeTracker.addListener {
            mainHandler.post {
                Guard.run(TAG, Unit) {
                    // Relock / wake: reload the picture (a new wallpaper may have been applied) and re-evaluate.
                    if (GlassConfig.lockscreenClockActive && DozeTracker.statusBarState == 1 && !DozeTracker.isDozing) {
                        loadForeground(force = true)
                    }
                    apply()
                    if (foreground == null) ensureRetry()
                }
            }
        }
        LockWallpaperTracker.addListener {
            Guard.run(TAG, Unit) {
                for (overlay in overlays.values.toList()) overlay.invalidate()
            }
        }
        HookEnv.log("$TAG: $hooks clock hooks")
        return hooks
    }

    fun refresh() {
        mainHandler.post {
            Guard.run(TAG, Unit) {
                if (!GlassConfig.lockscreenClockActive) {
                    hideAll()
                    return@run
                }
                // Module settings changed: drop the cached picture so a new wallpaper is picked up too.
                generation++
                foreground = null
                loading = false
                reload = false
                noImageLogged = false
                shownLogged = false
                lastAttempt = 0L
                mainHandler.removeCallbacks(retry)
                retryScheduled = false
                clocks.keys.toList().forEach { clock -> attach(clock) }
                loadForeground()
                apply()
            }
        }
    }

    /** True while the keyguard clock is the visible screen (lockscreen, not the pulled shade and not dozing). */
    private fun onLockscreen(clock: View): Boolean {
        if (DozeTracker.isDozing) return false
        if (DozeTracker.stateKnown) {
            // StatusBarState: 1 = keyguard. 0 = unlocked/shade, 2 = shade pulled over the lockscreen.
            if (DozeTracker.statusBarState != 1) return false
        }
        return clock.isAttachedToWindow && clock.isShown && clock.windowVisibility == View.VISIBLE
    }

    private fun removeOverlay(overlay: View) {
        (overlay.parent as? ViewGroup)?.removeView(overlay)
    }

    private fun attach(clock: View) {
        if (clock.javaClass.name != CLOCK_VIEW) return
        // Remember every clock instance even while the glass clock is off, so refresh() can attach it later.
        clocks[clock] = true
        if (!watched.containsKey(clock)) {
            watched[clock] = true
            clock.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) {
                    mainHandler.post { Guard.run(TAG, Unit) { attach(v) } }
                }

                override fun onViewDetachedFromWindow(v: View) {
                    overlays.remove(v)?.let { overlay -> removeOverlay(overlay) }
                }
            })
        }
        if (!GlassConfig.lockscreenClockActive) {
            overlays[clock]?.visibility = View.GONE
            return
        }
        val root = clock.rootView as? ViewGroup
        // Only attach once the clock is in its window: before that rootView is the clock itself, and an overlay
        // parented there would stay inside the clock (clipped to its height and under its render effect).
        if (clock.isAttachedToWindow && root != null && root !== clock) {
            var overlay = overlays[clock]
            if (overlay == null) {
                overlay = DepthOverlay(clock.context)
                overlays[clock] = overlay
            }
            if (overlay.parent !== root) {
                removeOverlay(overlay)
                root.addView(
                    overlay,
                    FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                )
                note("overlay attached to ${root.javaClass.simpleName}")
            }
            overlay.setImage(foreground)
        }
        loadForeground()
        apply()
    }

    private fun hideAll() {
        mainHandler.removeCallbacks(retry)
        retryScheduled = false
        for (overlay in overlays.values.toList()) {
            overlay.visibility = View.GONE
        }
    }

    private fun apply() {
        if (!GlassConfig.lockscreenClockActive) {
            hideAll()
            return
        }
        if (foreground == null && !loading) loadForeground()
        val image = foreground
        for ((clock, overlay) in overlays.toList()) {
            if (!clock.isAttachedToWindow) {
                removeOverlay(overlay)
                overlays.remove(clock)
                continue
            }
            val root = clock.rootView as? ViewGroup
            if (root == null || root === clock) {
                overlay.visibility = View.GONE
                continue
            }
            if (overlay.parent !== root) {
                removeOverlay(overlay)
                root.addView(
                    overlay,
                    FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                )
            }
            val show = image != null && onLockscreen(clock)
            if (!show) {
                overlay.visibility = View.GONE
                continue
            }
            overlay.setImage(image)
            if (overlay.visibility != View.VISIBLE) overlay.visibility = View.VISIBLE
            overlay.bringToFront()
            if (!shownLogged) {
                shownLogged = true
                HookEnv.log("$TAG: depth foreground shown over the clock (${image.width}x${image.height})")
            }
        }
    }

    private fun loadForeground(force: Boolean = false) {
        val now = android.os.SystemClock.uptimeMillis()
        if (loading) {
            // A newer wallpaper (or a settings change) came in while a load is running: load again after it.
            if (force && foreground == null) reload = true
            return
        }
        if (!force && foreground != null) return
        if (!force && now - lastAttempt < RETRY_MS) {
            ensureRetry()
            return
        }
        lastAttempt = now
        loading = true
        val request = generation
        worker.execute {
            val context = HostApplication.get()
            val image = if (context != null) Guard.run("$TAG.load", null as Bitmap?) { load(context) } else null
            mainHandler.post {
                if (request != generation) return@post
                loading = false
                if (image != null) {
                    foreground = image
                    noImageLogged = false
                    mainHandler.removeCallbacks(retry)
                    retryScheduled = false
                    if (!logged) {
                        logged = true
                        HookEnv.log("$TAG: depth foreground loaded ${image.width}x${image.height}")
                    }
                    apply()
                } else {
                    if (!noImageLogged) {
                        noImageLogged = true
                        HookEnv.log("$TAG: depth foreground not found yet; will retry")
                    }
                    // The wallpaper app may write the cutout right after the lock screen appears, so keep trying
                    // while a clock is attached instead of waiting for the next settings change.
                    ensureRetry()
                }
                if (reload) {
                    reload = false
                    loadForeground(force = true)
                }
            }
        }
    }

    private fun load(context: Context): Bitmap? {
        val resolver = context.contentResolver
        val candidates = authorities(context)
        val errors = ArrayList<String>()
        // 1. Ask Custom Pictorial's provider for the foreground PNG bytes (works across app sandboxes).
        for (authority in candidates) {
            val uri = Uri.parse("content://$authority")
            val data = try {
                resolver.call(uri, METHOD_DEPTH, null, null)?.getByteArray("data")
            } catch (t: Throwable) {
                errors.add("$authority:${t.javaClass.simpleName}")
                null
            }
            if (data != null && data.isNotEmpty()) {
                val image = decodeCutout(data, context)
                if (image != null) {
                    note("depth image from provider $authority")
                    return image
                }
            }
        }
        if (errors.isNotEmpty()) note("provider depth call failed: ${errors.joinToString()}")
        // 2. Files the module mirrored, then the app's own device-protected files folder.
        val user = try {
            ActivityManager::class.java.callStatic("getCurrentUser") as? Int ?: 0
        } catch (_: Throwable) {
            0
        }
        val paths = ArrayList<String>()
        paths.add("/data/user_de/$user/$PKG/files/$OUT_NAME")
        paths.add("/data/user/$user/$PKG/files/$OUT_NAME")
        paths.add("/storage/emulated/$user/Android/data/$PKG/files/$OUT_NAME")
        paths.add("/sdcard/Android/data/$PKG/files/$OUT_NAME")
        paths.add("/data/user_de/$user/$PKG/files/temp_image_fg.png")
        paths.add("/data/user/$user/$PKG/files/temp_image_fg.png")
        paths.add("/data/data/$PKG/files/temp_image_fg.png")
        paths.add("/data/user/$user/$PKG/cache/temp_image_fg.png")
        paths.add("/data/user/$user/$PKG/files/fake_expand_temp_image_fg.png")
        for (path in paths) {
            val image = decodeCutoutFile(path, context)
            if (image != null) {
                note("depth image from file $path")
                return image
            }
        }
        // 3. The provider's normal wallpaper info: wallpaperFg / wallpaperConfig carries the foreground path.
        for (authority in candidates) {
            val uri = Uri.parse("content://$authority")
            val found = Guard.run("$TAG.provider", null as Bitmap?) {
                val values = ArrayList<String>()
                for (method in listOf("getKeyguardWallpaper", "getCurrentWallpaperInfo", "getStaticWallpaperInfo")) {
                    val bundle = try {
                        resolver.call(uri, method, null, null)
                    } catch (_: Throwable) {
                        null
                    }
                    if (bundle != null) collectStrings(bundle, values)
                }
                var image: Bitmap? = null
                for (value in values) {
                    for (candidate in candidatesIn(value)) {
                        image = if (candidate.startsWith("content:")) {
                            decodeCutoutUri(context, candidate)
                        } else {
                            decodeCutoutFile(candidate, context)
                        }
                        if (image != null) break
                    }
                    if (image != null) break
                }
                image
            }
            if (found != null) return found
        }
        return null
    }

    private fun decodeCutout(data: ByteArray, context: Context): Bitmap? {
        val image = decodeSampled(data, context) ?: return null
        if (isCutout(image)) return image
        image.recycle()
        note("depth picture rejected: no transparent area (no separate depth layer)")
        return null
    }

    private fun decodeSampled(data: ByteArray, context: Context): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        try {
            BitmapFactory.decodeByteArray(data, 0, data.size, bounds)
        } catch (_: Throwable) {
            return null
        }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val options = BitmapFactory.Options().apply {
            inSampleSize = sampleSize(bounds.outWidth, bounds.outHeight)
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inScaled = false
        }
        return try {
            BitmapFactory.decodeByteArray(data, 0, data.size, options)
        } catch (_: Throwable) {
            null
        }
    }

    private fun sampleSize(width: Int, height: Int): Int {
        val longest = max(width, height)
        if (longest <= 0) return 1
        val metrics = Resources.getSystem().displayMetrics
        val limit = max(metrics.widthPixels, metrics.heightPixels) * 3 / 2
        if (limit <= 0) return 1
        var sample = 1
        while (longest / (sample * 2) >= limit) sample *= 2
        return sample
    }

    /** A depth foreground is a cutout of the wallpaper subject, so it has transparent pixels. */
    private fun isCutout(bitmap: Bitmap): Boolean {
        if (!bitmap.hasAlpha()) return false
        val w = bitmap.width
        val h = bitmap.height
        if (w <= 0 || h <= 0) return false
        val stepX = max(1, w / 16)
        val stepY = max(1, h / 16)
        var x = 0
        while (x < w) {
            if (transparent(bitmap, x, 0) || transparent(bitmap, x, h - 1)) return true
            x += stepX
        }
        var y = 0
        while (y < h) {
            if (transparent(bitmap, 0, y) || transparent(bitmap, w - 1, y)) return true
            y += stepY
        }
        val cols = 24
        val rows = 24
        for (r in 1 until rows) {
            val py = (h * r / rows).coerceAtMost(h - 1)
            for (c in 1 until cols) {
                val px = (w * c / cols).coerceAtMost(w - 1)
                if (transparent(bitmap, px, py)) return true
            }
        }
        return false
    }

    private fun transparent(bitmap: Bitmap, x: Int, y: Int): Boolean {
        val px = x.coerceIn(0, bitmap.width - 1)
        val py = y.coerceIn(0, bitmap.height - 1)
        return Color.alpha(bitmap.getPixel(px, py)) < 250
    }

    private fun decodeCutoutFile(path: String, context: Context): Bitmap? = try {
        val clean = path.removePrefix("file://")
        val file = java.io.File(clean)
        if (file.canRead() && file.length() > 0) decodeCutout(file.readBytes(), context) else null
    } catch (_: Throwable) {
        null
    }

    private fun decodeCutoutUri(context: Context, uri: String): Bitmap? = try {
        context.contentResolver.openInputStream(Uri.parse(uri))?.use { input ->
            decodeCutout(input.readBytes(), context)
        }
    } catch (_: Throwable) {
        null
    }

    private fun collectStrings(value: Any?, out: MutableList<String>, depth: Int = 0) {
        if (value == null || depth > 4) return
        when (value) {
            is Bundle -> for (key in value.keySet()) collectStrings(safeGet(value, key), out, depth + 1)
            is CharSequence -> out.add(value.toString())
            is Iterable<*> -> for (item in value) collectStrings(item, out, depth + 1)
            is Array<*> -> for (item in value) collectStrings(item, out, depth + 1)
        }
    }

    private fun safeGet(bundle: Bundle, key: String): Any? = try {
        @Suppress("DEPRECATION")
        bundle.get(key)
    } catch (_: Throwable) {
        null
    }

    private fun candidatesIn(text: String): List<String> {
        val result = ArrayList<String>()
        val pattern = Regex("(?:content://|file://|/)[^\"',\\s{}]+?\\.png")
        for (match in pattern.findAll(text)) {
            val path = match.value
            if (path.contains("fg", ignoreCase = true) || path.contains("depth", ignoreCase = true) ||
                path.contains("foreground", ignoreCase = true)
            ) result.add(path)
        }
        if (text.endsWith(".png") && !text.contains(' ')) result.add(text.removePrefix("file://"))
        return result
    }

    /** Transparent, non-interactive layer that draws the depth foreground picture over the clock. */
    private class DepthOverlay(context: Context) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        private val matrix = Matrix()
        private val src = RectF()
        private val dst = RectF()
        private var image: Bitmap? = null

        // Same center zoom the lock wallpaper uses (LockscreenClockGlass.mapWallpaper), so the cutout stays aligned
        // with the wallpaper background behind it.
        private val maxZoom by lazy {
            val system = Resources.getSystem()
            val id = system.getIdentifier(MAX_SCALE_RES, "dimen", "android")
            if (id == 0) DEFAULT_MAX_ZOOM else runCatching { system.getFloat(id) }.getOrNull()?.takeIf { it > 0f } ?: DEFAULT_MAX_ZOOM
        }

        init {
            isClickable = false
            isFocusable = false
            isSoundEffectsEnabled = false
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }

        fun setImage(bitmap: Bitmap?) {
            if (image === bitmap) return
            image = bitmap
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            val bitmap = image ?: return
            if (width <= 0 || height <= 0 || bitmap.width <= 0 || bitmap.height <= 0) return
            src.set(0f, 0f, bitmap.width.toFloat(), bitmap.height.toFloat())
            val placed = LockWallpaperTracker.placement
            val centerX = width / 2f
            val centerY = height / 2f
            if (placed != null && LockWallpaperTracker.source != null) {
                val zoom = LockWallpaperTracker.scale
                dst.set(
                    centerX + (placed.left - centerX) * zoom,
                    centerY + (placed.top - centerY) * zoom,
                    centerX + (placed.right - centerX) * zoom,
                    centerY + (placed.bottom - centerY) * zoom
                )
            } else {
                val scale = max(width.toFloat() / bitmap.width, height.toFloat() / bitmap.height) * maxZoom
                val drawnWidth = bitmap.width * scale
                val drawnHeight = bitmap.height * scale
                val left = (width - drawnWidth) / 2f
                val top = (height - drawnHeight) / 2f
                dst.set(
                    centerX + (left - centerX) * maxZoom,
                    centerY + (top - centerY) * maxZoom,
                    centerX + (left + drawnWidth - centerX) * maxZoom,
                    centerY + (top + drawnHeight - centerY) * maxZoom
                )
            }
            matrix.setRectToRect(src, dst, Matrix.ScaleToFit.FILL)
            canvas.drawBitmap(bitmap, matrix, paint)
        }

        override fun onTouchEvent(event: android.view.MotionEvent?): Boolean = false
    }
}

private const val MAX_SCALE_RES = "config_wallpaperMaxScale"
