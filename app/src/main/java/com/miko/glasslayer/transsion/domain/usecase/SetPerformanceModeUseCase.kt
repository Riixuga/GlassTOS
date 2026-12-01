package com.miko.glasslayer.transsion.domain.usecase

import com.miko.glasslayer.transsion.domain.model.PerformanceMode
import com.miko.glasslayer.transsion.domain.repository.SettingsRepository

class SetPerformanceModeUseCase(private val repository: SettingsRepository) {
    suspend operator fun invoke(mode: PerformanceMode) = repository.setPerformance(mode)
}
