package com.miko.glasslayer.transsion.ui.settings

import androidx.compose.ui.graphics.Color
import com.miko.glasslayer.transsion.domain.model.ModuleStatus
import com.miko.glasslayer.transsion.ui.theme.Negative
import com.miko.glasslayer.transsion.ui.theme.Warning

internal fun ModuleStatus.issueColor(): Color? = when {
    !frameworkActive || safeMode -> Negative
    restartNeeded -> Warning
    else -> null
}
