package com.miko.ghost.domain.usecase

import com.miko.ghost.domain.model.GlassToggle
import com.miko.ghost.domain.repository.SettingsRepository

class SetToggleUseCase(private val repository: SettingsRepository) {
    suspend operator fun invoke(toggle: GlassToggle, enabled: Boolean) = repository.setToggle(toggle, enabled)
}
