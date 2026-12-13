package com.miko.ghost.xposed.glass

data class LiquidGlassStyle(
    val refraction: Float = 1f,
    val reflection: Float = 1f,
    val rim: Float = 1f,
    val shadow: Float = 1f,
    val overlay: Boolean = false,
    // Multiplier for the rim band width. Small tiles (1x1 folders) use < 1 so the highlight does not read as a
    // thick border on a tile that is only a few dozen dp wide.
    val rimWidth: Float = 1f,
    // Multiplier for the refraction band: the wide wash near the edge (min(side) * 0.18, capped at 40px) that the
    // shader uses for the bend/reflection highlight. It is a fraction of the tile size, so on a small tile the
    // same band covers most of the face and reads as a thick border next to the thin rim line.
    val edgeWidth: Float = 1f,
    // Black dim (0..1) laid under the tint of this surface. It is set per surface key from the "Quick tiles dim"
    // slider, so every glass surface of that group darkens by the same amount, whatever its own tint is.
    val dim: Float = 0f
)
