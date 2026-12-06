package com.miko.ghost.domain.usecase

import com.miko.ghost.domain.model.ThermalAction
import com.miko.ghost.domain.repository.SettingsRepository

class SetThermalActionUseCase(private val repository: SettingsRepository) {
    suspend operator fun invoke(action: ThermalAction) = repository.setThermalAction(action)
}
