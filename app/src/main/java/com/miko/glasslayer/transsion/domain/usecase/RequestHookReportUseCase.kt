package com.miko.glasslayer.transsion.domain.usecase

import com.miko.glasslayer.transsion.domain.repository.StatusRepository

class RequestHookReportUseCase(private val repository: StatusRepository) {
    operator fun invoke() = repository.requestHookReport()
}
