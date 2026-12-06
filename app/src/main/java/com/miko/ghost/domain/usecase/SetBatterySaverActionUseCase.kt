package com.miko.ghost.domain.usecase

import com.miko.ghost.domain.model.BatterySaverAction
import com.miko.ghost.domain.repository.SettingsRepository

class SetBatterySaverActionUseCase(private val repository: SettingsRepository) {
    suspend operator fun invoke(action: BatterySaverAction) = repository.setBatterySaverAction(action)
}
