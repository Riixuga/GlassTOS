package com.miko.ghost.xposed.systemui

import android.graphics.Canvas
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.view.View
import androidx.core.graphics.ColorUtils
import com.miko.ghost.data.source.PrefKeys
import com.miko.ghost.xposed.compose.ComposeModifiers
import com.miko.ghost.xposed.compose.ComposeToolkit
import com.miko.ghost.xposed.glass.ComposeLiquidGlass
import com.miko.ghost.xposed.hook.Guard
import com.miko.ghost.xposed.hook.HookEnv
import com.miko.ghost.xposed.hook.anyField
import com.miko.ghost.xposed.hook.call
import com.miko.ghost.xposed.hook.field
import com.miko.ghost.xposed.hook.hookAll
import com.miko.ghost.xposed.hook.hookAllAfter
import com.miko.ghost.xposed.hook.hookMatchingAfter
import com.miko.ghost.xposed.hook.proceedWithArgs
import com.miko.ghost.xposed.hook.setField
import java.lang.reflect.Method
import java.util.Collections
import java.util.WeakHashMap
import kotlin.math.roundToInt

object QsTileGlass {

    private const val TILE_DEFAULTS = "${SystemUiModule.PACKAGE}.qs.panels.ui.compose.infinitegrid.TileDefaults"
    private const val TILE_KT = "${SystemUiModule.PACKAGE}.qs.panels.ui.compose.infinitegrid.TileKt"
    private const val TR_ICON_FRAME = "com.transsion.systemui.qs.tileimpl.TrIconFrame"
    private const val STATE_ACTIVE = 2
    private const val RGB_MASK = 0x00FFFFFF
    private const val OPAQUE = 255
    private const val RADII = 8
    private const val EXPANDABLE_CONTROLLER_KT = "com.android.compose.animation.ExpandableControllerKt"

    private val tileModifierToOriginal = WeakHashMap<Any, Any>()
    private val recomposeScopes = Collections.newSetFromMap(WeakHashMap<Any, Boolean>())
    private val mainHandler = Handler(Looper.getMainLooper())
    private val composing = ArrayDeque<ExpandableState>()

    fun install(): Int {
        var hooks = 0
        hooks += HookEnv.findClass(TILE_KT).hookAll("TileExpandable") { chain ->
            val state = ExpandableState()
            composing.addLast(state)
            try {
                chain.proceedWithArgs { args -> applyTileGlass(chain.executable as Method, args, state) }
            } finally {
                composing.removeLastOrNull()
            }
        }
        hooks += HookEnv.findClass(EXPANDABLE_CONTROLLER_KT).hookMatchingAfter(Regex("rememberExpandableController.*")) { _, result ->
            composing.lastOrNull()?.let { it.controller = result }
        }

        hooks += HookEnv.findClass(TILE_DEFAULTS).hookAllAfter("getColorForState") { chain, result ->
            captureRecomposeScope(chain.executable as Method, chain.args)
            if (GlassConfig.tilesActive) applyGlassTileAlpha(chain.args.firstOrNull(), result)
        }
        // Transsion's QS uses view tiles, not the Compose tile path. The round tile background is painted by
        // TrIconFrame, so draw our glass there and skip the stock liquid-glass frame.
        hooks += HookEnv.findClass(TR_ICON_FRAME).hookAll("onDraw") { chain ->
            if (!GlassConfig.tilesActive) return@hookAll chain.proceed()
            val view = chain.thisObject as? View ?: return@hookAll chain.proceed()
            val canvas = chain.args.firstOrNull() as? Canvas ?: return@hookAll chain.proceed()
            Guard.run("QsTileGlass.icon_frame", Unit) {
                drawViewGlass(view, canvas, view.field("mState") as? Int ?: 1)
            }
            null
        }
        return hooks
    }

    fun refresh() {
        mainHandler.post {
            recomposeScopes.toList().forEach { it.call("invalidateForResult", null) }
        }
    }

