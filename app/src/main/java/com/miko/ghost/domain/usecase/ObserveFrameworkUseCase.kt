package com.miko.ghost.domain.usecase

import com.miko.ghost.domain.model.FrameworkInfo
import com.miko.ghost.domain.repository.StatusRepository
import kotlinx.coroutines.flow.Flow

class ObserveFrameworkUseCase(private val repository: StatusRepository) {
    operator fun invoke(): Flow<FrameworkInfo?> = repository.framework
}
