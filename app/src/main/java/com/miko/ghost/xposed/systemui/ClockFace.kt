package com.miko.ghost.xposed.systemui

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.RuntimeShader
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.TextView
import com.miko.ghost.xposed.glass.ClockMask
import com.miko.ghost.xposed.glass.ClockMasks
import java.lang.ref.WeakReference
import kotlin.math.abs

internal class ClockFace(view: View) : View.OnAttachStateChangeListener, ViewTreeObserver.OnPreDrawListener {

    val view = WeakReference(view)
    var observer: ViewTreeObserver? = null
    var shader: RuntimeShader? = null
    var backdrop: BitmapShader? = null
    var image: Bitmap? = null
    var applied: ClockGlassSettings? = null
    var appliedDensity = 0f
    var appliedWidth = 0
    var appliedHeight = 0
    val appliedMatrix = Matrix()
    val wallpaperSrc = RectF()
    val wallpaperDst = RectF()
    val localToScreen = Matrix()
    val screenToLocal = Matrix()
    val wallpaperToScreen = Matrix()
    val wallpaperToView = Matrix()
    private val appliedValues = FloatArray(MATRIX_SIZE)
    private val nextValues = FloatArray(MATRIX_SIZE)

    private var mask: ClockMask? = null
    private var maskWidth = 0
    private var maskHeight = 0
    private var maskBlurRadius = -1
    private var maskContent: String? = null
    private var maskShadowSigma = 0f
    var failures = 0
    var unsupported = false

    override fun onViewAttachedToWindow(view: View) = LockscreenClockGlass.attach(this, view)

    override fun onViewDetachedFromWindow(view: View) = LockscreenClockGlass.detach(this, view)

    override fun onPreDraw(): Boolean {
        LockscreenClockGlass.update(this)
        return true
    }

    fun needsMask(width: Int, height: Int, edge: Float, content: String, shadowSigma: Float): Boolean =
        mask == null || maskWidth != width || maskHeight != height ||
            maskBlurRadius != ClockMasks.blurRadius(edge, ClockMasks.scale(width)) || maskContent != content ||
            maskShadowSigma != shadowSigma

    fun ensureMask(view: View, edge: Float, content: String, shadowSigma: Float): ClockMask? {
        val existing = mask
        if (existing != null && !needsMask(view.width, view.height, edge, content, shadowSigma)) return existing
        val entry = ClockMasks.build(view.width, view.height, edge, shadowSigma) { drawGlyphs(view, it) } ?: return null
        mask = entry
        maskWidth = view.width
        maskHeight = view.height
        maskBlurRadius = ClockMasks.blurRadius(edge, ClockMasks.scale(view.width))
        maskContent = content
        maskShadowSigma = shadowSigma
        return entry
    }

    // The date is far too small for glass: it turned into unreadable blobs. It stays out of the mask, and the shader
    // returns the view's own drawing outside the glass shape, so the date is drawn normally.
    private fun drawGlyphs(root: View, canvas: Canvas) {
        val saved = canvas.save()
        if (root is ViewGroup) {
            val texts = ArrayList<TextView>()
            collectTexts(root, texts)
            val tallest = texts.maxOfOrNull { it.height } ?: 0
            val rect = Rect()
            for (text in texts) {
                if (text.height * 2 >= tallest) continue
                rect.set(0, 0, text.width, text.height)
                root.offsetDescendantRectToMyCoords(text, rect)
                canvas.clipOutRect(rect)
            }
        }
        root.draw(canvas)
        canvas.restoreToCount(saved)
    }

    private fun collectTexts(group: ViewGroup, out: MutableList<TextView>) {
        for (index in 0 until group.childCount) {
            val child = group.getChildAt(index)
            if (child is TextView && child.visibility == View.VISIBLE && child.width > 0 && child.height > 0 && child.text.isNotEmpty()) {
                out.add(child)
            }
            if (child is ViewGroup) collectTexts(child, out)
        }
    }

    fun sameMapping(next: Matrix): Boolean {
        appliedMatrix.getValues(appliedValues)
        next.getValues(nextValues)
        for (index in 0 until MATRIX_SIZE) {
            val tolerance = if (index == Matrix.MTRANS_X || index == Matrix.MTRANS_Y) TRANSLATION_SLOP else SCALE_SLOP
            if (abs(appliedValues[index] - nextValues[index]) > tolerance) return false
        }
        return true
    }

    fun clear(view: View) {
        // Forget the size the glass was drawn at: the next one must not animate from a layout that is long gone.
        appliedWidth = 0
        appliedHeight = 0
        if (image == null && shader == null) return
        view.setRenderEffect(null)
        // The date and the weekday are drawn plain only while our effect is on the clock root.
        ClockUnionBlur.invalidateDates()
        image = null
        backdrop = null
        shader = null
        applied = null
        mask = null
    }
}

private const val MATRIX_SIZE = 9
private const val TRANSLATION_SLOP = 1f
private const val SCALE_SLOP = 0.001f
