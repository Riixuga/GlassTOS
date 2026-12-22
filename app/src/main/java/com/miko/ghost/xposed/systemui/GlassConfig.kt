package com.miko.ghost.xposed.systemui

import android.content.res.Resources
import com.miko.ghost.data.source.PrefKeys
import com.miko.ghost.domain.model.BatterySaverAction
import com.miko.ghost.domain.model.PerformanceMode
import com.miko.ghost.domain.model.BatterySaverBackground
import com.miko.ghost.domain.model.ThermalAction
import com.miko.ghost.xposed.glass.ComposeLiquidGlass
import com.miko.ghost.xposed.glass.LiquidGlassStyle
import com.miko.ghost.xposed.prefs.ModulePrefs

object GlassConfig {

    private var masterEnabled = PrefKeys.DEFAULT_ENABLED

    @Volatile
    var powerPaused = false

    val enabled: Boolean
        get() = masterEnabled && !powerPaused
    var tileTint = PrefKeys.DEFAULT_TILE_TINT / 100f
        private set
    var activeTileTint = PrefKeys.DEFAULT_ACTIVE_TILE_TINT / 100f
        private set
    var footerTint = PrefKeys.DEFAULT_FOOTER_TINT / 100f
        private set
    var activeFooterTint = PrefKeys.DEFAULT_ACTIVE_FOOTER_TINT / 100f
        private set
    var brightnessTint = PrefKeys.DEFAULT_BRIGHTNESS_TINT / 100f
        private set
    var activeBrightnessTint = PrefKeys.DEFAULT_ACTIVE_BRIGHTNESS_TINT / 100f
        private set
    var mediaTint = PrefKeys.DEFAULT_MEDIA_TINT / 100f
        private set
    var backgroundDim = PrefKeys.DEFAULT_BACKGROUND_DIM / 100f
        private set
    var backgroundBlur = PrefKeys.DEFAULT_BACKGROUND_BLUR / 100f
        private set
    var wallpaperDimOn = PrefKeys.DEFAULT_MODULE
        private set
    var wallpaperDim = PrefKeys.DEFAULT_WALLPAPER_DIM / 100f
        private set
    var tiles = PrefKeys.DEFAULT_MODULE
        private set
    var footer = PrefKeys.DEFAULT_MODULE
        private set
    var brightness = PrefKeys.DEFAULT_MODULE
        private set
    var media = PrefKeys.DEFAULT_MODULE
        private set
    var shadeBackground = PrefKeys.DEFAULT_MODULE
        private set
    var notifications = PrefKeys.DEFAULT_MODULE
        private set
    var notificationTint = PrefKeys.DEFAULT_NOTIFICATION_TINT / 100f
        private set
    var notificationFooterTint = PrefKeys.DEFAULT_NOTIFICATION_FOOTER_TINT / 100f
        private set
    var dockTint = PrefKeys.DEFAULT_DOCK_TINT / 100f
        private set
    var launcherDockCorner = PrefKeys.DEFAULT_DOCK_CORNER
        private set
    var folderTint = PrefKeys.DEFAULT_FOLDER_TINT / 100f
        private set
    var launcherSearchTint = PrefKeys.DEFAULT_LAUNCHER_SEARCH_TINT / 100f
        private set
    var launcherClockTint = PrefKeys.DEFAULT_LAUNCHER_CLOCK_TINT / 100f
        private set
    var launcherSuggestionsTint = PrefKeys.DEFAULT_LAUNCHER_SUGGESTIONS_TINT / 100f
        private set
    var launcherWidgetsTint = PrefKeys.DEFAULT_LAUNCHER_WIDGETS_TINT / 100f
        private set
    var launcherSuggestionsContentBlur = PrefKeys.DEFAULT_LAUNCHER_SUGGESTIONS_CONTENT_BLUR
        private set
    var launcherAppLibraryTint = PrefKeys.DEFAULT_LAUNCHER_APP_LIBRARY_TINT / 100f
        private set
    var launcherDock = PrefKeys.DEFAULT_MODULE
        private set
    var launcherFolder = PrefKeys.DEFAULT_MODULE
        private set
    var launcherIcons = PrefKeys.DEFAULT_MODULE
        private set
    var launcherIconsTint = PrefKeys.DEFAULT_ICONS_TINT / 100f
        private set
    var launcherSearch = PrefKeys.DEFAULT_MODULE
        private set
    var launcherClock = PrefKeys.DEFAULT_MODULE
        private set
    var launcherSuggestions = PrefKeys.DEFAULT_MODULE
        private set
    var launcherWidgets = PrefKeys.DEFAULT_MODULE
        private set
    var launcherAppLibrary = PrefKeys.DEFAULT_MODULE
        private set
    var launcherShadeDim = PrefKeys.DEFAULT_LAUNCHER_SHADE_DIM / 100f
        private set
    var quickTilesDim = PrefKeys.DEFAULT_QUICK_TILES_DIM / 100f
        private set
    var launcherDim = PrefKeys.DEFAULT_LAUNCHER_DIM / 100f
        private set
    var headsUp = PrefKeys.DEFAULT_MODULE
        private set
    var headsUpTint = PrefKeys.DEFAULT_HEADS_UP_TINT / 100f
        private set
    var lockscreenNotifications = PrefKeys.DEFAULT_LOCKSCREEN
        private set
    var lockscreenNotificationTint = PrefKeys.DEFAULT_LOCKSCREEN_NOTIFICATION_TINT / 100f
        private set
    var lockscreenPill = PrefKeys.DEFAULT_LOCKSCREEN
        private set
    var lockscreenPillTint = PrefKeys.DEFAULT_LOCKSCREEN_PILL_TINT / 100f
        private set
    var lockscreenShortcuts = PrefKeys.DEFAULT_LOCKSCREEN
        private set
    var lockscreenShortcutTint = PrefKeys.DEFAULT_LOCKSCREEN_SHORTCUT_TINT / 100f
        private set
    var lockscreenClock = PrefKeys.DEFAULT_LOCKSCREEN
        private set
    var lockscreenClockTint = PrefKeys.DEFAULT_LOCKSCREEN_CLOCK_TINT / 100f
        private set
    var lockscreenClockSaturation = PrefKeys.DEFAULT_LOCKSCREEN_CLOCK_SATURATION / 100f
        private set
    var bouncer = PrefKeys.DEFAULT_LOCKSCREEN
        private set
    var bouncerTint = PrefKeys.DEFAULT_BOUNCER_TINT / 100f
        private set
    var fingerprint = PrefKeys.DEFAULT_LOCKSCREEN
        private set
    var fingerprintTint = PrefKeys.DEFAULT_FINGERPRINT_TINT / 100f
        private set
    var bouncerAccentTint = PrefKeys.DEFAULT_BOUNCER_ACCENT_TINT / 100f
        private set
    var volume = PrefKeys.DEFAULT_MODULE
        private set
    var volumeTint = PrefKeys.DEFAULT_VOLUME_TINT / 100f
        private set
    var volumeSliderTint = PrefKeys.DEFAULT_VOLUME_SLIDER_TINT / 100f
        private set
    var activeVolumeSliderTint = PrefKeys.DEFAULT_ACTIVE_VOLUME_SLIDER_TINT / 100f
        private set
    var powerMenu = PrefKeys.DEFAULT_MODULE
        private set
    var powerMenuTint = PrefKeys.DEFAULT_POWER_MENU_TINT / 100f
        private set
    var powerMenuButtonTint = PrefKeys.DEFAULT_POWER_MENU_BUTTON_TINT / 100f
        private set
    var powerMenuAccentTint = PrefKeys.DEFAULT_POWER_MENU_ACCENT_TINT / 100f
        private set
    var switches = PrefKeys.DEFAULT_MODULE
        private set
    var switchPress = PrefKeys.DEFAULT_MODULE
        private set
    var buttonPress = PrefKeys.DEFAULT_MODULE
        private set
    var captureFps = 0
        private set
    var batterySaverAction = BatterySaverAction.ULTRA
        private set
    var thermalAction = ThermalAction.SAVER
    var batterySaverBackground = BatterySaverBackground.SEMI_TRANSPARENT
        private set
    var switchTint = PrefKeys.DEFAULT_SWITCH_TINT / 100f
        private set
    var sliders = PrefKeys.DEFAULT_MODULE
        private set
    var unlockRipple = PrefKeys.DEFAULT_MODULE
        private set
    var chargingRipple = PrefKeys.DEFAULT_MODULE
        private set
    var unlockRippleDurationMs = PrefKeys.DEFAULT_UNLOCK_RIPPLE_DURATION.toLong()
        private set
    var unlockRippleStrength = PrefKeys.DEFAULT_UNLOCK_RIPPLE_STRENGTH / 100f
        private set
    var unlockRippleSpeed = PrefKeys.DEFAULT_UNLOCK_RIPPLE_SPEED / 100f
        private set
    var dynamicIsland = PrefKeys.DEFAULT_ISLAND
        private set
    var islandLandscape = PrefKeys.DEFAULT_ISLAND
        private set
    var iosTiles = PrefKeys.DEFAULT_IOS_TILES
        private set
    var iosTilesFolder = PrefKeys.DEFAULT_IOS_TILES_FOLDER
        private set

