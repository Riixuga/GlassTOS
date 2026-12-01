package com.miko.glasslayer.transsion.data.repository

import com.miko.glasslayer.transsion.data.source.LocalPrefsSource
import com.miko.glasslayer.transsion.data.source.PrefKeys
import com.miko.glasslayer.transsion.data.source.RootShell
import com.miko.glasslayer.transsion.domain.repository.AppStateRepository

class AppStateRepositoryImpl(private val local: LocalPrefsSource) : AppStateRepository {

    override fun isOnboardingDone(): Boolean = local.boolean(PrefKeys.ONBOARDING_DONE, false)

    override fun completeOnboarding() {
        local.putBoolean(PrefKeys.ONBOARDING_DONE, true)
    }

    override suspend fun hasRoot(): Boolean = RootShell.run(ROOT_PROBE)
}

private const val ROOT_PROBE = "true"
