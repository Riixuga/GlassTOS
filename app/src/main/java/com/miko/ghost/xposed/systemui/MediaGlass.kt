package com.miko.ghost.xposed.systemui

import android.content.res.Resources
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.DrawableWrapper
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.SeekBar
import com.miko.ghost.data.source.PrefKeys
import com.miko.ghost.xposed.compose.ComposeModifiers
import com.miko.ghost.xposed.compose.ComposeToolkit
import com.miko.ghost.xposed.glass.ComposeLiquidGlass
import com.miko.ghost.xposed.hook.Guard
import com.miko.ghost.xposed.hook.HookEnv
import com.miko.ghost.xposed.hook.call
import com.miko.ghost.xposed.hook.extra
import com.miko.ghost.xposed.hook.field
import com.miko.ghost.xposed.hook.hookAll
import com.miko.ghost.xposed.hook.hookAllAfter
import com.miko.ghost.xposed.hook.hookAllBefore
import com.miko.ghost.xposed.hook.proceedWithArgs
import com.miko.ghost.xposed.hook.setExtra
import com.miko.ghost.xposed.hook.setField
import java.lang.reflect.Method
import java.util.Collections
import java.util.WeakHashMap
import kotlin.math.roundToInt

object MediaGlass {

    private const val MEDIA_KT = "${SystemUiModule.PACKAGE}.media.remedia.ui.compose.MediaKt"
    private const val MEDIA_PANEL = "${SystemUiModule.PACKAGE}.media.controls.ui.controller.MediaControlPanel"
    private const val TR_BASE_MEDIA_PANEL = "${SystemUiModule.PACKAGE}.media.controls.ui.controller.TrBaseMediaControlPanel"
    private const val TRANSITION_LAYOUT = "${SystemUiModule.PACKAGE}.util.animation.TransitionLayout"
    private const val MODIFIER_SEARCH_DEPTH = 32
    private const val ART_TRANSPARENCY_RATIO = 0.4f
    private const val LOADED_ICON_SUFFIX = "Icon${'$'}Loaded"
    private const val FULL_ALPHA = 1f
    private const val MEDIA_OVERLAY_FIELD = "glassLayerMediaOverlay"
    private const val MEDIA_ART_FIELD = "glassLayerMediaHasArt"
    private const val MEDIA_STOCK_FIELD = "glassLayerMediaStockBackground"
    private const val MEDIA_STOCK_GLASS_FIELD = "glassLayerMediaStockGlass"
    private const val SEEK_BAR_DEPTH = 6
    private const val MEDIA_SEARCH_DEPTH = 16

    private val noBackground = ColorDrawable(Color.TRANSPARENT)

    private val mediaPanels = Collections.newSetFromMap(WeakHashMap<Any, Boolean>())
    private val mediaGlassViews = Collections.newSetFromMap(WeakHashMap<View, Boolean>())
    private val seekBars = Collections.newSetFromMap(WeakHashMap<View, Boolean>())
    private val loggedPanels = Collections.newSetFromMap(WeakHashMap<Any, Boolean>())
    private val mainHandler = Handler(Looper.getMainLooper())

    fun install(): Int {
        var hooks = 0
        hooks += HookEnv.findClass(MEDIA_KT).hookAll("CardBackground") { chain ->
            chain.proceedWithArgs { args -> applyMediaGlass(chain.executable as Method, args) }
        }

        hooks += HookEnv.findClass(MEDIA_PANEL, TR_BASE_MEDIA_PANEL).hookAllAfter("bindPlayer") { chain, _ ->
            val hasArt = chain.args.firstOrNull()?.field("artwork") != null
            mediaPanels.add(chain.thisObject)
            chain.thisObject.setExtra(MEDIA_ART_FIELD, hasArt)
            applyLegacyMediaGlass(chain.thisObject)
            noteMediaPanel(chain.thisObject, hasArt)
        }

        // XOS draws its own liquid glass on the player inside dispatchDraw, and that glass is what still read as a
        // thick black tint under ours. It is taken out while the media glass is on (it can be drawn after our overlay,
        // so a per-frame removal was drawn back over it) and put back when the media page is switched off.
        hooks += HookEnv.findClass(TRANSITION_LAYOUT).hookAllBefore("dispatchDraw") { chain ->
            val view = chain.thisObject as? View ?: return@hookAllBefore
            if (GlassConfig.mediaActive) hideStockMediaGlass(view)
        }

        hooks += HookEnv.findClass(TRANSITION_LAYOUT).hookAllAfter("dispatchDraw") { chain, _ ->
            val view = chain.thisObject as View
            val canvas = chain.args.firstOrNull() as? Canvas ?: return@hookAllAfter
            drawLegacyMediaOverlay(view, canvas)
        }
        HookEnv.log(
            "MediaGlass: hooks=$hooks mediaPanel=${HookEnv.findClass(MEDIA_PANEL) != null} " +
                "trBase=${HookEnv.findClass(TR_BASE_MEDIA_PANEL) != null} transition=${HookEnv.findClass(TRANSITION_LAYOUT) != null}"
        )
        return hooks
    }

