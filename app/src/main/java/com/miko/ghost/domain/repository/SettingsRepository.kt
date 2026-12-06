package com.miko.ghost.domain.repository

import com.miko.ghost.domain.model.BatterySaverAction
import com.miko.ghost.domain.model.GlassLevel
import com.miko.ghost.domain.model.GlassSettings
import com.miko.ghost.domain.model.GlassSurface
import com.miko.ghost.domain.model.GlassToggle
import com.miko.ghost.domain.model.PerformanceMode
import com.miko.ghost.domain.model.StyleParam
import com.miko.ghost.domain.model.BatterySaverBackground
import com.miko.ghost.domain.model.ThermalAction
import kotlinx.coroutines.flow.Flow

interface SettingsRepository {
    val settings: Flow<GlassSettings>
    val defaults: GlassSettings
    suspend fun setToggle(toggle: GlassToggle, enabled: Boolean)
    suspend fun setLevel(level: GlassLevel, value: Float)
    suspend fun setStyle(param: StyleParam, value: Float)
    suspend fun setStyleOverride(surface: GlassSurface, param: StyleParam, value: Float?)
    suspend fun setPerformance(mode: PerformanceMode)
    suspend fun setBatterySaverAction(action: BatterySaverAction)
    suspend fun setThermalAction(action: ThermalAction)
    suspend fun setBatterySaverBackground(background: BatterySaverBackground)
}
