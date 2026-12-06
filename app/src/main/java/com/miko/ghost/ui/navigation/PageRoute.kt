package com.miko.ghost.ui.navigation

import androidx.navigation3.runtime.NavKey
import com.miko.ghost.ui.settings.GlassPage
import kotlinx.serialization.Serializable

@Serializable
data class PageRoute(val page: GlassPage) : NavKey
