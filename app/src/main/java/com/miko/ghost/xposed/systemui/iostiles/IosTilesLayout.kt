package com.miko.ghost.xposed.systemui.iostiles

import android.content.res.Configuration
import android.view.View
import android.view.ViewGroup
import com.miko.ghost.xposed.hook.call
import com.miko.ghost.xposed.hook.field
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt
import java.util.WeakHashMap

internal const val IOS_COLUMNS = 4

internal const val OWNER_GROUP = 0
internal const val OWNER_HEADER = 1
internal const val OWNER_TILES = 2

internal const val CONN_NONE = 0
internal const val CONN_AIRPLANE = 1
internal const val CONN_WIFI = 2
internal const val CONN_CELL = 3
internal const val CONN_BLUETOOTH = 4
internal const val CONN_HOTSPOT = 5
internal const val CONN_VPN = 6
internal const val CONN_NFC = 7
internal const val CONN_SHARE = 8

internal const val ID_MEDIA = "media"
internal const val ID_SEEK = "seek"
internal const val ID_FOLDER = "folder"

/**
 * The three containers the XOS control center is built from (see the notes on [IosTiles]) plus the views inside them.
 * [content] is the vertical LinearLayout holding the header block and the tile panel.
 */
internal class IosBody(
    val content: ViewGroup,
    val header: ViewGroup,
    val panel: ViewGroup,
    val tiles: ViewGroup,
    val group: ViewGroup?,
    val media: View?,
    val seek: View?
)

/** Cell geometry read from the live layout. One cell is [pitchX] by [pitchY], with a [gapX] / [gapY] gap inside it. */
internal class IosMetrics(val pitchX: Int, val pitchY: Int, val inset: Int, val gapX: Int, val gapY: Int, val columns: Int = 4)

internal class IosItem(
    val id: String,
    val view: View,
    val owner: Int,
    val cols: Int,
    val rows: Int,
    val conn: Int,
    val priority: Int,
    val order: Int
)

internal class IosSlot(val item: IosItem, val col: Int, val row: Int, val visible: Boolean, val dim: Boolean)

internal class IosPlan(
    val slots: List<IosSlot>,
    val rows: Int,
    val pitchX: Int,
    val pitchY: Int,
    val inset: Int,
    val gapX: Int,
    val gapY: Int,
    val columns: Int = 4
) {
    val bodyHeight: Int
        get() = rows * pitchY
}

internal object IosLayout {

    private const val MAX_ROWS = 40

    /** Tiles that get the first cells, in this order, when the user has not placed them somewhere else. */
    private val PRESET: List<List<String>> = listOf(
        listOf("rotation"),
        listOf("ringer", "silent", "sound"),
        listOf("dnd", "modes", "focus"),
        listOf("flashlight", "torch"),
        listOf("uimode", "darktheme", "dark"),
        listOf("screenrecord"),
        listOf("batterysaver", "battery"),
        listOf("qrcode", "scanner"),
        listOf("cast")
    )

    fun hasType(view: Any?, simple: String): Boolean {
        var type: Class<*>? = view?.javaClass
        while (type != null) {
            if (type.simpleName == simple) return true
            type = type.superclass
        }
        return false
    }

    private fun child(parent: ViewGroup, simple: String): ViewGroup? {
        for (index in 0 until parent.childCount) {
            val candidate = parent.getChildAt(index)
            if (candidate is ViewGroup && hasType(candidate, simple)) return candidate
        }
        return null
    }

    fun bodyOf(view: View): IosBody? {
        var current: View? = view
        var depth = 0
        while (current != null && depth < 6) {
            val parent = current.parent as? ViewGroup ?: return null
            val header = child(parent, "QSItemAdapterLayout")
            val panel = child(parent, "TrQSPanel")
            if (header != null && panel != null) return build(parent, header, panel)
            current = parent
            depth++
        }
        return null
    }

    private fun build(content: ViewGroup, header: ViewGroup, panel: ViewGroup): IosBody? {
        var tiles: ViewGroup? = child(panel, "TrTileLayout")
        if (tiles == null) {
            for (index in 0 until panel.childCount) {
                val candidate = panel.getChildAt(index)
                if (candidate is ViewGroup && candidate.field("mCellWidth") != null) tiles = candidate
            }
        }
        if (tiles == null) return null
        var group: ViewGroup? = null
        var media: View? = null
        var seek: View? = null
        for (index in 0 until header.childCount) {
            val candidate = header.getChildAt(index)
            if (candidate is ViewGroup && hasType(candidate, "CustomGridLayout")) group = candidate
            if (hasType(candidate, "SeekLayout")) seek = candidate
            if (hasType(candidate, "QuickCenterMediaView")) media = candidate
        }
        return IosBody(content, header, panel, tiles, group, media, seek)
    }