    /** Opacity of quick tile titles and home screen app labels, 0..1. */
    var fontOpacity = PrefKeys.DEFAULT_FONT_OPACITY / 100f
        private set

    /** Vertical shift of the island window in dp. Positive moves it down. */
    var islandOffsetDp = PrefKeys.DEFAULT_ISLAND_OFFSET / 10f
        private set
    var sliderTint = PrefKeys.DEFAULT_SLIDER_TINT / 100f
        private set
    var activeSliderTint = PrefKeys.DEFAULT_ACTIVE_SLIDER_TINT / 100f
        private set
    var buttons = PrefKeys.DEFAULT_MODULE
        private set
    var buttonTint = PrefKeys.DEFAULT_BUTTON_TINT / 100f
        private set
    var volumePanel = PrefKeys.DEFAULT_MODULE
        private set
    var volumePanelTint = PrefKeys.DEFAULT_VOLUME_PANEL_TINT / 100f
        private set
    var volumePanelButtonTint = PrefKeys.DEFAULT_VOLUME_PANEL_BUTTON_TINT / 100f
        private set
    var activeVolumePanelButtonTint = PrefKeys.DEFAULT_ACTIVE_VOLUME_PANEL_BUTTON_TINT / 100f
        private set
    var volumePanelSliderTint = PrefKeys.DEFAULT_VOLUME_PANEL_SLIDER_TINT / 100f
        private set
    var activeVolumePanelSliderTint = PrefKeys.DEFAULT_ACTIVE_VOLUME_PANEL_SLIDER_TINT / 100f
        private set
    var dialogs = PrefKeys.DEFAULT_MODULE
        private set
    var dialogTint = PrefKeys.DEFAULT_DIALOG_TINT / 100f
        private set
    var dialogButtonTint = PrefKeys.DEFAULT_DIALOG_BUTTON_TINT / 100f
        private set
    var dialogAccentTint = PrefKeys.DEFAULT_DIALOG_ACCENT_TINT / 100f
        private set
    var dialogActiveTint = PrefKeys.DEFAULT_DIALOG_ACTIVE_TINT / 100f
        private set
    var toasts = PrefKeys.DEFAULT_MODULE
        private set
    var toastTint = PrefKeys.DEFAULT_TOAST_TINT / 100f
    var backGesture = PrefKeys.DEFAULT_MODULE
    var backGestureTint = PrefKeys.DEFAULT_BACK_GESTURE_TINT / 100f
        private set
    var statusBarChips = PrefKeys.DEFAULT_MODULE
        private set
    var statusBarChipTint = PrefKeys.DEFAULT_STATUS_BAR_CHIP_TINT / 100f
        private set
    var transitions = PrefKeys.DEFAULT_MODULE
        private set
    var transitionTint = PrefKeys.DEFAULT_TRANSITION_TINT / 100f
        private set
    var settingsCards = PrefKeys.DEFAULT_MODULE
        private set
    var settingsCardTint = PrefKeys.DEFAULT_SETTINGS_CARD_TINT / 100f
        private set
    var settingsIconTint = PrefKeys.DEFAULT_SETTINGS_ICON_TINT / 100f
        private set
    var settingsAccentTint = PrefKeys.DEFAULT_SETTINGS_ACCENT_TINT / 100f
        private set
    var installerDialogs = PrefKeys.DEFAULT_MODULE
        private set
    var installerDialogTint = PrefKeys.DEFAULT_INSTALLER_DIALOG_TINT / 100f
    var keyboard = PrefKeys.DEFAULT_MODULE
    var keyboardTint = PrefKeys.DEFAULT_KEYBOARD_TINT / 100f
    var keyboardKeyTint = PrefKeys.DEFAULT_KEYBOARD_KEY_TINT / 100f
    var keyboardAccentTint = PrefKeys.DEFAULT_KEYBOARD_ACCENT_TINT / 100f
        private set

