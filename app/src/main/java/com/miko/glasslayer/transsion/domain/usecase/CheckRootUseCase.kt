package com.miko.glasslayer.transsion.domain.usecase

import com.miko.glasslayer.transsion.domain.repository.AppStateRepository

class CheckRootUseCase(private val repository: AppStateRepository) {
    suspend operator fun invoke(): Boolean = repository.hasRoot()
}
