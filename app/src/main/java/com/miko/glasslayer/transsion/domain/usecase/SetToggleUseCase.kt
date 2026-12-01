package com.miko.glasslayer.transsion.domain.usecase

import com.miko.glasslayer.transsion.domain.model.GlassToggle
import com.miko.glasslayer.transsion.domain.repository.SettingsRepository

class SetToggleUseCase(private val repository: SettingsRepository) {
    suspend operator fun invoke(toggle: GlassToggle, enabled: Boolean) = repository.setToggle(toggle, enabled)
}
