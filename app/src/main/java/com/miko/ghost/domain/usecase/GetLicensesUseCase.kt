package com.miko.ghost.domain.usecase

import com.miko.ghost.domain.model.License
import com.miko.ghost.domain.repository.LicenseRepository

class GetLicensesUseCase(private val repository: LicenseRepository) {
    suspend operator fun invoke(): List<License> = repository.licenses()
}
