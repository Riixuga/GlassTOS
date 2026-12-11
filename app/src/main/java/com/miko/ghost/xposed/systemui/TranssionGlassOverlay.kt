package com.miko.ghost.xposed.systemui

import android.content.res.Resources
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.view.View
import com.miko.ghost.data.source.PrefKeys
import com.miko.ghost.xposed.glass.LiquidGlassStyle
import com.miko.ghost.xposed.hook.Guard
import com.miko.ghost.xposed.hook.HookEnv
import com.miko.ghost.xposed.hook.field
import com.miko.ghost.xposed.hook.hookAll
import com.miko.ghost.xposed.hook.hookAllAfter
import io.github.libxposed.api.XposedInterface.Chain

/**
 * Draws glass on Transsion's own QS tiles, media card and volume slider. Those views paint their background with
 * [com.transsion.utils.LiquidGlassShadow], not a normal drawable, so ViewGlassUnderlay never sees a surface to
 * replace. Draw the glass directly on the same canvas after the stock shadow.
 */
object TranssionGlassOverlay {

    private const val SHADOW = "com.transsion.utils.LiquidGlassShadow"
    private const val TR_ICON_FRAME = "com.transsion.systemui.qs.tileimpl.TrIconFrame"
    private const val TR_TILE_VIEW = "com.transsion.systemui.qs.tileimpl.TrQSTileView"
    private const val TR_SEEKBAR = "com.transsion.systemui.widget.TrSeekbar"
    private const val MEDIA_VIEW = "com.android.systemui.controls.media.QuickCenterMediaView"
    private const val QS_ITEM_BG = "com.transsion.systemui.qs.tileimpl.QsItemBgView"

    private const val STATE_ACTIVE = 2
    private const val MIN_SIZE = 8f

    private val inTile = ThreadLocal<Boolean>()
    private val inVolume = ThreadLocal<Boolean>()
    private val inMedia = ThreadLocal<Boolean>()
    private val volumeDrawn = ThreadLocal<Boolean>()

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()
    private val scratch = RectF()
    private val volumeRect = RectF()

    private val loggedKeys = HashSet<String>()
    private var loggedActiveTile = false
    private var loggedVolume = false
    private var loggedMedia = false
    private var loggedNoSurface = false

    fun install(): Int {
        var hooks = 0
        val shadowClass = HookEnv.findClass(SHADOW)
        val iconFrameClass = HookEnv.findClass(TR_ICON_FRAME)
        val tileViewClass = HookEnv.findClass(TR_TILE_VIEW)
        val seekbarClass = HookEnv.findClass(TR_SEEKBAR)
        val mediaClass = HookEnv.findClass(MEDIA_VIEW)
        val itemBgClass = HookEnv.findClass(QS_ITEM_BG)
        hooks += iconFrameClass.hookAll("onDraw") { chain -> around(inTile) { chain.proceed() } }
        hooks += HookEnv.findClass(TR_ICON_FRAME).hookAllAfter("onDraw") { chain, _ ->
            if (!GlassConfig.tilesActive) return@hookAllAfter
            val view = chain.thisObject as? View ?: return@hookAllAfter
            if ((view.field("mState") as? Int) != STATE_ACTIVE) return@hookAllAfter
            val canvas = chain.args.firstOrNull() as? Canvas ?: return@hookAllAfter
            Guard.run("TranssionGlassOverlay.active_tile", Unit) {
                if (!loggedActiveTile) {
                    loggedActiveTile = true
                    HookEnv.log("TranssionGlassOverlay: active tile draw ${view.width}x${view.height}")
                }
                scratch.set(0f, 0f, view.width.toFloat(), view.height.toFloat())
                drawSurface(canvas, scratch, minOf(view.width, view.height) / 2f, PrefKeys.TILES)
            }
        }
        hooks += HookEnv.findClass(TR_TILE_VIEW).hookAll("onDraw") { chain -> around(inTile) { chain.proceed() } }
        hooks += HookEnv.findClass(TR_SEEKBAR).hookAll("onDraw") { chain ->
            inVolume.set(true)
            volumeDrawn.set(false)
            try {
                val result = chain.proceed()
                if (GlassConfig.volumeActive && volumeDrawn.get() != true) {
                    drawVolumeFallback(chain, chain.args.firstOrNull() as? Canvas)
                }
                result
            } finally {
                inVolume.set(false)
                volumeDrawn.set(false)
            }
        }
        hooks += itemBgClass.hookAll("onDraw") { chain ->
            if (mediaClass?.isInstance(chain.thisObject) == true) around(inMedia) { chain.proceed() } else chain.proceed()
        }

        hooks += shadowClass.hookAllAfter("draw") { chain, _ ->
            val key = surfaceKey()
            if (key == null) {
                if (!loggedNoSurface) {
                    loggedNoSurface = true
                    HookEnv.log("TranssionGlassOverlay: shadow draw without a QS/media/volume marker, skipped")
                }
                return@hookAllAfter
            }
            val canvas = chain.args.firstOrNull() as? Canvas ?: return@hookAllAfter
            Guard.run("TranssionGlassOverlay.shadow", Unit) {
                if (key == PrefKeys.VOLUME) volumeDrawn.set(true)
                if (loggedKeys.add(key)) {
                    HookEnv.log("TranssionGlassOverlay: first shadow draw key=$key active=${active(key)}")
                }
                drawShadow(chain.thisObject, canvas, key)
            }
        }
        HookEnv.log(
            "TranssionGlassOverlay: hooks=$hooks shadow=${shadowClass != null} " +
                "iconFrame=${iconFrameClass != null} tileView=${tileViewClass != null} " +
                "seekbar=${seekbarClass != null} media=${mediaClass != null} itemBg=${itemBgClass != null} " +
                "tilesActive=${GlassConfig.tilesActive} volumeActive=${GlassConfig.volumeActive} mediaActive=${GlassConfig.mediaActive}"
        )
        return hooks
    }

