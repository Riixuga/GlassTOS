package com.miko.ghost.domain.usecase

import com.miko.ghost.domain.model.HookReport
import com.miko.ghost.domain.repository.StatusRepository
import kotlinx.coroutines.flow.Flow

class ObserveHookReportUseCase(private val repository: StatusRepository) {
    operator fun invoke(): Flow<HookReport?> = repository.hookReport
}
