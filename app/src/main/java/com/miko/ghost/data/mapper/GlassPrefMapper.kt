package com.miko.ghost.data.mapper

import com.miko.ghost.data.source.PrefKeys
import com.miko.ghost.domain.model.GlassLevel
import com.miko.ghost.domain.model.GlassSurface
import com.miko.ghost.domain.model.GlassToggle
import com.miko.ghost.domain.model.StyleParam

object GlassPrefMapper {

    fun key(toggle: GlassToggle): String = when (toggle) {
        GlassToggle.ENABLED -> PrefKeys.ENABLED
        GlassToggle.TILES -> PrefKeys.TILES
        GlassToggle.FOOTER -> PrefKeys.FOOTER
        GlassToggle.BRIGHTNESS -> PrefKeys.BRIGHTNESS
        GlassToggle.MEDIA -> PrefKeys.MEDIA
        GlassToggle.SHADE_BACKGROUND -> PrefKeys.SHADE_BACKGROUND
        GlassToggle.WALLPAPER_DIM -> PrefKeys.WALLPAPER_DIM
        GlassToggle.NOTIFICATIONS -> PrefKeys.NOTIFICATIONS
        GlassToggle.HEADS_UP -> PrefKeys.HEADS_UP
        GlassToggle.LOCKSCREEN_NOTIFICATIONS -> PrefKeys.LOCKSCREEN_NOTIFICATIONS
        GlassToggle.LOCKSCREEN_PILL -> PrefKeys.LOCKSCREEN_PILL
        GlassToggle.LOCKSCREEN_SHORTCUTS -> PrefKeys.LOCKSCREEN_SHORTCUTS
        GlassToggle.LOCKSCREEN_CLOCK -> PrefKeys.LOCKSCREEN_CLOCK
        GlassToggle.FINGERPRINT -> PrefKeys.FINGERPRINT
        GlassToggle.BOUNCER -> PrefKeys.BOUNCER
        GlassToggle.VOLUME -> PrefKeys.VOLUME
        GlassToggle.POWER_MENU -> PrefKeys.POWER_MENU
        GlassToggle.SWITCHES -> PrefKeys.SWITCHES
        GlassToggle.SLIDERS -> PrefKeys.SLIDERS
        GlassToggle.BUTTONS -> PrefKeys.BUTTONS
        GlassToggle.VOLUME_PANEL -> PrefKeys.VOLUME_PANEL
        GlassToggle.DIALOGS -> PrefKeys.DIALOGS
        GlassToggle.TOASTS -> PrefKeys.TOASTS
        GlassToggle.BACK_GESTURE -> PrefKeys.BACK_GESTURE
        GlassToggle.STATUS_BAR_CHIPS -> PrefKeys.STATUS_BAR_CHIPS
        GlassToggle.TRANSITIONS -> PrefKeys.TRANSITIONS
        GlassToggle.SETTINGS_CARDS -> PrefKeys.SETTINGS_CARDS
        GlassToggle.INSTALLER_DIALOGS -> PrefKeys.INSTALLER_DIALOGS
        GlassToggle.KEYBOARD -> PrefKeys.KEYBOARD
        GlassToggle.UNLOCK_RIPPLE -> PrefKeys.UNLOCK_RIPPLE
        GlassToggle.CHARGING_RIPPLE -> PrefKeys.CHARGING_RIPPLE
        GlassToggle.SWITCH_PRESS -> PrefKeys.SWITCH_PRESS
        GlassToggle.BUTTON_PRESS -> PrefKeys.BUTTON_PRESS
        GlassToggle.LAUNCHER_SUGGESTIONS_CONTENT_BLUR -> PrefKeys.LAUNCHER_SUGGESTIONS_CONTENT_BLUR
        GlassToggle.LAUNCHER_DOCK -> PrefKeys.DOCK
        GlassToggle.LAUNCHER_FOLDER -> PrefKeys.FOLDER
        GlassToggle.LAUNCHER_ICONS -> PrefKeys.ICONS
        GlassToggle.LAUNCHER_SEARCH -> PrefKeys.LAUNCHER_SEARCH
        GlassToggle.LAUNCHER_CLOCK -> PrefKeys.LAUNCHER_CLOCK
        GlassToggle.LAUNCHER_SUGGESTIONS -> PrefKeys.LAUNCHER_SUGGESTIONS
        GlassToggle.LAUNCHER_WIDGETS -> PrefKeys.LAUNCHER_WIDGETS
        GlassToggle.LAUNCHER_APP_LIBRARY -> PrefKeys.LAUNCHER_APP_LIBRARY
        GlassToggle.DYNAMIC_ISLAND -> PrefKeys.DYNAMIC_ISLAND
        GlassToggle.ISLAND_LANDSCAPE -> PrefKeys.ISLAND_LANDSCAPE
        GlassToggle.IOS_TILES -> PrefKeys.IOS_TILES
        GlassToggle.IOS_TILES_FOLDER -> PrefKeys.IOS_TILES_FOLDER
    }