    fun refresh() {
        if (!GlassConfig.mediaActive) restoreStockMediaGlass()
        refreshLegacyMedia()
    }

    private fun hideStockMediaGlass(view: View) {
        if (view.extra(MEDIA_STOCK_GLASS_FIELD) != null) return
        val saved = java.util.ArrayList<Pair<String, Any?>>()
        var cls: Class<*>? = view.javaClass
        while (cls != null && cls != Any::class.java) {
            for (f in cls.declaredFields) {
                val lower = f.name.lowercase()
                if (lower.contains("glass") || lower.contains("scrim") || lower.contains("dim")) {
                    try {
                        f.isAccessible = true
                        val value = f.get(view)
                        val isBoolean = f.type == Boolean::class.javaPrimitiveType || f.type == Boolean::class.java
                        if (isBoolean) {
                            saved.add(f.name to value)
                            f.set(view, false)
                        } else if (value != null) {
                            saved.add(f.name to value)
                            f.set(view, null)
                        }
                    } catch (_: Throwable) {
                    }
                }
            }
            cls = cls.superclass
        }
        // The media container paints its stock liquid glass on a child background view (AnchorBackgroundView).
        // Hide it too, otherwise its tint still covers our glass.
        val backgroundView = try {
            view.call("getBackgroundView") as? View
        } catch (_: Throwable) {
            null
        }
        if (backgroundView != null && backgroundView !== view) {
            hideStockMediaGlass(backgroundView)
        }
        if (saved.isEmpty() && (backgroundView == null || backgroundView.extra(MEDIA_STOCK_GLASS_FIELD) == null)) return
        view.setExtra(MEDIA_STOCK_GLASS_FIELD, saved)
        mediaGlassViews.add(view)
        HookEnv.log(
            "MediaGlass: XOS glass/scrim/dim fields hidden on ${view.javaClass.simpleName}: " +
                saved.map { it.first }
        )
    }

    private fun restoreStockMediaGlass() {
        mediaGlassViews.toList().forEach { view ->
            val saved = view.extra(MEDIA_STOCK_GLASS_FIELD)
            if (saved is List<*>) {
                saved.forEach { item ->
                    val pair = item as? Pair<*, *> ?: return@forEach
                    val name = pair.first as? String ?: return@forEach
                    try {
                        view.setField(name, pair.second)
                    } catch (_: Throwable) {
                    }
                }
            }
            view.setExtra(MEDIA_STOCK_GLASS_FIELD, null)
            mediaGlassViews.remove(view)
            view.invalidate()
        }
    }

    // The player card's stock background is black. It is swapped for a transparent stand-in while the glass
    // draws, because keeping it under the glass (even at 30%) is what still read as a black tint. The swap is
    // repeated every frame in drawLegacyMediaOverlay: the artwork loads asynchronously after bindPlayer and sets its
    // scrim background again, which is what brought the black tint back under the glass on the lockscreen.
    private fun applyLegacyMediaGlass(panel: Any) {
        val holder = panel.field("mMediaViewHolder") ?: return
        val player = (holder.field("player") ?: holder.call("getPlayer")) as? View
            ?: return
        val album = (holder.field("albumView") ?: holder.call("getAlbumView")) as? View
        val hasArt = panel.extra(MEDIA_ART_FIELD) == true

        if (!GlassConfig.mediaActive) {
            player.setExtra(MEDIA_OVERLAY_FIELD, null)
            album?.alpha = 1f
            restoreStockMediaBackground(player)
            restoreStockMediaGlass()
            player.invalidate()
            return
        }

        // A tap on the lockscreen seek bar reached it but a drag did not: the swipe gesture above the player
        // intercepted the move. The bar is given the drag back while the glass is on.
        attachSeekBarDrag(player)
        keepStockMediaBackground(player)
        ViewGlassUnderlay.attach(player, PrefKeys.MEDIA, { GlassConfig.mediaActive }, { FULL_ALPHA })
        ViewGlassUnderlay.setSurfaceKeyOf(player) { mediaSurfaceKey(it) }
        album?.alpha = mediaContentAlpha(hasArt)
        player.setExtra(
            MEDIA_OVERLAY_FIELD,
            if (hasArt) mediaCornerRadius(album?.background, player.extra(MEDIA_STOCK_FIELD) as? Drawable) else null
        )
        player.invalidate()
    }

