package com.miko.glasslayer.transsion.ui.navigation

import androidx.navigation3.runtime.NavKey
import com.miko.glasslayer.transsion.ui.settings.GlassPage
import kotlinx.serialization.Serializable

@Serializable
data class PageRoute(val page: GlassPage) : NavKey
