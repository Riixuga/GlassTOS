package com.miko.ghost.ui.settings

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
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
import androidx.compose.ui.unit.dp
import com.miko.ghost.ui.components.GlassContainer
import com.miko.ghost.ui.components.GlassScene

/**
 * Pinned preview of the iOS tiles page: the same blocks the quick settings panel has (the two connectivity pills,
 * the media card, the two sliders and a few tiles) sliding between the stock arrangement and the iOS one.
 */
@Composable
internal fun IosTilesPreview(enabled: Boolean, modifier: Modifier = Modifier) {
    GlassContainer(CardShape, modifier.fillMaxWidth(), frosted = true) {
        Box(
            Modifier
                .fillMaxWidth()
                .height(IosPreviewHeight)
                .padding(8.dp)
                .clip(IosPreviewInner)
        ) {
            GlassScene(Modifier.fillMaxSize())
            Box(
                Modifier
                    .align(Alignment.Center)
                    .size(IosGridWidth, IosGridHeight)
            ) {
                IosBlocks.forEach { block -> IosPreviewBlock(block, enabled) }
            }
        }
    }
}

@Composable
private fun IosPreviewBlock(block: IosBlock, enabled: Boolean) {
    val col = if (enabled) block.iosCol else block.oriCol
    val row = if (enabled) block.iosRow else block.oriRow
    val x by animateDpAsState(IosPitch * col, tween(IOS_MOVE_MS), label = "iosTileX")
    val y by animateDpAsState(IosPitch * row, tween(IOS_MOVE_MS), label = "iosTileY")
    Box(
        Modifier
            .offset(x = x, y = y)
            .size(
                IosCell * block.cols + IosGap * (block.cols - 1),
                IosCell * block.rows + IosGap * (block.rows - 1)
            )
            .background(Color.White.copy(alpha = block.alpha), IosBlockShape)
    )
}

private class IosBlock(
    val oriCol: Int,
    val oriRow: Int,
    val iosCol: Int,
    val iosRow: Int,
    val cols: Int,
    val rows: Int,
    val alpha: Float
)

private val IosCell = 28.dp
private val IosGap = 5.dp
private val IosPitch = IosCell + IosGap
private val IosGridWidth = IosCell * 4 + IosGap * 3
private val IosGridHeight = IosCell * 5 + IosGap * 4
private val IosPreviewHeight = 196.dp
private val IosPreviewInner = RoundedCornerShape(22.dp)
private val IosBlockShape = RoundedCornerShape(9.dp)
private const val IOS_MOVE_MS = 320

private val IosBlocks = listOf(
    // Wi-Fi and mobile data pills
    IosBlock(0, 0, 0, 0, 2, 1, 0.34f),
    IosBlock(2, 0, 0, 1, 2, 1, 0.34f),
    // Media card and the brightness / volume sliders
    IosBlock(0, 1, 2, 0, 2, 2, 0.28f),
    IosBlock(2, 1, 2, 2, 2, 2, 0.28f),
    // Tiles
    IosBlock(0, 3, 0, 2, 1, 1, 0.22f),
    IosBlock(1, 3, 1, 2, 1, 1, 0.22f),
    IosBlock(2, 3, 0, 3, 1, 1, 0.22f),
    IosBlock(3, 3, 1, 3, 1, 1, 0.22f),
    IosBlock(0, 4, 0, 4, 1, 1, 0.22f),
    IosBlock(1, 4, 1, 4, 1, 1, 0.22f),
    IosBlock(2, 4, 2, 4, 1, 1, 0.22f),
    IosBlock(3, 4, 3, 4, 1, 1, 0.22f)
)
