package com.miko.glasslayer.transsion.domain.usecase

import com.miko.glasslayer.transsion.domain.model.GlassSurface
import com.miko.glasslayer.transsion.domain.model.StyleParam
import com.miko.glasslayer.transsion.domain.repository.SettingsRepository
import kotlin.math.roundToInt

class SetStyleUseCase(private val repository: SettingsRepository) {
    suspend operator fun invoke(surface: GlassSurface?, param: StyleParam, value: Float?) {
        val clamped = value?.coerceIn(0f, param.max)?.roundToInt()?.toFloat()
        when {
            surface != null -> repository.setStyleOverride(surface, param, clamped)
            clamped != null -> repository.setStyle(param, clamped)
            else -> repository.setStyle(param, repository.defaults.style(param))
        }
    }
}
