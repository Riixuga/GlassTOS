package com.miko.ghost.xposed.systemui

import android.app.WallpaperManager
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.TextView
import com.miko.ghost.xposed.hook.HookEnv
import com.miko.ghost.xposed.hook.call
import com.miko.ghost.xposed.hook.callStatic
import com.miko.ghost.xposed.hook.field

/**
 * Diagnostic only, draws nothing. When LockscreenClockGlass finds its watched KeyguardClockView hidden while the
 * display is on, this logs which wallpaper is set for the lockscreen and every view in every SystemUI window that
 * looks like the clock (class name with "clock", or a TextView whose text is only digits and colons), with its
 * visibility. Search the log for "ClockProbe". It tells which view really draws the digits on screen.
 */
internal object ClockProbe {

    private const val MIN_GAP_MS = 5000L
    private const val MAX_DUMPS = 8
    private const val MAX_NODES = 4000
    private const val MAX_MATCHES = 16
    private val TIME_TEXT = Regex("^[0-9:\\s]{1,8}$")

    private var dumps = 0
    private var lastAt = 0L

    fun dump(view: View, reason: String) {
        val now = SystemClock.uptimeMillis()
        if (dumps >= MAX_DUMPS || now - lastAt < MIN_GAP_MS) return
        dumps++
        lastAt = now
        try {
            run(view, reason, dumps)
        } catch (t: Throwable) {
            HookEnv.log("ClockProbe: dump failed $t")
        }
    }

    private fun run(view: View, reason: String, number: Int) {
        HookEnv.log("ClockProbe #$number ($reason) wallpaper ${wallpaper(view)}")
        HookEnv.log("ClockProbe #$number watched view chain: ${chain(view)}")
        val global = HookEnv.findClass("android.view.WindowManagerGlobal").callStatic("getInstance")
        val roots = (global.field("mRoots") as? List<*>)?.toList() ?: return
        var matches = 0
        roots.forEach { root ->
            val rootView = root.call("getView") as? View ?: return@forEach
            val attrs = root.field("mWindowAttributes") as? WindowManager.LayoutParams
            val window = "type=${attrs?.type} title=${attrs?.title} shown=${rootView.isShown}"
            val queue = ArrayDeque<View>()
            queue.add(rootView)
            var visited = 0
            while (queue.isNotEmpty() && visited < MAX_NODES) {
                val node = queue.removeFirst()
                visited++
                if (node is ViewGroup) {
                    for (index in 0 until node.childCount) queue.add(node.getChildAt(index))
                }
                val name = node.javaClass.name
                val text = (node as? TextView)?.text?.toString()
                val looksLikeClock = name.contains("clock", ignoreCase = true) ||
                    (text != null && TIME_TEXT.matches(text))
                if (!looksLikeClock || matches >= MAX_MATCHES) continue
                matches++
                HookEnv.log(
                    "ClockProbe #$number [$window] ${node.javaClass.simpleName} text='$text' " +
                        "shown=${node.isShown} vis=${node.visibility} alpha=${node.alpha} " +
                        "${node.width}x${node.height} parent=${node.parent?.javaClass?.simpleName}"
                )
            }
        }
        if (matches == 0) HookEnv.log("ClockProbe #$number no clock-like view found in ${roots.size} SystemUI windows")
    }

    /** One line with the visibility and paint state of a clock view and its text children. */
    fun describe(view: View): String {
        val out = StringBuilder("vis=${view.visibility} a=${view.alpha} shown=${view.isShown} ${view.width}x${view.height}")
        var count = 0
        fun walk(node: View) {
            if (count >= 12) return
            if (node is TextView) {
                count++
                out.append(" | ${node.javaClass.simpleName}('${node.text}') vis=${node.visibility} a=${node.alpha} ${node.width}x${node.height}")
                node.field("alphaProgress")?.let { out.append(" progress=$it") }
                node.field("isFillClock")?.let { out.append(" fill=$it") }
            }
            if (node is ViewGroup) {
                for (index in 0 until node.childCount) walk(node.getChildAt(index))
            }
        }
        walk(view)
        return out.toString()
    }

    private fun wallpaper(view: View): String {
        val manager = WallpaperManager.getInstance(view.context)
        fun info(which: Int): String =
            manager.getWallpaperInfo(which)?.component?.flattenToShortString() ?: "static image"
        return "lock=${info(WallpaperManager.FLAG_LOCK)} system=${info(WallpaperManager.FLAG_SYSTEM)}"
    }

    private fun chain(view: View): String {
        val out = StringBuilder()
        var node: View? = view
        var depth = 0
        while (node != null && depth < 14) {
            if (out.isNotEmpty()) out.append(" < ")
            out.append("${node.javaClass.simpleName}(vis=${node.visibility},a=${node.alpha},${node.width}x${node.height})")
            node = node.parent as? View
            depth++
        }
        return out.toString()
    }
}
