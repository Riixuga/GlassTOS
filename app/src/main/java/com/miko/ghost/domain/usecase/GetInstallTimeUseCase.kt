package com.miko.ghost.domain.usecase

import com.miko.ghost.domain.repository.StatusRepository

class GetInstallTimeUseCase(private val repository: StatusRepository) {
    operator fun invoke(): Long = repository.installedAt()
}
