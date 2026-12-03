package com.miko.glasslayer.transsion.xposed.launcher

import android.graphics.RectF
import android.view.View
import com.miko.glasslayer.transsion.xposed.glass.LiquidGlassStyle
import com.miko.glasslayer.transsion.xposed.hook.HookEnv
import com.miko.glasslayer.transsion.xposed.systemui.GlassConfig
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.min
import kotlin.math.roundToInt

// Diagnostic logging for the home-screen folder tile ("RimTrace ..." lines in logcat / the in-app report).
//
// The rim of a folder tile is produced by three different things, and only the trace tells them apart:
//   1. LiquidGlassShader rim band : RIM_WIDTH_DP * density * style.rimWidth, i.e. the thin highlight ring.
//   2. LiquidGlassShader edge band: min(side) * 0.18 capped at 40dp, the wide bright wash near the edge. It is
//      derived from the tile size, so a small 1x1 tile gets the same pixel band as a large tile in absolute
//      terms and it reads as a thick border.
//   3. GlassSheet.drawEdge        : bevel/depth strokes (skipped for folders, thin = true) and the contact shadow.
//
// Each line is logged once per view and per geometry, so a 1x1 tile and a 2x2 tile both report their own values,
// and a tile logs again when it is resized (folder open/close, grid change).
internal object FolderRimTrace {

    private const val MAX_SIGNATURES = 160

    // Mirrors of the shader/renderer constants, logged so the trace shows the real pixel bands.
    private const val SHADER_RIM_WIDTH_DP = 2.5f
    private const val SHADER_REFRACTION_RATIO = 0.18f
    private const val SHADER_MAX_EDGE_DP = 40f

    private val seen = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())

    private inline fun emit(key: String, message: () -> String) {
        if (seen.size >= MAX_SIGNATURES) seen.clear()
        if (!seen.add(key)) return
        try {
            HookEnv.log("RimTrace ${message()}")
        } catch (_: Throwable) {
        }
    }

    private fun id(view: View): String =
        "${view.javaClass.simpleName}@${Integer.toHexString(System.identityHashCode(view))}"

    private fun n(value: Float): String = ((value * 10f).roundToInt() / 10f).toString()

    private fun dp(value: Float, density: Float): String = "${n(value / density)}dp"

    // One line per density/config state: what the folder surface is configured with before any tile draws.
    fun config(view: View) {
        val density = view.resources.displayMetrics.density
        val surface = GlassConfig.surface(LauncherShapes.FOLDER_SURFACE)
        emit("config@$density|${surface.style}|${LauncherShapes.stock}|${LauncherShapes.active}") {
            "config folder active=${LauncherShapes.active} stock=${LauncherShapes.stock} " +
                "density=$density surface=${LauncherShapes.FOLDER_SURFACE} " +
                "rim=${surface.style.rim} reflection=${surface.style.reflection} shadow=${surface.style.shadow} " +
                "blur=${surface.blurRadiusPx}px cornerPref=${LauncherShapes.folderCornerDp}dp " +
                "reference=${LauncherShapes.RIM_REFERENCE_DP}dp minScale=${LauncherShapes.MIN_RIM_SCALE}"
        }
    }

    // Tile geometry as resolved from the folder background (mBackground preview fields, bounds or the view box).
    fun geometry(view: View, rect: RectF, source: String, radius: Float, shaped: Boolean, background: Any?) {
        val density = view.resources.displayMetrics.density
        emit("geom ${id(view)} ${rect.width().roundToInt()}x${rect.height().roundToInt()} $source $shaped") {
            "folder geometry ${id(view)} tile=${dp(rect.width(), density)}x${dp(rect.height(), density)} " +
                "rect=[${n(rect.left / density)},${n(rect.top / density)},${n(rect.right / density)}," +
                "${n(rect.bottom / density)}]dp radius=${dp(radius, density)} clipShape=$shaped " +
                "background=${background?.javaClass?.name} source=$source"
        }
    }

    // Decides the rim: logged with the stock surface style, the scaled one, and the resulting pixel widths.
    fun body(
        view: View,
        rect: RectF,
        radius: Float,
        shaped: Boolean,
        surface: LiquidGlassStyle,
        scaled: LiquidGlassStyle,
        live: Boolean
    ) {
        val density = view.resources.displayMetrics.density
        val minSide = min(rect.width(), rect.height())
        // The renderer passes its own resolution (1 for the bitmap path, density for the padded node path), so both
        // candidates are logged.
        val rimBandPx = SHADER_RIM_WIDTH_DP * scaled.rimWidth
        val rimBandDensityPx = rimBandPx * density
        val edgeBandPx = (minSide * SHADER_REFRACTION_RATIO).coerceAtMost(SHADER_MAX_EDGE_DP * density) / density
        val edgeBandDensityPx = edgeBandPx * density
        emit("body ${id(view)} ${rect.width().roundToInt()}x${rect.height().roundToInt()} ${scaled.rimWidth} $live") {
            "folder body ${id(view)} tile=${dp(rect.width(), density)}x${dp(rect.height(), density)} " +
                "minSide=${dp(minSide, density)} radius=${dp(radius, density)} clipShape=$shaped " +
                "liveGlass=$live fallback=${if (live) "none" else "GlassSheet.drawBody"} " +
                "rim=${surface.rim} reflection=${surface.reflection} shadow=${surface.shadow} " +
                "rimScale=${n(scaled.rimWidth)} rimBand≈${n(rimBandPx)}-${n(rimBandDensityPx)}px " +
                "edgeBand≈${n(edgeBandPx)}-${n(edgeBandDensityPx)}px " +
                "edgePass=thin(bevel/depth off) contactShadow=${dp(minSide * 0.03f, density)}"
        }
    }

    // What the launcher's own folder background was allowed to paint on top of (or under) the glass.
    fun stock(view: View, handled: Boolean) {
        emit("stock ${id(view)} ${view.width}x${view.height} $handled ${LauncherShapes.stock}") {
            "folder stock ${id(view)} tile=${view.width}x${view.height}px glassBodyDrawn=$handled " +
                "stockKept=${LauncherShapes.stock} stockSkip=${handled && !LauncherShapes.stock}"
        }
    }

    // A folder background call that was handed back to the launcher untouched.
    fun skip(view: View, reason: String) {
        emit("skip ${id(view)} ${view.width}x${view.height} $reason") {
            "folder skip ${id(view)} tile=${view.width}x${view.height}px reason=$reason"
        }
    }
}