    @Volatile
    private var global = SurfaceStyle(PrefKeys.DEFAULT_BLUR_RADIUS * density(), LiquidGlassStyle())

    @Volatile
    private var surfaces: Map<String, SurfaceStyle> = emptyMap()

    val isActive: Boolean
        get() = enabled && ComposeLiquidGlass.isAvailable

    val tilesActive: Boolean
        get() = isActive && tiles

    val footerActive: Boolean
        get() = isActive && footer

    val brightnessActive: Boolean
        get() = isActive && brightness

    val mediaActive: Boolean
        get() = isActive && media

    val shadeBackgroundActive: Boolean
        get() = isActive && shadeBackground

    // Dimming the wallpaper is not glass, so the power-saver pause and the glass availability do not apply.
    val wallpaperDimActive: Boolean
        get() = masterEnabled && wallpaperDimOn

    val notificationsActive: Boolean
        get() = isActive && notifications

    val headsUpActive: Boolean
        get() = isActive && headsUp

    val lockscreenNotificationsActive: Boolean
        get() = isActive && lockscreenNotifications && !DozeTracker.isDozing

    val lockscreenPillActive: Boolean
        get() = isActive && lockscreenPill && !DozeTracker.isDozing

    val lockscreenShortcutsActive: Boolean
        get() = isActive && lockscreenShortcuts && !DozeTracker.isDozing

    val lockscreenClockActive: Boolean
        get() = isActive && lockscreenClock && !DozeTracker.isDozing

    val fingerprintActive: Boolean
        get() = isActive && fingerprint

    val bouncerActive: Boolean
        get() = isActive && bouncer

    val volumeActive: Boolean
        get() = isActive && volume

    val powerMenuActive: Boolean
        get() = isActive && powerMenu

    val switchesActive: Boolean
        get() = enabled && switches

    val slidersActive: Boolean
        get() = enabled && sliders

    val unlockRippleActive: Boolean
        get() = enabled && unlockRipple

    val chargingRippleActive: Boolean
        get() = unlockRippleActive && chargingRipple

    // The island mod moves a window rather than drawing glass, so the power-saver pause does not apply to it.
    val islandActive: Boolean
        get() = masterEnabled && dynamicIsland

    val islandLandscapeActive: Boolean
        get() = islandActive && islandLandscape

