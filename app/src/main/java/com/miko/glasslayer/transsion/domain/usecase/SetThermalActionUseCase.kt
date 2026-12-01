package com.miko.glasslayer.transsion.domain.usecase

import com.miko.glasslayer.transsion.domain.model.ThermalAction
import com.miko.glasslayer.transsion.domain.repository.SettingsRepository

class SetThermalActionUseCase(private val repository: SettingsRepository) {
    suspend operator fun invoke(action: ThermalAction) = repository.setThermalAction(action)
}
