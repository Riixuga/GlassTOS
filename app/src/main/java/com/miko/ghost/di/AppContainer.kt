package com.miko.ghost.di

import android.content.Context
import com.miko.ghost.data.repository.AppStateRepositoryImpl
import com.miko.ghost.data.repository.LicenseRepositoryImpl
import com.miko.ghost.data.repository.SettingsRepositoryImpl
import com.miko.ghost.data.repository.StatusRepositoryImpl
import com.miko.ghost.data.source.HookReportSource
import com.miko.ghost.data.source.LocalPrefsSource
import com.miko.ghost.data.source.ReportFileSource
import com.miko.ghost.data.source.XposedServiceSource
import com.miko.ghost.domain.repository.AppStateRepository
import com.miko.ghost.domain.repository.LicenseRepository
import com.miko.ghost.domain.repository.SettingsRepository
import com.miko.ghost.domain.repository.StatusRepository
import com.miko.ghost.domain.usecase.CheckRootUseCase
import com.miko.ghost.domain.usecase.CompleteOnboardingUseCase
import com.miko.ghost.domain.usecase.GetDefaultSettingsUseCase
import com.miko.ghost.domain.usecase.GetInstallTimeUseCase
import com.miko.ghost.domain.usecase.GetInstalledApkUseCase
import com.miko.ghost.domain.usecase.GetLicensesUseCase
import com.miko.ghost.domain.usecase.IsOnboardingDoneUseCase
import com.miko.ghost.domain.usecase.ObserveFrameworkUseCase
import com.miko.ghost.domain.usecase.ObserveHookReportUseCase
import com.miko.ghost.domain.usecase.ObserveModuleStatusUseCase
import com.miko.ghost.domain.usecase.ObserveSettingsUseCase
import com.miko.ghost.domain.usecase.RequestHookReportUseCase
import com.miko.ghost.domain.usecase.RestartSystemUiUseCase
import com.miko.ghost.domain.usecase.SaveReportUseCase
import com.miko.ghost.domain.usecase.SetBatterySaverActionUseCase
import com.miko.ghost.domain.usecase.SetLevelUseCase
import com.miko.ghost.domain.usecase.SetPerformanceModeUseCase
import com.miko.ghost.domain.usecase.SetStyleUseCase
import com.miko.ghost.domain.usecase.SetBatterySaverBackgroundUseCase
import com.miko.ghost.domain.usecase.SetThermalActionUseCase
import com.miko.ghost.domain.usecase.SetToggleUseCase

class AppContainer(context: Context) {

    private val app = context.applicationContext
    private val settingsRepository: SettingsRepository =
        SettingsRepositoryImpl(LocalPrefsSource(app), XposedServiceSource)
    private val statusRepository: StatusRepository =
        StatusRepositoryImpl(XposedServiceSource, HookReportSource(app), ReportFileSource(app))
    private val licenseRepository: LicenseRepository = LicenseRepositoryImpl(app)
    private val appStateRepository: AppStateRepository = AppStateRepositoryImpl(LocalPrefsSource(app))

    val observeSettings = ObserveSettingsUseCase(settingsRepository)
    val getDefaultSettings = GetDefaultSettingsUseCase(settingsRepository)
    val setToggle = SetToggleUseCase(settingsRepository)
    val setLevel = SetLevelUseCase(settingsRepository)
    val setStyle = SetStyleUseCase(settingsRepository)
    val setPerformanceMode = SetPerformanceModeUseCase(settingsRepository)
    val setBatterySaverAction = SetBatterySaverActionUseCase(settingsRepository)
    val setThermalAction = SetThermalActionUseCase(settingsRepository)
    val setBatterySaverBackground = SetBatterySaverBackgroundUseCase(settingsRepository)
    val observeModuleStatus = ObserveModuleStatusUseCase(statusRepository)
    val observeFramework = ObserveFrameworkUseCase(statusRepository)
    val observeHookReport = ObserveHookReportUseCase(statusRepository)
    val getInstallTime = GetInstallTimeUseCase(statusRepository)
    val requestHookReport = RequestHookReportUseCase(statusRepository)
    val restartSystemUi = RestartSystemUiUseCase(statusRepository)
    val getInstalledApk = GetInstalledApkUseCase(statusRepository)
    val saveReport = SaveReportUseCase(statusRepository)
    val getLicenses = GetLicensesUseCase(licenseRepository)
    val isOnboardingDone = IsOnboardingDoneUseCase(appStateRepository)
    val completeOnboarding = CompleteOnboardingUseCase(appStateRepository)
    val checkRoot = CheckRootUseCase(appStateRepository)
}
