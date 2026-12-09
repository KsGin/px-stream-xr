package com.pico.ps5stream.data

import android.content.Context
import android.util.Base64
import com.metallic.chiaki.lib.Codec
import com.metallic.chiaki.lib.VideoFPSPreset
import com.metallic.chiaki.lib.VideoResolutionPreset
import org.json.JSONArray
import org.json.JSONObject

enum class UpscaleMode(val value: Int) {
    NATIVE(0),
    FSR_CLASSIC(1),
    ULTRA_RECONSTRUCT(2);

    companion object {
        fun fromValue(v: Int): UpscaleMode = values().firstOrNull { it.value == v } ?: ULTRA_RECONSTRUCT
    }
}

enum class SmoothnessMode(val value: Int) {
    VSYNC_PACER_90HZ(0),
    OPTICAL_FLOW_90FPS(1),
    ADAPTIVE_SMOOTH(2);

    companion object {
        fun fromValue(v: Int): SmoothnessMode = values().firstOrNull { it.value == v } ?: VSYNC_PACER_90HZ
    }
}

enum class PicoControllerMode(val value: Int) {
    /** Automatically enable PICO dual controllers when no Bluetooth gamepad is connected. */
    AUTO(0),
    /** Always enable PICO dual controllers alongside Bluetooth gamepad. */
    ALWAYS_ON(1),
    /** Bluetooth DualSense / USB gamepad only; keep Shared Space window without opening Full Space Stage. */
    OFF(2);

    companion object {
        fun fromValue(v: Int): PicoControllerMode = values().firstOrNull { it.value == v } ?: AUTO
    }
}

enum class ConnectionRoute {
    LAN,
    PSN_CLOUD,
    DIRECT_WAN
}

data class SavedHost(
    val id: String,
    val name: String,
    val hostAddr: String,
    val isPs5: Boolean,
    val serverMacHex: String,
    val rpRegistKeyBase64: String,
    val rpKeyBase64: String,
    val psnAccountIdBase64: String,
    val remoteAddr: String = "",
    val psnConsoleDuid: String = ""
) {
    fun rpRegistKeyBytes(): ByteArray = Base64.decode(rpRegistKeyBase64, Base64.DEFAULT)
    fun rpKeyBytes(): ByteArray = Base64.decode(rpKeyBase64, Base64.DEFAULT)
}

data class PsnCloudAuth(
    val accessToken: String = "",
    val refreshToken: String = "",
    val expiresAtMs: Long = 0L,
    val clientDuid: String = ""
) {
    val isSignedIn: Boolean
        get() = refreshToken.isNotBlank() || accessToken.isNotBlank()
}

data class StreamSettings(
    val resolution: VideoResolutionPreset = VideoResolutionPreset.RES_1080P,
    val fps: VideoFPSPreset = VideoFPSPreset.FPS_60,
    val codec: Codec = Codec.CODEC_H265,
    val bitrateKbps: Int = 25000,
    val swapCrossCircle: Boolean = false,
    // Core visual & smoothness settings
    val upscaleMode: UpscaleMode = UpscaleMode.ULTRA_RECONSTRUCT,
    val casSharpening: Float = 0.78f,
    val hdrToneMapping: Boolean = false,
    val smoothnessMode: SmoothnessMode = SmoothnessMode.VSYNC_PACER_90HZ,
    val showTelemetryHud: Boolean = false,
    // Essential cinema optics (window size & lie-down angle are handled natively by PICO OS 6)
    val screenCurvature: Float = 0.0f,
    val environmentDimming: Float = 0.75f,
    // True 3D panoramic curved giant screen preferences (Stage mode)
    val panoramicWidthMeters: Float = 4.2f,
    val panoramicCurvatureDeg: Float = 56f,
    val panoramicDistanceMeters: Float = 3.2f,
    /** 0 = Mixed passthrough, 1 = Soft dim theater, 2 = Pure dark IMAX theater */
    val panoramicTheaterEnv: Int = 0,
    // Connection convenience
    val autoConnectLastHost: Boolean = true,
    val autoReconnect: Boolean = true,
    // PICO 6DoF dual controller mapping (default OFF to stay in Shared Space multi-window mode)
    val picoControllerMode: PicoControllerMode = PicoControllerMode.OFF,
    val picoInvertStickY: Boolean = false
)

