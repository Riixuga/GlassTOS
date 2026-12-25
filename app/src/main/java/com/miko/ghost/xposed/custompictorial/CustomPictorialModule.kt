package com.miko.ghost.xposed.custompictorial

import android.content.ContentProvider
import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.Bundle
import com.miko.ghost.xposed.hook.Guard
import com.miko.ghost.xposed.hook.HookEnv
import com.miko.ghost.xposed.hook.HostApplication
import com.miko.ghost.xposed.hook.hookAllAfter
import com.miko.ghost.xposed.hook.intercept
import com.miko.ghost.xposed.prefs.ModulePrefs
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Runs inside Custom Pictorial (`com.transsion.livewallpaper.custompictorial`).
 *
 * Custom Pictorial is the live wallpaper that draws the lock screen depth wallpaper. It saves the foreground
 * (depth) layer as `temp_image_fg.png` in its device-protected files folder (see FileUtil `s`/`t` and `f/q` in the
 * app dex) and serves the wallpaper info from CustomWallpaperProvider. SystemUI cannot read that private folder,
 * so the provider gets one extra call method, `ghost_depth_fg`, that returns the PNG bytes. LockscreenDepth in
 * SystemUI calls it and draws the picture above the glass clock.
 *
 * The module also mirrors the picture to the app's external files folder as a fallback, and inspects the normal
 * provider results (wallpaperConfig / wallpaperFg) so a new wallpaper is picked up at once.
 */
object CustomPictorialModule {

    val PACKAGES = setOf(
        "com.transsion.livewallpaper.custompictorial",
        "com.transsion.livewallpaper.custom"
    )

    private const val TAG = "CustomPictorial"
    private const val OUT_NAME = "ghost_depth_fg.png"
    private const val METHOD_DEPTH = "ghost_depth_fg"
    private const val PROVIDER = "com.transsion.resource.provider.CustomWallpaperProvider"
    // FileUtil classes of the Custom Pictorial dex that write / read temp_image_fg.png.
    private const val FILE_UTIL = "s1.e"
    private const val IMAGE_UTIL = "s1.f"
    private val started = AtomicBoolean(false)

    fun claim(): Boolean = started.compareAndSet(false, true)

    fun start(info: ApplicationInfo?) {
        ModulePrefs.init(HookEnv.module, info?.deviceProtectedDataDir)
        var hooks = 0
        // Intercept the provider call so SystemUI can ask for the depth foreground bytes, and watch the normal
        // results (wallpaperConfig JSON has wallpaperFg) for a fresh picture.
        val provider = HookEnv.findClass(PROVIDER)
        if (provider != null) {
            provider.declaredMethods
                .filter { it.name == "call" && it.parameterTypes.size == 3 }
                .forEach { method ->
                    method.isAccessible = true
                    if (method.intercept { chain ->
                            val name = chain.args.getOrNull(1) as? String
                            if (name == METHOD_DEPTH) {
                                val context = (chain.thisObject as? ContentProvider)?.context ?: HostApplication.get()
                                val bundle = Bundle()
                                val data = Guard.run("$TAG.depth", null as ByteArray?) { readDepthBytes(context) }
                                if (data != null) bundle.putByteArray("data", data)
                                return@intercept bundle
                            }
                            val result = chain.proceed()
                            Guard.run("$TAG.call", Unit) {
                                mirrorFromResult(result)
                                mirrorFile()
                            }
                            result
                        } != null
                    ) hooks++
                }
        }
        // After the app writes the foreground picture, mirror it to the external files folder.
        val fileUtil = HookEnv.findClass(FILE_UTIL)
        if (fileUtil != null) {
            hooks += fileUtil.hookAllAfter("s") { _, _ -> Guard.run("$TAG.mirror", Unit) { mirrorFile() } }
            hooks += fileUtil.hookAllAfter("t") { _, _ -> Guard.run("$TAG.mirror", Unit) { mirrorFile() } }
        }
        val imageUtil = HookEnv.findClass(IMAGE_UTIL)
        if (imageUtil != null) {
            hooks += imageUtil.hookAllAfter("f") { _, _ -> Guard.run("$TAG.mirror", Unit) { mirrorFile() } }
            hooks += imageUtil.hookAllAfter("q") { _, _ -> Guard.run("$TAG.mirror", Unit) { mirrorFile() } }
        }
        HookEnv.log(if (hooks > 0) "$TAG: $hooks hooks" else "$TAG: no hooks matched")
    }