    fun refresh() = Unit

    private inline fun around(flag: ThreadLocal<Boolean>, block: () -> Any?): Any? {
        flag.set(true)
        return try {
            block()
        } finally {
            flag.set(false)
        }
    }

    private fun surfaceKey(): String? = when {
        inVolume.get() == true -> PrefKeys.VOLUME
        inMedia.get() == true -> {
            if (!loggedMedia) {
                loggedMedia = true
                HookEnv.log("TranssionGlassOverlay: media draw marker reached")
            }
            PrefKeys.MEDIA
        }
        inTile.get() == true -> PrefKeys.TILES
        else -> null
    }

    private fun active(key: String): Boolean = when (key) {
        PrefKeys.VOLUME -> GlassConfig.volumeActive
        PrefKeys.MEDIA -> GlassConfig.mediaActive
        else -> GlassConfig.tilesActive
    }

    private fun drawShadow(shadow: Any?, canvas: Canvas, key: String) {
        if (!active(key)) return
        val clip = shadow?.field("rectClip") as? RectF
        if (clip != null && clip.width() >= MIN_SIZE && clip.height() >= MIN_SIZE) {
            scratch.set(clip)
        } else {
            val width = shadow?.field("actualWidth") as? Int ?: 0
            val height = shadow?.field("actualHeight") as? Int ?: 0
            if (width < MIN_SIZE || height < MIN_SIZE) return
            scratch.set(0f, 0f, width.toFloat(), height.toFloat())
        }
        val circle = shadow?.field("shouldDrawCircle") as? Boolean ?: false
        val corner = shadow?.field("cornerRadius") as? Float ?: 0f
        val radius = when {
            circle -> minOf(scratch.width(), scratch.height()) / 2f
            corner > 1f -> corner
            else -> minOf(scratch.width(), scratch.height()) / 2f
        }
        drawSurface(canvas, scratch, radius, key)
    }

    private fun drawVolumeFallback(chain: Chain, canvas: Canvas?) {
        if (!active(PrefKeys.VOLUME) || canvas == null) return
        val view = chain.thisObject as? View ?: return
        val width = view.width
        val height = view.height
        if (width < 16 || height < 40) return
        if (!loggedVolume) {
            loggedVolume = true
            HookEnv.log("TranssionGlassOverlay: volume fallback draw ${width}x${height}")
        }
        val track = (view.field("mCurrentTrackWidth") as? Float) ?: width.toFloat()
        val trackWidth = if (track < 12f || track > width) width.toFloat() else track
        val half = trackWidth / 2f
        volumeRect.set(width / 2f - half, 0f, width / 2f + half, height.toFloat())
        drawSurface(canvas, volumeRect, half, PrefKeys.VOLUME)
    }

