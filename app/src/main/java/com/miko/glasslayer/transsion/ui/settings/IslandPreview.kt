package com.miko.glasslayer.transsion.ui.settings

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.coerceAtLeast
import androidx.compose.ui.unit.dp
import com.miko.glasslayer.transsion.ui.components.GlassContainer
import com.miko.glasslayer.transsion.ui.components.GlassScene

/**
 * Pinned preview of the Dynamic Island page: a black capsule at the top of a mock screen that follows the position
 * slider in real dp (1 preview dp is 1 screen dp), with an outline marking where the stock island sits.
 */
@Composable
internal fun IslandPreview(offsetDeciDp: Float, modifier: Modifier = Modifier) {
    val target = (STOCK_TOP + (offsetDeciDp / DECI).dp).coerceAtLeast(0.dp)
    val top by animateDpAsState(target, tween(MOVE_MS), label = "islandTop")
    GlassContainer(CardShape, modifier.fillMaxWidth(), frosted = true) {
        Box(
            Modifier
                .fillMaxWidth()
                .height(PREVIEW_HEIGHT)
                .padding(8.dp)
                .clip(InnerShape)
        ) {
            GlassScene(Modifier.fillMaxSize())
            Box(
                Modifier
                    .align(Alignment.TopCenter)
                    .offset(y = STOCK_TOP)
                    .size(PILL_WIDTH, PILL_HEIGHT)
                    .border(1.dp, Color.White.copy(alpha = GHOST_ALPHA), PillShape)
            )
            Box(
                Modifier
                    .align(Alignment.TopCenter)
                    .offset(y = top)
                    .size(PILL_WIDTH, PILL_HEIGHT)
                    .background(Color.Black, PillShape)
            )
        }
    }
}

private val PREVIEW_HEIGHT = 196.dp
private val InnerShape = RoundedCornerShape(22.dp)
private val PillShape = RoundedCornerShape(50)
private val STOCK_TOP = 26.dp
private val PILL_WIDTH = 120.dp
private val PILL_HEIGHT = 34.dp
private const val DECI = 10f
private const val MOVE_MS = 180
private const val GHOST_ALPHA = 0.3f