    fun default(toggle: GlassToggle): Boolean = when (toggle) {
        GlassToggle.ENABLED -> PrefKeys.DEFAULT_ENABLED
        GlassToggle.WALLPAPER_DIM -> true
        GlassToggle.DYNAMIC_ISLAND, GlassToggle.ISLAND_LANDSCAPE -> PrefKeys.DEFAULT_ISLAND
        GlassToggle.IOS_TILES -> PrefKeys.DEFAULT_IOS_TILES
        GlassToggle.IOS_TILES_FOLDER -> PrefKeys.DEFAULT_IOS_TILES_FOLDER
        GlassToggle.LOCKSCREEN_NOTIFICATIONS, GlassToggle.LOCKSCREEN_PILL, GlassToggle.LOCKSCREEN_SHORTCUTS, GlassToggle.LOCKSCREEN_CLOCK, GlassToggle.FINGERPRINT, GlassToggle.BOUNCER -> PrefKeys.DEFAULT_LOCKSCREEN
        else -> PrefKeys.DEFAULT_MODULE
    }

    fun key(level: GlassLevel): String = when (level) {
        GlassLevel.TILE_TINT -> PrefKeys.TILE_TINT
        GlassLevel.ACTIVE_TILE_TINT -> PrefKeys.ACTIVE_TILE_TINT
        GlassLevel.FOOTER_TINT -> PrefKeys.FOOTER_TINT
        GlassLevel.ACTIVE_FOOTER_TINT -> PrefKeys.ACTIVE_FOOTER_TINT
        GlassLevel.BRIGHTNESS_TINT -> PrefKeys.BRIGHTNESS_TINT
        GlassLevel.ACTIVE_BRIGHTNESS_TINT -> PrefKeys.ACTIVE_BRIGHTNESS_TINT
        GlassLevel.MEDIA_TINT -> PrefKeys.MEDIA_TINT
        GlassLevel.BACKGROUND_DIM -> PrefKeys.BACKGROUND_DIM
        GlassLevel.BACKGROUND_BLUR -> PrefKeys.BACKGROUND_BLUR
        GlassLevel.WALLPAPER_DIM -> PrefKeys.WALLPAPER_DIM_AMOUNT
        GlassLevel.NOTIFICATION_TINT -> PrefKeys.NOTIFICATION_TINT
        GlassLevel.DOCK_TINT -> PrefKeys.DOCK_TINT
        GlassLevel.DOCK_CORNER -> PrefKeys.DOCK_CORNER
        GlassLevel.FOLDER_TINT -> PrefKeys.FOLDER_TINT
        GlassLevel.ICON_TINT -> PrefKeys.ICONS_TINT
        GlassLevel.LAUNCHER_SEARCH_TINT -> PrefKeys.LAUNCHER_SEARCH_TINT
        GlassLevel.LAUNCHER_CLOCK_TINT -> PrefKeys.LAUNCHER_CLOCK_TINT
        GlassLevel.LAUNCHER_SUGGESTIONS_TINT -> PrefKeys.LAUNCHER_SUGGESTIONS_TINT
        GlassLevel.LAUNCHER_APP_LIBRARY_TINT -> PrefKeys.LAUNCHER_APP_LIBRARY_TINT
        GlassLevel.LAUNCHER_SHADE_DIM -> PrefKeys.LAUNCHER_SHADE_DIM
        GlassLevel.QUICK_TILES_DIM -> PrefKeys.QUICK_TILES_DIM
        GlassLevel.LAUNCHER_DIM -> PrefKeys.LAUNCHER_DIM
        GlassLevel.LOCKSCREEN_NOTIFICATIONS_DIM -> PrefKeys.LOCKSCREEN_NOTIFICATIONS_DIM
        GlassLevel.HEADS_UP_DIM -> PrefKeys.HEADS_UP_DIM
        GlassLevel.LOCKSCREEN_MEDIA_DIM -> PrefKeys.LOCKSCREEN_MEDIA_DIM
        GlassLevel.LAUNCHER_WIDGETS_TINT -> PrefKeys.LAUNCHER_WIDGETS_TINT
        GlassLevel.NOTIFICATION_FOOTER_TINT -> PrefKeys.NOTIFICATION_FOOTER_TINT
        GlassLevel.HEADS_UP_TINT -> PrefKeys.HEADS_UP_TINT
        GlassLevel.LOCKSCREEN_NOTIFICATION_TINT -> PrefKeys.LOCKSCREEN_NOTIFICATION_TINT
        GlassLevel.LOCKSCREEN_PILL_TINT -> PrefKeys.LOCKSCREEN_PILL_TINT
        GlassLevel.LOCKSCREEN_SHORTCUT_TINT -> PrefKeys.LOCKSCREEN_SHORTCUT_TINT
        GlassLevel.LOCKSCREEN_CLOCK_TINT -> PrefKeys.LOCKSCREEN_CLOCK_TINT
        GlassLevel.LOCKSCREEN_CLOCK_SATURATION -> PrefKeys.LOCKSCREEN_CLOCK_SATURATION
        GlassLevel.FINGERPRINT_TINT -> PrefKeys.FINGERPRINT_TINT
        GlassLevel.BOUNCER_TINT -> PrefKeys.BOUNCER_TINT
        GlassLevel.BOUNCER_ACCENT_TINT -> PrefKeys.BOUNCER_ACCENT_TINT
        GlassLevel.VOLUME_TINT -> PrefKeys.VOLUME_TINT
        GlassLevel.VOLUME_SLIDER_TINT -> PrefKeys.VOLUME_SLIDER_TINT
        GlassLevel.ACTIVE_VOLUME_SLIDER_TINT -> PrefKeys.ACTIVE_VOLUME_SLIDER_TINT
        GlassLevel.POWER_MENU_TINT -> PrefKeys.POWER_MENU_TINT
        GlassLevel.POWER_MENU_BUTTON_TINT -> PrefKeys.POWER_MENU_BUTTON_TINT
        GlassLevel.POWER_MENU_ACCENT_TINT -> PrefKeys.POWER_MENU_ACCENT_TINT
        GlassLevel.SWITCH_TINT -> PrefKeys.SWITCH_TINT
        GlassLevel.SLIDER_TINT -> PrefKeys.SLIDER_TINT
        GlassLevel.ACTIVE_SLIDER_TINT -> PrefKeys.ACTIVE_SLIDER_TINT
        GlassLevel.VOLUME_PANEL_TINT -> PrefKeys.VOLUME_PANEL_TINT
        GlassLevel.VOLUME_PANEL_BUTTON_TINT -> PrefKeys.VOLUME_PANEL_BUTTON_TINT
        GlassLevel.ACTIVE_VOLUME_PANEL_BUTTON_TINT -> PrefKeys.ACTIVE_VOLUME_PANEL_BUTTON_TINT
        GlassLevel.VOLUME_PANEL_SLIDER_TINT -> PrefKeys.VOLUME_PANEL_SLIDER_TINT
        GlassLevel.ACTIVE_VOLUME_PANEL_SLIDER_TINT -> PrefKeys.ACTIVE_VOLUME_PANEL_SLIDER_TINT
        GlassLevel.DIALOG_TINT -> PrefKeys.DIALOG_TINT
        GlassLevel.DIALOG_BUTTON_TINT -> PrefKeys.DIALOG_BUTTON_TINT
        GlassLevel.DIALOG_ACCENT_TINT -> PrefKeys.DIALOG_ACCENT_TINT
        GlassLevel.DIALOG_ACTIVE_TINT -> PrefKeys.DIALOG_ACTIVE_TINT
        GlassLevel.TOAST_TINT -> PrefKeys.TOAST_TINT
        GlassLevel.BACK_GESTURE_TINT -> PrefKeys.BACK_GESTURE_TINT
        GlassLevel.BUTTON_TINT -> PrefKeys.BUTTON_TINT
        GlassLevel.STATUS_BAR_CHIP_TINT -> PrefKeys.STATUS_BAR_CHIP_TINT
        GlassLevel.TRANSITION_TINT -> PrefKeys.TRANSITION_TINT
        GlassLevel.SETTINGS_CARD_TINT -> PrefKeys.SETTINGS_CARD_TINT
        GlassLevel.SETTINGS_ICON_TINT -> PrefKeys.SETTINGS_ICON_TINT
        GlassLevel.SETTINGS_ACCENT_TINT -> PrefKeys.SETTINGS_ACCENT_TINT
        GlassLevel.INSTALLER_DIALOG_TINT -> PrefKeys.INSTALLER_DIALOG_TINT
        GlassLevel.KEYBOARD_TINT -> PrefKeys.KEYBOARD_TINT
        GlassLevel.KEYBOARD_KEY_TINT -> PrefKeys.KEYBOARD_KEY_TINT
        GlassLevel.KEYBOARD_ACCENT_TINT -> PrefKeys.KEYBOARD_ACCENT_TINT
        GlassLevel.UNLOCK_RIPPLE_DURATION -> PrefKeys.UNLOCK_RIPPLE_DURATION
        GlassLevel.UNLOCK_RIPPLE_STRENGTH -> PrefKeys.UNLOCK_RIPPLE_STRENGTH
        GlassLevel.UNLOCK_RIPPLE_SPEED -> PrefKeys.UNLOCK_RIPPLE_SPEED
        GlassLevel.ISLAND_OFFSET -> PrefKeys.ISLAND_OFFSET
        GlassLevel.FONT_OPACITY -> PrefKeys.FONT_OPACITY
    }

