package com.miko.ghost.domain.usecase

import com.miko.ghost.domain.model.GlassLevel
import com.miko.ghost.domain.repository.SettingsRepository
import kotlin.math.roundToInt

class SetLevelUseCase(private val repository: SettingsRepository) {
    suspend operator fun invoke(level: GlassLevel, value: Float) =
        repository.setLevel(level, value.coerceIn(level.min, level.max).roundToInt().toFloat())
}
