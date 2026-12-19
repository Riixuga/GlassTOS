package com.miko.ghost.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.miko.ghost.BuildConfig
import com.miko.ghost.R
import com.miko.ghost.domain.model.ModuleStatus
import com.miko.ghost.ui.components.AppIcon
import com.miko.ghost.ui.components.GlassContainer
import com.miko.ghost.ui.theme.Accent
import com.miko.ghost.ui.theme.LocalPalette
import com.miko.ghost.ui.theme.Negative
import com.miko.ghost.ui.theme.OnInk
import com.miko.ghost.ui.theme.OnInkMuted
import com.miko.ghost.ui.theme.Positive
import com.miko.ghost.ui.theme.Surface
import com.miko.ghost.ui.theme.Warning
import com.kyant.shapes.Capsule

@Composable
internal fun HeroCard(status: ModuleStatus, modifier: Modifier = Modifier) {
    val tint = if (LocalPalette.current.isDark) HERO_TINT_DARK else HERO_TINT_LIGHT
    GlassContainer(HeroShape, modifier.fillMaxWidth(), tint = { tint }) {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(start = 20.dp, end = 20.dp, top = 22.dp, bottom = 20.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                Modifier
                    .size(ICON_SIZE)
                    .clip(IconShape)
                    .background(Accent.copy(alpha = ICON_FILL)),
                contentAlignment = Alignment.Center
            ) {
                AppIcon(R.drawable.ic_launcher_monochrome, tint = Accent, size = 40.dp)
            }
            Spacer(Modifier.width(16.dp))
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.app_name), style = MaterialTheme.typography.headlineMedium, color = OnInk)
                Text(
                    stringResource(R.string.about_tagline),
                    style = MaterialTheme.typography.bodySmall,
                    color = OnInkMuted,
                    modifier = Modifier.padding(top = 2.dp)
                )
            }
        }
        Row(
            Modifier
                .fillMaxWidth()
                .padding(start = 20.dp, end = 20.dp, bottom = 20.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            StatusPill(status)
            Spacer(Modifier.weight(1f))
            VersionPill(stringResource(R.string.hero_version, BuildConfig.VERSION_NAME))
        }
    }
}

@Composable
private fun StatusPill(status: ModuleStatus) {
    val label = when {
        status.safeMode -> stringResource(R.string.hero_paused)
        !status.frameworkActive -> stringResource(R.string.hero_detached)
        status.restartNeeded -> stringResource(R.string.hero_restart)
        else -> stringResource(R.string.hero_running)
    }
    val dot = when {
        status.safeMode || !status.frameworkActive -> Negative
        status.restartNeeded -> Warning
        else -> Positive
    }
    Row(
        Modifier
            .clip(Capsule())
            .background(Surface)
            .padding(horizontal = 14.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            Modifier
                .size(DOT_SIZE)
                .background(dot, CircleShape)
        )
        Spacer(Modifier.width(8.dp))
        Text(label, style = MaterialTheme.typography.labelLarge, color = OnInk, maxLines = 1)
    }
}

@Composable
private fun VersionPill(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.labelLarge,
        color = OnInk,
        maxLines = 1,
        modifier = Modifier
            .clip(Capsule())
            .background(Surface)
            .padding(horizontal = 14.dp, vertical = 8.dp)
    )
}

private val HeroShape = RoundedCornerShape(30.dp)
private val IconShape = RoundedCornerShape(20.dp)
private val ICON_SIZE = 64.dp
private val DOT_SIZE = 8.dp
private const val ICON_FILL = 0.18f
private val HERO_TINT_DARK = Color(0xFF0A1C4A).copy(alpha = 0.55f)
private val HERO_TINT_LIGHT = Color(0xFF2F5FD0).copy(alpha = 0.3f)
