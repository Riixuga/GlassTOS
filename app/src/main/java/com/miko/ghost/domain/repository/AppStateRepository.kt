package com.miko.ghost.domain.repository

interface AppStateRepository {
    fun isOnboardingDone(): Boolean
    fun completeOnboarding()
    suspend fun hasRoot(): Boolean
}
