package com.miko.ghost.xposed.systemui.iostiles

import android.view.View
import android.view.ViewGroup
import com.miko.ghost.xposed.hook.call
import com.miko.ghost.xposed.hook.field
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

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
internal class IosMetrics(val pitchX: Int, val pitchY: Int, val inset: Int, val gapX: Int, val gapY: Int)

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
    val gapY: Int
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
        val columns = body.tiles.field("mColumns") as? Int ?: return null
        if (columns != IOS_COLUMNS) return null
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
        return IosMetrics(pitchX, pitchY, inset, gapX, gapY)
    }

    private fun normalize(text: String): String = text.lowercase().filter { it.isLetterOrDigit() }

    fun isTile(view: View): Boolean =
        hasType(view, "TrQSTileView") || view.call("getTileSpec") != null || view.field("mTile") != null ||
            view.javaClass.simpleName.contains("Tile", ignoreCase = true)

    private fun keyOf(view: View): String {
        val spec = (view.call("getTileSpec") as? String).orEmpty()
        val tileClass = view.field("mTile")?.javaClass?.simpleName.orEmpty().ifEmpty { view.javaClass.simpleName }
        val desc = view.contentDescription?.toString().orEmpty()
        return normalize("$spec $tileClass $desc")
    }

    fun connOf(key: String): Int = when {
        key.contains("airplane") || key.contains("flight") -> CONN_AIRPLANE
        key.contains("hotspot") || key.contains("tether") -> CONN_HOTSPOT
        key.contains("wifi") || key.contains("wlan") -> CONN_WIFI
        key.contains("bluetooth") || key.startsWith("bt") -> CONN_BLUETOOTH
        key.contains("cell") || key.contains("mobile") || key.contains("internet") || key.contains("data") || key.contains("sim") || key.contains("lte") -> CONN_CELL
        key.contains("vpn") -> CONN_VPN
        key.contains("nfc") -> CONN_NFC
        key.contains("quickshare") || key.contains("nearbyshare") || key.contains("airdrop") || key.contains("share") -> CONN_SHARE
        else -> CONN_NONE
    }

    /** True when the panel has at least one connectivity tile, which is what the folder is made of. */
    fun hasConnectivity(body: IosBody): Boolean {
        val group = body.group
        if (group != null) {
            for (index in 0 until group.childCount) {
                val view = group.getChildAt(index)
                if (isTile(view) && connOf(keyOf(view)) != CONN_NONE) return true
            }
        }
        for (index in 0 until body.tiles.childCount) {
            val view = body.tiles.getChildAt(index)
            if (isTile(view) && connOf(keyOf(view)) != CONN_NONE) return true
        }
        return false
    }

    private fun priorityOf(key: String, order: Int): Int {
        PRESET.forEachIndexed { index, words ->
            if (words.any { key.contains(it) }) return index
        }
        return 1000 + order
    }

    private fun tileItem(view: View, owner: Int, m: IosMetrics, order: Int): IosItem? {
        // A pass can run while a tile has not been measured yet (the header measures before its children). Its last
        // laid-out size is used instead of dropping it, which left the tile at its stock position under the iOS grid.
        val width = if (view.measuredWidth > 0) view.measuredWidth else view.width
        val height = if (view.measuredHeight > 0) view.measuredHeight else view.height
        if (width <= 0 || height <= 0) return null
        val spec = (view.call("getTileSpec") as? String).orEmpty()
        val tileClass = view.field("mTile")?.javaClass?.simpleName.orEmpty()
        val key = normalize("$spec $tileClass")
        val id = "tile:" + (if (spec.isNotEmpty()) spec else tileClass + order)
        val cols = if (owner == OWNER_TILES) 1 else spanOf(width, m.gapX, m.pitchX)
        val rows = if (owner == OWNER_TILES) 1 else spanOf(height, m.gapY, m.pitchY)
        return IosItem(id, view, owner, cols, rows, connOf(key), priorityOf(key, order), order)
    }

    private fun spanOf(size: Int, gap: Int, pitch: Int): Int =
        max(1, ((size + gap).toFloat() / pitch).roundToInt())

    /** Every block that takes part in the arrangement, in the order the stock layout lists them. */
    fun collect(body: IosBody, m: IosMetrics, folder: View?): List<IosItem> {
        val items = ArrayList<IosItem>()
        var order = 0
        val group = body.group
        if (group != null) {
            for (index in 0 until group.childCount) {
                val view = group.getChildAt(index)
                if (view.visibility == View.GONE || !isTile(view)) continue
                val item = tileItem(view, OWNER_GROUP, m, order)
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
            items.add(IosItem(ID_FOLDER, folder, OWNER_TILES, 2, 2, CONN_NONE, 0, order))
            order++
        }
        for (index in 0 until body.tiles.childCount) {
            val view = body.tiles.getChildAt(index)
            if (view.visibility == View.GONE || !isTile(view)) continue
            val item = tileItem(view, OWNER_TILES, m, order)
            order++
            if (item != null) items.add(item)
        }
        return items
    }

    private fun blockItem(id: String, view: View, m: IosMetrics, order: Int): IosItem {
        val width = if (view.measuredWidth > 0) view.measuredWidth else view.width
        val height = if (view.measuredHeight > 0) view.measuredHeight else view.height
        val cols = spanOf(max(1, width), m.gapX, m.pitchX)
        val rows = spanOf(max(1, height), m.gapY, m.pitchY)
        return IosItem(id, view, OWNER_HEADER, cols, rows, CONN_NONE, 0, order)
    }

    /**
     * The arrangement: blocks the user placed keep their cell, the folder / media card / sliders go where the iOS
     * layout has them, and every other tile flows into the free cells in reading order.
     */
    fun plan(m: IosMetrics, items: List<IosItem>, editing: Boolean, folderPresent: Boolean): IosPlan {
        val store = IosTilesStore
        val folderOn = folderPresent && !store.isHidden(ID_FOLDER)
        val used = HashSet<Int>()
        val slots = ArrayList<IosSlot>()
        val done = HashSet<String>()
        val byId = HashMap<String, IosItem>()
        for (item in items) byId[item.id] = item

        fun fits(col: Int, row: Int, cols: Int, rows: Int): Boolean {
            if (col < 0 || row < 0 || col + cols > IOS_COLUMNS) return false
            for (r in row until row + rows) {
                for (c in col until col + cols) {
                    if (used.contains(r * IOS_COLUMNS + c)) return false
                }
            }
            return true
        }

        fun take(item: IosItem, col: Int, row: Int) {
            for (r in row until row + item.rows) {
                for (c in col until col + item.cols) used.add(r * IOS_COLUMNS + c)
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

        for (pin in store.pinned()) {
            val item = byId[pin.first] ?: continue
            if (done.contains(item.id)) continue
            if (fits(pin.second.col, pin.second.row, item.cols, item.rows)) take(item, pin.second.col, pin.second.row)
        }

        var pillRow = 0
        for (item in items) {
            if (done.contains(item.id)) continue
            var col = -1
            var row = 0
            if (item.id == ID_FOLDER) {
                col = 0
                row = 0
            } else if (item.owner == OWNER_GROUP) {
                col = 0
                row = pillRow
                pillRow += item.rows
            } else if (item.id == ID_MEDIA) {
                col = IOS_COLUMNS - item.cols
                row = 0
            } else if (item.id == ID_SEEK) {
                col = IOS_COLUMNS - item.cols
                row = 2
            }
            if (col >= 0 && fits(col, row, item.cols, item.rows)) take(item, col, row)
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
                while (col + item.cols <= IOS_COLUMNS) {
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
        return IosPlan(slots, rows, m.pitchX, m.pitchY, m.inset, m.gapX, m.gapY)
    }
}
