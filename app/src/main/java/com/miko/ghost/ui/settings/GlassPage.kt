package com.miko.ghost.ui.settings

import androidx.annotation.StringRes
import com.miko.ghost.R
import com.miko.ghost.domain.model.GlassLevel
import com.miko.ghost.domain.model.GlassSurface
import com.miko.ghost.domain.model.GlassToggle
import com.miko.ghost.domain.model.StyleParam

enum class GlassPage(
    @param:StringRes val title: Int,
    @param:StringRes val pageTitle: Int,
    @param:StringRes val summary: Int,
    val toggle: GlassToggle?,
    val surface: GlassSurface?,
    val hasStyle: Boolean,
    val levels: List<GlassLevel>,
    val styleParams: List<StyleParam> = StyleParam.entries,
    val options: List<GlassToggle> = emptyList(),
    val motion: List<GlassLevel> = emptyList(),
    val position: List<GlassLevel> = emptyList(),
    val preview: Boolean = false
) {

    STYLE(R.string.page_style, R.string.page_style_title, R.string.page_style_summary, null, null, true, listOf(GlassLevel.QUICK_TILES_DIM, GlassLevel.LAUNCHER_DIM)),
    PERFORMANCE(R.string.page_performance, R.string.page_performance, R.string.page_performance_summary, null, null, false, emptyList()),
    BACKGROUND(
        R.string.mod_background,
        R.string.page_background_title,
        R.string.mod_background_summary,
        GlassToggle.SHADE_BACKGROUND,
        null,
        false,
        listOf(GlassLevel.BACKGROUND_DIM, GlassLevel.BACKGROUND_BLUR)
    ),
    WALLPAPER_DIM(
        R.string.mod_wallpaper_dim,
        R.string.page_wallpaper_dim_title,
        R.string.mod_wallpaper_dim_summary,
        GlassToggle.WALLPAPER_DIM,
        null,
        false,
        listOf(GlassLevel.WALLPAPER_DIM)
    ),
    TILES(
        R.string.mod_tiles,
        R.string.page_tiles_title,
        R.string.mod_tiles_summary,
        GlassToggle.TILES,
        GlassSurface.TILES,
        true,
        listOf(GlassLevel.TILE_TINT, GlassLevel.ACTIVE_TILE_TINT)
    ),
    FOOTER(
        R.string.mod_footer,
        R.string.page_footer_title,
        R.string.mod_footer_summary,
        GlassToggle.FOOTER,
        GlassSurface.FOOTER,
        true,
        listOf(GlassLevel.FOOTER_TINT, GlassLevel.ACTIVE_FOOTER_TINT)
    ),
    BRIGHTNESS(
        R.string.mod_brightness,
        R.string.page_brightness_title,
        R.string.mod_brightness_summary,
        GlassToggle.BRIGHTNESS,
        GlassSurface.BRIGHTNESS,
        true,
        listOf(GlassLevel.BRIGHTNESS_TINT, GlassLevel.ACTIVE_BRIGHTNESS_TINT)
    ),
    MEDIA(
        R.string.mod_media,
        R.string.page_media_title,
        R.string.mod_media_summary,
        GlassToggle.MEDIA,
        GlassSurface.MEDIA,
        true,
        listOf(GlassLevel.MEDIA_TINT, GlassLevel.LOCKSCREEN_MEDIA_DIM)
    ),
    NOTIFICATIONS(
        R.string.mod_notifications,
        R.string.page_notifications_title,
        R.string.mod_notifications_summary,
        GlassToggle.NOTIFICATIONS,
        GlassSurface.NOTIFICATIONS,
        true,
        listOf(GlassLevel.NOTIFICATION_TINT, GlassLevel.NOTIFICATION_FOOTER_TINT)
    ),
    HEADS_UP(
        R.string.mod_heads_up,
        R.string.page_heads_up_title,
        R.string.mod_heads_up_summary,
        GlassToggle.HEADS_UP,
        GlassSurface.HEADS_UP,
        true,
        listOf(GlassLevel.HEADS_UP_TINT, GlassLevel.HEADS_UP_DIM)
    ),
    LOCKSCREEN_NOTIFICATIONS(
        R.string.mod_lockscreen_notifications,
        R.string.page_lockscreen_notifications_title,
        R.string.mod_lockscreen_notifications_summary,
        GlassToggle.LOCKSCREEN_NOTIFICATIONS,
        GlassSurface.LOCKSCREEN_NOTIFICATIONS,
        true,
        listOf(GlassLevel.LOCKSCREEN_NOTIFICATION_TINT, GlassLevel.LOCKSCREEN_NOTIFICATIONS_DIM)
    ),
    LOCKSCREEN_PILL(
        R.string.mod_lockscreen_pill,
        R.string.page_lockscreen_pill_title,
        R.string.mod_lockscreen_pill_summary,
        GlassToggle.LOCKSCREEN_PILL,
        GlassSurface.LOCKSCREEN_PILL,
        true,
        listOf(GlassLevel.LOCKSCREEN_PILL_TINT)
    ),
    LOCKSCREEN_SHORTCUTS(
        R.string.mod_lockscreen_shortcuts,
        R.string.page_lockscreen_shortcuts_title,
        R.string.mod_lockscreen_shortcuts_summary,
        GlassToggle.LOCKSCREEN_SHORTCUTS,
        GlassSurface.LOCKSCREEN_SHORTCUTS,
        true,
        listOf(GlassLevel.LOCKSCREEN_SHORTCUT_TINT)
    ),
    LOCKSCREEN_CLOCK(
        R.string.mod_lockscreen_clock,
        R.string.page_lockscreen_clock_title,
        R.string.mod_lockscreen_clock_summary,
        GlassToggle.LOCKSCREEN_CLOCK,
        GlassSurface.LOCKSCREEN_CLOCK,
        true,
        listOf(GlassLevel.LOCKSCREEN_CLOCK_TINT, GlassLevel.LOCKSCREEN_CLOCK_SATURATION),
        listOf(StyleParam.BLUR_RADIUS, StyleParam.REFRACTION, StyleParam.REFLECTION, StyleParam.RIM, StyleParam.SHADOW)
    ),
    FINGERPRINT(
        R.string.mod_fingerprint,
        R.string.page_fingerprint_title,
        R.string.mod_fingerprint_summary,
        GlassToggle.FINGERPRINT,
        GlassSurface.FINGERPRINT,
        true,
        listOf(GlassLevel.FINGERPRINT_TINT)
    ),
    BOUNCER(
        R.string.mod_bouncer,
        R.string.page_bouncer_title,
        R.string.mod_bouncer_summary,
        GlassToggle.BOUNCER,
        GlassSurface.BOUNCER,
        true,
        listOf(GlassLevel.BOUNCER_TINT, GlassLevel.BOUNCER_ACCENT_TINT)
    ),
    VOLUME(
        R.string.mod_volume,
        R.string.page_volume_title,
        R.string.mod_volume_summary,
        GlassToggle.VOLUME,
        GlassSurface.VOLUME,
        true,
        listOf(GlassLevel.VOLUME_TINT, GlassLevel.VOLUME_SLIDER_TINT, GlassLevel.ACTIVE_VOLUME_SLIDER_TINT)
    ),
    POWER_MENU(
        R.string.mod_power_menu,
        R.string.page_power_menu_title,
        R.string.mod_power_menu_summary,
        GlassToggle.POWER_MENU,
        GlassSurface.POWER_MENU,
        true,
        listOf(GlassLevel.POWER_MENU_TINT, GlassLevel.POWER_MENU_BUTTON_TINT, GlassLevel.POWER_MENU_ACCENT_TINT)
    ),
    UNLOCK_RIPPLE(
        R.string.mod_unlock_ripple,
        R.string.page_unlock_ripple_title,
        R.string.mod_unlock_ripple_summary,
        GlassToggle.UNLOCK_RIPPLE,
        null,
        false,
        emptyList(),
        options = listOf(GlassToggle.CHARGING_RIPPLE),
        motion = listOf(GlassLevel.UNLOCK_RIPPLE_DURATION, GlassLevel.UNLOCK_RIPPLE_STRENGTH, GlassLevel.UNLOCK_RIPPLE_SPEED)
    ),
    SWITCHES(
        R.string.mod_switches,
        R.string.page_switches_title,
        R.string.mod_switches_summary,
        GlassToggle.SWITCHES,
        GlassSurface.SWITCHES,
        true,
        listOf(GlassLevel.SWITCH_TINT),
        options = listOf(GlassToggle.SWITCH_PRESS)
    ),
    SLIDERS(
        R.string.mod_sliders,
        R.string.page_sliders_title,
        R.string.mod_sliders_summary,
        GlassToggle.SLIDERS,
        GlassSurface.SLIDERS,
        false,
        emptyList()
    ),
    VOLUME_PANEL(
        R.string.mod_volume_panel,
        R.string.page_volume_panel_title,
        R.string.mod_volume_panel_summary,
        GlassToggle.VOLUME_PANEL,
        GlassSurface.VOLUME_PANEL,
        true,
        listOf(GlassLevel.VOLUME_PANEL_TINT, GlassLevel.VOLUME_PANEL_BUTTON_TINT, GlassLevel.ACTIVE_VOLUME_PANEL_BUTTON_TINT, GlassLevel.VOLUME_PANEL_SLIDER_TINT, GlassLevel.ACTIVE_VOLUME_PANEL_SLIDER_TINT)
    ),
    DIALOGS(
        R.string.mod_dialogs,
        R.string.page_dialogs_title,
        R.string.mod_dialogs_summary,
        GlassToggle.DIALOGS,
        GlassSurface.DIALOGS,
        true,
        listOf(GlassLevel.DIALOG_TINT, GlassLevel.DIALOG_BUTTON_TINT, GlassLevel.DIALOG_ACCENT_TINT, GlassLevel.DIALOG_ACTIVE_TINT)
    ),
    BUTTONS(
        R.string.mod_buttons,
        R.string.page_buttons_title,
        R.string.mod_buttons_summary,
        GlassToggle.BUTTONS,
        GlassSurface.BUTTONS,
        true,
        listOf(GlassLevel.BUTTON_TINT),
        options = listOf(GlassToggle.BUTTON_PRESS)
    ),
    BACK_GESTURE(
        R.string.mod_back_gesture,
        R.string.page_back_gesture_title,
        R.string.mod_back_gesture_summary,
        GlassToggle.BACK_GESTURE,
        GlassSurface.BACK_GESTURE,
        true,
        listOf(GlassLevel.BACK_GESTURE_TINT)
    ),
    TOASTS(
        R.string.mod_toasts,
        R.string.page_toasts_title,
        R.string.mod_toasts_summary,
        GlassToggle.TOASTS,
        GlassSurface.TOASTS,
        true,
        listOf(GlassLevel.TOAST_TINT)
    ),
    STATUS_BAR_CHIPS(
        R.string.mod_status_bar_chips,
        R.string.page_status_bar_chips_title,
        R.string.mod_status_bar_chips_summary,
        GlassToggle.STATUS_BAR_CHIPS,
        GlassSurface.STATUS_BAR_CHIPS,
        true,
        listOf(GlassLevel.STATUS_BAR_CHIP_TINT)
    ),
    TRANSITIONS(
        R.string.mod_transitions,
        R.string.page_transitions_title,
        R.string.mod_transitions_summary,
        GlassToggle.TRANSITIONS,
        GlassSurface.TRANSITIONS,
        true,
        listOf(GlassLevel.TRANSITION_TINT)
    ),
    SETTINGS_CARDS(
        R.string.mod_settings_cards,
        R.string.page_settings_cards_title,
        R.string.mod_settings_cards_summary,
        GlassToggle.SETTINGS_CARDS,
        GlassSurface.SETTINGS_CARDS,
        true,
        listOf(GlassLevel.SETTINGS_CARD_TINT, GlassLevel.SETTINGS_ACCENT_TINT, GlassLevel.SETTINGS_ICON_TINT),
        listOf(StyleParam.REFLECTION, StyleParam.RIM, StyleParam.SHADOW)
    ),
    INSTALLER_DIALOGS(
        R.string.mod_installer_dialogs,
        R.string.page_installer_dialogs_title,
        R.string.mod_installer_dialogs_summary,
        GlassToggle.INSTALLER_DIALOGS,
        GlassSurface.INSTALLER_DIALOGS,
        true,
        listOf(GlassLevel.INSTALLER_DIALOG_TINT),
        listOf(StyleParam.BLUR_RADIUS, StyleParam.REFLECTION, StyleParam.RIM)
    ),
    KEYBOARD(
        R.string.mod_keyboard,
        R.string.page_keyboard_title,
        R.string.mod_keyboard_summary,
        GlassToggle.KEYBOARD,
        GlassSurface.KEYBOARD,
        true,
        listOf(GlassLevel.KEYBOARD_TINT, GlassLevel.KEYBOARD_KEY_TINT, GlassLevel.KEYBOARD_ACCENT_TINT),
        listOf(StyleParam.BLUR_RADIUS, StyleParam.REFLECTION, StyleParam.RIM)
    ),
    LAUNCHER(
        R.string.mod_launcher,
        R.string.page_launcher_title,
        R.string.mod_launcher_summary,
        null,
        GlassSurface.LAUNCHER,
        true,
        // Dimming of the home screen while the notification shade is open, never on the lockscreen.
        listOf(GlassLevel.LAUNCHER_SHADE_DIM),
        options = listOf(GlassToggle.LAUNCHER_ICONS)
    ),
    DOCK(
        R.string.mod_dock,
        R.string.page_dock_title,
        R.string.mod_dock_summary,
        GlassToggle.LAUNCHER_DOCK,
        GlassSurface.DOCK,
        true,
        listOf(GlassLevel.DOCK_TINT, GlassLevel.DOCK_CORNER)
    ),
    FOLDER(
        R.string.mod_folder,
        R.string.page_folder_title,
        R.string.mod_folder_summary,
        GlassToggle.LAUNCHER_FOLDER,
        GlassSurface.FOLDER,
        true,
        listOf(GlassLevel.FOLDER_TINT),
        // Folder tiles draw no border, so only blur, refraction, reflection and shadow do anything.
        listOf(StyleParam.BLUR_RADIUS, StyleParam.REFRACTION, StyleParam.REFLECTION, StyleParam.RIM, StyleParam.SHADOW)
    ),
    ICONS(
        R.string.mod_icons,
        R.string.page_icons_title,
        R.string.mod_icons_summary,
        GlassToggle.LAUNCHER_ICONS,
        GlassSurface.ICONS,
        // XOS only supplies the tile path; the glass inside it is drawn by the module, so every style slider
        // applies here as well (blur, refraction, reflection, rim, shadow).
        true,
        listOf(GlassLevel.ICON_TINT)
    ),
    LAUNCHER_SEARCH(
        R.string.mod_launcher_search,
        R.string.page_launcher_search_title,
        R.string.mod_launcher_search_summary,
        GlassToggle.LAUNCHER_SEARCH,
        GlassSurface.LAUNCHER_SEARCH,
        true,
        listOf(GlassLevel.LAUNCHER_SEARCH_TINT)
    ),
    LAUNCHER_WIDGETS(
        R.string.mod_launcher_widgets,
        R.string.page_launcher_widgets_title,
        R.string.mod_launcher_widgets_summary,
        GlassToggle.LAUNCHER_WIDGETS,
        GlassSurface.LAUNCHER_WIDGETS,
        true,
        listOf(GlassLevel.LAUNCHER_WIDGETS_TINT)
    ),
    LAUNCHER_APP_LIBRARY(
        R.string.mod_launcher_app_library,
        R.string.page_launcher_app_library_title,
        R.string.mod_launcher_app_library_summary,
        GlassToggle.LAUNCHER_APP_LIBRARY,
        GlassSurface.LAUNCHER_APP_LIBRARY,
        true,
        listOf(GlassLevel.LAUNCHER_APP_LIBRARY_TINT)
    ),
    FONT_OPACITY(
        R.string.mod_font_opacity,
        R.string.page_font_opacity_title,
        R.string.mod_font_opacity_summary,
        null,
        null,
        false,
        listOf(GlassLevel.FONT_OPACITY)
    ),
    IOS_TILES(
        R.string.mod_ios_tiles,
        R.string.page_ios_tiles_title,
        R.string.mod_ios_tiles_summary,
        GlassToggle.IOS_TILES,
        null,
        false,
        emptyList(),
        options = listOf(GlassToggle.IOS_TILES_FOLDER),
        preview = true
    ),
    DYNAMIC_ISLAND(
        R.string.mod_dynamic_island,
        R.string.page_dynamic_island_title,
        R.string.mod_dynamic_island_summary,
        GlassToggle.DYNAMIC_ISLAND,
        null,
        false,
        emptyList(),
        options = listOf(GlassToggle.ISLAND_LANDSCAPE),
        position = listOf(GlassLevel.ISLAND_OFFSET)
    );

    val hasSettings: Boolean
        get() = hasStyle || levels.isNotEmpty() || options.isNotEmpty() || motion.isNotEmpty() || position.isNotEmpty() || preview
}
