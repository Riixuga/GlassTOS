package com.miko.ghost.domain.usecase

import com.miko.ghost.domain.model.GlassSettings
import com.miko.ghost.domain.repository.SettingsRepository
import kotlinx.coroutines.flow.Flow

class ObserveSettingsUseCase(private val repository: SettingsRepository) {
    operator fun invoke(): Flow<GlassSettings> = repository.settings
}
