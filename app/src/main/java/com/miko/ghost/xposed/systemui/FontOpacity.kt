package com.miko.ghost.xposed.systemui

import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.TextView
import com.miko.ghost.xposed.hook.Guard
import com.miko.ghost.xposed.hook.HookEnv
import com.miko.ghost.xposed.hook.field
import com.miko.ghost.xposed.hook.hookAllAfter
import com.miko.ghost.xposed.systemui.iostiles.IosTiles
import java.util.WeakHashMap

/**
 * Font opacity for the quick settings tiles: the title text of a stock tile is its own TextView, so its alpha is set
 * to the chosen opacity. The titles of the stretched tiles and the folder dialog are painted by the glass overlay and
 * the dialog and read [GlassConfig.fontAlpha] directly.
 */
internal object FontOpacity {

    private const val TILE_VIEW = "com.transsion.systemui.qs.tileimpl.TrQSTileView"
    private val tiles = WeakHashMap<View, Boolean>()
    private val mainHandler = Handler(Looper.getMainLooper())

    fun install(): Int {
        val cls = HookEnv.findClass(TILE_VIEW) ?: return 0
        var hooks = 0
        hooks += cls.hookAllAfter("onLayout") { chain, _ ->
            Guard.run("FontOpacity.tile", Unit) { apply(chain.thisObject as? View) }
        }
        hooks += cls.hookAllAfter("handleStateChanged") { chain, _ ->
            Guard.run("FontOpacity.state", Unit) { apply(chain.thisObject as? View) }
        }
        hooks += cls.hookAllAfter("onStateChanged") { chain, _ ->
            Guard.run("FontOpacity.state", Unit) { apply(chain.thisObject as? View) }
        }
        return hooks
    }

    private fun apply(view: View?) {
        view ?: return
        synchronized(tiles) { tiles[view] = true }
        val label = view.field("mLabel") as? TextView ?: return
        val alpha = GlassConfig.fontAlpha()
        if (label.alpha != alpha) label.alpha = alpha
    }

    fun refresh() {
        mainHandler.post {
            val views = synchronized(tiles) { tiles.keys.toList() }
            for (view in views) {
                apply(view)
                view.invalidate()
            }
            IosTiles.refreshFont()
        }
    }
}