    fun metrics(body: IosBody): IosMetrics? {
        // The stock tile layout may have a different column count in landscape; the iOS arrangement keeps its own four
        // columns, so only the cell size (from the header group) is needed here.
        val gapX = body.header.field("mCellMarginHorizontal") as? Int ?: return null
        val gapY = body.header.field("mCellMarginVertical") as? Int ?: return null
        val inset = body.header.field("mSidePadding") as? Int ?: return null
        val oneCell = body.group?.field("mOneCellWidth") as? Int ?: return null
        if (oneCell <= 0) return null
        val pitchX = oneCell + gapX
        val pitchY = oneCell + gapY
        val cellWidth = body.tiles.field("mCellWidth") as? Int
        if (cellWidth != null && abs(cellWidth - pitchX) > 2) return null
        val cellHeight = body.tiles.field("mCellHeight") as? Int
        val marginY = body.tiles.field("mCellMarginVertical") as? Int ?: 0
        if (cellHeight != null && abs(cellHeight + marginY - pitchY) > 2) return null
        val landscape = body.content.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        val columns = if (landscape) 6 else 4
        return IosMetrics(pitchX, pitchY, inset, gapX, gapY, columns)
    }

    private fun normalize(text: String): String = text.lowercase().filter { it.isLetterOrDigit() }

    fun isTile(view: View): Boolean =
        hasType(view, "TrQSTileView") || view.call("getTileSpec") != null || view.field("mTile") != null

    /**
     * The first size each tile view was measured at. A resized tile is measured to its new shape by the layout, so
     * its own size cannot be read back as "how many cells it takes"; the stock one-cell size is kept instead.
     */
    private val originalSizes = WeakHashMap<View, Pair<Int, Int>>()

    private fun originalSize(view: View): Pair<Int, Int> {
        synchronized(originalSizes) {
            val known = originalSizes[view]
            if (known != null) return known
            val created = Pair(view.measuredWidth, view.measuredHeight)
            originalSizes[view] = created
            return created
        }
    }

    /** Everything the connectivity and priority checks look at: spec, tile class, view class, description. */
    private fun keyOf(view: View, spec: String): String {
        val tile = view.field("mTile")
        val tileClass = tile?.javaClass?.simpleName.orEmpty()
        val desc = view.contentDescription?.toString().orEmpty()
        var inner = ""
        if (tile != null) {
            try {
                inner = tile.call("getTileSpec")?.toString().orEmpty()
            } catch (ignored: Throwable) {
            }
            try {
                inner = inner + " " + tile.javaClass.simpleName
            } catch (ignored: Throwable) {
            }
        }
        return normalize("$spec $tileClass ${view.javaClass.simpleName} $desc $inner")
    }

    private fun specOf(view: View): String = (view.call("getTileSpec") as? String).orEmpty()

    /** The words that identify a tile (spec, tile class, description), lower case, for kind checks. */
    fun keyFor(view: View): String = keyOf(view, specOf(view))

    /** The columns a stretched folder or media card may have: two (stock) or the whole width. */
    fun wideCols(cols: Int, columns: Int = IOS_COLUMNS): Int = if (cols >= 3) columns else 2

    fun connOf(key: String): Int = when {
        key.contains("airplane") || key.contains("flight") || key.contains("aeroplane") -> CONN_AIRPLANE
        key.contains("hotspot") || key.contains("tether") -> CONN_HOTSPOT
        key.contains("wifi") || key.contains("wireless") || key.contains("wlan") -> CONN_WIFI
        key.contains("bluetooth") || key.startsWith("bt") || key.contains("bt") -> CONN_BLUETOOTH
        key.contains("cell") || key.contains("mobile") || key.contains("internet") || key.contains("data") ||
            key.contains("network") || key.contains("cellular") -> CONN_CELL
        key.contains("vpn") -> CONN_VPN
        key.contains("nfc") -> CONN_NFC
        key.contains("quickshare") || key.contains("nearbyshare") || key.contains("share") || key.contains("nearby") -> CONN_SHARE
        else -> CONN_NONE
    }

