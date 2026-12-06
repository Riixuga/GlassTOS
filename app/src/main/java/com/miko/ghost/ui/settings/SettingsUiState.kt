package com.miko.ghost.ui.settings

import com.miko.ghost.domain.model.GlassSettings
import com.miko.ghost.domain.model.ModuleStatus

data class SettingsUiState(
    val settings: GlassSettings = GlassSettings(),
    val defaults: GlassSettings = GlassSettings(),
    val status: ModuleStatus = ModuleStatus(),
    val restart: RestartState = RestartState.IDLE,
    val loaded: Boolean = false
)
