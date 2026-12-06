package com.miko.ghost.domain.usecase

import com.miko.ghost.domain.repository.StatusRepository

class GetInstalledApkUseCase(private val repository: StatusRepository) {
    operator fun invoke(): String = repository.installedApkPath()
}
