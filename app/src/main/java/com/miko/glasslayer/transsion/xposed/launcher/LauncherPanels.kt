package com.miko.glasslayer.transsion.xposed.launcher

import android.view.View
import android.view.ViewGroup
import com.miko.glasslayer.transsion.data.source.PrefKeys
import com.miko.glasslayer.transsion.xposed.hook.HookEnv
import com.miko.glasslayer.transsion.xposed.hook.intercept
import com.miko.glasslayer.transsion.xposed.systemui.GlassConfig
import com.miko.glasslayer.transsion.xposed.systemui.ViewGlassUnderlay
import java.util.Collections
import java.util.WeakHashMap

// Glass for the launcher surfaces that are not the dock or the folder tiles: the home screen search
// button, the AI Suggestions folder and the App Library search bar.
//
// Their classes are obfuscated in the launcher APK and their drawing methods are not known by name, so
// nothing here hooks a draw method. The views are picked up when they are attached to the window (a
// framework method, so obfuscation cannot hide it) and ViewGlassUnderlay draws the glass under their
// stock background. The log line names every view that got glass, so a miss is visible in LSPosed.
object LauncherPanels {

    // Most specific first: the app library bar must not be mistaken for the home search pill.
    private val APP_LIBRARY = arrayOf("AppLibBar", "AZSearchBar", "AppsSearchContainerLayout", "AppLibrarySearch")
    private val SUGGESTIONS = arrayOf(
        "AiSuggestion",
        "SuggestionWidget",
        "SuggestionChildWidgetHostView",
        "SuggestionFolder"
    )
    private val SEARCH = arrayOf(
        "QsbContainerView",
        "QsbWidgetHostView",
        "HotseatQsb",
        "SearchBarView",
        "SearchContainerView"
    )

    private val attached = Collections.newSetFromMap(WeakHashMap<View, Boolean>())
    private val attempts = WeakHashMap<View, Int>()
    private const val MAX_ATTEMPTS = 4

    fun install(): Int {
        val method = try {
            View::class.java.getDeclaredMethod("onAttachedToWindow").apply { isAccessible = true }
        } catch (_: Throwable) {
            null
        } ?: return 0
        return if (method.intercept { chain ->
                (chain.thisObject as? View)?.let { probe(it) }
                chain.proceed()
            } != null
        ) 1 else 0
    }

    private fun probe(view: View) {
        if (!GlassConfig.enabled) return
        if (view.width <= 0 || view.height <= 0) {
            // Still zero-sized right after attach; retry a few times once the layout pass is done.
            retry(view) { probe(view) }
            return
        }
        val name = view.javaClass.simpleName
        when {
            matches(name, APP_LIBRARY) -> attach(view, PrefKeys.LAUNCHER_APP_LIBRARY) { GlassConfig.launcherAppLibraryTint }
            matches(name, SUGGESTIONS) -> attach(view, PrefKeys.LAUNCHER_SUGGESTIONS) { GlassConfig.launcherSuggestionsTint }
            matches(name, SEARCH) -> attach(view, PrefKeys.LAUNCHER_SEARCH) { GlassConfig.launcherSearchTint }
        }
    }

    private fun matches(name: String, patterns: Array<String>): Boolean = patterns.any { name.contains(it) }

    private fun attach(view: View, surfaceKey: String, tint: () -> Float) {
        // ViewGlassUnderlay needs a background drawable for the shape and the stock fill it replaces; the
        // container is often plain, so the first child that paints a background is used instead.
        val target = view.takeIf { it.background != null } ?: backgroundChild(view, 2) ?: return
        if (attached.contains(target) || ViewGlassUnderlay.isAttached(target)) return
        if (target.width <= 0 || target.height <= 0) {
            retry(target) { attach(view, surfaceKey, tint) }
            return
        }
        attached.add(target)
        ViewGlassUnderlay.attach(
            target,
            surfaceKey,
            { GlassConfig.enabled },
            tint,
            openEdges = false,
            tintInGlass = true
        )
        HookEnv.log("LauncherPanels: $surfaceKey glass attached to ${target.javaClass.name}")
    }

    private fun retry(view: View, block: () -> Unit) {
        val count = attempts[view] ?: 0
        if (count >= MAX_ATTEMPTS) return
        attempts[view] = count + 1
        view.post(block)
    }

    private fun backgroundChild(view: View, depth: Int): View? {
        if (depth <= 0 || view !is ViewGroup) return null
        for (index in 0 until view.childCount) {
            val child = view.getChildAt(index) ?: continue
            if (child.background != null) return child
            backgroundChild(child, depth - 1)?.let { return it }
        }
        return null
    }
}