    // Like the island, the tile layout moves views rather than drawing glass, so the power-saver pause does not apply.
    val iosTilesActive: Boolean
        get() = masterEnabled && iosTiles

    val iosFolderActive: Boolean
        get() = iosTilesActive && iosTilesFolder

    /** Opacity factor for text under the font opacity setting; 1 while the master switch is off. */
    fun fontAlpha(base: Float = 1f): Float = if (masterEnabled) (base * fontOpacity).coerceIn(0f, 1f) else base

    val buttonsActive: Boolean
        get() = enabled && buttons

    val volumePanelActive: Boolean
        get() = isActive && volumePanel

    val dialogsActive: Boolean
        get() = isActive && dialogs

    val toastsActive: Boolean
        get() = isActive && toasts

    val backGestureActive: Boolean
        get() = isActive && backGesture

    val statusBarChipsActive: Boolean
        get() = isActive && statusBarChips

    val transitionsActive: Boolean
        get() = isActive && transitions

    val settingsCardsActive: Boolean
        get() = enabled && settingsCards

    val installerDialogsActive: Boolean
        get() = enabled && installerDialogs

    val keyboardActive: Boolean
        get() = enabled && keyboard

    // XOS's IconGlass draws its own blur, so this only needs the master switch and the icons page, not live glass.
    val launcherIconsActive: Boolean
        get() = enabled && launcherIcons

    val glassAvailable: Boolean
        get() = liveGlass && isActive

    var liveGlass = true

    val lockscreenShortcutsEnabled: Boolean
        get() = isActive && lockscreenShortcuts

    fun surface(key: String): SurfaceStyle = surfaces[key] ?: global

    // Quick settings (tiles, footer, brightness, media), dialogs, the volume dialog and its panel, notifications,
    // heads-up and lockscreen notifications. Launcher surfaces are dimmed as a whole by the launcher hook instead.
    private val QUICK_TILES_DIM_SURFACES = setOf(
        PrefKeys.TILES,
        PrefKeys.FOOTER,
        PrefKeys.BRIGHTNESS,
        PrefKeys.MEDIA,
        PrefKeys.NOTIFICATIONS,
        PrefKeys.VOLUME,
        PrefKeys.VOLUME_PANEL,
        PrefKeys.DIALOGS
    )

