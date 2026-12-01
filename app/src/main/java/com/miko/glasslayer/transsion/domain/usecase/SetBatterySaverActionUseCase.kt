package com.miko.glasslayer.transsion.domain.usecase

import com.miko.glasslayer.transsion.domain.model.BatterySaverAction
import com.miko.glasslayer.transsion.domain.repository.SettingsRepository

class SetBatterySaverActionUseCase(private val repository: SettingsRepository) {
    suspend operator fun invoke(action: BatterySaverAction) = repository.setBatterySaverAction(action)
}
