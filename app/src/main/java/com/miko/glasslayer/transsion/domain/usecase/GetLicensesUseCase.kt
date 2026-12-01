package com.miko.glasslayer.transsion.domain.usecase

import com.miko.glasslayer.transsion.domain.model.License
import com.miko.glasslayer.transsion.domain.repository.LicenseRepository

class GetLicensesUseCase(private val repository: LicenseRepository) {
    suspend operator fun invoke(): List<License> = repository.licenses()
}
