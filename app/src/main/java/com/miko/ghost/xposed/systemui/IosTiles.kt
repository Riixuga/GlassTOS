package com.miko.ghost.xposed.systemui

import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import com.miko.ghost.xposed.hook.Guard
import com.miko.ghost.xposed.hook.HookEnv
import com.miko.ghost.xposed.hook.HostApplication
import com.miko.ghost.xposed.hook.call
import com.miko.ghost.xposed.hook.field
import com.miko.ghost.xposed.hook.hookAllAfter
import java.io.File
import java.util.WeakHashMap

/**
 * iOS tiles: the "iOS tiles" page switch (`GlassConfig.iosTilesActive`).
 *
 * The XOS control center is not one grid. What the dex of this build shows:
 *
 *  - `QSItemAdapterLayout` is the header block. `TrQSPanelHeaderController.onInit()` creates three views for it: a
 *    `CustomGridLayout` (`mFirstTilesGroup`, the resident tiles, i.e. the Wi-Fi and mobile data pills), the
 *    `SeekLayout` (brightness + volume sliders as one view) and the `QuickCenterMediaView`.
 *  - The ordinary tiles live in the panel's own tile layout below it (`TrTileLayout` / `TrSideLabelTileLayout`).
 *  - `CustomGridLayout` lays children out as a plain left-to-right flow: widths come from
 *    `getTileMultipleOfColumns()`, every line is as tall as its tallest child.
 *
 * The iOS arrangement puts tiles next to the sliders, so it crosses those containers. Where exactly the views sit
 * (parents, bounds, margins, clipping) is only known at runtime, so this stage walks the live view tree once the
 * switch is on and writes it to the module log and to `cache/ios_tiles_probe.txt` of SystemUI. The positions are not
 * moved yet: the placement is written from that tree.
 */
object IosTiles {

    private const val HEADER = "com.android.systemui.qs.QSItemAdapterLayout"
    private const val TAG_DUMP = "IosTiles.dump"
    private const val TAG_REFRESH = "IosTiles.refresh"
    private const val DUMP_DELAY_MS = 800L
    private const val PARENT_LEVELS = 3
    private const val MAX_DEPTH = 4
    private const val MAX_NODES = 120
    private const val LOG_CHUNK = 40
    private const val FILE_NAME = "ios_tiles_probe.txt"

    private val GRID_FIELDS = listOf(
        "mOneCellWidth",
        "mHorizontalSpace",
        "mOffsetHorizontalSpace",
        "mVerticalSpace",
        "mSidePadding",
        "mColumns",
        "mMaxColumns",
        "mCellMarginHorizontal",
        "mCellMarginVertical"
    )

    private val mainHandler = Handler(Looper.getMainLooper())

    /** Header blocks seen so far, so a switch change can lay them out (and probe them) again. */
    private val headers = WeakHashMap<ViewGroup, Boolean>()

    /** Header blocks already probed since the switch was last turned on. */
    private val probed = WeakHashMap<ViewGroup, Boolean>()

    fun install(): Int {
        val header = HookEnv.findClass(HEADER) ?: return 0
        return header.hookAllAfter("onLayout") { chain, _ -> onHeaderLayout(chain.thisObject) }
    }

    /** Runs when the switch changes: forgets the last probe and lays the header out again so it is probed anew. */
    fun refresh() {
        val targets = synchronized(headers) { headers.keys.toList() }
        if (targets.isEmpty()) return
        mainHandler.post {
            targets.forEach { header ->
                Guard.run(TAG_REFRESH, Unit) {
                    synchronized(probed) { probed.remove(header) }
                    header.requestLayout()
                }
            }
        }
    }

    private fun onHeaderLayout(target: Any?) {
        val header = target as? ViewGroup ?: return
        synchronized(headers) { headers[header] = true }
        if (!GlassConfig.iosTilesActive) return
        val first = synchronized(probed) { probed.put(header, true) == null }
        if (!first) return
        mainHandler.postDelayed({ Guard.run(TAG_DUMP, Unit) { dump(header) } }, DUMP_DELAY_MS)
    }

    // Probe --------------------------------------------------------------------------------------------------

    private fun dump(header: ViewGroup) {
        if (!header.isAttachedToWindow) return
        val parents = StringBuilder("IosTiles probe, header and its parents:")
        parents.append("\n  header ").append(describe(header))
        var top: View = header
        var level = 0
        var next = header.parent as? View
        while (next != null && level < PARENT_LEVELS) {
            parents.append("\n  up").append(level).append(' ').append(describe(next))
            top = next
            level++
            next = next.parent as? View
        }
        val lines = ArrayList<String>()
        walk(top, 0, lines)
        val text = StringBuilder(parents)
        HookEnv.log(parents.toString())
        lines.chunked(LOG_CHUNK).forEach { chunk ->
            val part = "IosTiles probe, tree below ${top.javaClass.simpleName}:\n" + chunk.joinToString("\n")
            HookEnv.log(part)
            text.append("\n\n").append(part)
        }
        writeFile(text.toString())
    }

    private fun walk(view: View, depth: Int, lines: MutableList<String>) {
        if (lines.size >= MAX_NODES) return
        lines.add("  ".repeat(depth) + describe(view))
        if (view !is ViewGroup || depth >= MAX_DEPTH || isLeaf(view)) return
        for (index in 0 until view.childCount) walk(view.getChildAt(index), depth + 1, lines)
    }

    /** Tiles, the media card and the sliders are listed but not opened: their insides do not matter for placement. */
    private fun isLeaf(view: View): Boolean {
        val name = view.javaClass.simpleName
        return name == "SeekLayout" || name.endsWith("TileView") || name.endsWith("MediaView") || view.call("getTileSpec") != null
    }

    private fun describe(view: View): String {
        val builder = StringBuilder(view.javaClass.name)
        builder.append(" [").append(view.left).append(',').append(view.top).append(',')
            .append(view.right).append(',').append(view.bottom).append(']')
        if (view.visibility != View.VISIBLE) builder.append(" vis=").append(view.visibility)
        if (view.translationX != 0f || view.translationY != 0f) {
            builder.append(" tr=").append(view.translationX).append(',').append(view.translationY)
        }
        val params = view.layoutParams
        if (params is ViewGroup.MarginLayoutParams) {
            builder.append(" m=").append(params.leftMargin).append(',').append(params.topMargin).append(',')
                .append(params.rightMargin).append(',').append(params.bottomMargin)
        }
        (view.call("getTileSpec") as? String)?.let { builder.append(" spec=").append(it) }
        view.field("mTile")?.let { builder.append(" tile=").append(it.javaClass.simpleName) }
        (view.call("getTileMultipleOfColumns") as? Int)?.let { builder.append(" cols=").append(it) }
        (view.call("getTileMultipleOfRows") as? Int)?.let { builder.append(" rows=").append(it) }
        if (view is ViewGroup) {
            builder.append(" children=").append(view.childCount)
            if (!view.clipChildren) builder.append(" noclip")
            GRID_FIELDS.forEach { name ->
                (view.field(name) as? Int)?.let { builder.append(' ').append(name).append('=').append(it) }
            }
        }
        return builder.toString()
    }

    private fun writeFile(text: String) {
        val dir = HostApplication.get()?.cacheDir ?: return
        runCatching { File(dir, FILE_NAME).writeText(text) }
    }
}
