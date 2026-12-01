package com.miko.glasslayer.transsion.domain.usecase

import com.miko.glasslayer.transsion.domain.repository.AppStateRepository

class CompleteOnboardingUseCase(private val repository: AppStateRepository) {
    operator fun invoke() = repository.completeOnboarding()
}