    /** True when the panel has at least one connectivity tile, which is what the folder is made of. */
    fun hasConnectivity(body: IosBody): Boolean {
        val group = body.group
        if (group != null) {
            for (index in 0 until group.childCount) {
                val view = group.getChildAt(index)
                if (isTile(view) && connOf(keyOf(view, specOf(view))) != CONN_NONE) return true
            }
        }
        for (index in 0 until body.tiles.childCount) {
            val view = body.tiles.getChildAt(index)
            if (isTile(view) && connOf(keyOf(view, specOf(view))) != CONN_NONE) return true
        }
        return false
    }

    private fun priorityOf(key: String, order: Int): Int {
        PRESET.forEachIndexed { index, words ->
            if (words.any { key.contains(it) }) return index
        }
        return 1000 + order
    }

    /** One tile as a layout item; null while the tile has not been measured yet. */
    private fun tileItem(view: View, owner: Int, m: IosMetrics, order: Int, folderPresent: Boolean): IosItem? {
        if (view.measuredWidth <= 0 || view.measuredHeight <= 0) return null
        var spec = specOf(view)
        val tileClass = view.field("mTile")?.javaClass?.simpleName.orEmpty()
        val key = keyOf(view, spec)
        if (spec.isEmpty()) spec = tileClass + order
        val id = "tile:$spec"
        val conn = connOf(key)
        val absorbed = folderPresent && conn != CONN_NONE
        var cols = 1
        var rows = 1
        if (!absorbed) {
            val original = originalSize(view)
            cols = spanOf(original.first, m.gapX, m.pitchX)
            rows = spanOf(original.second, m.gapY, m.pitchY)
            val chosen = IosTilesStore.sizeOf(id)
            if (chosen != null) {
                cols = chosen.cols
                rows = chosen.rows
            }
        }
        return IosItem(id, view, owner, cols, rows, conn, priorityOf(key, order), order)
    }

    private fun spanOf(size: Int, gap: Int, pitch: Int): Int =
        max(1, ((size + gap).toFloat() / pitch).roundToInt())

    /** Every block that takes part in the arrangement, in the order the stock layout lists them. */
    fun collect(body: IosBody, m: IosMetrics, folder: View?): List<IosItem> {
        val folderPresent = folder != null
        val items = ArrayList<IosItem>()
        var order = 0
        val group = body.group
        if (group != null) {
            for (index in 0 until group.childCount) {
                val view = group.getChildAt(index)
                if (view.visibility == View.GONE || !isTile(view)) continue
                val item = tileItem(view, OWNER_GROUP, m, order, folderPresent)
                order++
                if (item != null) items.add(item)
            }
        }
        val media = body.media
        if (media != null && media.visibility != View.GONE && media.measuredWidth > 0) {
            items.add(blockItem(ID_MEDIA, media, m, order))
            order++
        }
        val seek = body.seek
        if (seek != null && seek.visibility != View.GONE && seek.measuredWidth > 0) {
            items.add(blockItem(ID_SEEK, seek, m, order))
            order++
        }
        if (folder != null) {
            val chosen = IosTilesStore.sizeOf(ID_FOLDER)
            val cols = if (chosen != null) wideCols(chosen.cols, m.columns) else 2
            items.add(IosItem(ID_FOLDER, folder, OWNER_TILES, cols, 2, CONN_NONE, 0, order))
            order++
        }
        for (index in 0 until body.tiles.childCount) {
            val view = body.tiles.getChildAt(index)
            if (view.visibility == View.GONE || !isTile(view)) continue
            val item = tileItem(view, OWNER_TILES, m, order, folderPresent)
            order++
            if (item != null) items.add(item)
        }
        return items
    }

    private fun blockItem(id: String, view: View, m: IosMetrics, order: Int): IosItem {
        // The media card may be measured to a stretched size by the layout, so its natural size is the first one seen.
        val natural = if (id == ID_MEDIA) originalSize(view) else Pair(view.measuredWidth, view.measuredHeight)
        var cols = spanOf(natural.first, m.gapX, m.pitchX)
        var rows = spanOf(natural.second, m.gapY, m.pitchY)
        if (id == ID_MEDIA) {
            // Our own exact measure of a stretched media card must not be read back as its natural size.
            val chosen = IosTilesStore.sizeOf(id)
            if (chosen != null) {
                cols = wideCols(chosen.cols, m.columns)
                rows = 2
            }
        }
        return IosItem(id, view, OWNER_HEADER, cols, rows, CONN_NONE, 0, order)
    }

