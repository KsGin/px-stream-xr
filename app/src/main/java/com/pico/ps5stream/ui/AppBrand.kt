package com.pico.ps5stream.ui

import androidx.compose.ui.graphics.Color

/**
 * Single-source brand and design-accent registry.
 * Native SpatialUI [com.pico.spatial.ui.design.PicoTheme.colorScheme] roles remain untouched.
 */
object AppBrand {
    const val APP_NAME = "PX 串流"
    const val APP_SUBTITLE = "低延迟空间巨幕主机串流 · 兼容 chiaki-ng 协议"
    const val OPEN_SOURCE_SUMMARY =
        "底层串流协议基于开源项目 chiaki-ng（AGPL-3.0-only w/ OpenSSL Exception），低延迟音频基于 Google Oboe（Apache-2.0）。本应用为独立第三方空间串流工具，与 Sony Interactive Entertainment 无隶属或官方授权关系。"
}

// Minimal app-owned semantic accent tokens (lowerCamelCase)
internal val cinemaAccentBlue = Color(0xFF0A84FF) // design-style: fixed-figma-color brand-accent
internal val cinemaCloudPurple = Color(0xFF5E5CE6) // design-style: fixed-figma-color brand-cloud
internal val cinemaStatusOnline = Color(0xFF30D158) // design-style: fixed-figma-color status-online
internal val cinemaStatusStandby = Color(0xFFFF9F0A) // design-style: fixed-figma-color status-standby
internal val cinemaStatusDanger = Color(0xFFFF453A) // design-style: fixed-figma-color status-danger
internal val cinemaOverlayScrim = Color(0xE810141E) // design-style: fixed-figma-color cinema-scrim
