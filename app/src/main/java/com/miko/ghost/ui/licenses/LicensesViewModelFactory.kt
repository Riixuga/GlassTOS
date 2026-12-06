package com.miko.ghost.ui.licenses

import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.miko.ghost.di.AppContainer

fun licensesViewModelFactory(container: AppContainer): ViewModelProvider.Factory = viewModelFactory {
    initializer { LicensesViewModel(container.getLicenses) }
}
