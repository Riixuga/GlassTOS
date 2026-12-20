package com.miko.ghost.xposed.systemui

internal data class ClockGlassSettings(
    val blurPx: Float,
    val tint: Float,
    val refraction: Float,
    val reflection: Float,
    val rim: Float,
    val saturation: Float,
    // Opacity of the drop shadow under the digits, 1 = the default Shadow slider (100%), 0 = no shadow.
    val shadow: Float
)
