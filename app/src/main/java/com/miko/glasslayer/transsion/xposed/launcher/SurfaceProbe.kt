package com.miko.glasslayer.transsion.xposed.launcher

import android.app.Activity
import android.view.View
import android.view.ViewGroup
import com.miko.glasslayer.transsion.xposed.hook.HookEnv
import com.miko.glasslayer.transsion.xposed.hook.intercept
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

// Porting aid for the launcher and wallpaper APKs: their glass surfaces (dock, folder, wallpaper,
// lockscreen clock) have names this module does not know yet, so every matching view class is logged
// once. It draws nothing and does not change behaviour.
object SurfaceProbe {

    private val PATTERNS = arrayOf(
        "dock", "folder", "blur", "glass", "wallpaper", "clock", "keyguard", "widget", "workspace", "page"
    )
    private val SKIP_PREFIXES = arrayOf("android.", "androidx.", "java.", "kotlin.")
    private val logged = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
    private val walked = AtomicBoolean(false)

    fun install(): Int {
        var hooks = 0
        Activity::class.java.getDeclaredMethod("onResume")
            ?.apply { isAccessible = true }
            ?.intercept { chain ->
                val result = chain.proceed()
                (chain.thisObject as? Activity)?.window?.decorView?.let(::walk)
                result
            }
            ?.let { hooks++ }
        View::class.java.getDeclaredMethod("onAttachedToWindow")
            ?.apply { isAccessible = true }
            ?.intercept { chain ->
                (chain.thisObject as? View)?.let(::probe)
                chain.proceed()
            }
            ?.let { hooks++ }
        return hooks
    }

    private fun walk(root: View) {
        if (!walked.compareAndSet(false, true)) return
        val queue = ArrayDeque<View>()
        queue.add(root)
        while (queue.isNotEmpty()) {
            val view = queue.removeFirst()
            probe(view)
            if (view is ViewGroup) {
                for (index in 0 until view.childCount) queue.add(view.getChildAt(index))
            }
        }
    }

    private fun probe(view: View) {
        val name = view.javaClass.name
        if (SKIP_PREFIXES.any { name.startsWith(it) }) return
        val simple = view.javaClass.simpleName.lowercase()
        if (PATTERNS.none { simple.contains(it) }) return
        if (logged.add(name)) {
            HookEnv.log("SurfaceProbe: $name ${view.width}x${view.height} attached")
        }
    }
}
