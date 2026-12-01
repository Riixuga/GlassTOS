package com.miko.glasslayer.transsion.domain.repository

import com.miko.glasslayer.transsion.domain.model.BatterySaverAction
import com.miko.glasslayer.transsion.domain.model.GlassLevel
import com.miko.glasslayer.transsion.domain.model.GlassSettings
import com.miko.glasslayer.transsion.domain.model.GlassSurface
import com.miko.glasslayer.transsion.domain.model.GlassToggle
import com.miko.glasslayer.transsion.domain.model.PerformanceMode
import com.miko.glasslayer.transsion.domain.model.StyleParam
import com.miko.glasslayer.transsion.domain.model.BatterySaverBackground
import com.miko.glasslayer.transsion.domain.model.ThermalAction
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
