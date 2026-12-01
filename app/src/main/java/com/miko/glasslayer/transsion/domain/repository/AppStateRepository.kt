package com.miko.glasslayer.transsion.domain.repository

interface AppStateRepository {
    fun isOnboardingDone(): Boolean
    fun completeOnboarding()
    suspend fun hasRoot(): Boolean
}