    fun default(level: GlassLevel): Float = when (level) {
        GlassLevel.TILE_TINT -> PrefKeys.DEFAULT_TILE_TINT
        GlassLevel.ACTIVE_TILE_TINT -> PrefKeys.DEFAULT_ACTIVE_TILE_TINT
        GlassLevel.FOOTER_TINT -> PrefKeys.DEFAULT_FOOTER_TINT
        GlassLevel.ACTIVE_FOOTER_TINT -> PrefKeys.DEFAULT_ACTIVE_FOOTER_TINT
        GlassLevel.BRIGHTNESS_TINT -> PrefKeys.DEFAULT_BRIGHTNESS_TINT
        GlassLevel.ACTIVE_BRIGHTNESS_TINT -> PrefKeys.DEFAULT_ACTIVE_BRIGHTNESS_TINT
        GlassLevel.MEDIA_TINT -> PrefKeys.DEFAULT_MEDIA_TINT
        GlassLevel.BACKGROUND_DIM -> PrefKeys.DEFAULT_BACKGROUND_DIM
        GlassLevel.BACKGROUND_BLUR -> PrefKeys.DEFAULT_BACKGROUND_BLUR
        GlassLevel.WALLPAPER_DIM -> PrefKeys.DEFAULT_WALLPAPER_DIM
        GlassLevel.NOTIFICATION_TINT -> PrefKeys.DEFAULT_NOTIFICATION_TINT
        GlassLevel.DOCK_TINT -> PrefKeys.DEFAULT_DOCK_TINT
        GlassLevel.DOCK_CORNER -> PrefKeys.DEFAULT_DOCK_CORNER
        GlassLevel.FOLDER_TINT -> PrefKeys.DEFAULT_FOLDER_TINT
        GlassLevel.ICON_TINT -> PrefKeys.DEFAULT_ICONS_TINT
        GlassLevel.LAUNCHER_SEARCH_TINT -> PrefKeys.DEFAULT_LAUNCHER_SEARCH_TINT
        GlassLevel.LAUNCHER_CLOCK_TINT -> PrefKeys.DEFAULT_LAUNCHER_CLOCK_TINT
        GlassLevel.LAUNCHER_SUGGESTIONS_TINT -> PrefKeys.DEFAULT_LAUNCHER_SUGGESTIONS_TINT
        GlassLevel.LAUNCHER_APP_LIBRARY_TINT -> PrefKeys.DEFAULT_LAUNCHER_APP_LIBRARY_TINT
        GlassLevel.LAUNCHER_SHADE_DIM -> PrefKeys.DEFAULT_LAUNCHER_SHADE_DIM
        GlassLevel.QUICK_TILES_DIM -> PrefKeys.DEFAULT_QUICK_TILES_DIM
        GlassLevel.LAUNCHER_DIM -> PrefKeys.DEFAULT_LAUNCHER_DIM
        GlassLevel.LOCKSCREEN_NOTIFICATIONS_DIM -> PrefKeys.DEFAULT_LOCKSCREEN_NOTIFICATIONS_DIM
        GlassLevel.HEADS_UP_DIM -> PrefKeys.DEFAULT_HEADS_UP_DIM
        GlassLevel.LOCKSCREEN_MEDIA_DIM -> PrefKeys.DEFAULT_LOCKSCREEN_MEDIA_DIM
        GlassLevel.LAUNCHER_WIDGETS_TINT -> PrefKeys.DEFAULT_LAUNCHER_WIDGETS_TINT
        GlassLevel.NOTIFICATION_FOOTER_TINT -> PrefKeys.DEFAULT_NOTIFICATION_FOOTER_TINT
        GlassLevel.HEADS_UP_TINT -> PrefKeys.DEFAULT_HEADS_UP_TINT
        GlassLevel.LOCKSCREEN_NOTIFICATION_TINT -> PrefKeys.DEFAULT_LOCKSCREEN_NOTIFICATION_TINT
        GlassLevel.LOCKSCREEN_PILL_TINT -> PrefKeys.DEFAULT_LOCKSCREEN_PILL_TINT
        GlassLevel.LOCKSCREEN_SHORTCUT_TINT -> PrefKeys.DEFAULT_LOCKSCREEN_SHORTCUT_TINT
        GlassLevel.LOCKSCREEN_CLOCK_TINT -> PrefKeys.DEFAULT_LOCKSCREEN_CLOCK_TINT
        GlassLevel.LOCKSCREEN_CLOCK_SATURATION -> PrefKeys.DEFAULT_LOCKSCREEN_CLOCK_SATURATION
        GlassLevel.FINGERPRINT_TINT -> PrefKeys.DEFAULT_FINGERPRINT_TINT
        GlassLevel.BOUNCER_TINT -> PrefKeys.DEFAULT_BOUNCER_TINT
        GlassLevel.BOUNCER_ACCENT_TINT -> PrefKeys.DEFAULT_BOUNCER_ACCENT_TINT
        GlassLevel.VOLUME_TINT -> PrefKeys.DEFAULT_VOLUME_TINT
        GlassLevel.VOLUME_SLIDER_TINT -> PrefKeys.DEFAULT_VOLUME_SLIDER_TINT
        GlassLevel.ACTIVE_VOLUME_SLIDER_TINT -> PrefKeys.DEFAULT_ACTIVE_VOLUME_SLIDER_TINT
        GlassLevel.POWER_MENU_TINT -> PrefKeys.DEFAULT_POWER_MENU_TINT
        GlassLevel.POWER_MENU_BUTTON_TINT -> PrefKeys.DEFAULT_POWER_MENU_BUTTON_TINT
        GlassLevel.POWER_MENU_ACCENT_TINT -> PrefKeys.DEFAULT_POWER_MENU_ACCENT_TINT
        GlassLevel.SWITCH_TINT -> PrefKeys.DEFAULT_SWITCH_TINT
        GlassLevel.SLIDER_TINT -> PrefKeys.DEFAULT_SLIDER_TINT
        GlassLevel.ACTIVE_SLIDER_TINT -> PrefKeys.DEFAULT_ACTIVE_SLIDER_TINT
        GlassLevel.VOLUME_PANEL_TINT -> PrefKeys.DEFAULT_VOLUME_PANEL_TINT
        GlassLevel.VOLUME_PANEL_BUTTON_TINT -> PrefKeys.DEFAULT_VOLUME_PANEL_BUTTON_TINT
        GlassLevel.ACTIVE_VOLUME_PANEL_BUTTON_TINT -> PrefKeys.DEFAULT_ACTIVE_VOLUME_PANEL_BUTTON_TINT
        GlassLevel.VOLUME_PANEL_SLIDER_TINT -> PrefKeys.DEFAULT_VOLUME_PANEL_SLIDER_TINT
        GlassLevel.ACTIVE_VOLUME_PANEL_SLIDER_TINT -> PrefKeys.DEFAULT_ACTIVE_VOLUME_PANEL_SLIDER_TINT
        GlassLevel.DIALOG_TINT -> PrefKeys.DEFAULT_DIALOG_TINT
        GlassLevel.DIALOG_BUTTON_TINT -> PrefKeys.DEFAULT_DIALOG_BUTTON_TINT
        GlassLevel.DIALOG_ACCENT_TINT -> PrefKeys.DEFAULT_DIALOG_ACCENT_TINT
        GlassLevel.DIALOG_ACTIVE_TINT -> PrefKeys.DEFAULT_DIALOG_ACTIVE_TINT
        GlassLevel.TOAST_TINT -> PrefKeys.DEFAULT_TOAST_TINT
        GlassLevel.BACK_GESTURE_TINT -> PrefKeys.DEFAULT_BACK_GESTURE_TINT
        GlassLevel.BUTTON_TINT -> PrefKeys.DEFAULT_BUTTON_TINT
        GlassLevel.STATUS_BAR_CHIP_TINT -> PrefKeys.DEFAULT_STATUS_BAR_CHIP_TINT
        GlassLevel.TRANSITION_TINT -> PrefKeys.DEFAULT_TRANSITION_TINT
        GlassLevel.SETTINGS_CARD_TINT -> PrefKeys.DEFAULT_SETTINGS_CARD_TINT
        GlassLevel.SETTINGS_ICON_TINT -> PrefKeys.DEFAULT_SETTINGS_ICON_TINT
        GlassLevel.SETTINGS_ACCENT_TINT -> PrefKeys.DEFAULT_SETTINGS_ACCENT_TINT
        GlassLevel.INSTALLER_DIALOG_TINT -> PrefKeys.DEFAULT_INSTALLER_DIALOG_TINT
        GlassLevel.KEYBOARD_TINT -> PrefKeys.DEFAULT_KEYBOARD_TINT
        GlassLevel.KEYBOARD_KEY_TINT -> PrefKeys.DEFAULT_KEYBOARD_KEY_TINT
        GlassLevel.KEYBOARD_ACCENT_TINT -> PrefKeys.DEFAULT_KEYBOARD_ACCENT_TINT
        GlassLevel.UNLOCK_RIPPLE_DURATION -> PrefKeys.DEFAULT_UNLOCK_RIPPLE_DURATION
        GlassLevel.UNLOCK_RIPPLE_STRENGTH -> PrefKeys.DEFAULT_UNLOCK_RIPPLE_STRENGTH
        GlassLevel.UNLOCK_RIPPLE_SPEED -> PrefKeys.DEFAULT_UNLOCK_RIPPLE_SPEED
        GlassLevel.ISLAND_OFFSET -> PrefKeys.DEFAULT_ISLAND_OFFSET
        GlassLevel.FONT_OPACITY -> PrefKeys.DEFAULT_FONT_OPACITY
    }

