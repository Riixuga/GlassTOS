package com.miko.glasslayer.transsion.ui.settings

import com.miko.glasslayer.transsion.domain.model.GlassSettings
import com.miko.glasslayer.transsion.domain.model.ModuleStatus

data class SettingsUiState(
    val settings: GlassSettings = GlassSettings(),
    val defaults: GlassSettings = GlassSettings(),
    val status: ModuleStatus = ModuleStatus(),
    val restart: RestartState = RestartState.IDLE,
    val loaded: Boolean = false
)
