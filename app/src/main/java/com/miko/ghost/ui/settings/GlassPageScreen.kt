package com.miko.ghost.ui.settings

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.miko.ghost.R
import com.miko.ghost.domain.model.BatterySaverAction
import com.miko.ghost.domain.model.GlassLevel
import com.miko.ghost.domain.model.GlassToggle
import com.miko.ghost.domain.model.PerformanceMode
import com.miko.ghost.domain.model.StyleParam
import com.miko.ghost.domain.model.BatterySaverBackground
import com.miko.ghost.domain.model.ThermalAction
import com.miko.ghost.ui.components.ChoiceDialog
import com.miko.ghost.ui.components.ChoiceOption
import com.miko.ghost.ui.components.GlassContainer
import com.miko.ghost.ui.components.PageScaffold
import com.miko.ghost.ui.components.pressable
import com.miko.ghost.ui.theme.OnInk
import com.miko.ghost.ui.theme.OnInkMuted

@Composable
fun GlassPageScreen(page: GlassPage, viewModel: SettingsViewModel, onBack: () -> Unit) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val settings = state.settings
    val toggle = page.toggle
    val surface = page.surface
    val master = settings.isOn(GlassToggle.ENABLED)
    val active = master && (toggle == null || settings.isOn(toggle))
    val dim by animateFloatAsState(if (active) 1f else DIMMED_ALPHA, tween(DIM_MS), label = "pageDim")
    val masterDim by animateFloatAsState(if (master) 1f else DIMMED_ALPHA, tween(DIM_MS), label = "masterDim")
    val dimmed = Modifier
        .fillMaxWidth()
        .graphicsLayer { alpha = dim }
    val styleDrafts = remember(page) { mutableStateMapOf<StyleParam, Float>() }
    val levelDrafts = remember(page) { mutableStateMapOf<GlassLevel, Float>() }

    fun styleValue(param: StyleParam): Float =
        styleDrafts[param] ?: if (surface == null) settings.style(param) else settings.effective(surface, param)

    fun levelValue(level: GlassLevel): Float = levelDrafts[level] ?: settings.level(level)

    var choice by remember { mutableStateOf<PerformanceChoice?>(null) }
    val modeOptions = PerformanceMode.entries.map { ChoiceOption(stringResource(modeTitle(it)), stringResource(modeSummary(it))) }
    val saverOptions = BatterySaverAction.entries.map { ChoiceOption(stringResource(saverTitle(it)), stringResource(saverSummary(it))) }
    val thermalOptions = ThermalAction.entries.map { ChoiceOption(stringResource(thermalTitle(it)), stringResource(thermalSummary(it))) }
    val saverBackgroundOptions = BatterySaverBackground.entries.map {
        ChoiceOption(stringResource(saverBackgroundTitle(it)), stringResource(saverBackgroundSummary(it)))
    }

    PageScaffold(
        title = stringResource(page.pageTitle),
        onBack = onBack,
        pinned = if (page == GlassPage.UNLOCK_RIPPLE && state.loaded) {
            {
                RipplePreview(
                    durationMs = levelValue(GlassLevel.UNLOCK_RIPPLE_DURATION),
                    strength = levelValue(GlassLevel.UNLOCK_RIPPLE_STRENGTH) / PERCENT,
                    speed = levelValue(GlassLevel.UNLOCK_RIPPLE_SPEED) / PERCENT,
                    modifier = dimmed
                )
            }
        } else if (page == GlassPage.DYNAMIC_ISLAND && state.loaded) {
            {
                IslandPreview(offsetDeciDp = levelValue(GlassLevel.ISLAND_OFFSET), modifier = dimmed)
            }
        } else if (page == GlassPage.IOS_TILES && state.loaded) {
            {
                IosTilesPreview(enabled = settings.isOn(GlassToggle.IOS_TILES), modifier = dimmed)
            }
        } else if (page == GlassPage.FONT_OPACITY && state.loaded) {
            {
                FontOpacityPreview(opacity = levelValue(GlassLevel.FONT_OPACITY) / PERCENT, modifier = dimmed)
            }
        } else if (page == GlassPage.LOCKSCREEN_CLOCK && state.loaded) {
            {
                ClockPreview(
                    blurDp = styleValue(StyleParam.BLUR_RADIUS),
                    refraction = styleValue(StyleParam.REFRACTION) / PERCENT,
                    reflection = styleValue(StyleParam.REFLECTION) / PERCENT,
                    rim = styleValue(StyleParam.RIM) / PERCENT,
                    tint = levelValue(GlassLevel.LOCKSCREEN_CLOCK_TINT) / PERCENT,
                    saturation = levelValue(GlassLevel.LOCKSCREEN_CLOCK_SATURATION) / PERCENT,
                    shadow = styleValue(StyleParam.SHADOW) / PERCENT,
                    modifier = dimmed
                )
            }
        } else if (page != GlassPage.PERFORMANCE && state.loaded) {
            {
                GlassPreview(
                    blurDp = if (StyleParam.BLUR_RADIUS in page.styleParams) styleValue(StyleParam.BLUR_RADIUS) else 0f,
                    refraction = if (StyleParam.REFRACTION in page.styleParams) styleValue(StyleParam.REFRACTION) / PERCENT else 0f,
                    reflection = styleValue(StyleParam.REFLECTION) / PERCENT,
                    rim = styleValue(StyleParam.RIM) / PERCENT,
                    shadow = styleValue(StyleParam.SHADOW) / PERCENT,
                    tints = page.levels.map { levelValue(it) / PERCENT },
                    pieces = rememberPreviewPieces(page),
                    // The wallpaper page shows its own dim on the preview scene instead of a glass piece.
                    sceneDim = when (page) {
                        GlassPage.BACKGROUND -> levelValue(GlassLevel.BACKGROUND_DIM) / PERCENT
                        GlassPage.WALLPAPER_DIM -> levelValue(GlassLevel.WALLPAPER_DIM) / PERCENT
                        else -> 0f
                    },
                    sceneBlurDp = if (page == GlassPage.BACKGROUND) levelValue(GlassLevel.BACKGROUND_BLUR) / PERCENT * SCENE_BLUR_MAX else 0f,
                    showGlass = page.hasStyle,
                    modifier = dimmed
                )
            }
        } else {
            null
        },
        overlay = {
            ChoiceDialog(
                visible = choice == PerformanceChoice.MODE,
                title = stringResource(R.string.performance_frame_rate),
                options = modeOptions,
                selected = settings.performance.ordinal,
                onSelect = { viewModel.onPerformance(PerformanceMode.entries[it]) },
                onDismiss = { choice = null }
            )
            ChoiceDialog(
                visible = choice == PerformanceChoice.SAVER,
                title = stringResource(R.string.performance_saver_title),
                options = saverOptions,
                selected = settings.batterySaver.ordinal,
                onSelect = { viewModel.onBatterySaver(BatterySaverAction.entries[it]) },
                onDismiss = { choice = null }
            )
            ChoiceDialog(
                visible = choice == PerformanceChoice.THERMAL,
                title = stringResource(R.string.performance_thermal_title),
                options = thermalOptions,
                selected = settings.thermal.ordinal,
                onSelect = { viewModel.onThermal(ThermalAction.entries[it]) },
                onDismiss = { choice = null }
            )
            ChoiceDialog(
                visible = choice == PerformanceChoice.SAVER_BACKGROUND,
                title = stringResource(R.string.section_battery_saver_background),
                options = saverBackgroundOptions,
                selected = settings.batterySaverBackground.ordinal,
                onSelect = { viewModel.onBatterySaverBackground(BatterySaverBackground.entries[it]) },
                onDismiss = { choice = null }
            )
        }
    ) {
        if (toggle == null) item(key = "summary") { Caption(stringResource(page.summary)) }
        if (!state.loaded) return@PageScaffold
        if (toggle != null) {
            item(key = "toggle") {
                GlassContainer(
                    CardShape,
                    Modifier
                        .fillMaxWidth()
                        .animateItem()
                        .graphicsLayer { alpha = masterDim },
                    enabled = master
                ) {
                    ToggleRow(
                        stringResource(R.string.page_enabled),
                        stringResource(page.summary),
                        settings.isOn(toggle)
                    ) { viewModel.onToggle(toggle, it) }
                }
            }
        }
        if (page.options.isNotEmpty()) {
            item(key = "options") {
                GlassContainer(CardShape, dimmed.animateItem(), enabled = active) {
                    page.options.forEachIndexed { index, option ->
                        if (index > 0) RowDivider()
                        ToggleRow(
                            stringResource(optionTitle(option)),
                            stringResource(optionSummary(option)),
                            settings.isOn(option)
                        ) { viewModel.onToggle(option, it) }
                    }
                }
            }
        }
        if (page.levels.isNotEmpty()) {
            val levelsTitle = when (page) {
                GlassPage.WALLPAPER_DIM, GlassPage.STYLE -> R.string.section_dim
                GlassPage.FONT_OPACITY -> R.string.section_opacity
                else -> R.string.section_tint
            }
            item(key = "tint_label") { SectionLabel(stringResource(levelsTitle), Modifier.animateItem(), R.drawable.ic_section_tint) }
            item(key = "tints") {
                GlassContainer(CardShape, dimmed.animateItem(), enabled = active) {
                    page.levels.forEachIndexed { index, level ->
                        if (index > 0) RowDivider()
                        LevelSlider(
                            label = stringResource(levelLabel(level)),
                            value = settings.level(level),
                            max = level.max,
                            percentOfMax = false,
                            modified = settings.level(level).toInt() != state.defaults.level(level).toInt(),
                            onChange = { viewModel.onLevelChange(level, it) },
                            onReset = {
                                levelDrafts.remove(level)
                                viewModel.onLevelReset(level)
                            },
                            onDraft = { levelDrafts[level] = it },
                            min = level.min,
                            unit = level.unit
                        )
                    }
                }
            }
        }
        if (page.motion.isNotEmpty()) {
            item(key = "motion_label") {
                SectionLabel(stringResource(R.string.section_animation), Modifier.animateItem(), R.drawable.ic_section_animation)
            }
            item(key = "motion") {
                GlassContainer(CardShape, dimmed.animateItem(), enabled = active) {
                    page.motion.forEachIndexed { index, level ->
                        if (index > 0) RowDivider()
                        LevelSlider(
                            label = stringResource(levelLabel(level)),
                            value = settings.level(level),
                            max = level.max,
                            percentOfMax = false,
                            modified = settings.level(level).toInt() != state.defaults.level(level).toInt(),
                            onChange = { viewModel.onLevelChange(level, it) },
                            onReset = {
                                levelDrafts.remove(level)
                                viewModel.onLevelReset(level)
                            },
                            onDraft = { levelDrafts[level] = it },
                            min = level.min,
                            unit = level.unit
                        )
                    }
                }
            }
        }
        if (page.position.isNotEmpty()) {
            item(key = "position_label") {
                SectionLabel(stringResource(R.string.section_position), Modifier.animateItem(), R.drawable.ic_section_position)
            }
            item(key = "position") {
                GlassContainer(CardShape, dimmed.animateItem(), enabled = active) {
                    page.position.forEachIndexed { index, level ->
                        if (index > 0) RowDivider()
                        LevelSlider(
                            label = stringResource(levelLabel(level)),
                            value = settings.level(level),
                            max = level.max,
                            percentOfMax = false,
                            modified = settings.level(level).toInt() != state.defaults.level(level).toInt(),
                            onChange = { viewModel.onLevelChange(level, it) },
                            onReset = {
                                levelDrafts.remove(level)
                                viewModel.onLevelReset(level)
                            },
                            onDraft = { levelDrafts[level] = it },
                            min = level.min,
                            unit = level.unit
                        )
                    }
                }
            }
        }
        if (page == GlassPage.STYLE && state.loaded) {
            item(key = "presets") {
                GlassContainer(CardShape, dimmed.animateItem(), enabled = active) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .pressable(Role.Button) {
                                viewModel.onStyleChange(null, StyleParam.BLUR_RADIUS, 4f)
                                viewModel.onStyleChange(null, StyleParam.REFRACTION, 200f)
                                viewModel.onStyleChange(null, StyleParam.REFLECTION, 20f)
                                viewModel.onStyleChange(null, StyleParam.RIM, 50f)
                                viewModel.onStyleChange(null, StyleParam.SHADOW, 50f)
                            }
                            .padding(horizontal = 20.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(stringResource(R.string.preset_liquid_glass), style = MaterialTheme.typography.titleSmall, color = OnInk, modifier = Modifier.weight(1f))
                        Text(stringResource(R.string.preset_liquid_glass_summary), style = MaterialTheme.typography.bodySmall, color = OnInkMuted)
                    }
                    RowDivider()
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .pressable(Role.Button) {
                                viewModel.onStyleChange(null, StyleParam.BLUR_RADIUS, 24f)
                                viewModel.onStyleChange(null, StyleParam.REFRACTION, 200f)
                                viewModel.onStyleChange(null, StyleParam.REFLECTION, 20f)
                                viewModel.onStyleChange(null, StyleParam.RIM, 50f)
                                viewModel.onStyleChange(null, StyleParam.SHADOW, 50f)
                            }
                            .padding(horizontal = 20.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(stringResource(R.string.preset_frosted), style = MaterialTheme.typography.titleSmall, color = OnInk, modifier = Modifier.weight(1f))
                        Text(stringResource(R.string.preset_frosted_summary), style = MaterialTheme.typography.bodySmall, color = OnInkMuted)
                    }
                }
            }
        }
        if (page.hasStyle) {
            if (surface != null) {
                item(key = "style_label") { SectionLabel(stringResource(R.string.section_glass), Modifier.animateItem(), R.drawable.ic_section_glass) }
            }
            item(key = "style") {
                GlassContainer(CardShape, dimmed.animateItem(), enabled = active) {
                    page.styleParams.forEachIndexed { index, param ->
                        if (index > 0) RowDivider()
                        val value = if (surface == null) settings.style(param) else settings.effective(surface, param)
                        val modified = if (surface == null) {
                            value.toInt() != state.defaults.style(param).toInt()
                        } else {
                            settings.override(surface, param) != null
                        }
                        LevelSlider(
                            label = stringResource(styleLabel(param)),
                            value = value,
                            max = param.max,
                            percentOfMax = param == StyleParam.BLUR_RADIUS,
                            modified = modified,
                            onChange = { viewModel.onStyleChange(surface, param, it) },
                            onReset = {
                                styleDrafts.remove(param)
                                viewModel.onStyleReset(surface, param)
                            },
                            onDraft = { styleDrafts[param] = it }
                        )
                    }
                }
            }
        }
        if (page == GlassPage.PERFORMANCE) {
            item(key = "performance_hero") {
                PerformanceHero(settings.performance, settings.batterySaver, dimmed.animateItem())
            }
            item(key = "frame_rate_label") {
                SectionLabel(stringResource(R.string.performance_frame_rate), Modifier.animateItem(), R.drawable.ic_section_frame_rate)
            }
            item(key = "performance") {
                PerformanceCard(
                    mode = settings.performance,
                    saver = settings.batterySaver,
                    thermal = settings.thermal,
                    enabled = active,
                    onOpenMode = { choice = PerformanceChoice.MODE },
                    onOpenSaver = { choice = PerformanceChoice.SAVER },
                    onOpenThermal = { choice = PerformanceChoice.THERMAL },
                    modifier = dimmed.animateItem()
                )
            }
            item(key = "battery_saver_label") {
                SectionLabel(stringResource(R.string.section_battery_saver_group), Modifier.animateItem(), R.drawable.ic_section_battery)
            }
            item(key = "battery_saver") {
                GlassContainer(CardShape, dimmed.animateItem(), enabled = active) {
                    ChoiceRow(
                        stringResource(R.string.qs_background),
                        stringResource(saverBackgroundTitle(settings.batterySaverBackground))
                    ) { choice = PerformanceChoice.SAVER_BACKGROUND }
                }
            }
        }
    }
}

@Composable
private fun Caption(text: String, modifier: Modifier = Modifier) {
    Text(
        text,
        style = MaterialTheme.typography.bodyMedium,
        color = OnInkMuted,
        modifier = modifier.padding(start = 4.dp, end = 4.dp)
    )
}

private const val DIM_MS = 300
private const val PERCENT = 100f
private const val SCENE_BLUR_MAX = 24f
