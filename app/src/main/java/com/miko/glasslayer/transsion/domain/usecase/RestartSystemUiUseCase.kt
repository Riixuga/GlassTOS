package com.miko.glasslayer.transsion.domain.usecase

import com.miko.glasslayer.transsion.domain.repository.StatusRepository

class RestartSystemUiUseCase(private val repository: StatusRepository) {
    suspend operator fun invoke(): Boolean = repository.restartSystemUi()
}