    private fun drawSurface(canvas: Canvas, rect: RectF, radius: Float, key: String) {
        val width = rect.width()
        val height = rect.height()
        if (width < MIN_SIZE || height < MIN_SIZE) return
        val style = GlassConfig.surface(key).style
        val density = Resources.getSystem().displayMetrics.density
        val r = radius.coerceIn(0f, minOf(width, height) / 2f)
        val save = canvas.save()
        try {
            canvas.translate(rect.left, rect.top)
            path.rewind()
            path.addRoundRect(0f, 0f, width, height, r, r, Path.Direction.CW)
            canvas.clipPath(path)

            body(canvas, style, width, height)
            reflection(canvas, style, width, height)
            refraction(canvas, style, width, height, r, density)
            rim(canvas, style, width, height, r, density)
        } finally {
            paint.shader = null
            paint.style = Paint.Style.FILL
            canvas.restoreToCount(save)
        }
    }

    private fun body(canvas: Canvas, style: LiquidGlassStyle, width: Float, height: Float) {
        val shadow = style.shadow.coerceIn(0f, 1.5f)
        val top = (42f + 34f * shadow).toInt().coerceIn(24, 112)
        val bottom = (18f + 22f * shadow).toInt().coerceIn(12, 72)
        paint.style = Paint.Style.FILL
        paint.shader = LinearGradient(
            0f, 0f, 0f, height,
            intArrayOf(Color.argb(top, 242, 248, 255), Color.argb(bottom, 18, 28, 44)),
            floatArrayOf(0f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawRect(0f, 0f, width, height, paint)
    }

    private fun reflection(canvas: Canvas, style: LiquidGlassStyle, width: Float, height: Float) {
        val factor = style.reflection.coerceIn(0f, 1.5f)
        if (factor <= 0.01f) return
        val alpha = (52f * factor).toInt().coerceIn(0, 92)
        paint.shader = LinearGradient(
            0f, 0f, width, height,
            intArrayOf(Color.argb(alpha, 255, 255, 255), Color.TRANSPARENT),
            floatArrayOf(0f, 0.72f),
            Shader.TileMode.CLAMP
        )
        canvas.drawRect(0f, 0f, width, height, paint)
    }

    private fun refraction(
        canvas: Canvas,
        style: LiquidGlassStyle,
        width: Float,
        height: Float,
        radius: Float,
        density: Float
    ) {
        val factor = style.refraction.coerceIn(0f, 1f)
        if (factor <= 0.01f) return
        val stroke = (1.2f + 1.8f * factor) * density
        val inset = stroke * 0.5f
        if (width <= inset * 3f || height <= inset * 3f) return
        val alpha = (58f * factor).toInt().coerceIn(0, 96)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = stroke
        paint.shader = LinearGradient(
            0f, 0f, width, height,
            intArrayOf(
                Color.argb(alpha, 255, 255, 255),
                Color.argb(alpha / 2, 120, 230, 255),
                Color.argb(alpha, 180, 246, 255)
            ),
            floatArrayOf(0f, 0.5f, 1f),
            Shader.TileMode.CLAMP
        )
        val inner = (radius - inset).coerceAtLeast(0f)
        canvas.drawRoundRect(inset, inset, width - inset, height - inset, inner, inner, paint)
    }

    private fun rim(
        canvas: Canvas,
        style: LiquidGlassStyle,
        width: Float,
        height: Float,
        radius: Float,
        density: Float
    ) {
        val factor = style.rim.coerceIn(0f, 1.5f)
        if (factor <= 0.01f) return
        val stroke = (0.9f + 0.8f * factor) * density
        val half = stroke * 0.5f
        if (width <= stroke * 2f || height <= stroke * 2f) return
        val alpha = (165f * factor).toInt().coerceIn(0, 232)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = stroke
        paint.shader = LinearGradient(
            0f, 0f, width, height,
            intArrayOf(
                Color.argb(alpha, 255, 255, 255),
                Color.argb(alpha / 3, 235, 250, 255),
                Color.argb((alpha * 0.7f).toInt(), 175, 246, 255)
            ),
            floatArrayOf(0f, 0.55f, 1f),
            Shader.TileMode.CLAMP
        )
        val inner = (radius - half).coerceAtLeast(0f)
        canvas.drawRoundRect(half, half, width - half, height - half, inner, inner, paint)
    }
}
