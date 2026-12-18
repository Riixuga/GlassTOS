package com.miko.ghost.xposed.systemui.iostiles

import android.content.Context
import android.net.Uri
import com.miko.ghost.xposed.hook.HostApplication

/**
 * What the user arranged in the iOS tiles editor, kept in SystemUI's own storage: the cell each moved block was
 * dropped on, and the blocks that were hidden. Everything else follows the default iOS arrangement.
 */
internal object IosTilesStore {

    private const val PREFS = "glass_ios_tiles"
    private const val KEY_PINS = "pins"
    private const val KEY_HIDDEN = "hidden"

    class Cell(val col: Int, val row: Int)

    private val pins = LinkedHashMap<String, Cell>()
    private val hidden = HashSet<String>()
    private var loaded = false

    @Synchronized
    fun pinned(): List<Pair<String, Cell>> {
        load()
        val result = ArrayList<Pair<String, Cell>>()
        for (entry in pins.entries) result.add(Pair(entry.key, entry.value))
        return result
    }

    @Synchronized
    fun isHidden(id: String): Boolean {
        load()
        return hidden.contains(id)
    }

    /** The block that was just dropped goes first, so it wins over the blocks it lands on. */
    @Synchronized
    fun pin(id: String, col: Int, row: Int) {
        load()
        val rest = LinkedHashMap<String, Cell>(pins)
        rest.remove(id)
        pins.clear()
        pins[id] = Cell(col, row)
        pins.putAll(rest)
        save()
    }

    @Synchronized
    fun setHidden(id: String, value: Boolean) {
        load()
        if (value) hidden.add(id) else hidden.remove(id)
        save()
    }

    @Synchronized
    fun reset() {
        load()
        pins.clear()
        hidden.clear()
        save()
    }

    private fun prefs() = HostApplication.get()?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun load() {
        if (loaded) return
        val prefs = prefs() ?: return
        loaded = true
        for (part in (prefs.getString(KEY_PINS, "") ?: "").split(';')) {
            if (part.isEmpty()) continue
            val fields = part.split(',')
            if (fields.size != 3) continue
            val col = fields[1].toIntOrNull() ?: continue
            val row = fields[2].toIntOrNull() ?: continue
            pins[Uri.decode(fields[0])] = Cell(col, row)
        }
        for (part in (prefs.getString(KEY_HIDDEN, "") ?: "").split(';')) {
            if (part.isNotEmpty()) hidden.add(Uri.decode(part))
        }
    }

    private fun save() {
        val prefs = prefs() ?: return
        val pinText = StringBuilder()
        for (entry in pins.entries) {
            if (pinText.isNotEmpty()) pinText.append(';')
            pinText.append(Uri.encode(entry.key)).append(',').append(entry.value.col).append(',').append(entry.value.row)
        }
        val hiddenText = StringBuilder()
        for (id in hidden) {
            if (hiddenText.isNotEmpty()) hiddenText.append(';')
            hiddenText.append(Uri.encode(id))
        }
        prefs.edit().putString(KEY_PINS, pinText.toString()).putString(KEY_HIDDEN, hiddenText.toString()).apply()
    }
}
