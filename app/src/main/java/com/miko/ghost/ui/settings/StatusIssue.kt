package com.miko.ghost.ui.settings

import androidx.compose.ui.graphics.Color
import com.miko.ghost.domain.model.ModuleStatus
import com.miko.ghost.ui.theme.Negative
import com.miko.ghost.ui.theme.Warning

internal fun ModuleStatus.issueColor(): Color? = when {
    !frameworkActive || safeMode -> Negative
    restartNeeded -> Warning
    else -> null
}