    /** The foreground picture as stored by Custom Pictorial, in order of preference. */
    private fun sourceFiles(context: Context?): List<File> {
        val files = ArrayList<File>()
        if (context != null) {
            val protectedDir = try {
                context.createDeviceProtectedStorageContext().filesDir
            } catch (_: Throwable) {
                null
            }
            listOfNotNull(protectedDir, context.filesDir, context.cacheDir).forEach { dir ->
                files.add(File(dir, "temp_image_fg.png"))
                files.add(File(dir, "fake_expand_temp_image_fg.png"))
            }
        }
        val host = HostApplication.get()
        if (host != null) {
            listOfNotNull(host.getExternalFilesDir(null), host.filesDir).forEach { dir ->
                files.add(File(dir, OUT_NAME))
                files.add(File(dir, "temp_image_fg.png"))
            }
        }
        return files
    }

    private fun readDepthBytes(context: Context?): ByteArray? {
        val local = sourceFiles(context)
        local.firstOrNull { it.canRead() && it.length() > 0 }?.let { file ->
            return try {
                file.readBytes()
            } catch (_: Throwable) {
                null
            }
        }
        return null
    }

    private fun outputFile(context: Context?): File? {
        val host = context ?: HostApplication.get() ?: return null
        val dir = try {
            host.getExternalFilesDir(null) ?: host.filesDir
        } catch (_: Throwable) {
            host.filesDir
        } ?: return null
        return File(dir, OUT_NAME)
    }

    private fun mirrorFile() {
        val context = HostApplication.get()
        val target = outputFile(context) ?: return
        val source = sourceFiles(context).firstOrNull { it.absolutePath != target.absolutePath && it.canRead() && it.length() > 0 }
            ?: return
        try {
            if (target.length() == source.length() && target.lastModified() >= source.lastModified()) return
            source.copyTo(target, overwrite = true)
            HookEnv.log("$TAG: depth foreground mirrored from ${source.name}")
        } catch (t: Throwable) {
            HookEnv.log("$TAG: cannot mirror ${source.absolutePath}", t)
        }
    }

    private fun mirrorFromResult(result: Any?) {
        val texts = ArrayList<String>()
        collect(result, texts)
        for (text in texts) {
            val pattern = Regex("(?:file://)?/[^\"',\\s{}]+\\.png")
            for (match in pattern.findAll(text)) {
                val path = match.value.removePrefix("file://")
                if (!path.contains("fg", ignoreCase = true) && !path.contains("depth", ignoreCase = true)) continue
                val source = File(path)
                if (!source.canRead()) continue
                val target = outputFile(HostApplication.get()) ?: continue
                try {
                    source.copyTo(target, overwrite = true)
                    HookEnv.log("$TAG: depth foreground copied from $path")
                } catch (t: Throwable) {
                    HookEnv.log("$TAG: cannot copy $path", t)
                }
            }
        }
    }

    private fun collect(value: Any?, out: MutableList<String>, depth: Int = 0) {
        if (value == null || depth > 4) return
        when (value) {
            is Bundle -> for (key in value.keySet()) collect(safeGet(value, key), out, depth + 1)
            is CharSequence -> out.add(value.toString())
            is Iterable<*> -> for (item in value) collect(item, out, depth + 1)
            is Array<*> -> for (item in value) collect(item, out, depth + 1)
        }
    }

    private fun safeGet(bundle: Bundle, key: String): Any? = try {
        @Suppress("DEPRECATION")
        bundle.get(key)
    } catch (_: Throwable) {
        null
    }
}
