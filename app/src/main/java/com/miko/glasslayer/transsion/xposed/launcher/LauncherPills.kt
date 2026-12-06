package com.miko.glasslayer.transsion.xposed.launcher

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.view.View
import com.miko.glasslayer.transsion.xposed.glass.ComposeLiquidGlass
import com.miko.glasslayer.transsion.xposed.glass.GlassStill
import com.miko.glasslayer.transsion.xposed.glass.LiquidGlassStyle
import com.miko.glasslayer.transsion.xposed.hook.Guard
import com.miko.glasslayer.transsion.xposed.systemui.GlassConfig
import java.lang.ref.WeakReference
import java.util.WeakHashMap
import kotlin.math.min
import kotlin.math.roundToInt

// Glass pills and cards in the same shape language as the dock and the folder tiles (LauncherShapes):
//
//   body : liquid glass (ComposeLiquidGlass.drawView) clipped to the shape, with the dark translucent fallback
//          while there is no live backdrop frame. Installed as the view's BACKGROUND, so it sits under the content.
//   edge : GlassSheet (soft shadow, bevel, sheen, glint, far-side depth). Installed as the view's FOREGROUND, so
//          it sits over the content.
//
// Both are plain drawables, so no draw method has to be hooked and the obfuscated launcher classes do not matter.
// The stock background / foreground of the view (the launcher's own fill, or the App Library mod's fake glow) is
// kept and handed back whenever the module or live glass is switched off.
internal object GlassPills {

    private val pills = WeakHashMap<View, GlassPill>()
    private val main = Handler(Looper.getMainLooper())

    // capsule  : radius = half the short side (search pills).
    // stockRadius : radius to use when it is not a capsule and the stock background does not report one (dp).
    // thin     : edge pass without the bevel ring, like the folder tiles.
    fun attach(
        view: View,
        surfaceKey: String,
        tint: () -> Float,
        capsule: Boolean,
        thin: Boolean = false,
        radiusPx: Float? = null,
        fallbackDp: Float = 26f
    ): Boolean {
        val existing = pills[view]
        if (existing != null && view.background === existing.body && view.foreground === existing.edge) {
            existing.radiusPx = radiusPx ?: existing.radiusPx
            return true
        }
        val pill = existing ?: GlassPill(view, surfaceKey, tint, capsule, thin, fallbackDp)
        // Whatever the launcher put there since the last attach becomes the new stock look.
        view.background?.takeUnless { it === pill.body }?.let { pill.stockBackground = it }
        view.foreground?.takeUnless { it === pill.edge }?.let { pill.stockForeground = it }
        pill.radiusPx = radiusPx
        pills[view] = pill
        view.background = pill.body
        view.foreground = pill.edge
        view.invalidate()
        return true
    }

    fun isAttached(view: View): Boolean = pills.containsKey(view)

    fun refresh() {
        main.post { pills.keys.toList().forEach { it.invalidate() } }
    }
}

internal class GlassPill(
    view: View,
    val surfaceKey: String,
    val tint: () -> Float,
    val capsule: Boolean,
    val thin: Boolean,
    val fallbackDp: Float
) {
    val viewRef = WeakReference(view)
    val sheet = GlassSheet()
    val body = PillBody(this)
    val edge = PillEdge(this)

    var stockBackground: Drawable? = null
    var stockForeground: Drawable? = null
    var radiusPx: Float? = null

    private val rect = RectF()

    // Full size of the view in its own coordinates. Foreground drawables can be given bounds inside the padding,
    // so the view size is used instead of the drawable bounds.
    fun shape(view: View): RectF {
        rect.set(0f, 0f, view.width.toFloat(), view.height.toFloat())
        return rect
    }

    fun radius(view: View, rect: RectF): Float {
        val half = min(rect.width(), rect.height()) * 0.5f
        if (capsule) return half
        val given = radiusPx?.takeIf { it > 0f }
        val stock = (stockBackground as? GradientDrawable)?.let { drawable ->
            val radii = drawable.cornerRadii
            if (radii != null && radii.isNotEmpty()) radii.max() else drawable.cornerRadius
        }?.takeIf { it > 0f }
        val value = given ?: stock ?: (fallbackDp * view.resources.displayMetrics.density)
        return value.coerceIn(0f, half)
    }

    // Small tiles scale the rim band down (same rule as the folder tiles) so a 44dp pill does not get a border as
    // thick as a full size panel.
    fun style(view: View, rect: RectF): LiquidGlassStyle {
        val surface = GlassConfig.surface(surfaceKey)
        val minSide = min(rect.width(), rect.height())
        return surface.style.copy(rimWidth = LauncherShapes.rimScale(minSide, view.resources.displayMetrics.density))
    }

    fun invalidate() {
        viewRef.get()?.invalidate()
    }
}

