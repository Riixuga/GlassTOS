package com.miko.ghost.domain.usecase

import com.miko.ghost.domain.model.BatterySaverBackground
import com.miko.ghost.domain.repository.SettingsRepository

class SetBatterySaverBackgroundUseCase(private val repository: SettingsRepository) {
    suspend operator fun invoke(background: BatterySaverBackground) = repository.setBatterySaverBackground(background)
}
