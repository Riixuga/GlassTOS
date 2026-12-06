package com.miko.ghost.domain.usecase

import com.miko.ghost.domain.repository.StatusRepository

class RestartSystemUiUseCase(private val repository: StatusRepository) {
    suspend operator fun invoke(): Boolean = repository.restartSystemUi()
}
