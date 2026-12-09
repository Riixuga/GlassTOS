package com.miko.ghost.ui.settings

import androidx.annotation.StringRes
import com.miko.ghost.R
import com.miko.ghost.domain.model.GlassToggle

@StringRes
internal fun optionTitle(option: GlassToggle): Int = when (option) {
    GlassToggle.SWITCH_PRESS -> R.string.option_switch_press
    GlassToggle.BUTTON_PRESS -> R.string.option_button_press
    GlassToggle.CHARGING_RIPPLE -> R.string.option_charging_ripple
    GlassToggle.LAUNCHER_SUGGESTIONS_CONTENT_BLUR -> R.string.option_launcher_suggestions_content_blur
    GlassToggle.ISLAND_LANDSCAPE -> R.string.option_island_landscape
    GlassToggle.ALBUM_ART_WALLPAPER -> R.string.option_album_art_wallpaper
    else -> R.string.page_enabled
}

@StringRes
internal fun optionSummary(option: GlassToggle): Int = when (option) {
    GlassToggle.SWITCH_PRESS -> R.string.option_switch_press_summary
    GlassToggle.BUTTON_PRESS -> R.string.option_button_press_summary
    GlassToggle.CHARGING_RIPPLE -> R.string.option_charging_ripple_summary
    GlassToggle.LAUNCHER_SUGGESTIONS_CONTENT_BLUR -> R.string.option_launcher_suggestions_content_blur_summary
    GlassToggle.ISLAND_LANDSCAPE -> R.string.option_island_landscape_summary
    GlassToggle.ALBUM_ART_WALLPAPER -> R.string.option_album_art_wallpaper_summary
    else -> R.string.page_enabled
}
