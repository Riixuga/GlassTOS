package com.miko.ghost.ui.theme

import androidx.compose.ui.graphics.Color

val LightPalette = Palette(
    isDark = false,
    ink = Color(0xFFF2F5FB),
    onInk = Color(0xFF000000),
    onInkMuted = Color(0x993C3C43),
    onInkFaint = Color(0x4D3C3C43),
    container = Color.White.copy(alpha = 0.5f),
    hairline = Color(0x1F000000),
    accent = Color(0xFFFF0038),
    toggleTrack = Color(0xFF787878).copy(alpha = 0.2f),
    toggleOn = Color(0xFFFF0038),
    mesh = listOf(Color(0xFFF1F5FC), Color(0xFFC6D8F0), Color(0xFFCBD3F2), Color(0xFFD2E6F2))
)

val DarkPalette = Palette(
    isDark = true,
    ink = Color(0xFF01030A),
    onInk = Color(0xFFF2F2F7),
    onInkMuted = Color(0x99EBEBF5),
    onInkFaint = Color(0x4DEBEBF5),
    container = Color.White.copy(alpha = 0.1f),
    hairline = Color(0x1FFFFFFF),
    accent = Color(0xFFFF0038),
    toggleTrack = Color(0xFF787880).copy(alpha = 0.36f),
    toggleOn = Color(0xFFFF0038),
    mesh = listOf(Color(0xFF01030C), Color(0xFF02091D), Color(0xFF03102F), Color(0xFF010208))
)
