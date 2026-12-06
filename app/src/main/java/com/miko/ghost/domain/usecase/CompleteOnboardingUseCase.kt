package com.miko.ghost.domain.usecase

import com.miko.ghost.domain.repository.AppStateRepository

class CompleteOnboardingUseCase(private val repository: AppStateRepository) {
    operator fun invoke() = repository.completeOnboarding()
}
