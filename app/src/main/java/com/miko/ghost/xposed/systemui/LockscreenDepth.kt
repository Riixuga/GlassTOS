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
 * The picture is looked up from the Custom Pictorial provider (current_wallpaper -> wallpaperConfig JSON) and from
 * the usual file locations. The Custom Pictorial module also copies it to the app's external files folder where
 * SystemUI can read it.
 */
object LockscreenDepth {

    private const val TAG = "LockscreenDepth"
    private const val CLOCK_VIEW = "com.transsion.keyguard.clock.ui.KeyguardClockView"
    private const val PKG = "com.transsion.livewallpaper.custompictorial"
    private const val URI_PRIMARY = "content://com.transsion.livewallpaper.custom.provider.WallpaperProvider/current_wallpaper"
    private const val URI_SECONDARY = "content://com.transsion.livewallpaper.custompictorial.provider.WallpaperProvider/current_wallpaper"
    private const val OUT_NAME = "ghost_depth_fg.png"

    private val mainHandler = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "GhostDepth").apply { isDaemon = true } }
    private val overlays = WeakHashMap<View, DepthOverlay>()
    private var foreground: Bitmap? = null
    private var loading = false
    private var logged = false

    fun install(): Int {
        val clock = HookEnv.findClass(CLOCK_VIEW) ?: return 0
        return clock.hookAllAfter("onAttachedToWindow") { chain, _ ->
            (chain.thisObject as? View)?.let { view ->
                mainHandler.post { Guard.run(TAG, Unit) { attach(view) } }
            }
        }
    }

    fun refresh() {
        mainHandler.post {
            Guard.run(TAG, Unit) {
                if (!GlassConfig.lockscreenClockActive) {
                    hideAll()
                    return@run
                }
                loadForeground()
                apply()
            }
        }
    }

    private fun attach(clock: View) {
        if (!GlassConfig.lockscreenClockActive) return
        val root = clock.rootView as? ViewGroup ?: return
        if (overlays.containsKey(clock)) return
        val overlay = DepthOverlay(clock.context)
        overlays[clock] = overlay
        root.addView(overlay, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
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
        val image = foreground
        for ((clock, overlay) in overlays.toList()) {
            if (!clock.isAttachedToWindow) {
                (overlay.parent as? ViewGroup)?.removeView(overlay)
                overlays.remove(clock)
                continue
            }
            overlay.setImage(image)
            overlay.visibility = if (image != null && !DozeTracker.isDozing && clock.isShown) View.VISIBLE else View.GONE
            overlay.bringToFront()
        }
    }

    private fun loadForeground() {
        if (loading || foreground != null) return
        loading = true
        worker.execute {
            val context = HostApplication.get()
            val image = if (context != null) Guard.run("$TAG.load", null) { load(context) } else null
            mainHandler.post {
                loading = false
                if (image != null) {
                    foreground = image
                    if (!logged) {
                        logged = true
                        HookEnv.log("$TAG: depth foreground loaded ${image.width}x${image.height}")
                    }
                    apply()
                }
            }
        }
    }

    private fun load(context: Context): Bitmap? {
        val user = try {
            ActivityManager::class.java.callStatic("getCurrentUser") as? Int ?: 0
        } catch (_: Throwable) {
            0
        }
        val paths = ArrayList<String>()
        paths.add("/data/user/$user/$PKG/files/$OUT_NAME")
        paths.add("/data/data/$PKG/files/$OUT_NAME")
        paths.add("/storage/emulated/$user/Android/data/$PKG/files/$OUT_NAME")
        paths.add("/sdcard/Android/data/$PKG/files/$OUT_NAME")
        paths.add("/data/user/$user/$PKG/files/temp_image_fg.png")
        paths.add("/data/user/$user/$PKG/cache/temp_image_fg.png")
        paths.add("/data/user/$user/$PKG/files/fake_expand_temp_image_fg.png")
        for (path in paths) {
            val image = decodeFile(path)
            if (image != null) return image
        }
        // Ask the Custom Pictorial provider for the current wallpaper config and look for the foreground picture.
        for (uri in listOf(Uri.parse(URI_PRIMARY), Uri.parse(URI_SECONDARY))) {
            val found = Guard.run("$TAG.provider", null as Bitmap?) {
                val resolver = context.contentResolver
                val values = ArrayList<String>()
                for (method in listOf("current_wallpaper", "get_current_wallpaper", null)) {
                    val bundle = try {
                        resolver.call(uri, method, null, null)
                    } catch (_: Throwable) {
                        null
                    }
                    if (bundle != null) collectStrings(bundle, values)
                    if (values.isNotEmpty()) break
                }
                if (values.isEmpty()) {
                    try {
                        resolver.query(uri, null, null, null, null)?.use { cursor ->
                            while (cursor.moveToNext()) {
                                for (column in 0 until cursor.columnCount) {
                                    cursor.getString(column)?.let { values.add(it) }
                                }
                            }
                        }
                    } catch (_: Throwable) {
                    }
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
        // Whole value is a path.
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
