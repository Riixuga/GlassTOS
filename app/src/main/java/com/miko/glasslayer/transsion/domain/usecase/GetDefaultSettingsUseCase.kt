package com.miko.glasslayer.transsion.domain.usecase

import com.miko.glasslayer.transsion.domain.model.GlassSettings
import com.miko.glasslayer.transsion.domain.repository.SettingsRepository

class GetDefaultSettingsUseCase(private val repository: SettingsRepository) {
    operator fun invoke(): GlassSettings = repository.defaults
}