internal class PillBody(private val pill: GlassPill) : Drawable() {

    override fun draw(canvas: Canvas) {
        val view = pill.viewRef.get() ?: return
        val bounds = bounds
        if (!LauncherShapes.active) {
            // Module or live glass off: the launcher's own fill comes back.
            pill.stockBackground?.let {
                it.bounds = bounds
                it.draw(canvas)
            }
            return
        }
        // Covered by the shade or the keyguard: the pill is not visible, so the glass is off and its still of the
        // last captured frame is drawn instead (LauncherShapes.quiet). Same for the home screen Search pill, the AI
        // suggestions, the page indicator and the App Library cards, which all use this body.
        if (LauncherShapes.quiet) {
            GlassStill.draw(view, canvas)
            return
        }
        val rect = pill.shape(view)
        if (rect.width() < 4f || rect.height() < 4f) return
        val radius = pill.radius(view, rect)
        val surface = GlassConfig.surface(pill.surfaceKey)
        val tintAlpha = (pill.tint() * LauncherShapes.TINT_SCALE * 255f).roundToInt().coerceIn(0, 255)
        val style = pill.style(view, rect)
        ComposeLiquidGlass.keepAlive(view, true)
        val live = Guard.run(TAG, false) {
            ComposeLiquidGlass.drawView(
                view,
                canvas,
                rect.left,
                rect.top,
                rect.width(),
                rect.height(),
                // drawView wants 8 values (x and y per corner).
                FloatArray(8) { radius },
                surface.blurRadiusPx,
                Color.argb(tintAlpha, 0, 0, 0),
                style,
                key = TAG.hashCode(),
                shape = null
            )
        }
        if (!live) pill.sheet.drawBody(canvas, rect, radius, null)
    }

    // Keep the stock padding, otherwise the content of the view moves when the background is swapped.
    override fun getPadding(padding: Rect): Boolean = pill.stockBackground?.getPadding(padding) ?: false

    override fun setAlpha(alpha: Int) {}

    override fun setColorFilter(colorFilter: ColorFilter?) {}

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

    private companion object {
        const val TAG = "LauncherPills.body"
    }
}

internal class PillEdge(private val pill: GlassPill) : Drawable() {

    override fun draw(canvas: Canvas) {
        val view = pill.viewRef.get() ?: return
        if (!LauncherShapes.active) {
            pill.stockForeground?.let {
                it.bounds = bounds
                it.draw(canvas)
            }
            return
        }
        if (LauncherShapes.quiet) return
        val rect = pill.shape(view)
        if (rect.width() < 8f || rect.height() < 8f) return
        val radius = pill.radius(view, rect)
        val style = pill.style(view, rect)
        Guard.run(TAG, Unit) {
            pill.sheet.drawEdge(view, canvas, rect, radius, null, style, thin = pill.thin)
        }
    }

    override fun setAlpha(alpha: Int) {}

    override fun setColorFilter(colorFilter: ColorFilter?) {}

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

    private companion object {
        const val TAG = "LauncherPills.edge"
    }
}
