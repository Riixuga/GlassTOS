package com.miko.ghost.xposed.launcher

import android.graphics.Canvas
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.TextView
import com.miko.ghost.xposed.hook.intercept
import com.miko.ghost.xposed.systemui.GlassConfig
import io.github.libxposed.api.XposedInterface.Chain
import java.util.WeakHashMap
import kotlin.math.roundToInt

/**
 * Font opacity for the home screen labels: the text paint of every app icon label (BubbleTextView) and of the labels
 * inside a widget is dimmed for the duration of its draw and restored right after, so the icon and the widget
 * artwork stay fully bright.
 */
internal object LauncherFontOpacity {

    private const val MAX_WIDGET_DEPTH = 8
    private val labels = WeakHashMap<TextView, Boolean>()
    private val mainHandler = Handler(Looper.getMainLooper())

    fun install(): Int {
        val draw = try {
            View::class.java.getDeclaredMethod("draw", Canvas::class.java)
        } catch (_: Throwable) {
            null
        } ?: return 0
        return if (draw.intercept { chain -> onDraw(chain) } != null) 1 else 0
    }

    fun refresh() {
        mainHandler.post {
            val views = synchronized(labels) { labels.keys.toList() }
            views.forEach { it.invalidate() }
        }
    }

    private fun onDraw(chain: Chain): Any? {
        val view = chain.thisObject as? TextView ?: return chain.proceed()
        if (!isLabel(view)) return chain.proceed()
        synchronized(labels) { labels[view] = true }
        val opacity = GlassConfig.fontAlpha()
        if (opacity >= 1f) return chain.proceed()
        val paint = view.paint
        val oldPaint = paint.alpha
        // TextView.onDraw resets the paint colour from mCurTextColor, so the paint alpha alone is ignored; dim that
        // colour as well and restore it afterwards.
        val colorField = runCatching {
            TextView::class.java.getDeclaredField("mCurTextColor").apply { isAccessible = true }
        }.getOrNull()
        val oldColor = colorField?.getInt(view)
        if (colorField != null && oldColor != null) {
            val a = (oldColor ushr 24).coerceIn(0, 255)
            colorField.setInt(view, (oldColor and 0x00FFFFFF) or (((a * opacity).roundToInt()).coerceIn(0, 255) shl 24))
        }
        paint.alpha = (oldPaint * opacity).roundToInt().coerceIn(0, 255)
        // A colour filter is applied at draw time, so it survives TextView.onDraw resetting the paint colour.
        val oldFilter = paint.colorFilter
        paint.colorFilter = android.graphics.PorterDuffColorFilter(
            android.graphics.Color.argb((opacity * 255f).roundToInt().coerceIn(0, 255), 255, 255, 255),
            android.graphics.PorterDuff.Mode.MULTIPLY
        )
        return try {
            chain.proceed()
        } finally {
            paint.alpha = oldPaint
            paint.colorFilter = oldFilter
            if (colorField != null && oldColor != null) colorField.setInt(view, oldColor)
        }
    }

    private fun isLabel(view: TextView): Boolean {
        var type: Class<*>? = view.javaClass
        while (type != null && !type.name.startsWith("android.")) {
            if (type.name.endsWith("BubbleTextView")) return true
            type = type.superclass
        }
        var parent = view.parent
        var depth = 0
        while (parent is View && depth < MAX_WIDGET_DEPTH) {
            val name = parent.javaClass.name
            if (name.contains("AppWidgetHostView") || name.contains("SmoothRoundWidgetLayout") ||
                name.contains("Suggestion")
            ) return true
            parent = parent.parent
            depth++
        }
        return false
    }
}
