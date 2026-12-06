package com.miko.ghost.domain.usecase

import com.miko.ghost.domain.model.PerformanceMode
import com.miko.ghost.domain.repository.SettingsRepository

class SetPerformanceModeUseCase(private val repository: SettingsRepository) {
    suspend operator fun invoke(mode: PerformanceMode) = repository.setPerformance(mode)
}