    // The same player views sit in the quick settings and on the lockscreen, and the lockscreen one has its own dim.
    // The lockscreen player is the one under the notification stack / keyguard containers; everything else is the
    // quick settings player.
    internal fun mediaSurfaceKey(view: View?): String {
        // On the lockscreen (shade closed) every media player is the lockscreen player.
        if (DozeTracker.onLockscreen) return PrefKeys.LOCKSCREEN_MEDIA
        var parent: Any? = view?.parent
        var depth = 0
        while (parent is View && depth < MEDIA_SEARCH_DEPTH) {
            val name = parent.javaClass.name
            if (name.contains("NotificationStackScrollLayout") || name.contains("Keyguard")) return PrefKeys.LOCKSCREEN_MEDIA
            parent = parent.parent
            depth++
        }
        return PrefKeys.MEDIA
    }

    private fun keepStockMediaBackground(player: View) {
        val current = player.background
        if (current != null && current !== noBackground && player.extra(MEDIA_STOCK_FIELD) == null) {
            player.setExtra(MEDIA_STOCK_FIELD, current)
        }
        if (current !== noBackground) player.background = noBackground
        player.backgroundTintList = null
        player.backgroundTintMode = null
    }

    private fun restoreStockMediaBackground(player: View) {
        val stock = player.extra(MEDIA_STOCK_FIELD) as? Drawable ?: return
        if (player.background === noBackground) player.background = stock
    }

