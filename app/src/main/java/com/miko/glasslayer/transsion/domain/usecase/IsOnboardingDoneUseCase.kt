package com.miko.glasslayer.transsion.domain.usecase

import com.miko.glasslayer.transsion.domain.repository.AppStateRepository

class IsOnboardingDoneUseCase(private val repository: AppStateRepository) {
    operator fun invoke(): Boolean = repository.isOnboardingDone()
}
