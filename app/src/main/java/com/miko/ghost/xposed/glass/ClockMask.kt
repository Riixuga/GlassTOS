package com.miko.ghost.xposed.glass

import android.graphics.BitmapShader

internal class ClockMask(
    val shader: BitmapShader,
    val originX: Float,
    val originY: Float,
    val scale: Float,
    val range: Float,
    // Wide blur of the same glyph shapes, the soft drop shadow drawn under the glass. Null when the shadow is off.
    // It is a bigger bitmap than [shader] (the blur grows it), so it has its own origin, in the same mask pixels.
    val shadow: BitmapShader? = null,
    val shadowOriginX: Float = 0f,
    val shadowOriginY: Float = 0f
)