    // The lockscreen player sits under a horizontal swipe gesture, so a tap still reached the seek bar but a drag
    // was intercepted before the bar could move. Asking the parents to stop intercepting while the finger starts on
    // the bar gives the drag back to the SeekBar; its own touch listener still runs first.
    private fun attachSeekBarDrag(player: View) {
        val seekBar = findSeekBar(player, 0) ?: return
        if (!seekBars.add(seekBar)) return
        val previous = seekBar.extra("mListenerInfo")?.field("mOnTouchListener") as? View.OnTouchListener
        seekBar.setOnTouchListener { view, event ->
            previous?.onTouch(view, event)
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> view.parent?.requestDisallowInterceptTouchEvent(true)
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                    view.parent?.requestDisallowInterceptTouchEvent(false)
            }
            false
        }
        HookEnv.log("MediaGlass: seek bar ${seekBar.javaClass.simpleName} drag enabled")
    }

    private fun findSeekBar(view: View, depth: Int): View? {
        if (depth > SEEK_BAR_DEPTH) return null
        if (view is SeekBar || view.javaClass.name.endsWith("SeekBar")) return view
        val group = view as? ViewGroup ?: return null
        for (index in 0 until group.childCount) {
            findSeekBar(group.getChildAt(index), depth + 1)?.let { return it }
        }
        return null
    }

    // Diagnostics: logged once per player so the hook report shows whether bindPlayer matched at all and which class
    // draws the card, instead of guessing the XOS media panel from the AOSP names alone.
    private fun noteMediaPanel(panel: Any, hasArt: Boolean) {
        if (!loggedPanels.add(panel)) return
        val holder = panel.field("mMediaViewHolder")
        val player = holder?.field("player") ?: holder?.call("getPlayer")
        val album = holder?.field("albumView") ?: holder?.call("getAlbumView")
        HookEnv.log(
            "MediaGlass: panel ${panel.javaClass.name}, hasArt=$hasArt, " +
                "player=${(player as? View)?.javaClass?.name}, background=${(player as? View)?.background?.javaClass?.name}, " +
                "album=${(album as? View)?.javaClass?.name}"
        )
    }

    private fun mediaCornerRadius(vararg backgrounds: Drawable?): Float? {
        backgrounds.forEach { background ->
            background?.shapeCornerRadius()?.let { return it }
        }
        return null
    }

    private fun Drawable.shapeCornerRadius(): Float? {
        var drawable: Drawable? = this
        while (drawable != null) {
            when (drawable) {
                is GradientDrawable -> return drawable.cornerRadii?.firstOrNull() ?: drawable.cornerRadius
                is LayerDrawable -> drawable = if (drawable.numberOfLayers > 0) {
                    drawable.getDrawable(drawable.numberOfLayers - 1)
                } else {
                    null
                }

                is DrawableWrapper -> drawable = drawable.drawable
                else -> drawable = null
            }
        }
        return null
    }

    private fun drawLegacyMediaOverlay(view: View, canvas: Canvas) {
        if (!GlassConfig.mediaActive) {
            restoreStockMediaBackground(view)
            restoreStockMediaGlass()
            return
        }
        // The player draws its own background before its children, so the black card (or the artwork scrim set
        // after bindPlayer) is swapped here on every frame, not only once per bind.
        keepStockMediaBackground(view)
        val radius = view.extra(MEDIA_OVERLAY_FIELD) as? Float ?: return
        // The QS media card is glassed on the card itself (TranssionGlassOverlay). This container pane is larger
        // than the card, so both together read as a second, thick rim over the card and its neighbours.
        if (TranssionGlassOverlay.mediaCardHandled()) return
        Guard.run("MediaGlass.media_overlay", Unit) {
            ComposeLiquidGlass.drawView(
                view,
                canvas,
                0f,
                0f,
                view.width.toFloat(),
                view.height.toFloat(),
                FloatArray(8) { radius },
                GlassConfig.surface(mediaSurfaceKey(view)).blurRadiusPx,
                Color.argb((GlassConfig.mediaTint * 255f).toInt().coerceIn(0, 255), 0, 0, 0),
                GlassConfig.surface(mediaSurfaceKey(view)).style.copy(overlay = true),
                key = 1
            )
        }
    }

    // The media card carries the glass itself. Keep the artwork and controls at full opacity so the old stock
    // tint/scrim does not read through the glass.
    private fun mediaContentAlpha(hasArt: Boolean): Float = FULL_ALPHA

    private fun refreshLegacyMedia() {
        mainHandler.post { mediaPanels.toList().forEach { applyLegacyMediaGlass(it) } }
    }

    private fun applyMediaGlass(method: Method, args: Array<Any?>) {
        if (!GlassConfig.mediaActive) return
        val modifierIndex = method.parameterTypes.indexOfFirst { it.name == ComposeToolkit.MODIFIER_CLASS }
        if (modifierIndex == -1) return

        val hasArt = args.firstOrNull()?.javaClass?.name?.endsWith(LOADED_ICON_SUFFIX) == true
        val modifier = args[modifierIndex] ?: ComposeToolkit.emptyModifier ?: return
        val shape = findShape(modifier) ?: return
        val drawer = ComposeModifiers.contentProxy("MediaGlass.draw") { drawScope -> drawMediaGlass(drawScope, shape, hasArt) } ?: return
        try {
            ComposeModifiers.drawWithContent(modifier, drawer)?.let { args[modifierIndex] = it }
        } catch (_: Throwable) {
        }
    }

    private fun findShape(modifier: Any, depth: Int = 0): Any? {
        if (depth > MODIFIER_SEARCH_DEPTH) return null
        val shapeClass = ComposeToolkit.loadClass(ComposeToolkit.SHAPE_CLASS) ?: return null
        val outer = modifier.field("outer")
        val inner = modifier.field("inner")
        if (outer != null || inner != null) {
            return inner?.let { findShape(it, depth + 1) } ?: outer?.let { findShape(it, depth + 1) }
        }

        var type: Class<*>? = modifier.javaClass
        while (type != null && type != Any::class.java) {
            type.declaredFields.forEach { field ->
                if (!shapeClass.isAssignableFrom(field.type)) return@forEach
                val value = try {
                    field.isAccessible = true
                    field.get(modifier)
                } catch (_: Throwable) {
                    null
                }
                if (value != null) return value
            }
            type = type.superclass
        }
        return null
    }

    private fun drawMediaGlass(drawScope: Any, shape: Any, hasArt: Boolean) {
        if (!GlassConfig.mediaActive) {
            drawScope.call("drawContent")
            return
        }

        val canvas = ComposeToolkit.nativeCanvas(drawScope)
        val packedSize = ComposeToolkit.drawSize(drawScope)
        if (canvas == null || packedSize == null) {
            drawScope.call("drawContent")
            return
        }

        val width = Float.fromBits((packedSize ushr 32).toInt())
        val height = Float.fromBits((packedSize and 0xFFFFFFFFL).toInt())
        val density = Resources.getSystem().displayMetrics.density

        Guard.run("MediaGlass.media_glass", Unit) {
            ComposeLiquidGlass.draw(
                drawScope,
                shape,
                GlassConfig.surface(mediaSurfaceKey(null)).blurRadiusPx,
                Color.argb((GlassConfig.mediaTint * 255f).toInt().coerceIn(0, 255), 0, 0, 0),
                GlassConfig.surface(mediaSurfaceKey(null)).style
            )
        }

        val saveCount = canvas.saveLayerAlpha(
            0f,
            0f,
            width,
            height,
            (255 * mediaContentAlpha(hasArt)).roundToInt().coerceIn(0, 255)
        )
        try {
            drawScope.call("drawContent")
        } finally {
            canvas.restoreToCount(saveCount)
        }

        if (!hasArt) return
        Guard.run("MediaGlass.media_overlay", Unit) {
            ComposeLiquidGlass.draw(
                drawScope,
                shape,
                GlassConfig.surface(mediaSurfaceKey(null)).blurRadiusPx,
                Color.argb((GlassConfig.mediaTint * 255f).toInt().coerceIn(0, 255), 0, 0, 0),
                GlassConfig.surface(mediaSurfaceKey(null)).style.copy(overlay = true),
                key = 1
            )
        }
    }
}
