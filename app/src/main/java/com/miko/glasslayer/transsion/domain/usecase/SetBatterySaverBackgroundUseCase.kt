package com.miko.glasslayer.transsion.domain.usecase

import com.miko.glasslayer.transsion.domain.model.BatterySaverBackground
import com.miko.glasslayer.transsion.domain.repository.SettingsRepository

class SetBatterySaverBackgroundUseCase(private val repository: SettingsRepository) {
    suspend operator fun invoke(background: BatterySaverBackground) = repository.setBatterySaverBackground(background)
}
