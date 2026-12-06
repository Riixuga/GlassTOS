package com.miko.ghost.domain.usecase

import com.miko.ghost.domain.repository.AppStateRepository

class IsOnboardingDoneUseCase(private val repository: AppStateRepository) {
    operator fun invoke(): Boolean = repository.isOnboardingDone()
}
