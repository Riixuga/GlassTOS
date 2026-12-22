package com.miko.ghost.ui.settings

import androidx.annotation.StringRes
import com.miko.ghost.R
import com.miko.ghost.domain.model.GlassLevel
import com.miko.ghost.domain.model.StyleParam

@StringRes
internal fun levelLabel(level: GlassLevel): Int = when (level) {
    GlassLevel.TILE_TINT -> R.string.level_tile_tint
    GlassLevel.ACTIVE_TILE_TINT -> R.string.level_active_tile_tint
    GlassLevel.FOOTER_TINT -> R.string.level_footer_tint
    GlassLevel.ACTIVE_FOOTER_TINT -> R.string.level_active_footer_tint
    GlassLevel.BRIGHTNESS_TINT -> R.string.level_brightness_tint
    GlassLevel.ACTIVE_BRIGHTNESS_TINT -> R.string.level_active_brightness_tint
    GlassLevel.MEDIA_TINT -> R.string.level_media_tint
    GlassLevel.BACKGROUND_DIM -> R.string.level_background_dim
    GlassLevel.BACKGROUND_BLUR -> R.string.level_background_blur
    GlassLevel.WALLPAPER_DIM -> R.string.level_wallpaper_dim
    GlassLevel.NOTIFICATION_TINT -> R.string.level_notification_tint
    GlassLevel.DOCK_TINT -> R.string.level_dock_tint
    GlassLevel.DOCK_CORNER -> R.string.level_dock_corner
    GlassLevel.FOLDER_TINT -> R.string.level_folder_tint
    GlassLevel.ICON_TINT -> R.string.level_icon_tint
    GlassLevel.LAUNCHER_SEARCH_TINT -> R.string.level_launcher_search_tint
    GlassLevel.LAUNCHER_CLOCK_TINT -> R.string.level_launcher_clock_tint
    GlassLevel.LAUNCHER_SUGGESTIONS_TINT -> R.string.level_launcher_suggestions_tint
    GlassLevel.LAUNCHER_APP_LIBRARY_TINT -> R.string.level_launcher_app_library_tint
    GlassLevel.LAUNCHER_SHADE_DIM -> R.string.level_launcher_shade_dim
    GlassLevel.QUICK_TILES_DIM -> R.string.level_quick_tiles_dim
    GlassLevel.LAUNCHER_DIM -> R.string.level_launcher_dim
    GlassLevel.LOCKSCREEN_NOTIFICATIONS_DIM -> R.string.level_lockscreen_notifications_dim
    GlassLevel.HEADS_UP_DIM -> R.string.level_heads_up_dim
    GlassLevel.LOCKSCREEN_MEDIA_DIM -> R.string.level_lockscreen_media_dim
    GlassLevel.LAUNCHER_WIDGETS_TINT -> R.string.level_launcher_widgets_tint
    GlassLevel.NOTIFICATION_FOOTER_TINT -> R.string.level_notification_footer_tint
    GlassLevel.HEADS_UP_TINT -> R.string.level_heads_up_tint
    GlassLevel.LOCKSCREEN_NOTIFICATION_TINT -> R.string.level_notification_tint
    GlassLevel.LOCKSCREEN_PILL_TINT -> R.string.level_lockscreen_pill_tint
    GlassLevel.LOCKSCREEN_SHORTCUT_TINT -> R.string.level_shortcut_tint
    GlassLevel.LOCKSCREEN_CLOCK_TINT -> R.string.level_lockscreen_clock_tint
    GlassLevel.LOCKSCREEN_CLOCK_SATURATION -> R.string.level_lockscreen_clock_saturation
    GlassLevel.FINGERPRINT_TINT -> R.string.level_fingerprint_tint
    GlassLevel.BOUNCER_TINT -> R.string.level_bouncer_tint
    GlassLevel.BOUNCER_ACCENT_TINT -> R.string.level_keyboard_accent_tint
    GlassLevel.VOLUME_TINT -> R.string.level_volume_tint
    GlassLevel.VOLUME_SLIDER_TINT -> R.string.level_brightness_tint
    GlassLevel.ACTIVE_VOLUME_SLIDER_TINT -> R.string.level_active_volume_tint
    GlassLevel.POWER_MENU_TINT -> R.string.level_volume_tint
    GlassLevel.POWER_MENU_BUTTON_TINT -> R.string.level_power_menu_button_tint
    GlassLevel.POWER_MENU_ACCENT_TINT -> R.string.level_power_menu_accent_tint
    GlassLevel.SWITCH_TINT -> R.string.level_brightness_tint
    GlassLevel.SLIDER_TINT -> R.string.level_brightness_tint
    GlassLevel.ACTIVE_SLIDER_TINT -> R.string.level_active_brightness_tint
    GlassLevel.VOLUME_PANEL_TINT -> R.string.level_volume_tint
    GlassLevel.VOLUME_PANEL_BUTTON_TINT -> R.string.level_power_menu_button_tint
    GlassLevel.ACTIVE_VOLUME_PANEL_BUTTON_TINT -> R.string.level_active_button_tint
    GlassLevel.VOLUME_PANEL_SLIDER_TINT -> R.string.level_brightness_tint
    GlassLevel.ACTIVE_VOLUME_PANEL_SLIDER_TINT -> R.string.level_active_brightness_tint
    GlassLevel.DIALOG_TINT -> R.string.level_volume_tint
    GlassLevel.DIALOG_BUTTON_TINT -> R.string.level_power_menu_button_tint
    GlassLevel.DIALOG_ACCENT_TINT -> R.string.level_power_menu_accent_tint
    GlassLevel.DIALOG_ACTIVE_TINT -> R.string.level_active_item_tint
    GlassLevel.TOAST_TINT -> R.string.level_toast_tint
    GlassLevel.BACK_GESTURE_TINT -> R.string.level_back_gesture_tint
    GlassLevel.BUTTON_TINT -> R.string.level_button_tint
    GlassLevel.STATUS_BAR_CHIP_TINT -> R.string.level_chip_tint
    GlassLevel.TRANSITION_TINT -> R.string.level_transition_tint
    GlassLevel.SETTINGS_CARD_TINT -> R.string.level_settings_card_tint
    GlassLevel.SETTINGS_ICON_TINT -> R.string.level_settings_icon_tint
    GlassLevel.SETTINGS_ACCENT_TINT -> R.string.level_settings_accent_tint
    GlassLevel.INSTALLER_DIALOG_TINT -> R.string.level_installer_dialog_tint
    GlassLevel.KEYBOARD_TINT -> R.string.level_keyboard_tint
    GlassLevel.KEYBOARD_KEY_TINT -> R.string.level_keyboard_key_tint
    GlassLevel.KEYBOARD_ACCENT_TINT -> R.string.level_keyboard_accent_tint
    GlassLevel.UNLOCK_RIPPLE_DURATION -> R.string.level_ripple_duration
    GlassLevel.UNLOCK_RIPPLE_STRENGTH -> R.string.level_ripple_strength
    GlassLevel.UNLOCK_RIPPLE_SPEED -> R.string.level_ripple_speed
    GlassLevel.ISLAND_OFFSET -> R.string.level_island_offset
    GlassLevel.FONT_OPACITY -> R.string.level_font_opacity
}

@StringRes
internal fun styleLabel(param: StyleParam): Int = when (param) {
    StyleParam.BLUR_RADIUS -> R.string.level_blur
    StyleParam.REFRACTION -> R.string.level_refraction
    StyleParam.REFLECTION -> R.string.level_reflection
    StyleParam.RIM -> R.string.level_rim
    StyleParam.SHADOW -> R.string.level_shadow
}