class HostRepository(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun loadHosts(): List<SavedHost> {
        val raw = prefs.getString(KEY_HOSTS, "[]") ?: "[]"
        return try {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    add(
                        SavedHost(
                            id = o.optString("id"),
                            name = o.optString("name", "PlayStation 5"),
                            hostAddr = o.optString("hostAddr"),
                            isPs5 = o.optBoolean("isPs5", true),
                            serverMacHex = o.optString("serverMacHex"),
                            rpRegistKeyBase64 = o.optString("rpRegistKeyBase64"),
                            rpKeyBase64 = o.optString("rpKeyBase64"),
                            psnAccountIdBase64 = o.optString("psnAccountIdBase64"),
                            remoteAddr = o.optString("remoteAddr", ""),
                            psnConsoleDuid = o.optString("psnConsoleDuid", "")
                        )
                    )
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun upsertHost(host: SavedHost): List<SavedHost> {
        val current = loadHosts().toMutableList()
        val idx = current.indexOfFirst {
            (host.serverMacHex.isNotBlank() && it.serverMacHex.equals(host.serverMacHex, ignoreCase = true)) ||
                it.id == host.id
        }
        if (idx >= 0) {
            val existing = current[idx]
            current[idx] = host.copy(
                remoteAddr = host.remoteAddr.ifBlank { existing.remoteAddr },
                psnConsoleDuid = host.psnConsoleDuid.ifBlank { existing.psnConsoleDuid }
            )
        } else {
            current.add(0, host)
        }
        saveHosts(current)
        return current
    }

    fun updateHostRemoteConfig(hostId: String, remoteAddr: String, psnConsoleDuid: String): List<SavedHost> {
        val current = loadHosts().toMutableList()
        val idx = current.indexOfFirst { it.id == hostId }
        if (idx >= 0) {
            current[idx] = current[idx].copy(
                remoteAddr = remoteAddr.trim(),
                psnConsoleDuid = psnConsoleDuid.trim()
            )
            saveHosts(current)
        }
        return current
    }

    fun deleteHost(id: String): List<SavedHost> {
        val updated = loadHosts().filterNot { it.id == id }
        saveHosts(updated)
        return updated
    }

    fun loadLastAccountId(): String = prefs.getString(KEY_LAST_ACCOUNT_ID, "") ?: ""

    fun saveLastAccountId(accountId: String) {
        prefs.edit().putString(KEY_LAST_ACCOUNT_ID, accountId.trim()).apply()
    }

    fun loadPsnCloudAuth(): PsnCloudAuth = PsnCloudAuth(
        accessToken = prefs.getString(KEY_PSN_ACCESS_TOKEN, "") ?: "",
        refreshToken = prefs.getString(KEY_PSN_REFRESH_TOKEN, "") ?: "",
        expiresAtMs = prefs.getLong(KEY_PSN_TOKEN_EXPIRY, 0L),
        clientDuid = prefs.getString(KEY_PSN_CLIENT_DUID, "") ?: ""
    )

    fun savePsnCloudAuth(auth: PsnCloudAuth) {
        prefs.edit()
            .putString(KEY_PSN_ACCESS_TOKEN, auth.accessToken)
            .putString(KEY_PSN_REFRESH_TOKEN, auth.refreshToken)
            .putLong(KEY_PSN_TOKEN_EXPIRY, auth.expiresAtMs)
            .putString(KEY_PSN_CLIENT_DUID, auth.clientDuid)
            .apply()
    }

    fun clearPsnCloudAuth() {
        val duid = prefs.getString(KEY_PSN_CLIENT_DUID, "") ?: ""
        prefs.edit()
            .remove(KEY_PSN_ACCESS_TOKEN)
            .remove(KEY_PSN_REFRESH_TOKEN)
            .remove(KEY_PSN_TOKEN_EXPIRY)
            .putString(KEY_PSN_CLIENT_DUID, duid)
            .apply()
    }

    fun loadLastConnectedHostId(): String = prefs.getString(KEY_LAST_HOST_ID, "") ?: ""

    fun saveLastConnectedHostId(hostId: String) {
        prefs.edit().putString(KEY_LAST_HOST_ID, hostId).apply()
    }

    fun loadSettings(): StreamSettings {
        val codecVal = prefs.getInt(KEY_CODEC, Codec.CODEC_H265.value)
        val resolvedCodec = Codec.values().firstOrNull { it.value == codecVal } ?: Codec.CODEC_H265
        val bitrate = prefs.getInt(KEY_BITRATE_V4, 25000)
        return StreamSettings(
            resolution = VideoResolutionPreset.RES_1080P,
            fps = VideoFPSPreset.FPS_60,
            codec = resolvedCodec,
            bitrateKbps = bitrate.coerceIn(15000, 100000),
            swapCrossCircle = false,
            upscaleMode = UpscaleMode.fromValue(prefs.getInt(KEY_UPSCALE_MODE_V4, UpscaleMode.ULTRA_RECONSTRUCT.value)),
            casSharpening = prefs.getFloat(KEY_CAS, 0.78f).coerceIn(0f, 1f),
            hdrToneMapping = prefs.getBoolean(KEY_HDR_TM_V5, resolvedCodec == Codec.CODEC_H265_HDR),
            smoothnessMode = SmoothnessMode.fromValue(prefs.getInt(KEY_SMOOTHNESS_MODE_V6, SmoothnessMode.VSYNC_PACER_90HZ.value)),
            showTelemetryHud = prefs.getBoolean(KEY_TELEMETRY_V3, false),
            screenCurvature = 0.0f,
            environmentDimming = prefs.getFloat(KEY_DIMMING, 0.75f).coerceIn(0f, 0.96f),
            panoramicWidthMeters = prefs.getFloat(KEY_PANO_WIDTH, 4.2f).coerceIn(2.6f, 5.6f),
            panoramicCurvatureDeg = prefs.getFloat(KEY_PANO_CURVE, 56f).coerceIn(0f, 85f),
            panoramicDistanceMeters = prefs.getFloat(KEY_PANO_DIST, 3.2f).coerceIn(2.2f, 4.6f),
            panoramicTheaterEnv = prefs.getInt(KEY_PANO_ENV, 0).coerceIn(0, 2),
            autoConnectLastHost = prefs.getBoolean(KEY_AUTO_CONNECT, true),
            autoReconnect = prefs.getBoolean(KEY_AUTO_RECONNECT, true),
            picoControllerMode = PicoControllerMode.fromValue(
                prefs.getInt(KEY_PICO_CTRL_MODE_V2, PicoControllerMode.OFF.value)
            ),
            picoInvertStickY = prefs.getBoolean(KEY_PICO_INVERT_Y, false)
        )
    }

    fun saveSettings(settings: StreamSettings) {
        prefs.edit()
            .putInt(KEY_CODEC, settings.codec.value)
            .putInt(KEY_BITRATE_V4, settings.bitrateKbps)
            .putInt(KEY_UPSCALE_MODE_V4, settings.upscaleMode.value)
            .putFloat(KEY_CAS, settings.casSharpening)
            .putBoolean(KEY_HDR_TM_V5, settings.hdrToneMapping)
            .putInt(KEY_SMOOTHNESS_MODE_V6, settings.smoothnessMode.value)
            .putBoolean(KEY_TELEMETRY_V3, settings.showTelemetryHud)
            .putFloat(KEY_CURVATURE, settings.screenCurvature)
            .putFloat(KEY_DIMMING, settings.environmentDimming)
            .putFloat(KEY_PANO_WIDTH, settings.panoramicWidthMeters)
            .putFloat(KEY_PANO_CURVE, settings.panoramicCurvatureDeg)
            .putFloat(KEY_PANO_DIST, settings.panoramicDistanceMeters)
            .putInt(KEY_PANO_ENV, settings.panoramicTheaterEnv)
            .putBoolean(KEY_AUTO_CONNECT, settings.autoConnectLastHost)
            .putBoolean(KEY_AUTO_RECONNECT, settings.autoReconnect)
            .putInt(KEY_PICO_CTRL_MODE_V2, settings.picoControllerMode.value)
            .putBoolean(KEY_PICO_INVERT_Y, settings.picoInvertStickY)
            .apply()
    }

    private fun saveHosts(hosts: List<SavedHost>) {
        val arr = JSONArray()
        hosts.forEach { h ->
            arr.put(
                JSONObject().apply {
                    put("id", h.id)
                    put("name", h.name)
                    put("hostAddr", h.hostAddr)
                    put("isPs5", h.isPs5)
                    put("serverMacHex", h.serverMacHex)
                    put("rpRegistKeyBase64", h.rpRegistKeyBase64)
                    put("rpKeyBase64", h.rpKeyBase64)
                    put("psnAccountIdBase64", h.psnAccountIdBase64)
                    put("remoteAddr", h.remoteAddr)
                    put("psnConsoleDuid", h.psnConsoleDuid)
                }
            )
        }
        prefs.edit().putString(KEY_HOSTS, arr.toString()).apply()
    }

    companion object {
        private const val PREFS_NAME = "ps5_stream_xr_prefs"
        private const val KEY_HOSTS = "saved_hosts_v1"
        private const val KEY_LAST_ACCOUNT_ID = "last_account_id"
        private const val KEY_LAST_HOST_ID = "last_connected_host_id"
        private const val KEY_PSN_ACCESS_TOKEN = "psn_access_token_v1"
        private const val KEY_PSN_REFRESH_TOKEN = "psn_refresh_token_v1"
        private const val KEY_PSN_TOKEN_EXPIRY = "psn_token_expiry_v1"
        private const val KEY_PSN_CLIENT_DUID = "psn_client_duid_v1"
        private const val KEY_CODEC = "video_codec"
        private const val KEY_BITRATE_V4 = "video_bitrate_kbps_v4"
        private const val KEY_UPSCALE_MODE_V4 = "upscale_mode_v4"
        private const val KEY_CAS = "cas_sharpening_v3"
        private const val KEY_HDR_TM_V5 = "hdr_tone_mapping_v5"
        private const val KEY_SMOOTHNESS_MODE_V6 = "smoothness_mode_v6"
        private const val KEY_TELEMETRY_V3 = "show_telemetry_hud_v3"
        private const val KEY_CURVATURE = "screen_curvature_v2"
        private const val KEY_DIMMING = "env_dimming"
        private const val KEY_PANO_WIDTH = "pano_width_m_v1"
        private const val KEY_PANO_CURVE = "pano_curve_deg_v1"
        private const val KEY_PANO_DIST = "pano_dist_m_v1"
        private const val KEY_PANO_ENV = "pano_env_v1"
        private const val KEY_AUTO_CONNECT = "auto_connect_last_host"
        private const val KEY_AUTO_RECONNECT = "auto_reconnect"
        private const val KEY_PICO_CTRL_MODE_V2 = "pico_controller_mode_v2"
        private const val KEY_PICO_INVERT_Y = "pico_invert_stick_y_v1"
    }
}
