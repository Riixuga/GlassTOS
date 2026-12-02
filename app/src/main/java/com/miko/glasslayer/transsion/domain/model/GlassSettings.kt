package com.miko.glasslayer.transsion.domain.model

data class GlassSettings(
    val toggles: Map<GlassToggle, Boolean> = emptyMap(),
    val levels: Map<GlassLevel, Float> = emptyMap(),
    val style: Map<StyleParam, Float> = emptyMap(),
    val overrides: Map<GlassSurface, Map<StyleParam, Float>> = emptyMap(),
    val performance: PerformanceMode = PerformanceMode.FULL,
    val batterySaver: BatterySaverAction = BatterySaverAction.ULTRA,
    val thermal: ThermalAction = ThermalAction.SAVER,
    val batterySaverBackground: BatterySaverBackground = BatterySaverBackground.SEMI_TRANSPARENT
) {
    fun isOn(toggle: GlassToggle): Boolean = toggles[toggle] ?: false

    fun level(level: GlassLevel): Float = levels[level] ?: 0f

    fun style(param: StyleParam): Float = style[param] ?: 0f

    fun override(surface: GlassSurface, param: StyleParam): Float? = overrides[surface]?.get(param)

    fun effective(surface: GlassSurface, param: StyleParam): Float = override(surface, param)
        ?: if (surface == GlassSurface.DOCK || surface == GlassSurface.FOLDER) effective(GlassSurface.LAUNCHER, param)
        else style(param)
}
