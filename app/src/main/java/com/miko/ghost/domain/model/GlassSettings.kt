package com.miko.ghost.domain.model

import com.miko.ghost.data.source.PrefKeys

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
        ?: launcherDefault(surface, param)
        ?: style(param)

    // Dock and folders follow the Launcher page, never the global glass style. Keep the values in sync with
    // GlassConfig.reload, which the module reads.
    private fun launcherDefault(surface: GlassSurface, param: StyleParam): Float? = when {
        surface == GlassSurface.LAUNCHER -> when (param) {
            StyleParam.BLUR_RADIUS -> PrefKeys.DEFAULT_LAUNCHER_BLUR
            StyleParam.REFRACTION -> PrefKeys.DEFAULT_LAUNCHER_REFRACTION
            StyleParam.REFLECTION -> PrefKeys.DEFAULT_LAUNCHER_REFLECTION
            StyleParam.RIM -> PrefKeys.DEFAULT_LAUNCHER_RIM
            StyleParam.SHADOW -> PrefKeys.DEFAULT_LAUNCHER_SHADOW
        }

        surface == GlassSurface.DOCK ||
            surface == GlassSurface.FOLDER ||
            surface == GlassSurface.ICONS ||
            surface == GlassSurface.LAUNCHER_SEARCH ||
            surface == GlassSurface.LAUNCHER_CLOCK ||
            surface == GlassSurface.LAUNCHER_SUGGESTIONS ||
            surface == GlassSurface.LAUNCHER_WIDGETS ||
            surface == GlassSurface.LAUNCHER_APP_LIBRARY -> launcherDefault(GlassSurface.LAUNCHER, param)

        else -> null
    }
}
