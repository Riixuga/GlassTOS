package com.miko.glasslayer.transsion.domain.usecase

import com.miko.glasslayer.transsion.domain.model.HookReport
import com.miko.glasslayer.transsion.domain.repository.StatusRepository
import kotlinx.coroutines.flow.Flow

class ObserveHookReportUseCase(private val repository: StatusRepository) {
    operator fun invoke(): Flow<HookReport?> = repository.hookReport
}
