package com.miko.glasslayer.transsion.ui.licenses

import com.miko.glasslayer.transsion.domain.model.License

data class LicensesUiState(
    val licenses: List<License> = emptyList()
)