    fun reload() {
        masterEnabled = ModulePrefs.boolean(PrefKeys.ENABLED, PrefKeys.DEFAULT_ENABLED)
        val blurDp = ModulePrefs.float(PrefKeys.BLUR_RADIUS, PrefKeys.DEFAULT_BLUR_RADIUS)
        val refraction = ModulePrefs.float(PrefKeys.REFRACTION, PrefKeys.DEFAULT_STYLE)
        val reflection = ModulePrefs.float(PrefKeys.REFLECTION, PrefKeys.DEFAULT_STYLE)
        val rim = ModulePrefs.float(PrefKeys.RIM, PrefKeys.DEFAULT_STYLE)
        val shadow = ModulePrefs.float(PrefKeys.SHADOW, PrefKeys.DEFAULT_STYLE)
        global = styleOf(blurDp, refraction, reflection, rim, shadow)
        // The launcher has its own base style, so its sliders never move the notification/global glass and the
        // global sliders never move the launcher. Dock and folders inherit that base and can still be overridden
        // per surface on their own pages.
        val base = listOf(blurDp, refraction, reflection, rim, shadow)
        // Main glass style controls every surface, including launcher surfaces.
        // The Quick tiles dim is a black layer under the tint of every surface in QUICK_TILES_DIM_SURFACES. It rides on
        // the surface style, so each of those surfaces gets it without its own tint code touching it.
        val quickDim = percent(PrefKeys.QUICK_TILES_DIM, PrefKeys.DEFAULT_QUICK_TILES_DIM).coerceIn(0f, 1f)
        quickTilesDim = quickDim
        // Heads-up and lockscreen notifications and the lockscreen media player have a dim slider of their own, on
        // their own page, instead of following the Quick tiles dim.
        val ownDim = mapOf(
            PrefKeys.HEADS_UP to percent(PrefKeys.HEADS_UP_DIM, PrefKeys.DEFAULT_HEADS_UP_DIM).coerceIn(0f, 1f),
            PrefKeys.LOCKSCREEN_NOTIFICATIONS to
                percent(PrefKeys.LOCKSCREEN_NOTIFICATIONS_DIM, PrefKeys.DEFAULT_LOCKSCREEN_NOTIFICATIONS_DIM)
                    .coerceIn(0f, 1f)
        )
        val lockscreenMediaDim =
            percent(PrefKeys.LOCKSCREEN_MEDIA_DIM, PrefKeys.DEFAULT_LOCKSCREEN_MEDIA_DIM).coerceIn(0f, 1f)
        surfaces = PrefKeys.STYLE_SURFACES.associateWith { surface ->
            val values = base.mapIndexed { index, value -> override(surface, PrefKeys.STYLE_PARAMS[index], value) }
            val style = styleOf(values[0], values[1], values[2], values[3], values[4])
            val dim = when {
                surface in QUICK_TILES_DIM_SURFACES -> quickDim
                else -> ownDim[surface]
            }
            if (dim != null) style.copy(style = style.style.copy(dim = dim)) else style
        }.let { all ->
            // The lockscreen media player is the media surface with its own dim.
            val media = all[PrefKeys.MEDIA]
            if (media == null) all else all + (PrefKeys.LOCKSCREEN_MEDIA to media.copy(style = media.style.copy(dim = lockscreenMediaDim)))
        }
        tileTint = percent(PrefKeys.TILE_TINT, PrefKeys.DEFAULT_TILE_TINT)
        activeTileTint = percent(PrefKeys.ACTIVE_TILE_TINT, PrefKeys.DEFAULT_ACTIVE_TILE_TINT)
        footerTint = percent(PrefKeys.FOOTER_TINT, PrefKeys.DEFAULT_FOOTER_TINT)
        activeFooterTint = percent(PrefKeys.ACTIVE_FOOTER_TINT, PrefKeys.DEFAULT_ACTIVE_FOOTER_TINT)
        brightnessTint = percent(PrefKeys.BRIGHTNESS_TINT, PrefKeys.DEFAULT_BRIGHTNESS_TINT)
        activeBrightnessTint = percent(PrefKeys.ACTIVE_BRIGHTNESS_TINT, PrefKeys.DEFAULT_ACTIVE_BRIGHTNESS_TINT)
        mediaTint = percent(PrefKeys.MEDIA_TINT, PrefKeys.DEFAULT_MEDIA_TINT)
        backgroundDim = percent(PrefKeys.BACKGROUND_DIM, PrefKeys.DEFAULT_BACKGROUND_DIM)
        backgroundBlur = percent(PrefKeys.BACKGROUND_BLUR, PrefKeys.DEFAULT_BACKGROUND_BLUR)
        wallpaperDimOn = ModulePrefs.boolean(PrefKeys.WALLPAPER_DIM, true)
        wallpaperDim = percent(PrefKeys.WALLPAPER_DIM_AMOUNT, PrefKeys.DEFAULT_WALLPAPER_DIM)
        tiles = ModulePrefs.boolean(PrefKeys.TILES, PrefKeys.DEFAULT_MODULE)
        footer = ModulePrefs.boolean(PrefKeys.FOOTER, PrefKeys.DEFAULT_MODULE)
        brightness = ModulePrefs.boolean(PrefKeys.BRIGHTNESS, PrefKeys.DEFAULT_MODULE)
        media = ModulePrefs.boolean(PrefKeys.MEDIA, PrefKeys.DEFAULT_MODULE)
        shadeBackground = ModulePrefs.boolean(PrefKeys.SHADE_BACKGROUND, PrefKeys.DEFAULT_MODULE)
        notifications = ModulePrefs.boolean(PrefKeys.NOTIFICATIONS, PrefKeys.DEFAULT_MODULE)
        notificationTint = percent(PrefKeys.NOTIFICATION_TINT, PrefKeys.DEFAULT_NOTIFICATION_TINT)
        notificationFooterTint =
            percent(PrefKeys.NOTIFICATION_FOOTER_TINT, PrefKeys.DEFAULT_NOTIFICATION_FOOTER_TINT)
        dockTint = percent(PrefKeys.DOCK_TINT, PrefKeys.DEFAULT_DOCK_TINT)
        launcherDockCorner = ModulePrefs.float(PrefKeys.DOCK_CORNER, PrefKeys.DEFAULT_DOCK_CORNER)
        folderTint = percent(PrefKeys.FOLDER_TINT, PrefKeys.DEFAULT_FOLDER_TINT)
        launcherSearchTint = percent(PrefKeys.LAUNCHER_SEARCH_TINT, PrefKeys.DEFAULT_LAUNCHER_SEARCH_TINT)
        launcherClockTint = percent(PrefKeys.LAUNCHER_CLOCK_TINT, PrefKeys.DEFAULT_LAUNCHER_CLOCK_TINT)
        launcherSuggestionsTint =
            percent(PrefKeys.LAUNCHER_SUGGESTIONS_TINT, PrefKeys.DEFAULT_LAUNCHER_SUGGESTIONS_TINT)
        launcherSuggestionsContentBlur =
            ModulePrefs.boolean(PrefKeys.LAUNCHER_SUGGESTIONS_CONTENT_BLUR, PrefKeys.DEFAULT_LAUNCHER_SUGGESTIONS_CONTENT_BLUR)
        launcherAppLibraryTint =
            percent(PrefKeys.LAUNCHER_APP_LIBRARY_TINT, PrefKeys.DEFAULT_LAUNCHER_APP_LIBRARY_TINT)
        launcherDock = ModulePrefs.boolean(PrefKeys.DOCK, PrefKeys.DEFAULT_MODULE)
        launcherFolder = ModulePrefs.boolean(PrefKeys.FOLDER, PrefKeys.DEFAULT_MODULE)
        launcherIcons = ModulePrefs.boolean(PrefKeys.ICONS, PrefKeys.DEFAULT_MODULE)
        launcherIconsTint = percent(PrefKeys.ICONS_TINT, PrefKeys.DEFAULT_ICONS_TINT)
        launcherSearch = ModulePrefs.boolean(PrefKeys.LAUNCHER_SEARCH, PrefKeys.DEFAULT_MODULE)
        launcherClock = ModulePrefs.boolean(PrefKeys.LAUNCHER_CLOCK, PrefKeys.DEFAULT_MODULE)
        launcherWidgets = ModulePrefs.boolean(PrefKeys.LAUNCHER_WIDGETS, PrefKeys.DEFAULT_MODULE)
        launcherWidgetsTint = percent(PrefKeys.LAUNCHER_WIDGETS_TINT, PrefKeys.DEFAULT_LAUNCHER_WIDGETS_TINT)
        launcherSuggestions = ModulePrefs.boolean(PrefKeys.LAUNCHER_SUGGESTIONS, PrefKeys.DEFAULT_MODULE)
        launcherAppLibrary = ModulePrefs.boolean(PrefKeys.LAUNCHER_APP_LIBRARY, PrefKeys.DEFAULT_MODULE)
        launcherShadeDim = percent(PrefKeys.LAUNCHER_SHADE_DIM, PrefKeys.DEFAULT_LAUNCHER_SHADE_DIM)
        launcherDim = percent(PrefKeys.LAUNCHER_DIM, PrefKeys.DEFAULT_LAUNCHER_DIM)
        headsUp = ModulePrefs.boolean(PrefKeys.HEADS_UP, PrefKeys.DEFAULT_MODULE)
        headsUpTint = percent(PrefKeys.HEADS_UP_TINT, PrefKeys.DEFAULT_HEADS_UP_TINT)
        lockscreenNotifications =
            ModulePrefs.boolean(PrefKeys.LOCKSCREEN_NOTIFICATIONS, PrefKeys.DEFAULT_LOCKSCREEN)
        lockscreenNotificationTint =
            percent(PrefKeys.LOCKSCREEN_NOTIFICATION_TINT, PrefKeys.DEFAULT_LOCKSCREEN_NOTIFICATION_TINT)
        lockscreenPill = ModulePrefs.boolean(PrefKeys.LOCKSCREEN_PILL, PrefKeys.DEFAULT_LOCKSCREEN)
        lockscreenPillTint = percent(PrefKeys.LOCKSCREEN_PILL_TINT, PrefKeys.DEFAULT_LOCKSCREEN_PILL_TINT)
        lockscreenShortcuts = ModulePrefs.boolean(PrefKeys.LOCKSCREEN_SHORTCUTS, PrefKeys.DEFAULT_LOCKSCREEN)
        lockscreenShortcutTint =
            percent(PrefKeys.LOCKSCREEN_SHORTCUT_TINT, PrefKeys.DEFAULT_LOCKSCREEN_SHORTCUT_TINT)
        lockscreenClock = ModulePrefs.boolean(PrefKeys.LOCKSCREEN_CLOCK, PrefKeys.DEFAULT_LOCKSCREEN)
        lockscreenClockTint =
            percent(PrefKeys.LOCKSCREEN_CLOCK_TINT, PrefKeys.DEFAULT_LOCKSCREEN_CLOCK_TINT)
        lockscreenClockSaturation =
            percent(PrefKeys.LOCKSCREEN_CLOCK_SATURATION, PrefKeys.DEFAULT_LOCKSCREEN_CLOCK_SATURATION)
        bouncer = ModulePrefs.boolean(PrefKeys.BOUNCER, PrefKeys.DEFAULT_LOCKSCREEN)
        bouncerTint = percent(PrefKeys.BOUNCER_TINT, PrefKeys.DEFAULT_BOUNCER_TINT)
        fingerprint = ModulePrefs.boolean(PrefKeys.FINGERPRINT, PrefKeys.DEFAULT_LOCKSCREEN)
        fingerprintTint = percent(PrefKeys.FINGERPRINT_TINT, PrefKeys.DEFAULT_FINGERPRINT_TINT)
        bouncerAccentTint = percent(PrefKeys.BOUNCER_ACCENT_TINT, PrefKeys.DEFAULT_BOUNCER_ACCENT_TINT)
        volume = ModulePrefs.boolean(PrefKeys.VOLUME, PrefKeys.DEFAULT_MODULE)
        volumeTint = percent(PrefKeys.VOLUME_TINT, PrefKeys.DEFAULT_VOLUME_TINT)
        volumeSliderTint = percent(PrefKeys.VOLUME_SLIDER_TINT, PrefKeys.DEFAULT_VOLUME_SLIDER_TINT)
        activeVolumeSliderTint = percent(PrefKeys.ACTIVE_VOLUME_SLIDER_TINT, PrefKeys.DEFAULT_ACTIVE_VOLUME_SLIDER_TINT)
        powerMenu = ModulePrefs.boolean(PrefKeys.POWER_MENU, PrefKeys.DEFAULT_MODULE)
        powerMenuTint = percent(PrefKeys.POWER_MENU_TINT, PrefKeys.DEFAULT_POWER_MENU_TINT)
        powerMenuButtonTint = percent(PrefKeys.POWER_MENU_BUTTON_TINT, PrefKeys.DEFAULT_POWER_MENU_BUTTON_TINT)
        powerMenuAccentTint = percent(PrefKeys.POWER_MENU_ACCENT_TINT, PrefKeys.DEFAULT_POWER_MENU_ACCENT_TINT)
        switches = ModulePrefs.boolean(PrefKeys.SWITCHES, PrefKeys.DEFAULT_MODULE)
        switchPress = ModulePrefs.boolean(PrefKeys.SWITCH_PRESS, PrefKeys.DEFAULT_MODULE)
        buttonPress = ModulePrefs.boolean(PrefKeys.BUTTON_PRESS, PrefKeys.DEFAULT_MODULE)
        captureFps = PerformanceMode.entries.getOrNull(ModulePrefs.float(PrefKeys.PERFORMANCE_MODE, 0f).toInt())?.maxFps ?: 0
        batterySaverAction = ModulePrefs.float(PrefKeys.BATTERY_SAVER_ACTION, BatterySaverAction.ULTRA.code.toFloat()).toInt()
            .let { code -> BatterySaverAction.entries.firstOrNull { it.code == code } } ?: BatterySaverAction.ULTRA
        thermalAction = ThermalAction.entries.getOrNull(
            ModulePrefs.float(PrefKeys.THERMAL_ACTION, ThermalAction.SAVER.ordinal.toFloat()).toInt()
        ) ?: ThermalAction.SAVER
        batterySaverBackground = BatterySaverBackground.entries.getOrNull(
            ModulePrefs.float(PrefKeys.BATTERY_SAVER_BACKGROUND, BatterySaverBackground.SEMI_TRANSPARENT.ordinal.toFloat()).toInt()
        ) ?: BatterySaverBackground.SEMI_TRANSPARENT
        switchTint = percent(PrefKeys.SWITCH_TINT, PrefKeys.DEFAULT_SWITCH_TINT)
        sliders = ModulePrefs.boolean(PrefKeys.SLIDERS, PrefKeys.DEFAULT_MODULE)
        unlockRipple = ModulePrefs.boolean(PrefKeys.UNLOCK_RIPPLE, PrefKeys.DEFAULT_MODULE)
        chargingRipple = ModulePrefs.boolean(PrefKeys.CHARGING_RIPPLE, PrefKeys.DEFAULT_MODULE)
        unlockRippleDurationMs = ModulePrefs.float(PrefKeys.UNLOCK_RIPPLE_DURATION, PrefKeys.DEFAULT_UNLOCK_RIPPLE_DURATION).toLong()
        unlockRippleStrength = percent(PrefKeys.UNLOCK_RIPPLE_STRENGTH, PrefKeys.DEFAULT_UNLOCK_RIPPLE_STRENGTH)
        unlockRippleSpeed = percent(PrefKeys.UNLOCK_RIPPLE_SPEED, PrefKeys.DEFAULT_UNLOCK_RIPPLE_SPEED)
        dynamicIsland = ModulePrefs.boolean(PrefKeys.DYNAMIC_ISLAND, PrefKeys.DEFAULT_ISLAND)
        islandLandscape = ModulePrefs.boolean(PrefKeys.ISLAND_LANDSCAPE, PrefKeys.DEFAULT_ISLAND)
        iosTiles = ModulePrefs.boolean(PrefKeys.IOS_TILES, PrefKeys.DEFAULT_IOS_TILES)
        iosTilesFolder = ModulePrefs.boolean(PrefKeys.IOS_TILES_FOLDER, PrefKeys.DEFAULT_IOS_TILES_FOLDER)
        fontOpacity = percent(PrefKeys.FONT_OPACITY, PrefKeys.DEFAULT_FONT_OPACITY).coerceIn(0f, 1f)
        islandOffsetDp = ModulePrefs.float(PrefKeys.ISLAND_OFFSET, PrefKeys.DEFAULT_ISLAND_OFFSET) / 10f
        sliderTint = percent(PrefKeys.SLIDER_TINT, PrefKeys.DEFAULT_SLIDER_TINT)
        activeSliderTint = percent(PrefKeys.ACTIVE_SLIDER_TINT, PrefKeys.DEFAULT_ACTIVE_SLIDER_TINT)
        buttons = ModulePrefs.boolean(PrefKeys.BUTTONS, PrefKeys.DEFAULT_MODULE)
        buttonTint = percent(PrefKeys.BUTTON_TINT, PrefKeys.DEFAULT_BUTTON_TINT)
        volumePanel = ModulePrefs.boolean(PrefKeys.VOLUME_PANEL, PrefKeys.DEFAULT_MODULE)
        volumePanelTint = percent(PrefKeys.VOLUME_PANEL_TINT, PrefKeys.DEFAULT_VOLUME_PANEL_TINT)
        volumePanelButtonTint = percent(PrefKeys.VOLUME_PANEL_BUTTON_TINT, PrefKeys.DEFAULT_VOLUME_PANEL_BUTTON_TINT)
        activeVolumePanelButtonTint = percent(PrefKeys.ACTIVE_VOLUME_PANEL_BUTTON_TINT, PrefKeys.DEFAULT_ACTIVE_VOLUME_PANEL_BUTTON_TINT)
        volumePanelSliderTint = percent(PrefKeys.VOLUME_PANEL_SLIDER_TINT, PrefKeys.DEFAULT_VOLUME_PANEL_SLIDER_TINT)
        activeVolumePanelSliderTint = percent(PrefKeys.ACTIVE_VOLUME_PANEL_SLIDER_TINT, PrefKeys.DEFAULT_ACTIVE_VOLUME_PANEL_SLIDER_TINT)
        dialogs = ModulePrefs.boolean(PrefKeys.DIALOGS, PrefKeys.DEFAULT_MODULE)
        dialogTint = percent(PrefKeys.DIALOG_TINT, PrefKeys.DEFAULT_DIALOG_TINT)
        dialogButtonTint = percent(PrefKeys.DIALOG_BUTTON_TINT, PrefKeys.DEFAULT_DIALOG_BUTTON_TINT)
        dialogAccentTint = percent(PrefKeys.DIALOG_ACCENT_TINT, PrefKeys.DEFAULT_DIALOG_ACCENT_TINT)
        dialogActiveTint = percent(PrefKeys.DIALOG_ACTIVE_TINT, PrefKeys.DEFAULT_DIALOG_ACTIVE_TINT)
        toasts = ModulePrefs.boolean(PrefKeys.TOASTS, PrefKeys.DEFAULT_MODULE)
        toastTint = percent(PrefKeys.TOAST_TINT, PrefKeys.DEFAULT_TOAST_TINT)
        backGesture = ModulePrefs.boolean(PrefKeys.BACK_GESTURE, PrefKeys.DEFAULT_MODULE)
        backGestureTint = percent(PrefKeys.BACK_GESTURE_TINT, PrefKeys.DEFAULT_BACK_GESTURE_TINT)
        statusBarChips = ModulePrefs.boolean(PrefKeys.STATUS_BAR_CHIPS, PrefKeys.DEFAULT_MODULE)
        statusBarChipTint = percent(PrefKeys.STATUS_BAR_CHIP_TINT, PrefKeys.DEFAULT_STATUS_BAR_CHIP_TINT)
        transitions = ModulePrefs.boolean(PrefKeys.TRANSITIONS, PrefKeys.DEFAULT_MODULE)
        transitionTint = percent(PrefKeys.TRANSITION_TINT, PrefKeys.DEFAULT_TRANSITION_TINT)
        settingsCards = ModulePrefs.boolean(PrefKeys.SETTINGS_CARDS, PrefKeys.DEFAULT_MODULE)
        settingsCardTint = percent(PrefKeys.SETTINGS_CARD_TINT, PrefKeys.DEFAULT_SETTINGS_CARD_TINT)
        settingsIconTint = percent(PrefKeys.SETTINGS_ICON_TINT, PrefKeys.DEFAULT_SETTINGS_ICON_TINT)
        settingsAccentTint = percent(PrefKeys.SETTINGS_ACCENT_TINT, PrefKeys.DEFAULT_SETTINGS_ACCENT_TINT)
        installerDialogs = ModulePrefs.boolean(PrefKeys.INSTALLER_DIALOGS, PrefKeys.DEFAULT_MODULE)
        installerDialogTint = percent(PrefKeys.INSTALLER_DIALOG_TINT, PrefKeys.DEFAULT_INSTALLER_DIALOG_TINT)
        keyboard = ModulePrefs.boolean(PrefKeys.KEYBOARD, PrefKeys.DEFAULT_MODULE)
        keyboardTint = percent(PrefKeys.KEYBOARD_TINT, PrefKeys.DEFAULT_KEYBOARD_TINT)
        keyboardKeyTint = percent(PrefKeys.KEYBOARD_KEY_TINT, PrefKeys.DEFAULT_KEYBOARD_KEY_TINT)
        keyboardAccentTint = percent(PrefKeys.KEYBOARD_ACCENT_TINT, PrefKeys.DEFAULT_KEYBOARD_ACCENT_TINT)

        // Removed menu entries: keep their effects disabled.
        // QS tiles and the volume slider are still wired through TranssionGlassOverlay, so honor their toggles.
        footer = false
        brightness = false
        statusBarChips = false
        toasts = false
        lockscreenShortcuts = false
        fingerprint = false
        bouncer = false
        unlockRipple = false
        chargingRipple = false
        volumePanel = false
        dialogs = false
        powerMenu = false
        transitions = false
        backGesture = false
        buttons = false
        switches = false
        sliders = false
        settingsCards = false
        installerDialogs = false
        keyboard = false
    }

    private fun styleOf(blurDp: Float, refraction: Float, reflection: Float, rim: Float, shadow: Float) =
        SurfaceStyle(
            blurRadiusPx = blurDp * density(),
            style = LiquidGlassStyle(
                refraction = refraction / 100f,
                reflection = reflection / 100f,
                rim = rim / 100f,
                shadow = shadow / 100f
            )
        )

    private fun override(surface: String, param: String, inherited: Float): Float {
        val value = ModulePrefs.float(PrefKeys.styleOverride(surface, param), PrefKeys.INHERIT)
        return if (value < 0f) inherited else value
    }

    private fun density(): Float = Resources.getSystem().displayMetrics.density

    private fun percent(key: String, default: Float): Float = ModulePrefs.float(key, default) / 100f
}