    private fun captureRecomposeScope(method: Method, args: List<Any?>) {
        val composerIndex = method.parameterTypes.indexOfFirst { it.name == ComposeToolkit.COMPOSER_CLASS }
        args.getOrNull(composerIndex)?.call("getRecomposeScope")?.let { recomposeScopes.add(it) }
    }

    private fun applyTileGlass(method: Method, args: Array<Any?>, state: ExpandableState) {
        val types = method.parameterTypes
        val modifierIndex = types.indexOfFirst { it.name == ComposeToolkit.MODIFIER_CLASS }
        val shapeClass = ComposeToolkit.loadClass(ComposeToolkit.SHAPE_CLASS)
        val shapeIndex = types.indexOfFirst { type ->
            type.name == ComposeToolkit.SHAPE_CLASS ||
                shapeClass?.isAssignableFrom(type) == true ||
                type.name.endsWith("RoundedCornerShape")
        }
        if (modifierIndex == -1 || shapeIndex == -1) return

        val modifier = args[modifierIndex] ?: return
        val original = tileModifierToOriginal[modifier] ?: modifier
        args[modifierIndex] = original
        if (!GlassConfig.tilesActive) return

        val shape = args[shapeIndex] ?: return
        val drawer = ComposeModifiers.proxy("QsTileGlass.draw") { drawScope -> drawTileGlass(drawScope, shape, state) } ?: return
        ComposeModifiers.drawBehind(original, drawer)?.let {
            tileModifierToOriginal[it] = original
            args[modifierIndex] = it
        }
    }

    private fun drawViewGlass(view: View, canvas: Canvas, state: Int) {
        if (view.width <= 0 || view.height <= 0 || !view.isAttachedToWindow) return
        val active = state == STATE_ACTIVE
        val tint = if (active) GlassConfig.activeTileTint else GlassConfig.tileTint
        val base = if (active) Color.WHITE else Color.BLACK
        val color = ColorUtils.setAlphaComponent(base, (OPAQUE * tint).roundToInt().coerceIn(0, OPAQUE))
        val radius = minOf(view.width, view.height) / 2f
        val surface = GlassConfig.surface(PrefKeys.TILES)
        ComposeLiquidGlass.drawView(
            view,
            canvas,
            0f,
            0f,
            view.width.toFloat(),
            view.height.toFloat(),
            FloatArray(RADII) { radius },
            surface.blurRadiusPx,
            color,
            surface.style
        )
    }

    private fun drawTileGlass(drawScope: Any, shape: Any, state: ExpandableState) {
        if (!GlassConfig.tilesActive || ExpandableTransitions.isTransitioning(state.controller)) return
        Guard.run("QsTileGlass.tile_glass", Unit) {
            ComposeLiquidGlass.draw(
                drawScope,
                shape,
                GlassConfig.surface(PrefKeys.TILES).blurRadiusPx,
                Color.TRANSPARENT,
                GlassConfig.surface(PrefKeys.TILES).style
            )
        }
    }

    private fun applyGlassTileAlpha(tileUiState: Any?, colors: Any?) {
        val state = tileUiState.anyField("visualState", "state") as? Int
        if (state == STATE_ACTIVE) {
            val dualTarget = colors.rgb("background").let { it != null && it != colors.rgb("iconBackground") }
            colors.scaleColorAlpha("background", if (dualTarget) GlassConfig.tileTint else GlassConfig.activeTileTint)
            colors.scaleColorAlpha("iconBackground", GlassConfig.activeTileTint)
        } else {
            colors.scaleColorAlpha("background", GlassConfig.tileTint)
        }
    }

    private fun Any?.rgb(field: String): Int? {
        val color = field(field) as? Long ?: return null
        return ComposeToolkit.toArgb(color)?.and(RGB_MASK)
    }

    private fun Any?.scaleColorAlpha(field: String, factor: Float) {
        val color = field(field) as? Long ?: return
        val argb = ComposeToolkit.toArgb(color) ?: return
        val alpha = (255 * factor).roundToInt().coerceIn(0, 255)
        setField(field, ComposeToolkit.colorOf(ColorUtils.setAlphaComponent(argb, alpha)))
    }
}
