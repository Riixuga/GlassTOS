package com.miko.glasslayer.transsion.domain.repository

import com.miko.glasslayer.transsion.domain.model.License

interface LicenseRepository {
    suspend fun licenses(): List<License>
}
