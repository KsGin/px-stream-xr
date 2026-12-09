package com.pico.ps5stream.ui

import com.metallic.chiaki.lib.Codec
import com.metallic.chiaki.lib.VideoFPSPreset
import com.metallic.chiaki.lib.VideoResolutionPreset
import com.pico.ps5stream.data.PicoControllerMode
import com.pico.ps5stream.data.SmoothnessMode
import com.pico.ps5stream.data.StreamSettings
import com.pico.ps5stream.data.UpscaleMode
import com.pico.ps5stream.render.CinemaRenderParams
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppBrandAndSettingsTest {
    @Test
    fun appBrand_nonEmptyAndIndependent() {
        assertTrue(AppBrand.APP_NAME.isNotBlank())
        assertTrue(AppBrand.APP_SUBTITLE.isNotBlank())
        assertTrue(AppBrand.OPEN_SOURCE_SUMMARY.contains("AGPL"))
        assertFalse(AppBrand.APP_NAME.contains("PlayStation", ignoreCase = true))
        assertFalse(AppBrand.APP_NAME.contains("PS5", ignoreCase = true))
    }

    @Test
    fun streamSettings_defaultsAreSafeForCinemaXr() {
        val defaults = StreamSettings()
        assertEquals(VideoResolutionPreset.RES_1080P, defaults.resolution)
        assertEquals(VideoFPSPreset.FPS_60, defaults.fps)
        assertEquals(Codec.CODEC_H265, defaults.codec)
        assertTrue(defaults.bitrateKbps in 10_000..50_000)
        assertEquals(SmoothnessMode.VSYNC_PACER_90HZ, defaults.smoothnessMode)
        assertEquals(UpscaleMode.ULTRA_RECONSTRUCT, defaults.upscaleMode)
        assertEquals(PicoControllerMode.OFF, defaults.picoControllerMode)
        assertFalse(defaults.hdrToneMapping)
        assertFalse(defaults.showTelemetryHud)
        assertTrue(defaults.screenCurvature in 0f..0.65f)
        assertTrue(defaults.environmentDimming in 0f..0.96f)
        assertTrue(defaults.panoramicWidthMeters in 2.6f..5.6f)
        assertTrue(defaults.panoramicCurvatureDeg in 0f..85f)
        assertTrue(defaults.panoramicDistanceMeters in 2.2f..4.6f)
        assertEquals(0, defaults.panoramicTheaterEnv)
    }

    @Test
    fun cinemaRenderParams_supportsDemoAndLiveDefaults() {
        val live = CinemaRenderParams()
        assertFalse(live.demoMode)
        assertTrue(live.environmentDimming in 0f..0.96f)

        val demo = CinemaRenderParams(
            demoMode = true,
            curvature = 0.40f,
            screenScale = 1.35f,
            environmentDimming = 0.80f
        )
        assertTrue(demo.demoMode)
        assertEquals(0.40f, demo.curvature, 0.001f)
        assertEquals(1.35f, demo.screenScale, 0.001f)
        assertEquals(0.80f, demo.environmentDimming, 0.001f)
    }
}
