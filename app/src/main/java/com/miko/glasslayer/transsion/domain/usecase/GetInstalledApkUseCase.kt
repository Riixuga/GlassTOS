package com.miko.glasslayer.transsion.domain.usecase

import com.miko.glasslayer.transsion.domain.repository.StatusRepository

class GetInstalledApkUseCase(private val repository: StatusRepository) {
    operator fun invoke(): String = repository.installedApkPath()
}
