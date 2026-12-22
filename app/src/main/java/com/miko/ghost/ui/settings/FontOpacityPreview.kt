package com.miko.ghost.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.miko.ghost.R
import com.miko.ghost.ui.components.GlassContainer
import com.miko.ghost.ui.theme.OnInk

/** Pinned preview of the Font opacity page: sample tile and app labels at the chosen opacity. */
@Composable
internal fun FontOpacityPreview(opacity: Float, modifier: Modifier = Modifier) {
    val alpha = opacity.coerceIn(0f, 1f)
    val label = OnInk.copy(alpha = alpha)
    GlassContainer(CardShape, modifier.fillMaxWidth(), frosted = true) {
        Box(
            Modifier
                .fillMaxWidth()
                .height(PREVIEW_HEIGHT)
                .padding(12.dp),
            contentAlignment = Alignment.Center
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(18.dp)) {
                    listOf(
                        R.string.mod_tiles,
                        R.string.mod_brightness,
                        R.string.mod_volume
                    ).forEach { title ->
                        Text(
                            stringResource(title),
                            style = MaterialTheme.typography.titleSmall,
                            color = label
                        )
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(18.dp)) {
                    listOf(
                        R.string.about_telegram_value,
                        R.string.page_style,
                        R.string.mod_icons
                    ).forEach { title ->
                        Text(
                            stringResource(title),
                            style = MaterialTheme.typography.bodySmall,
                            color = label
                        )
                    }
                }
            }
        }
    }
}

private val PREVIEW_HEIGHT = 132.dp
