package com.miko.ghost.domain.usecase

import com.miko.ghost.domain.model.GlassSettings
import com.miko.ghost.domain.repository.SettingsRepository

class GetDefaultSettingsUseCase(private val repository: SettingsRepository) {
    operator fun invoke(): GlassSettings = repository.defaults
}