    fun key(param: StyleParam): String = when (param) {
        StyleParam.BLUR_RADIUS -> PrefKeys.BLUR_RADIUS
        StyleParam.REFRACTION -> PrefKeys.REFRACTION
        StyleParam.REFLECTION -> PrefKeys.REFLECTION
        StyleParam.RIM -> PrefKeys.RIM
        StyleParam.SHADOW -> PrefKeys.SHADOW
    }

    fun default(param: StyleParam): Float = when (param) {
        StyleParam.BLUR_RADIUS -> PrefKeys.DEFAULT_BLUR_RADIUS
        StyleParam.REFRACTION -> 200f
        StyleParam.REFLECTION -> 20f
        StyleParam.RIM -> 50f
        StyleParam.SHADOW -> 50f
    }

    fun key(surface: GlassSurface): String = when (surface) {
        GlassSurface.TILES -> PrefKeys.TILES
        GlassSurface.FOOTER -> PrefKeys.FOOTER
        GlassSurface.BRIGHTNESS -> PrefKeys.BRIGHTNESS
        GlassSurface.MEDIA -> PrefKeys.MEDIA
        GlassSurface.NOTIFICATIONS -> PrefKeys.NOTIFICATIONS
        GlassSurface.HEADS_UP -> PrefKeys.HEADS_UP
        GlassSurface.LOCKSCREEN_NOTIFICATIONS -> PrefKeys.LOCKSCREEN_NOTIFICATIONS
        GlassSurface.LOCKSCREEN_PILL -> PrefKeys.LOCKSCREEN_PILL
        GlassSurface.LOCKSCREEN_SHORTCUTS -> PrefKeys.LOCKSCREEN_SHORTCUTS
        GlassSurface.LOCKSCREEN_CLOCK -> PrefKeys.LOCKSCREEN_CLOCK
        GlassSurface.FINGERPRINT -> PrefKeys.FINGERPRINT
        GlassSurface.BOUNCER -> PrefKeys.BOUNCER
        GlassSurface.VOLUME -> PrefKeys.VOLUME
        GlassSurface.POWER_MENU -> PrefKeys.POWER_MENU
        GlassSurface.SWITCHES -> PrefKeys.SWITCHES
        GlassSurface.SLIDERS -> PrefKeys.SLIDERS
        GlassSurface.BUTTONS -> PrefKeys.BUTTONS
        GlassSurface.VOLUME_PANEL -> PrefKeys.VOLUME_PANEL
        GlassSurface.DIALOGS -> PrefKeys.DIALOGS
        GlassSurface.TOASTS -> PrefKeys.TOASTS
        GlassSurface.BACK_GESTURE -> PrefKeys.BACK_GESTURE
        GlassSurface.STATUS_BAR_CHIPS -> PrefKeys.STATUS_BAR_CHIPS
        GlassSurface.TRANSITIONS -> PrefKeys.TRANSITIONS
        GlassSurface.SETTINGS_CARDS -> PrefKeys.SETTINGS_CARDS
        GlassSurface.INSTALLER_DIALOGS -> PrefKeys.INSTALLER_DIALOGS
        GlassSurface.KEYBOARD -> PrefKeys.KEYBOARD
        GlassSurface.LAUNCHER -> PrefKeys.LAUNCHER
        GlassSurface.DOCK -> PrefKeys.DOCK
        GlassSurface.FOLDER -> PrefKeys.FOLDER
        GlassSurface.ICONS -> PrefKeys.ICONS
        GlassSurface.LAUNCHER_SEARCH -> PrefKeys.LAUNCHER_SEARCH
        GlassSurface.LAUNCHER_CLOCK -> PrefKeys.LAUNCHER_CLOCK
        GlassSurface.LAUNCHER_SUGGESTIONS -> PrefKeys.LAUNCHER_SUGGESTIONS
        GlassSurface.LAUNCHER_WIDGETS -> PrefKeys.LAUNCHER_WIDGETS
        GlassSurface.LAUNCHER_APP_LIBRARY -> PrefKeys.LAUNCHER_APP_LIBRARY
    }

    fun key(surface: GlassSurface, param: StyleParam): String = PrefKeys.styleOverride(key(surface), key(param))
}
