package com.miko.ghost.ui.licenses

import com.miko.ghost.domain.model.License

data class LicensesUiState(
    val licenses: List<License> = emptyList()
)
