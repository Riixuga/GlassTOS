package com.miko.glasslayer.transsion.xposed.glass

data class LiquidGlassStyle(
    val refraction: Float = 1f,
    val reflection: Float = 1f,
    val rim: Float = 1f,
    val shadow: Float = 1f,
    val overlay: Boolean = false,
    // Multiplier for the rim band width. Small tiles (1x1 folders) use < 1 so the highlight does not read as a
    // thick border on a tile that is only a few dozen dp wide.
    val rimWidth: Float = 1f
)
