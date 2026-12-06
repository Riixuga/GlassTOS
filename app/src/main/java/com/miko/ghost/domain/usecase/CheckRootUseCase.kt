package com.miko.ghost.domain.usecase

import com.miko.ghost.domain.repository.AppStateRepository

class CheckRootUseCase(private val repository: AppStateRepository) {
    suspend operator fun invoke(): Boolean = repository.hasRoot()
}
