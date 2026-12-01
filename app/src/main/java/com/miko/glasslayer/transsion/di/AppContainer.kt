package com.miko.glasslayer.transsion.di

import android.content.Context
import com.miko.glasslayer.transsion.data.repository.AppStateRepositoryImpl
import com.miko.glasslayer.transsion.data.repository.LicenseRepositoryImpl
import com.miko.glasslayer.transsion.data.repository.SettingsRepositoryImpl
import com.miko.glasslayer.transsion.data.repository.StatusRepositoryImpl
import com.miko.glasslayer.transsion.data.source.HookReportSource
import com.miko.glasslayer.transsion.data.source.LocalPrefsSource
import com.miko.glasslayer.transsion.data.source.ReportFileSource
import com.miko.glasslayer.transsion.data.source.XposedServiceSource
import com.miko.glasslayer.transsion.domain.repository.AppStateRepository
import com.miko.glasslayer.transsion.domain.repository.LicenseRepository
import com.miko.glasslayer.transsion.domain.repository.SettingsRepository
import com.miko.glasslayer.transsion.domain.repository.StatusRepository
import com.miko.glasslayer.transsion.domain.usecase.CheckRootUseCase
import com.miko.glasslayer.transsion.domain.usecase.CompleteOnboardingUseCase
import com.miko.glasslayer.transsion.domain.usecase.GetDefaultSettingsUseCase
import com.miko.glasslayer.transsion.domain.usecase.GetInstallTimeUseCase
import com.miko.glasslayer.transsion.domain.usecase.GetInstalledApkUseCase
import com.miko.glasslayer.transsion.domain.usecase.GetLicensesUseCase
import com.miko.glasslayer.transsion.domain.usecase.IsOnboardingDoneUseCase
import com.miko.glasslayer.transsion.domain.usecase.ObserveFrameworkUseCase
import com.miko.glasslayer.transsion.domain.usecase.ObserveHookReportUseCase
import com.miko.glasslayer.transsion.domain.usecase.ObserveModuleStatusUseCase
import com.miko.glasslayer.transsion.domain.usecase.ObserveSettingsUseCase
import com.miko.glasslayer.transsion.domain.usecase.RequestHookReportUseCase
import com.miko.glasslayer.transsion.domain.usecase.RestartSystemUiUseCase
import com.miko.glasslayer.transsion.domain.usecase.SaveReportUseCase
import com.miko.glasslayer.transsion.domain.usecase.SetBatterySaverActionUseCase
import com.miko.glasslayer.transsion.domain.usecase.SetLevelUseCase
import com.miko.glasslayer.transsion.domain.usecase.SetPerformanceModeUseCase
import com.miko.glasslayer.transsion.domain.usecase.SetStyleUseCase
import com.miko.glasslayer.transsion.domain.usecase.SetBatterySaverBackgroundUseCase
import com.miko.glasslayer.transsion.domain.usecase.SetThermalActionUseCase
import com.miko.glasslayer.transsion.domain.usecase.SetToggleUseCase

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
