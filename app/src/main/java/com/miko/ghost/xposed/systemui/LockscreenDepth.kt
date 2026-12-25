package com.miko.ghost.xposed.systemui

import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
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
import java.util.WeakHashMap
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
    private const val RETRY_MS = 1800L
    private val AUTHORITIES = listOf(
        "com.transsion.livewallpaper.custompictorial.provider",
        "com.transsion.livewallpaper.custom.provider"
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "GhostDepth").apply { isDaemon = true } }
    private val overlays = WeakHashMap<View, DepthOverlay>()
    private val watched = WeakHashMap<View, Boolean>()
    private var foreground: Bitmap? = null
    private var loading = false
    private var lastAttempt = 0L
    private var logged = false
    private var noImageLogged = false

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
                    apply()
                    if (foreground == null) loadForeground()
                }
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
                foreground = null
                loading = false
                noImageLogged = false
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

    private fun attach(clock: View) {
        if (!GlassConfig.lockscreenClockActive) return
        if (clock.javaClass.name != CLOCK_VIEW) return
        if (!watched.containsKey(clock)) {
            watched[clock] = true
            clock.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) {
                    mainHandler.post { Guard.run(TAG, Unit) { attach(v) } }
                }

                override fun onViewDetachedFromWindow(v: View) {
                    overlays.remove(v)?.let { overlay -> (overlay.parent as? ViewGroup)?.removeView(overlay) }
                }
            })
        }
        val root = clock.rootView as? ViewGroup ?: return
        var overlay = overlays[clock]
        if (overlay == null || overlay.parent == null) {
            val created = DepthOverlay(clock.context)
            overlays[clock] = created
            root.addView(
                created,
                FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            )
            overlay = created
        }
        overlay.setImage(foreground)
        loadForeground()
        apply()
    }

    private fun hideAll() {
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
                (overlay.parent as? ViewGroup)?.removeView(overlay)
                overlays.remove(clock)
                continue
            }
            val show = image != null && onLockscreen(clock)
            if (!show) {
                overlay.visibility = View.GONE
                continue
            }
            overlay.setImage(image)
            overlay.visibility = View.VISIBLE
            if (overlay.parent is ViewGroup) overlay.bringToFront()
        }
    }

    private fun loadForeground(force: Boolean = false) {
        val now = android.os.SystemClock.uptimeMillis()
        if (loading) return
        if (!force && foreground != null) return
        if (now - lastAttempt < RETRY_MS) return
        lastAttempt = now
        loading = true
        worker.execute {
            val context = HostApplication.get()
            val image = if (context != null) Guard.run("$TAG.load", null as Bitmap?) { load(context) } else null
            mainHandler.post {
                loading = false
                if (image != null) {
                    foreground = image
                    noImageLogged = false
                    if (!logged) {
                        logged = true
                        HookEnv.log("$TAG: depth foreground loaded ${image.width}x${image.height}")
                    }
                    apply()
                } else if (!noImageLogged) {
                    noImageLogged = true
                    HookEnv.log("$TAG: depth foreground not found yet; will retry")
                }
            }
        }
    }

    private fun load(context: Context): Bitmap? {
        val resolver = context.contentResolver
        // 1. Ask Custom Pictorial's provider for the foreground PNG bytes (works across app sandboxes).
        for (authority in AUTHORITIES) {
            val uri = Uri.parse("content://$authority")
            val data = try {
                resolver.call(uri, METHOD_DEPTH, null, null)?.getByteArray("data")
            } catch (_: Throwable) {
                null
            }
            if (data != null && data.isNotEmpty()) {
                val image = BitmapFactory.decodeByteArray(data, 0, data.size)
                if (image != null) return image
            }
        }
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
            val image = decodeFile(path)
            if (image != null) return image
        }
        // 3. The provider's normal wallpaper info: wallpaperFg / wallpaperConfig carries the foreground path.
        for (authority in AUTHORITIES) {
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
                            decodeUri(context, candidate)
                        } else {
                            decodeFile(candidate)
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

    private fun decodeFile(path: String): Bitmap? = try {
        val clean = path.removePrefix("file://")
        if (java.io.File(clean).canRead()) BitmapFactory.decodeFile(clean) else null
    } catch (_: Throwable) {
        null
    }

    private fun decodeUri(context: Context, uri: String): Bitmap? = try {
        context.contentResolver.openInputStream(Uri.parse(uri))?.use { BitmapFactory.decodeStream(it) }
    } catch (_: Throwable) {
        null
    }

    /** Transparent, non-interactive layer that draws the depth foreground picture over the clock. */
    private class DepthOverlay(context: Context) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        private val matrix = Matrix()
        private var image: Bitmap? = null

        init {
            isClickable = false
            isFocusable = false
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
            val scale = max(width.toFloat() / bitmap.width, height.toFloat() / bitmap.height)
            val dx = (width - bitmap.width * scale) / 2f
            val dy = (height - bitmap.height * scale) / 2f
            matrix.setScale(scale, scale)
            matrix.postTranslate(dx, dy)
            canvas.drawBitmap(bitmap, matrix, paint)
        }

        override fun onTouchEvent(event: android.view.MotionEvent?): Boolean = false
    }
}
