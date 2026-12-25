package com.miko.ghost.xposed.custompictorial

import android.content.pm.ApplicationInfo
import android.graphics.Bitmap
import com.miko.ghost.xposed.hook.Guard
import com.miko.ghost.xposed.hook.HookEnv
import com.miko.ghost.xposed.hook.HostApplication
import com.miko.ghost.xposed.hook.hookAllAfter
import com.miko.ghost.xposed.prefs.ModulePrefs
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Runs inside Custom Pictorial (`com.transsion.livewallpaper.custompictorial`).
 *
 * When the user applies a depth wallpaper, Custom Pictorial saves its foreground (depth) layer as
 * `temp_image_fg.png` in its private data folder. SystemUI cannot read that folder, so this module copies the
 * foreground picture to the app's external files folder (`ghost_depth_fg.png`), where LockscreenDepth picks it up and
 * draws it above the glass lock screen clock.
 */
object CustomPictorialModule {

    val PACKAGES = setOf(
        "com.transsion.livewallpaper.custompictorial",
        "com.transsion.livewallpaper.custom"
    )

    private const val TAG = "CustomPictorial"
    private const val OUT_NAME = "ghost_depth_fg.png"
    private const val PROVIDER = "com.transsion.resource.provider.CustomWallpaperProvider"
    private const val PICTORIAL = "com.sr.wall.Pictorial"
    private val started = AtomicBoolean(false)

    fun claim(): Boolean = started.compareAndSet(false, true)

    fun start(info: ApplicationInfo?) {
        ModulePrefs.init(HookEnv.module, info?.deviceProtectedDataDir)
        var hooks = 0
        // The provider builds the current wallpaper bundle with wallpaperConfig (contains the fg picture path).
        hooks += HookEnv.findClass(PROVIDER)?.hookAllAfter("call") { _, result ->
            Guard.run("$TAG.call", Unit) { mirrorBundle(result) }
        } ?: 0
        // Direct path setter of the Pictorial engine.
        val pictorial = HookEnv.findClass(PICTORIAL)
        if (pictorial != null) {
            hooks += pictorial.hookAllAfter("setWallpaperFg") { chain, _ ->
                Guard.run("$TAG.fg", Unit) {
                    val value = chain.args.firstOrNull()
                    when (value) {
                        is String -> copyFromPath(value)
                        is Bitmap -> copyBitmap(value)
                    }
                }
            }
            hooks += pictorial.hookAllAfter("setDepthValid") { chain, _ -> Unit }
        }
        HookEnv.log(if (hooks > 0) "$TAG: $hooks hooks" else "$TAG: no hooks matched")
    }

    private fun mirrorBundle(result: Any?) {
        val texts = ArrayList<String>()
        collect(result, texts)
        for (text in texts) {
            if (text.contains("fg", ignoreCase = true) || text.contains("depth", ignoreCase = true) ||
                text.endsWith("temp_image_fg.png")
            ) {
                copyFromPath(text)
            }
        }
    }

    private fun collect(value: Any?, out: MutableList<String>, depth: Int = 0) {
        if (value == null || depth > 4) return
        when (value) {
            is android.os.Bundle -> for (key in value.keySet()) collect(safeGet(value, key), out, depth + 1)
            is CharSequence -> out.add(value.toString())
            is Iterable<*> -> for (item in value) collect(item, out, depth + 1)
            is Array<*> -> for (item in value) collect(item, out, depth + 1)
        }
    }

    private fun safeGet(bundle: android.os.Bundle, key: String): Any? = try {
        bundle.get(key)
    } catch (_: Throwable) {
        null
    }

    private fun copyFromPath(text: String) {
        val pattern = Regex("(?:file://)?/[^\"',\\s{}]+\\.png")
        val matches = pattern.findAll(text).map { it.value }.toList()
        val paths = if (matches.isNotEmpty()) matches else if (text.endsWith(".png")) listOf(text) else emptyList()
        for (path in paths) {
            val clean = path.removePrefix("file://")
            if (!clean.contains("fg", ignoreCase = true) && !clean.contains("depth", ignoreCase = true)) continue
            val source = File(clean)
            if (!source.canRead()) continue
            val target = outputFile() ?: continue
            try {
                source.copyTo(target, overwrite = true)
                HookEnv.log("$TAG: depth foreground copied from $clean")
            } catch (t: Throwable) {
                HookEnv.log("$TAG: cannot copy $clean", t)
            }
        }
    }

    private fun copyBitmap(bitmap: Bitmap) {
        val target = outputFile() ?: return
        try {
            target.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            HookEnv.log("$TAG: depth foreground bitmap saved")
        } catch (t: Throwable) {
            HookEnv.log("$TAG: cannot save depth bitmap", t)
        }
    }

    private fun outputFile(): File? {
        val context = HostApplication.get() ?: return null
        val dir = context.getExternalFilesDir(null) ?: context.filesDir ?: return null
        return File(dir, OUT_NAME)
    }
}
