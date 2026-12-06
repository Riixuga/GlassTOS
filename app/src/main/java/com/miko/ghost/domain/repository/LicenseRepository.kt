package com.miko.ghost.domain.repository

import com.miko.ghost.domain.model.License

interface LicenseRepository {
    suspend fun licenses(): List<License>
}