    /**
     * The arrangement: the folder takes the first cell, the pills, the media card and the sliders go where the iOS
     * layout has them, blocks the user moved keep their cell, and every other tile flows into the free cells in
     * reading order.
     */
    fun plan(m: IosMetrics, items: List<IosItem>, editing: Boolean, folderPresent: Boolean): IosPlan {
        val C = m.columns
        val store = IosTilesStore
        val folderOn = folderPresent && !store.isHidden(ID_FOLDER)
        val used = HashSet<Int>()
        val slots = ArrayList<IosSlot>()
        val done = HashSet<String>()
        val byId = HashMap<String, IosItem>()
        for (item in items) byId[item.id] = item

        fun fits(col: Int, row: Int, cols: Int, rows: Int): Boolean {
            if (col < 0 || row < 0 || col + cols > C) return false
            for (r in row until row + rows) {
                for (c in col until col + cols) {
                    if (used.contains(r * C + c)) return false
                }
            }
            return true
        }

        fun take(item: IosItem, col: Int, row: Int) {
            for (r in row until row + item.rows) {
                for (c in col until col + item.cols) used.add(r * C + c)
            }
            slots.add(IosSlot(item, col, row, true, store.isHidden(item.id)))
            done.add(item.id)
        }

        for (item in items) {
            val absorbed = folderOn && item.conn != CONN_NONE
            val hiddenByUser = store.isHidden(item.id) && !editing
            if (absorbed || hiddenByUser) {
                slots.add(IosSlot(item, 0, 0, false, false))
                done.add(item.id)
            }
        }

        val folder = byId[ID_FOLDER]
        // A folder or media card stretched over the whole width takes the top rows, one under the other.
        var wideRow = 0
        for (wide in listOf(folder, byId[ID_MEDIA])) {
            if (wide == null || done.contains(wide.id) || wide.cols < C) continue
            if (fits(0, wideRow, wide.cols, wide.rows)) {
                take(wide, 0, wideRow)
                wideRow += wide.rows
            }
        }
        if (folder != null && !done.contains(ID_FOLDER) && fits(0, 0, folder.cols, folder.rows)) take(folder, 0, 0)

        var pillRow = 0
        for (item in items) {
            if (done.contains(item.id) || item.id == ID_FOLDER) continue
            var col = -1
            var row = 0
            if (item.owner == OWNER_GROUP) {
                col = 0
                row = pillRow
                pillRow += item.rows
            } else if (item.id == ID_MEDIA) {
                // In landscape (6 columns) the media card sits beside the activity pills and the volume slider on
                // the top row; in portrait it stays on the right, above the slider.
                if (C >= 6) {
                    col = 2
                    row = 0
                } else {
                    col = C - item.cols
                    row = 0
                }
            } else if (item.id == ID_SEEK) {
                if (C >= 6) {
                    col = 4
                    row = 0
                } else {
                    col = C - item.cols
                    row = 2
                }
            }
            if (col >= 0 && fits(col, row, item.cols, item.rows)) take(item, col, row)
        }

        for (pin in store.pinned()) {
            val item = byId[pin.first] ?: continue
            if (done.contains(item.id)) continue
            if (item.id == ID_FOLDER || item.id == ID_MEDIA || item.id == ID_SEEK) continue
            if (fits(pin.second.col, pin.second.row, item.cols, item.rows)) take(item, pin.second.col, pin.second.row)
        }

        val flow = ArrayList<IosItem>()
        for (item in items) {
            if (!done.contains(item.id)) flow.add(item)
        }
        flow.sortWith(
            compareBy<IosItem>({ if (it.owner == OWNER_TILES) 0 else 1 }, { it.priority }, { it.order })
        )
        for (item in flow) {
            var placed = false
            var row = 0
            while (!placed && row < MAX_ROWS) {
                var col = 0
                while (col + item.cols <= C) {
                    if (fits(col, row, item.cols, item.rows)) {
                        take(item, col, row)
                        placed = true
                        break
                    }
                    col++
                }
                row++
            }
        }

        var rows = 0
        for (slot in slots) {
            if (slot.visible) rows = max(rows, slot.row + slot.item.rows)
        }
        return IosPlan(slots, rows, m.pitchX, m.pitchY, m.inset, m.gapX, m.gapY, m.columns)
    }
}
