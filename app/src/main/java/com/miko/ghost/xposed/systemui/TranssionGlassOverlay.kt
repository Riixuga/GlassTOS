package com.miko.ghost.xposed.systemui

import android.content.res.Resources
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.os.SystemClock
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.graphics.Typeface
import android.view.View
import com.miko.ghost.data.source.PrefKeys
import com.miko.ghost.xposed.glass.ComposeLiquidGlass
import com.miko.ghost.xposed.glass.LiquidGlassStyle
import com.miko.ghost.xposed.hook.Guard
import com.miko.ghost.xposed.hook.HookEnv
import com.miko.ghost.xposed.hook.call
import com.miko.ghost.xposed.hook.field
import com.miko.ghost.xposed.hook.hookAll
import com.miko.ghost.xposed.hook.hookAllAfter
import com.miko.ghost.xposed.hook.intercept
import com.miko.ghost.xposed.hook.setField
import com.miko.ghost.xposed.systemui.iostiles.IosFocus
import com.miko.ghost.xposed.systemui.iostiles.IosPress
import com.miko.ghost.xposed.systemui.iostiles.IosTiles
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
    private const val QC_TOGGLE_SEEKBAR = "com.transsion.systemui.widget.QcToggleSeekBar"
    private const val MEDIA_VIEW = "com.android.systemui.controls.media.QuickCenterMediaView"
    private const val QS_ITEM_BG = "com.transsion.systemui.qs.tileimpl.QsItemBgView"
    private const val PLUGIN_QS_ITEM_VIEW = "com.transsion.systemui.qs.tileimpl.PluginQsItemView"
    private const val TR_EXTENSION_VOLUME_VIEW = "com.android.systemui.volume.TrExtensionVolumeView"
    private const val TR_VOLUME_FRAME_LAYOUT_VIEW = "com.android.systemui.volume.TrVolumeFrameLayoutView"
    private const val ANCHOR_BACKGROUND_VIEW = "com.transsion.systemui.common.animator.AnchorBackgroundView"

    private const val STATE_ACTIVE = 2
    private const val MIN_SIZE = 8f
    private const val MEDIA_HANDLED_MS = 120L

    // Resolved in install(); used to tell the two wide tiles (Wi-Fi, mobile data) from the round ones.
    @Volatile
    private var tileViewType: Class<*>? = null

    @Volatile
    private var iconFrameType: Class<*>? = null

    private val inTile = ThreadLocal<Boolean>()
    private val inVolume = ThreadLocal<Boolean>()
    private val inMedia = ThreadLocal<Boolean>()
    private val volumeDrawn = ThreadLocal<Boolean>()
    // The view whose onDraw is running. ComposeLiquidGlass needs it to find the screen position of the surface and
    // to reach the backdrop capture, which is what turns the flat body below into real blur and refraction.
    private val liveView = ThreadLocal<View?>()

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private val subPaint = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()
    private val scratch = RectF()
    private val volumeRect = RectF()

    private val loggedKeys = HashSet<String>()
    private val liveLogged = HashSet<String>()
    private val loggedShadowCallers = HashSet<String>()
    private val autoHooked = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val mediaCardLogged = java.util.concurrent.atomic.AtomicBoolean(false)
    private var loggedActiveTile = false
    private var loggedVolume = false
    private var loggedNoSurface = false

    fun install(): Int {
        var hooks = 0
        val shadowClass = HookEnv.findClass(SHADOW)
        val iconFrameClass = HookEnv.findClass(TR_ICON_FRAME)
        val tileViewClass = HookEnv.findClass(TR_TILE_VIEW)
        iconFrameType = iconFrameClass
        tileViewType = tileViewClass
        val seekbarClass = HookEnv.findClass(TR_SEEKBAR)
        val mediaClass = HookEnv.findClass(MEDIA_VIEW)
        val itemBgClass = HookEnv.findClass(QS_ITEM_BG)
        hooks += iconFrameClass.hookAll("onDraw") { chain ->
            val view = chain.thisObject as? View
            // A resized tile draws its own small plain icon circle as the frame background, no stock frame glass.
            if (view != null && resizedRadius(view) > 0f) {
                null
            } else {
                around(inTile, view) { chain.proceed() }
            }
        }
        hooks += HookEnv.findClass(TR_ICON_FRAME).hookAllAfter("onDraw") { chain, _ ->
            val view = chain.thisObject as? View ?: return@hookAllAfter
            val canvas = chain.args.firstOrNull() as? Canvas ?: return@hookAllAfter
            // A tile the iOS layout made bigger is drawn by its own tile view (see resized_tile below).
            if (resizedRadius(view) > 0f) return@hookAllAfter
            if (bigTile(view)) {
                // The round button inside the wide Wi-Fi / mobile data tiles is a glass button of the Footer buttons
                // page, in both states; the tint of the active one comes from there too.
                if (!GlassConfig.footerActive) return@hookAllAfter
                Guard.run("TranssionGlassOverlay.icon_button", Unit) {
                    iconRect(view, scratch)
                    withView(view) { drawSurface(canvas, scratch, minOf(scratch.width(), scratch.height()) / 2f, PrefKeys.FOOTER) }
                }
                return@hookAllAfter
            }
            if (!GlassConfig.tilesActive) return@hookAllAfter
            if ((view.field("mState") as? Int) != STATE_ACTIVE) return@hookAllAfter
            // A tile the iOS layout made bigger gets one glass body over its whole size (see resized_tile below).
            if (resizedRadius(view) > 0f) return@hookAllAfter
            Guard.run("TranssionGlassOverlay.active_tile", Unit) {
                if (!loggedActiveTile) {
                    loggedActiveTile = true
                    HookEnv.log("TranssionGlassOverlay: active tile draw ${view.width}x${view.height}")
                }
                scratch.set(0f, 0f, view.width.toFloat(), view.height.toFloat())
                withView(view) { drawSurface(canvas, scratch, minOf(view.width, view.height) / 2f, PrefKeys.TILES) }
            }
        }
        hooks += HookEnv.findClass(TR_TILE_VIEW).hookAll("onDraw") { chain ->
            val view = chain.thisObject as? View
            val radius = if (view != null) resizedRadius(view) else 0f
            if (view != null && radius > 0f) {
                // A tile that takes more than one cell is drawn as one glass body of its full size, then its icon
                // circle and its two text lines, before its own icon child. No stock white body is ever drawn.
                val canvas = chain.args.firstOrNull() as? Canvas
                if (canvas != null && view.width >= MIN_SIZE && view.height >= MIN_SIZE) {
                    if (GlassConfig.tilesActive) {
                        Guard.run("TranssionGlassOverlay.resized_tile", Unit) {
                            scratch.set(0f, 0f, view.width.toFloat(), view.height.toFloat())
                            withView(view) { drawSurface(canvas, scratch, radius, PrefKeys.TILES) }
                        }
                    }
                    Guard.run("TranssionGlassOverlay.resized_content", Unit) { drawResizedContent(canvas, view) }
                    // The whole shape lights up softly while it is held (it grows and follows the finger itself). It fades
                    // with the panel so it never shows on a tile that has not opened yet.
                    Guard.run("TranssionGlassOverlay.resized_glow", Unit) {
                        if (IosTiles.panelFraction() > 0.001f) {
                            scratch.set(0f, 0f, view.width.toFloat(), view.height.toFloat())
                            val strength = IosPress.glowOf(view) * IosTiles.panelFraction()
                            if (strength > 0.01f) IosPress.drawGlow(canvas, scratch, radius, strength, IosPress.touchXOf(view, scratch.centerX()), IosPress.touchYOf(view, scratch.centerY()))
                        }
                    }
                }
                null
            } else {
                around(inTile, view) { chain.proceed() }
            }
        }
        hooks += HookEnv.findClass(TR_SEEKBAR).hookAll("onDraw") { chain ->
            inVolume.set(true)
            volumeDrawn.set(false)
            val view = chain.thisObject as? View
            liveView.set(view)
            view?.let { ComposeLiquidGlass.keepAlive(it, true) }
            try {
                val result = chain.proceed()
                if (GlassConfig.volumeActive && volumeDrawn.get() != true) {
                    drawVolumeFallback(chain, chain.args.firstOrNull() as? Canvas)
                }
                result
            } finally {
                inVolume.set(false)
                volumeDrawn.set(false)
                liveView.set(null)
            }
        }
        hooks += itemBgClass.hookAll("onDraw") { chain ->
            val view = chain.thisObject as? View
            if (mediaClass?.isInstance(chain.thisObject) != true || view == null) {
                chain.proceed()
            } else {
                drawMediaCard(chain, view)
            }
        }

        // Plugin tiles (joy connect, Hr & Sp02 and other IoT/custom tiles) paint their LiquidGlassShadow directly.
        // Mark the frame as a tile so the shadow hook below draws the glass over it.
        hooks += HookEnv.findClass(PLUGIN_QS_ITEM_VIEW).hookAll("onDraw") { chain ->
            around(inTile, chain.thisObject as? View) { chain.proceed() }
        }
        // Expanded resident dialogs (wifi, bluetooth, mobile data, media output) paint their liquid glass on an
        // AnchorBackgroundView. Mark it as a tile so the shadow hook below draws the glass over it.
        hooks += HookEnv.findClass(ANCHOR_BACKGROUND_VIEW).hookAll("onDraw") { chain ->
            around(inTile, chain.thisObject as? View) { chain.proceed() }
        }
        // Brightness tile slider uses its own seek bar with a LiquidGlassShadow.
        hooks += HookEnv.findClass(QC_TOGGLE_SEEKBAR).hookAll("onDraw") { chain ->
            around(inTile, chain.thisObject as? View) { chain.proceed() }
        }
        // Volume panel containers that paint a LiquidGlassShadow.
        hooks += HookEnv.findClass(TR_EXTENSION_VOLUME_VIEW).hookAll("onDraw") { chain ->
            inVolume.set(true)
            volumeDrawn.set(false)
            val view = chain.thisObject as? View
            liveView.set(view)
            view?.let { ComposeLiquidGlass.keepAlive(it, true) }
            try {
                chain.proceed()
            } finally {
                inVolume.set(false)
                volumeDrawn.set(false)
                liveView.set(null)
            }
        }
        hooks += HookEnv.findClass(TR_VOLUME_FRAME_LAYOUT_VIEW).hookAll("onDraw") { chain ->
            inVolume.set(true)
            volumeDrawn.set(false)
            val view = chain.thisObject as? View
            liveView.set(view)
            view?.let { ComposeLiquidGlass.keepAlive(it, true) }
            try {
                chain.proceed()
            } finally {
                inVolume.set(false)
                volumeDrawn.set(false)
                liveView.set(null)
            }
        }

                hooks += shadowClass.hookAllAfter("draw") { chain, _ ->
            val shadowObj = chain.thisObject
            val hadLive = liveView.get() != null
            val foundView = if (!hadLive) findViewInShadow(shadowObj) else liveView.get()
            val callerFrame = Thread.currentThread().stackTrace.firstOrNull { frame ->
                frame.className.contains("systemui") && !frame.className.contains("LiquidGlassShadow")
            }
            val callerFull = callerFrame?.className
            val callerSimple = callerFull?.substringAfterLast('.')
            val foundName = foundView?.javaClass?.name.orEmpty()
            if (excluded(foundName) || excluded(callerFull.orEmpty())) return@hookAllAfter
            var key = surfaceKey(foundView)
            if (key == null && callerFull != null) {
                val lowerCaller = callerFull.lowercase()
                val lowerView = foundView?.javaClass?.name?.lowercase().orEmpty()
                val isRelevant = relevant(lowerCaller) || relevant(lowerView)
                if (isRelevant) {
                    if (callerSimple != null && loggedShadowCallers.add(callerSimple)) {
                        HookEnv.log("TranssionGlassOverlay: shadow draw without a QS/media/volume marker from $callerSimple, skipped")
                    }
                    autoHook(callerFull, callerFrame?.methodName ?: "onDraw")
                    key = when {
                        lowerCaller.contains("volume") || lowerCaller.contains("seek") || lowerView.contains("volume") || lowerView.contains("seek") -> PrefKeys.VOLUME
                        else -> PrefKeys.TILES
                    }
                }
            }
            if (key == null && foundView != null) {
                val lowerView = foundView.javaClass.name.lowercase()
                if (relevant(lowerView)) {
                    key = if (lowerView.contains("volume") || lowerView.contains("seek")) PrefKeys.VOLUME else PrefKeys.TILES
                }
            }
            if (key == null) {
                if (!loggedNoSurface) {
                    loggedNoSurface = true
                    HookEnv.log("TranssionGlassOverlay: shadow draw without a QS/media/volume marker, skipped")
                }
                return@hookAllAfter
            }
            val canvas = chain.args.firstOrNull() as? Canvas ?: return@hookAllAfter
            val marked = liveView.get() ?: foundView
            if (marked != null && resizedRadius(marked) > 0f &&
                (tileViewType?.isInstance(marked) == true || iconFrameType?.isInstance(marked) == true)
            ) return@hookAllAfter
            if (bigTileIconFrame(liveView.get() ?: foundView)) return@hookAllAfter
            if (!hadLive && foundView != null) liveView.set(foundView)
            foundView?.let { ComposeLiquidGlass.keepAlive(it, true) }
            liveView.get()?.let { ComposeLiquidGlass.keepAlive(it, true) }
            Guard.run("TranssionGlassOverlay.shadow", Unit) {
                if (key == PrefKeys.VOLUME) volumeDrawn.set(true)
                if (loggedKeys.add(key)) {
                    HookEnv.log(
                        "TranssionGlassOverlay: first shadow draw key=$key active=${active(key)}"
                    )
                }
                drawShadow(shadowObj, canvas, key)
            }
            if (!hadLive && foundView != null) liveView.set(null)
        }
        val pluginItemBgClass = HookEnv.findClass(PLUGIN_QS_ITEM_VIEW)
        val qcToggleClass = HookEnv.findClass(QC_TOGGLE_SEEKBAR)
        val extVolumeClass = HookEnv.findClass(TR_EXTENSION_VOLUME_VIEW)
        val volumeFrameClass = HookEnv.findClass(TR_VOLUME_FRAME_LAYOUT_VIEW)
        HookEnv.log(
            "TranssionGlassOverlay: hooks=$hooks shadow=${shadowClass != null} " +
                "iconFrame=${iconFrameClass != null} tileView=${tileViewClass != null} " +
                "seekbar=${seekbarClass != null} qcToggle=${qcToggleClass != null} " +
                "pluginItem=${pluginItemBgClass != null} extVolume=${extVolumeClass != null} " +
                "volumeFrame=${volumeFrameClass != null} media=${mediaClass != null} itemBg=${itemBgClass != null} " +
                "anchorBg=${HookEnv.findClass(ANCHOR_BACKGROUND_VIEW) != null} " +
                "tilesActive=${GlassConfig.tilesActive} volumeActive=${GlassConfig.volumeActive} mediaActive=${GlassConfig.mediaActive}"
        )
        return hooks
    }

    fun refresh() = Unit

    // MediaGlass also paints a glass pane over the whole media container. While the card itself is glassed here,
    // that pane only added a second, oversized rim over the card and its neighbours.
    fun mediaCardHandled(): Boolean = SystemClock.uptimeMillis() - mediaCardAt < MEDIA_HANDLED_MS

    private var mediaCardAt = 0L

    private inline fun around(flag: ThreadLocal<Boolean>, view: View?, block: () -> Any?): Any? {
        val previous = liveView.get()
        flag.set(true)
        liveView.set(view)
        view?.let { ComposeLiquidGlass.keepAlive(it, true) }
        return try {
            block()
        } finally {
            flag.set(false)
            liveView.set(previous)
        }
    }

    /**
     * The tile glass for views of the iOS tiles that are not stock tiles (the connectivity folder and its dialog):
     * the same surface, tint and live backdrop as the tiles. [captureBounds] is the view-local area the backdrop
     * capture must cover, [alpha] fades the whole surface. False when the tile glass is off.
     */
    fun drawTiles(view: View, canvas: Canvas, rect: RectF, radius: Float, captureBounds: Rect?, alpha: Float): Boolean {
        if (!GlassConfig.tilesActive) return false
        if (rect.width() < MIN_SIZE || rect.height() < MIN_SIZE) return false
        if (alpha <= 0.01f) return true
        val layer = if (alpha < 0.999f) canvas.saveLayerAlpha(rect, (alpha * 255f).toInt().coerceIn(0, 255)) else -1
        try {
            withView(view) { drawSurface(canvas, rect, radius, PrefKeys.TILES, captureBounds) }
        } finally {
            if (layer >= 0) canvas.restoreToCount(layer)
        }
        return true
    }

    /** Corner radius the iOS layout gave to this tile or to the tile it sits in, 0 when it kept its stock size. */
    private fun resizedRadius(view: View?): Float {
        var current: View? = view
        var depth = 0
        while (current != null && depth < 5) {
            val radius = IosTiles.cornerRadius(current)
            if (radius > 0f) return radius
            if (IosTiles.isResized(current)) return 1f
            current = current.parent as? View
            depth++
        }
        return 0f
    }

    /**
     * The small flat icon circle and the title (and second line, when the tile has one) of a tile that takes more than
     * one cell. The circle turns blue when the tile is on, except for the ringer tile, which is always on. The title
     * takes up to two lines and is made smaller until it fits, so it is never cut off. The Focus tile gets a pair of
     * small chevrons after its title.
     */
    private fun drawResizedContent(canvas: Canvas, view: View) {
        val look = IosTiles.lookOf(view) ?: return
        val on = (view.field("mState") as? Int) == STATE_ACTIVE
        paint.shader = null
        paint.style = Paint.Style.FILL
        // The round icon button is white when the tile is on, like the stock 1x1 round tiles (blue was only our own).
        paint.color = if (on && !IosTiles.neutralCircle(view)) 0xFFFFFFFF.toInt() else 0x4DFFFFFF
        canvas.drawCircle(look.cx, look.cy, look.radius, paint)
        val lines = IosTiles.resizedLines(view)
        val text = lines.first
        val second = lines.second
        if (text.isEmpty() || look.textWidth <= 1f) return

        val width = look.textWidth.toInt().coerceAtLeast(1)
        val layout = fitTitle(text, width, look.titleSize, look.titleLines, look.centerText)
        subPaint.textSize = look.subSize
        subPaint.color = Color.argb((0xB3 * GlassConfig.fontAlpha()).toInt(), 255, 255, 255)
        subPaint.typeface = Typeface.DEFAULT
        subPaint.textAlign = if (look.centerText) Paint.Align.CENTER else Paint.Align.LEFT
        val gap = if (second.isEmpty()) 0f else look.titleSize * 0.1f
        val subHeight = if (second.isEmpty()) 0f else subPaint.fontSpacing
        val total = layout.height + gap + subHeight
        val top = if (look.anchorBottom) view.height - look.bottomMargin - total else (view.height - total) / 2f
        val saved = canvas.save()
        canvas.translate(look.textLeft, top)
        layout.draw(canvas)
        canvas.restoreToCount(saved)
        if (second.isNotEmpty()) {
            val fitted = TextUtils.ellipsize(second, subPaint, look.textWidth, TextUtils.TruncateAt.END).toString()
            val x = if (look.centerText) look.textLeft + look.textWidth / 2f else look.textLeft
            canvas.drawText(fitted, x, top + layout.height + gap - subPaint.ascent(), subPaint)
        } else if (IosFocus.isFocusTile(view) && layout.lineCount == 1) {
            drawChevrons(canvas, look.textLeft + layout.getLineWidth(0) + look.titleSize * 0.35f, top + layout.height / 2f, look.titleSize * 0.3f, look.textLeft + look.textWidth)
        }
    }

    private fun fitTitle(text: String, width: Int, size: Float, maxLines: Int, center: Boolean): StaticLayout {
        var current = size
        var layout = buildTitle(text, width, current, maxLines, center)
        var tries = 0
        while (tries < 6 && layout.lineCount > 0 && layout.getEllipsisCount(layout.lineCount - 1) > 0) {
            current *= 0.9f
            layout = buildTitle(text, width, current, maxLines, center)
            tries++
        }
        return layout
    }

    private fun buildTitle(text: String, width: Int, size: Float, maxLines: Int, center: Boolean): StaticLayout {
        titlePaint.color = Color.argb((255f * GlassConfig.fontAlpha()).toInt(), 255, 255, 255)
        titlePaint.textSize = size
        titlePaint.typeface = Typeface.DEFAULT_BOLD
        return StaticLayout.Builder.obtain(text, 0, text.length, titlePaint, width)
            .setAlignment(if (center) Layout.Alignment.ALIGN_CENTER else Layout.Alignment.ALIGN_NORMAL)
            .setMaxLines(maxLines)
            .setEllipsize(TextUtils.TruncateAt.END)
            .setIncludePad(false)
            .build()
    }

    /** Two small chevrons, one pointing up above one pointing down, like the Focus picker of iOS. */
    private fun drawChevrons(canvas: Canvas, x: Float, centerY: Float, size: Float, limit: Float) {
        if (x + size * 2f > limit) return
        paint.shader = null
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = maxOf(2f, size * 0.32f)
        paint.strokeCap = Paint.Cap.ROUND
        paint.strokeJoin = Paint.Join.ROUND
        paint.color = 0xB3FFFFFF.toInt()
        val half = size
        val rise = size * 0.55f
        val gap = size * 0.3f
        path.reset()
        path.moveTo(x, centerY - gap)
        path.lineTo(x + half, centerY - gap - rise)
        path.lineTo(x + 2f * half, centerY - gap)
        path.moveTo(x, centerY + gap)
        path.lineTo(x + half, centerY + gap + rise)
        path.lineTo(x + 2f * half, centerY + gap)
        canvas.drawPath(path, paint)
        paint.style = Paint.Style.FILL
        paint.strokeWidth = 0f
    }

    private inline fun withView(view: View, block: () -> Unit) {
        val previous = liveView.get()
        liveView.set(view)
        try {
            block()
        } finally {
            liveView.set(previous)
        }
    }

    // The QS media card is now treated as a quick tile (see drawMediaCard), so any media marker maps to tiles.
    private fun surfaceKey(view: View? = null): String? = when {
        inVolume.get() == true -> PrefKeys.VOLUME
        inMedia.get() == true -> PrefKeys.TILES
        inTile.get() == true -> PrefKeys.TILES
        else -> {
            val name = view?.javaClass?.name?.lowercase().orEmpty()
            if (name.isEmpty() || excluded(name) || !relevant(name)) null
            else if (name.contains("volume") || name.contains("seek")) PrefKeys.VOLUME
            else PrefKeys.TILES
        }
    }

    /** The split QS status bar capsule and other fake status bar views: never glass, they show while pulling the panel. */
    private fun excluded(name: String): Boolean {
        val lower = name.lowercase()
        return lower.contains("spliteqsstatusbar") || lower.contains("splitqsstatusbar") ||
            lower.contains("fakestatusbar") || lower.contains("fakeview") || lower.contains("capsule")
    }

    private fun relevant(name: String): Boolean {
        if (excluded(name)) return false
        val lower = name.lowercase()
        return lower.contains("tile") || lower.contains("qs") || lower.contains("qc") ||
            lower.contains("volume") || lower.contains("media") || lower.contains("seek") ||
            lower.contains("control") || lower.contains("detail") || lower.contains("card") ||
            lower.contains("item") || lower.contains("panel") || lower.contains("anchor") ||
            lower.contains("background")
    }

    private fun inferKey(caller: String): String? {
        val lower = caller.lowercase()
        return when {
            lower.contains("volume") || lower.contains("seek") -> PrefKeys.VOLUME
            lower.contains("media") -> PrefKeys.TILES
            else -> PrefKeys.TILES
        }
    }

    private fun findViewInShadow(shadow: Any?): View? {
        if (shadow == null) return null
        var cls: Class<*>? = shadow.javaClass
        while (cls != null && cls != Any::class.java) {
            for (field in cls.declaredFields) {
                try {
                    field.isAccessible = true
                    val value = field.get(shadow)
                    if (value is View) return value
                } catch (_: Throwable) {
                }
            }
            cls = cls.superclass
        }
        return null
    }

    private fun autoHook(className: String, methodName: String = "onDraw") {
        val key = "$className#$methodName"
        if (!autoHooked.add(key)) return
        val cls = HookEnv.findClass(className) ?: return
        val method = try {
            cls.declaredMethods.firstOrNull { m ->
                m.name == methodName && m.parameterTypes.any { it == Canvas::class.java }
            } ?: cls.declaredMethods.firstOrNull { m ->
                m.name == "onDraw" && m.parameterTypes.any { it == Canvas::class.java }
            }
        } catch (_: Throwable) {
            null
        } ?: return
        method.isAccessible = true
        val lower = className.lowercase()
        val isVolume = lower.contains("volume") || lower.contains("seek")
        val isMedia = lower.contains("media")
        method.intercept { chain ->
            val view = chain.thisObject as? View
            val prevTile = inTile.get()
            val prevVolume = inVolume.get()
            val prevMedia = inMedia.get()
            val prevLive = liveView.get()
            if (isVolume) {
                inVolume.set(true)
                volumeDrawn.set(false)
                liveView.set(view)
            } else if (isMedia) {
                inMedia.set(true)
                liveView.set(view)
            } else {
                inTile.set(true)
                liveView.set(view)
            }
            view?.let { ComposeLiquidGlass.keepAlive(it, true) }
            try {
                chain.proceed()
            } finally {
                if (prevTile == null) inTile.remove() else inTile.set(prevTile)
                if (prevVolume == null) inVolume.remove() else inVolume.set(prevVolume)
                if (prevMedia == null) inMedia.remove() else inMedia.set(prevMedia)
                if (prevLive == null) liveView.remove() else liveView.set(prevLive)
            }
        }
        HookEnv.log("TranssionGlassOverlay: auto-hooked $className#$methodName (volume=$isVolume media=$isMedia)")
    }

    // The card's own glass is drawn here instead of through the shadow, so the stock shadow is skipped and the
    // glass covers exactly the card. The children (artwork, title, buttons) still draw on top of it.
    private fun drawMediaCard(chain: Chain, view: View): Any? {
        val canvas = chain.args.firstOrNull() as? Canvas ?: return chain.proceed()
        if (!GlassConfig.tilesActive) {
            view.setField("mShouldDrawLiquidFrame", true)
            return chain.proceed()
        }
        view.setField("mShouldDrawLiquidFrame", false)
        val result = chain.proceed()
        Guard.run("TranssionGlassOverlay.media_card", Unit) {
            val width = view.width
            val height = view.height
            if (width < MIN_SIZE || height < MIN_SIZE) return@run
            mediaCardAt = SystemClock.uptimeMillis()
            val corner = view.field("mLiquidGlassShadow")?.field("cornerRadius") as? Float ?: 0f
            val density = Resources.getSystem().displayMetrics.density
            val radius = if (corner > 1f) corner else 28f * density
            IosTiles.noteMediaRadius(radius)
            if (mediaCardLogged.compareAndSet(false, true)) {
                HookEnv.log(
                    "TranssionGlassOverlay: media card draw ${width}x${height} " +
                        "radius=${radius.toInt()} stockShadow=off"
                )
            }
            withView(view) {
                ComposeLiquidGlass.keepAlive(view, true)
                scratch.set(0f, 0f, width.toFloat(), height.toFloat())
                // Only the real backdrop glass is drawn here. The flat fallback (body/rim) read as the thick fake
                // rim on the media card, so it is skipped; the card stays plain until the first capture frame.
                drawLive(canvas, scratch, radius, PrefKeys.TILES)
                drawMediaCastButton(canvas, view)
            }
        }
        return result
    }

    // The output switcher button in the corner of the media card (mPhoneIcon) is a glass button of the Footer
    // buttons page. It is drawn on the card, under the child that carries the icon.
    private fun drawMediaCastButton(canvas: Canvas, card: View) {
        if (!GlassConfig.footerActive || card !is android.view.ViewGroup) return
        val icon = card.call("getPhoneIcon") as? View ?: return
        if (icon.visibility != View.VISIBLE || icon.width < MIN_SIZE || icon.height < MIN_SIZE) return
        val bounds = android.graphics.Rect(0, 0, icon.width, icon.height)
        card.offsetDescendantRectToMyCoords(icon, bounds)
        scratch.set(bounds)
        drawSurface(canvas, scratch, minOf(scratch.width(), scratch.height()) / 2f, PrefKeys.FOOTER)
    }

    private fun bigTile(view: View?): Boolean {
        var current: View? = view
        var depth = 0
        while (current != null && depth < 4) {
            if (tileViewType?.isInstance(current) == true) return current.call("isBigTile") == true
            current = current.parent as? View
            depth++
        }
        return false
    }

    private fun bigTileIconFrame(view: View?): Boolean =
        view != null && iconFrameType?.isInstance(view) == true && bigTile(view)

    private fun iconRect(frame: View, out: RectF) {
        val rect = frame.field("mRectF") as? RectF
        if (rect != null && rect.width() >= MIN_SIZE && rect.height() >= MIN_SIZE) {
            out.set(rect)
        } else {
            out.set(0f, 0f, frame.width.toFloat(), frame.height.toFloat())
        }
    }

    private fun active(key: String): Boolean = when (key) {
        PrefKeys.VOLUME -> GlassConfig.volumeActive
        PrefKeys.MEDIA -> GlassConfig.mediaActive
        PrefKeys.FOOTER -> GlassConfig.footerActive
        else -> GlassConfig.tilesActive
    }

    private fun tintFor(key: String, view: View?): Int {
        val active = (view?.field("mState") as? Int) == STATE_ACTIVE
        val fraction = when (key) {
            PrefKeys.VOLUME -> GlassConfig.volumeTint
            PrefKeys.MEDIA -> GlassConfig.mediaTint
            PrefKeys.FOOTER -> if (active) GlassConfig.activeFooterTint else GlassConfig.footerTint
            else -> when {
                // The wide Wi-Fi / mobile data tiles carry no tint at all; only the round button inside them does
                // (Footer buttons page).
                bigTile(view) -> 0f
                // Resized tiles never take the white active tint: they stay dark glass in both states.
                resizedRadius(view) > 0f || IosTiles.isResized(view) -> GlassConfig.tileTint
                active -> GlassConfig.activeTileTint
                else -> GlassConfig.tileTint
            }
        }
        // White, active or not. The Quick tiles dim is not mixed in here: it is a black layer under the tint, added
        // once by the shader through the surface style, so it cannot stack with this tint.
        val alpha = (fraction * 255f).toInt().coerceIn(0, 255)
        return Color.argb(alpha, 255, 255, 255)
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

    private fun drawSurface(canvas: Canvas, rect: RectF, radius: Float, key: String, captureBounds: Rect? = null) {
        liveView.get()?.let { ComposeLiquidGlass.keepAlive(it, true) }
        val width = rect.width()
        val height = rect.height()
        if (width < MIN_SIZE || height < MIN_SIZE) return
        // Real glass first: ComposeLiquidGlass samples the live backdrop, so the surface gets blur and refraction
        // instead of only the flat body and the rim drawn below. It returns false until the first capture frame
        // exists (and whenever the capture is unavailable), and then the flat body is the fallback.
        if (drawLive(canvas, rect, radius, key, captureBounds)) return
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
            if (style.dim > 0f) {
                paint.shader = null
                paint.style = Paint.Style.FILL
                paint.color = Color.argb((style.dim * 255f).toInt().coerceIn(0, 255), 0, 0, 0)
                canvas.drawRect(0f, 0f, width, height, paint)
            }
            reflection(canvas, style, width, height)
            refraction(canvas, style, width, height, r, density)
            rim(canvas, style, width, height, r, density)
        } finally {
            paint.shader = null
            paint.style = Paint.Style.FILL
            canvas.restoreToCount(save)
        }
    }

    private fun drawLive(canvas: Canvas, rect: RectF, radius: Float, key: String, captureBounds: Rect? = null): Boolean {
        val view = liveView.get() ?: return false
        if (!view.isAttachedToWindow || view.width <= 0 || view.height <= 0) return false
        ComposeLiquidGlass.keepAlive(view, true)
        val surface = GlassConfig.surface(key)
        val half = minOf(rect.width(), rect.height()) / 2f
        val r = radius.coerceIn(0f, half)
        val tint = tintFor(key, view)
        val drawn = Guard.run("TranssionGlassOverlay.live", false) {
            ComposeLiquidGlass.drawView(
                view,
                canvas,
                rect.left,
                rect.top,
                rect.width(),
                rect.height(),
                FloatArray(8) { r },
                surface.blurRadiusPx,
                tint,
                surface.style,
                captureBounds = captureBounds
            )
        }
        if (liveLogged.add(key)) {
            HookEnv.log(
                "TranssionGlassOverlay: live glass key=$key drawn=$drawn " +
                    "rect=${rect.left.toInt()},${rect.top.toInt()} ${rect.width().toInt()}x${rect.height().toInt()} " +
                    "radius=${r.toInt()}"
            )
        }
        return drawn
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
