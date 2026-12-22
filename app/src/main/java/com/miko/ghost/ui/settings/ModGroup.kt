package com.miko.ghost.ui.settings

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import com.miko.ghost.R

enum class ModGroup(@param:StringRes val title: Int, @param:DrawableRes val icon: Int, val pages: List<GlassPage>) {
    QUICK_SETTINGS(
        R.string.group_quick_settings,
        R.drawable.ic_section_quick_settings,
        listOf(GlassPage.BACKGROUND, GlassPage.TILES, GlassPage.IOS_TILES, GlassPage.FONT_OPACITY, GlassPage.FOOTER, GlassPage.VOLUME)
    ),
    NOTIFICATIONS(
        R.string.group_notifications,
        R.drawable.ic_section_notifications,
        listOf(GlassPage.NOTIFICATIONS, GlassPage.HEADS_UP, GlassPage.MEDIA)
    ),
    DYNAMIC_ISLAND(
        R.string.group_dynamic_island,
        R.drawable.ic_section_island,
        listOf(GlassPage.DYNAMIC_ISLAND)
    ),
    LOCKSCREEN(
        R.string.group_lockscreen,
        R.drawable.ic_section_lockscreen,
        listOf(GlassPage.LOCKSCREEN_CLOCK, GlassPage.LOCKSCREEN_NOTIFICATIONS, GlassPage.LOCKSCREEN_PILL)
    ),
    WALLPAPER(
        R.string.group_wallpaper,
        R.drawable.ic_section_wallpaper,
        listOf(GlassPage.WALLPAPER_DIM)
    ),
    LAUNCHER(
        R.string.group_launcher,
        R.drawable.ic_section_system_apps,
        listOf(
            GlassPage.LAUNCHER,
            GlassPage.DOCK,
            GlassPage.FOLDER,
            GlassPage.ICONS,
            GlassPage.LAUNCHER_SEARCH,
            GlassPage.LAUNCHER_WIDGETS,
            GlassPage.LAUNCHER_APP_LIBRARY
        )
    )
}
