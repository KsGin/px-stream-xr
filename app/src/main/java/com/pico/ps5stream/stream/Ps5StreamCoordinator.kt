package com.pico.ps5stream.stream

import android.content.Context
import android.net.wifi.WifiManager
import android.util.Base64
import android.util.Log
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import com.metallic.chiaki.lib.ChiakiLog
import com.metallic.chiaki.lib.ConnectInfo
import com.metallic.chiaki.lib.ConnectVideoProfile
import com.metallic.chiaki.lib.ConnectedEvent
import com.metallic.chiaki.lib.CreateError
import com.metallic.chiaki.lib.DiscoveryHost
import com.metallic.chiaki.lib.DiscoveryService
import com.metallic.chiaki.lib.DiscoveryServiceOptions
import com.metallic.chiaki.lib.Event
import com.metallic.chiaki.lib.LoginPinRequestEvent
import com.metallic.chiaki.lib.PsnCloudDevice
import com.metallic.chiaki.lib.QuitEvent
import com.metallic.chiaki.lib.Regist
import com.metallic.chiaki.lib.RegistEventCanceled
import com.metallic.chiaki.lib.RegistEventFailed
import com.metallic.chiaki.lib.RegistEventSuccess
import com.metallic.chiaki.lib.RegistInfo
import com.metallic.chiaki.lib.RumbleEvent
import com.metallic.chiaki.lib.Session
import com.metallic.chiaki.lib.Target
import com.pico.ps5stream.auth.PsnAccountIdHelper
import com.pico.ps5stream.data.ConnectionRoute
import com.pico.ps5stream.data.HostRepository
import com.pico.ps5stream.data.PicoControllerMode
import com.pico.ps5stream.data.PsnCloudAuth
import com.pico.ps5stream.data.SavedHost
import com.pico.ps5stream.data.SmoothnessMode
import com.pico.ps5stream.data.StreamSettings
import com.pico.ps5stream.input.ConnectedGamepadInfo
import com.pico.ps5stream.input.PicoControllerBridge
import com.pico.ps5stream.input.PicoControllerLinkState
import com.pico.ps5stream.input.PsControllerInput
import com.pico.ps5stream.render.VideoTelemetry
import com.pico.spatial.ui.platform.SpatialHandControllerHaptic
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.nio.charset.StandardCharsets
import java.util.UUID

sealed class StreamPhase {
    object Idle : StreamPhase()
    data class Connecting(
        val hostName: String,
        val hostAddr: String,
        val retryAttempt: Int = 0,
        val route: ConnectionRoute = ConnectionRoute.LAN,
        val statusDetail: String = ""
    ) : StreamPhase()

    data class Streaming(
        val hostName: String,
        val hostAddr: String,
        val route: ConnectionRoute = ConnectionRoute.LAN
    ) : StreamPhase()

    object DemoPreview : StreamPhase()

    data class NeedLoginPin(val hostName: String, val hostAddr: String, val pinIncorrect: Boolean) : StreamPhase()
    data class Error(val message: String) : StreamPhase()
}

data class LiveControllerSnapshot(
    val buttons: UInt = 0U,
    val l2: Float = 0f,
    val r2: Float = 0f,
    val leftX: Float = 0f,
    val leftY: Float = 0f,
    val rightX: Float = 0f,
    val rightY: Float = 0f
)

sealed class RegistPhase {
    object Idle : RegistPhase()
    data class Running(val logs: List<String>) : RegistPhase()
    data class Success(val host: SavedHost, val logs: List<String>) : RegistPhase()
    data class Failed(val reason: String, val logs: List<String>) : RegistPhase()
}

data class AutoConnectPending(
    val host: SavedHost,
    val resolvedAddr: String,
    val secondsLeft: Int
)

enum class VideoSurfaceOwner {
    PLANAR,
    PANORAMIC
}

object Ps5StreamCoordinator {
    private const val TAG = "Ps5StreamXR"
    private const val DISCOVERY_PORT = 987
    private const val MAX_RECONNECT_ATTEMPTS = 3

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private lateinit var appContext: Context
    private lateinit var repository: HostRepository
    private lateinit var controllerInput: PsControllerInput
    private lateinit var picoControllerBridge: PicoControllerBridge
    private var multicastLock: WifiManager.MulticastLock? = null
    private var lowLatencyWifiLock: WifiManager.WifiLock? = null

    private var discoveryService: DiscoveryService? = null
    private var activeSession: Session? = null
    private var activeRegist: Regist? = null
    private val surfaceLock = Any()
    private var currentSurface: Surface? = null
    private var planarSurface: Surface? = null
    private var panoramicSurface: Surface? = null
    private var boundSurface: Surface? = null
    private var activeHost: SavedHost? = null
    private var activeHostAddr: String = ""
    private var activeRoute: ConnectionRoute = ConnectionRoute.LAN
    private var userRequestedStop = false
    private var reconnectAttempt = 0
    private var reconnectJob: Job? = null
    private var connectJob: Job? = null
    private var autoConnectJob: Job? = null
    private var autoConnectTriggeredThisLaunch = false

    private val _savedHosts = MutableStateFlow<List<SavedHost>>(emptyList())
    val savedHosts: StateFlow<List<SavedHost>> = _savedHosts.asStateFlow()

    private val _discoveredHosts = MutableStateFlow<List<DiscoveryHost>>(emptyList())
    val discoveredHosts: StateFlow<List<DiscoveryHost>> = _discoveredHosts.asStateFlow()

    private val _settings = MutableStateFlow(StreamSettings())
    val settings: StateFlow<StreamSettings> = _settings.asStateFlow()

    private val _streamPhase = MutableStateFlow<StreamPhase>(StreamPhase.Idle)
    val streamPhase: StateFlow<StreamPhase> = _streamPhase.asStateFlow()

    private val _registPhase = MutableStateFlow<RegistPhase>(RegistPhase.Idle)
    val registPhase: StateFlow<RegistPhase> = _registPhase.asStateFlow()

    private val _statusBanner = MutableStateFlow<String?>(null)
    val statusBanner: StateFlow<String?> = _statusBanner.asStateFlow()

    private val _telemetry = MutableStateFlow(VideoTelemetry())
    val telemetry: StateFlow<VideoTelemetry> = _telemetry.asStateFlow()

    private val _autoConnectPending = MutableStateFlow<AutoConnectPending?>(null)
    val autoConnectPending: StateFlow<AutoConnectPending?> = _autoConnectPending.asStateFlow()

    private val _psnCloudAuth = MutableStateFlow(PsnCloudAuth())
    val psnCloudAuth: StateFlow<PsnCloudAuth> = _psnCloudAuth.asStateFlow()

    private val _psnCloudDevices = MutableStateFlow<List<PsnCloudDevice>>(emptyList())
    val psnCloudDevices: StateFlow<List<PsnCloudDevice>> = _psnCloudDevices.asStateFlow()

    private val _psnCloudBusy = MutableStateFlow(false)
    val psnCloudBusy: StateFlow<Boolean> = _psnCloudBusy.asStateFlow()

    private val _liveControllerState = MutableStateFlow(LiveControllerSnapshot())
    val liveControllerState: StateFlow<LiveControllerSnapshot> = _liveControllerState.asStateFlow()

    private val _panoramicMode = MutableStateFlow(false)
    val panoramicMode: StateFlow<Boolean> = _panoramicMode.asStateFlow()

    @Volatile
    private var controllerMonitorEnabled = false

    val connectedGamepads: StateFlow<List<ConnectedGamepadInfo>>
        get() = controllerInput.connectedGamepads

    val picoLinkState: StateFlow<PicoControllerLinkState>
        get() = picoControllerBridge.linkState

    val picoDpadMode: StateFlow<Boolean>
        get() = picoControllerBridge.dpadMode

    @Volatile
    private var initialized = false

    fun init(context: Context) {
        if (initialized) return
        initialized = true
        appContext = context.applicationContext
        repository = HostRepository(appContext)
        _savedHosts.value = repository.loadHosts()
        val loadedSettings = repository.loadSettings()
        _settings.value = loadedSettings
        _psnCloudAuth.value = repository.loadPsnCloudAuth()
        applyNativeJitterMode(loadedSettings.smoothnessMode)

        controllerInput = PsControllerInput(appContext) { state ->
            activeSession?.setControllerState(state)
            _liveControllerState.value = LiveControllerSnapshot(
                buttons = state.buttons,
                l2 = state.l2State.toInt() / 255f,
                r2 = state.r2State.toInt() / 255f,
                leftX = (state.leftX.toFloat() / Short.MAX_VALUE.toFloat()).coerceIn(-1f, 1f),
                leftY = (state.leftY.toFloat() / Short.MAX_VALUE.toFloat()).coerceIn(-1f, 1f),
                rightX = (state.rightX.toFloat() / Short.MAX_VALUE.toFloat()).coerceIn(-1f, 1f),
                rightY = (state.rightY.toFloat() / Short.MAX_VALUE.toFloat()).coerceIn(-1f, 1f)
            )
        }.apply {
            swapCrossCircle = loadedSettings.swapCrossCircle
        }

        picoControllerBridge = PicoControllerBridge { mapped ->
            controllerInput.updatePicoControllerState(mapped)
        }.apply {
            swapCrossCircle = loadedSettings.swapCrossCircle
            invertStickY = loadedSettings.picoInvertStickY
        }
        controllerInput.setPicoHapticBridge { left, right ->
            picoControllerBridge.applyRumble(left, right)
        }

        // Export Android system CAs for native libcurl PSN holepunching on IO thread
        scope.launch {
            val caPath = PsnAccountIdHelper.ensureAndroidCaBundleFile(appContext)
            if (!caPath.isNullOrBlank()) {
                try {
                    Session.setHolepunchCaBundlePath(caPath)
                } catch (_: Throwable) {
                }
            }
            val needsCloudDuidSync = _savedHosts.value.isEmpty() ||
                _savedHosts.value.any { it.isPs5 && it.psnConsoleDuid.isBlank() }
            if (_psnCloudAuth.value.isSignedIn && needsCloudDuidSync) {
                refreshPsnCloudDevicesInternal(silent = true)
            }
        }

        startDiscovery()
    }

    fun shouldUsePicoControllers(
        curSettings: StreamSettings = _settings.value,
        gamepads: List<ConnectedGamepadInfo> = connectedGamepads.value
    ): Boolean {
        return when (curSettings.picoControllerMode) {
            PicoControllerMode.ALWAYS_ON -> true
            PicoControllerMode.OFF -> false
            PicoControllerMode.AUTO -> gamepads.isEmpty()
        }
    }

    fun attachPicoHaptic(haptic: SpatialHandControllerHaptic?) {
        if (initialized) picoControllerBridge.attachHaptic(haptic)
    }

    fun startPicoControllers() {
        if (initialized) picoControllerBridge.start()
    }

    fun stopPicoControllers() {
        if (initialized) picoControllerBridge.stop()
    }

    fun refreshPicoControllerState() {
        if (initialized) picoControllerBridge.refreshSupportState()
    }

    fun setPicoControllerForwarding(enabled: Boolean) {
        if (initialized) picoControllerBridge.setForwardingEnabled(enabled)
    }

    fun togglePicoDpadMode() {
        if (initialized) picoControllerBridge.toggleDpadMode()
    }

    fun loadLastAccountId(): String = repository.loadLastAccountId()

    fun buildPsnLoginUrl(): String {
        var auth = _psnCloudAuth.value
        var duid = auth.clientDuid
        if (duid.isBlank()) {
            duid = try {
                Session.generateClientDuid()
            } catch (_: Throwable) {
                ""
            }
            if (duid.isNotBlank()) {
                auth = auth.copy(clientDuid = duid)
                repository.savePsnCloudAuth(auth)
                _psnCloudAuth.value = auth
            }
        }
        return PsnAccountIdHelper.buildLoginUrl(duid.ifBlank { null })
    }

    suspend fun completePsnOAuthLogin(code: String): Result<String> {
        _psnCloudBusy.value = true
        return try {
            val res = PsnAccountIdHelper.exchangeCodeForSession(code)
            res.onSuccess { session ->
                if (session.accountIdBase64.isNotBlank()) {
                    repository.saveLastAccountId(session.accountIdBase64)
                }
                val updated = _psnCloudAuth.value.copy(
                    accessToken = session.accessToken,
                    refreshToken = session.refreshToken,
                    expiresAtMs = session.expiresAtMs
                )
                repository.savePsnCloudAuth(updated)
                _psnCloudAuth.value = updated
                refreshPsnCloudDevicesInternal(silent = false)
            }
            res.map { it.accountIdBase64 }
        } finally {
            _psnCloudBusy.value = false
        }
    }

    fun refreshPsnCloudDevices() {
        scope.launch {
            refreshPsnCloudDevicesInternal(silent = false)
        }
    }

    fun signOutPsnCloud() {
        repository.clearPsnCloudAuth()
        _psnCloudAuth.value = repository.loadPsnCloudAuth()
        _psnCloudDevices.value = emptyList()
        _statusBanner.value = "已退出 PSN 云端远程登录"
    }

    private suspend fun ensureFreshPsnAccessToken(): Result<String> {
        val cur = _psnCloudAuth.value
        if (!cur.isSignedIn) {
            return Result.failure(IllegalStateException("请先登录 PSN 账号以开启外网远程连接"))
        }
        if (cur.accessToken.isNotBlank() && System.currentTimeMillis() < cur.expiresAtMs - 30_000L) {
            return Result.success(cur.accessToken)
        }
        val refreshed = PsnAccountIdHelper.refreshAccessToken(cur.refreshToken)
        return refreshed.map { session ->
            val updated = cur.copy(
                accessToken = session.accessToken,
                refreshToken = session.refreshToken,
                expiresAtMs = session.expiresAtMs
            )
            repository.savePsnCloudAuth(updated)
            _psnCloudAuth.value = updated
            session.accessToken
        }
    }

    private suspend fun refreshPsnCloudDevicesInternal(silent: Boolean) {
        _psnCloudBusy.value = true
        try {
            val caPath = PsnAccountIdHelper.ensureAndroidCaBundleFile(appContext)
            if (!caPath.isNullOrBlank()) {
                try {
                    Session.setHolepunchCaBundlePath(caPath)
                } catch (_: Throwable) {
                }
            }
            val token = ensureFreshPsnAccessToken().getOrElse { err ->
                if (!silent) _statusBanner.value = "PSN 远程状态刷新失败: ${err.message}"
                return
            }
            val devices = try {
                Session.listPsnCloudDevices(token, isPs5 = true)
            } catch (e: Throwable) {
                Log.w(TAG, "listPsnCloudDevices failed", e)
                if (!silent) _statusBanner.value = "拉取 PSN 云端主机失败: ${e.message}"
                emptyList()
            }
            _psnCloudDevices.value = devices
            if (devices.isNotEmpty()) {
                autoLinkCloudDevicesToSavedHosts(devices)
                if (!silent) {
                    val names = devices.joinToString("、") { it.name.ifBlank { "PS5" } }
                    _statusBanner.value = "PSN 云端已同步 ${devices.size} 台主机：$names（支持外网远程直连）"
                }
            } else if (!silent) {
                _statusBanner.value = "PSN 已登录，未查询到开启远程游玩的云端 PS5（请在 PS5 确认已开启远程游玩）"
            }
        } finally {
            _psnCloudBusy.value = false
        }
    }

    private fun autoLinkCloudDevicesToSavedHosts(cloudDevices: List<PsnCloudDevice>) {
        var hosts = _savedHosts.value
        if (hosts.isEmpty() || cloudDevices.isEmpty()) return
        var changed = false
        hosts = hosts.map { host ->
            if (!host.isPs5) return@map host
            val exactByDuid = cloudDevices.firstOrNull {
                host.psnConsoleDuid.isNotBlank() && it.duidHex.equals(host.psnConsoleDuid, ignoreCase = true)
            }
            if (exactByDuid != null) return@map host

            val matched = cloudDevices.firstOrNull { d ->
                d.name.isNotBlank() && d.name.equals(host.name, ignoreCase = true)
            } ?: if (cloudDevices.size == 1 && hosts.count { it.isPs5 } == 1) cloudDevices.first() else null

            if (matched != null && matched.duidHex.isNotBlank()) {
                changed = true
                repository.updateHostRemoteConfig(host.id, host.remoteAddr, matched.duidHex)
                host.copy(psnConsoleDuid = matched.duidHex)
            } else {
                host
            }
        }
        if (changed) {
            _savedHosts.value = repository.loadHosts()
        }
    }

    fun updateHostRemoteConfig(hostId: String, remoteAddr: String, psnConsoleDuid: String) {
        _savedHosts.value = repository.updateHostRemoteConfig(hostId, remoteAddr, psnConsoleDuid)
        _statusBanner.value = "已保存远程连接配置"
    }

    fun updateSettings(newSettings: StreamSettings) {
        _settings.value = newSettings
        controllerInput.swapCrossCircle = newSettings.swapCrossCircle
        picoControllerBridge.swapCrossCircle = newSettings.swapCrossCircle
        picoControllerBridge.invertStickY = newSettings.picoInvertStickY
        applyNativeJitterMode(newSettings.smoothnessMode)
        repository.saveSettings(newSettings)
    }

    private fun applyNativeJitterMode(mode: SmoothnessMode) {
        val targetMs = when (mode) {
            SmoothnessMode.VSYNC_PACER_90HZ -> 0
            SmoothnessMode.ADAPTIVE_SMOOTH, SmoothnessMode.OPTICAL_FLOW_90FPS -> -1
        }
        try {
            Session.setGlobalJitterBufferMs(targetMs)
        } catch (_: Throwable) {
        }
    }

    fun updateTelemetry(t: VideoTelemetry) {
        _telemetry.value = t
    }

    fun getLastVideoFrameAgeMs(): Long {
        return try {
            Session.getLastVideoFrameAgeMs()
        } catch (_: Throwable) {
            -1L
        }
    }

    fun reconnectActiveStream() {
        val host = activeHost ?: return
        val route = activeRoute
        val addr = if (route == ConnectionRoute.PSN_CLOUD) null else activeHostAddr
        Log.i(TAG, "Manual stream reconnect requested for ${host.name} via $route")
        startStream(host = host, overrideAddr = addr, retryIndex = 0, route = route)
    }

    fun refreshGamepads() {
        controllerInput.refreshConnectedGamepads()
    }

    fun clearBanner() {
        _statusBanner.value = null
    }

    fun cancelAutoConnect() {
        autoConnectJob?.cancel()
        autoConnectJob = null
        autoConnectTriggeredThisLaunch = true
        _autoConnectPending.value = null
    }

    fun onAppForeground() {
        if (!initialized) return
        if (_streamPhase.value is StreamPhase.Idle) {
            startDiscovery()
        }
    }

    fun onAppBackground() {
        if (!initialized) return
        if (_streamPhase.value is StreamPhase.Idle) {
            pauseDiscoveryForStream()
        }
    }

    fun startDiscovery() {
        if (discoveryService != null) return
        try {
            val wifiManager = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            if (wifiManager != null) {
                if (multicastLock == null) {
                    multicastLock = wifiManager.createMulticastLock("ps5stream_discovery").apply {
                        setReferenceCounted(false)
                    }
                }
                if (multicastLock?.isHeld == false) {
                    multicastLock?.acquire()
                }
            }
            val broadcastAddr = findLanBroadcastAddress() ?: "255.255.255.255"
            Log.i(TAG, "Starting LAN discovery on broadcast $broadcastAddr:$DISCOVERY_PORT")
            discoveryService = DiscoveryService(
                DiscoveryServiceOptions(
                    hostsMax = 16U,
                    hostDropPings = 4U,
                    pingMs = 600U,
                    sendAddr = InetSocketAddress(broadcastAddr, DISCOVERY_PORT)
                )
            ) { hosts ->
                _discoveredHosts.value = hosts
                syncDiscoveredHostNames(hosts)
                maybeTriggerAutoConnect(hosts)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start discovery", e)
            _statusBanner.value = "局域网自动发现启动失败: ${e.message}"
        }
    }

    private fun syncDiscoveredHostNames(discovered: List<DiscoveryHost>) {
        if (discovered.isEmpty()) return
        val saved = _savedHosts.value
        if (saved.isEmpty()) return
        var updatedList = saved
        for (d in discovered) {
            val cleanName = d.hostName?.trim()?.takeIf { it.isNotEmpty() && !it.all { ch -> ch == '?' } } ?: continue
            val match = updatedList.firstOrNull { s ->
                (s.serverMacHex.isNotBlank() && s.serverMacHex.equals(d.hostId, ignoreCase = true)) ||
                    (d.hostAddr != null && s.hostAddr == d.hostAddr)
            } ?: continue
            val newAddr = d.hostAddr?.takeIf { it.isNotBlank() } ?: match.hostAddr
            if (match.name != cleanName || match.hostAddr != newAddr) {
                updatedList = repository.upsertHost(match.copy(name = cleanName, hostAddr = newAddr))
            }
        }
        if (updatedList !== saved) {
            _savedHosts.value = updatedList
        }
    }

    private fun maybeTriggerAutoConnect(discovered: List<DiscoveryHost>) {
        if (autoConnectTriggeredThisLaunch) return
        if (!_settings.value.autoConnectLastHost) return
        if (_streamPhase.value !is StreamPhase.Idle) return
        if (_registPhase.value !is RegistPhase.Idle) return

        val lastId = repository.loadLastConnectedHostId()
        val candidate = _savedHosts.value.firstOrNull { it.id == lastId }
            ?: _savedHosts.value.firstOrNull()
            ?: return

        val liveHost = discovered.firstOrNull { d ->
            d.state == DiscoveryHost.State.READY && (
                (candidate.serverMacHex.isNotBlank() && candidate.serverMacHex.equals(d.hostId, ignoreCase = true)) ||
                    (d.hostAddr != null && candidate.hostAddr == d.hostAddr)
                )
        } ?: return

        autoConnectTriggeredThisLaunch = true
        val addr = liveHost.hostAddr?.takeIf { it.isNotBlank() } ?: candidate.hostAddr
        autoConnectJob?.cancel()
        autoConnectJob = scope.launch {
            for (sec in 2 downTo 1) {
                if (_streamPhase.value !is StreamPhase.Idle) {
                    _autoConnectPending.value = null
                    return@launch
                }
                _autoConnectPending.value = AutoConnectPending(candidate, addr, sec)
                delay(1000L)
            }
            _autoConnectPending.value = null
            if (_streamPhase.value is StreamPhase.Idle) {
                startStream(candidate, addr, route = ConnectionRoute.LAN)
            }
        }
    }

    fun restartDiscovery() {
        discoveryService?.dispose()
        discoveryService = null
        _discoveredHosts.value = emptyList()
        startDiscovery()
        if (_psnCloudAuth.value.isSignedIn) {
            refreshPsnCloudDevices()
        }
    }

    fun sendWakeup(host: SavedHost, overrideAddr: String? = null) {
        val addr = overrideAddr?.takeIf { it.isNotBlank() }
            ?: host.hostAddr.takeIf { it.isNotBlank() }
            ?: host.remoteAddr
        if (addr.isBlank()) {
            _statusBanner.value = "缺少主机 IP 或公网地址，无法发送唤醒包"
            return
        }
        val registKey = host.rpRegistKeyBytes()
        val end = registKey.indexOfFirst { it == 0.toByte() }
        val keyStr = registKey.copyOfRange(0, if (end >= 0) end else registKey.size)
            .toString(StandardCharsets.UTF_8)
        val credential = try {
            keyStr.toULong(16)
        } catch (e: Exception) {
            _statusBanner.value = "唤醒凭据格式无效"
            return
        }
        scope.launch {
            try {
                DiscoveryService.wakeup(discoveryService, addr, credential, host.isPs5)
                _statusBanner.value = "已向 ${host.name} ($addr) 发送唤醒信号，待 PS5 亮灯即可进入影院"
            } catch (e: Exception) {
                _statusBanner.value = "唤醒失败: ${e.message}"
            }
        }
    }

    fun startRegist(
        hostAddr: String,
        isPs5: Boolean,
        psnAccountIdBase64: String,
        pinStr: String,
        remoteAddr: String = ""
    ) {
        cancelAutoConnect()
        val cleanHost = hostAddr.trim()
        val cleanRemote = remoteAddr.trim()
        val pin = pinStr.trim().replace(" ", "").toIntOrNull()
        val accountIdBytes = PsnAccountIdHelper.decodeAccountIdBase64(psnAccountIdBase64)

        if (cleanHost.isEmpty()) {
            _registPhase.value = RegistPhase.Failed("请输入 PS5 局域网 IP 地址", emptyList())
            return
        }
        if (accountIdBytes == null) {
            _registPhase.value = RegistPhase.Failed("PSN Account ID 无效（需为 8 字节 Base64，可点上方一键登录自动获取）", emptyList())
            return
        }
        if (pin == null || pinStr.trim().replace(" ", "").length != 8) {
            _registPhase.value = RegistPhase.Failed("请输入 PS5 屏幕上显示的 8 位数字配对码", emptyList())
            return
        }

        repository.saveLastAccountId(psnAccountIdBase64.trim())
        cancelRegist()

        val logs = mutableListOf("正在连接 $cleanHost (${if (isPs5) "PS5" else "PS4"}) 进行配对...")
        _registPhase.value = RegistPhase.Running(logs.toList())

        val chiakiLog = ChiakiLog(ChiakiLog.Level.ALL.value) { level, text ->
            val line = ChiakiLog.formatLog(level, text)
            Log.d(TAG, "Regist $line")
            synchronized(logs) {
                logs.add(line)
                if (logs.size > 40) logs.removeAt(0)
                if (_registPhase.value is RegistPhase.Running) {
                    _registPhase.value = RegistPhase.Running(logs.toList())
                }
            }
        }

        val info = RegistInfo(
            target = if (isPs5) Target.PS5_1 else Target.PS4_10,
            host = cleanHost,
            broadcast = false,
            psnOnlineId = null,
            psnAccountId = accountIdBytes,
            pin = pin
        )

        try {
            activeRegist = Regist(info, chiakiLog) { event ->
                when (event) {
                    is RegistEventSuccess -> {
                        val rh = event.host
                        val macHex = rh.serverMac.joinToString("") { "%02x".format(it) }
                        val matchedCloudDuid = _psnCloudDevices.value.firstOrNull { d ->
                            d.name.equals(rh.serverNickname, ignoreCase = true)
                        }?.duidHex ?: _psnCloudDevices.value.singleOrNull()?.duidHex.orEmpty()
                        val saved = SavedHost(
                            id = macHex.ifBlank { UUID.randomUUID().toString() },
                            name = rh.serverNickname.ifBlank { if (isPs5) "PlayStation 5" else "PlayStation 4" },
                            hostAddr = cleanHost,
                            isPs5 = rh.target.isPS5,
                            serverMacHex = macHex,
                            rpRegistKeyBase64 = Base64.encodeToString(rh.rpRegistKey, Base64.NO_WRAP),
                            rpKeyBase64 = Base64.encodeToString(rh.rpKey, Base64.NO_WRAP),
                            psnAccountIdBase64 = psnAccountIdBase64.trim(),
                            remoteAddr = cleanRemote,
                            psnConsoleDuid = matchedCloudDuid
                        )
                        _savedHosts.value = repository.upsertHost(saved)
                        _registPhase.value = RegistPhase.Success(saved, synchronized(logs) { logs.toList() })
                        cleanupRegistAsync()
                    }
                    is RegistEventCanceled -> {
                        _registPhase.value = RegistPhase.Idle
                        cleanupRegistAsync()
                    }
                    is RegistEventFailed -> {
                        _registPhase.value = RegistPhase.Failed(
                            "配对失败：请确认 PS5 停留在「关联设备」8 位 PIN 码页面，且头显与 PS5 在同一局域网。",
                            synchronized(logs) { logs.toList() }
                        )
                        cleanupRegistAsync()
                    }
                }
            }
        } catch (e: CreateError) {
            _registPhase.value = RegistPhase.Failed("创建配对任务失败: ${e.errorCode}", logs.toList())
        } catch (e: Exception) {
            _registPhase.value = RegistPhase.Failed("配对异常: ${e.message}", logs.toList())
        }
    }

    fun cancelRegist() {
        val r = activeRegist ?: return
        activeRegist = null
        scope.launch {
            try {
                r.stop()
                r.dispose()
            } catch (_: Exception) {
            }
        }
        _registPhase.value = RegistPhase.Idle
    }

    fun resetRegistPhase() {
        _registPhase.value = RegistPhase.Idle
    }

    private fun cleanupRegistAsync() {
        val r = activeRegist ?: return
        activeRegist = null
        scope.launch {
            try {
                r.dispose()
            } catch (_: Exception) {
            }
        }
    }

    fun deleteHost(id: String) {
        _savedHosts.value = repository.deleteHost(id)
    }

    fun startStream(
        host: SavedHost,
        overrideAddr: String? = null,
        retryIndex: Int = 0,
        route: ConnectionRoute = ConnectionRoute.LAN
    ) {
        cancelAutoConnect()
        reconnectJob?.cancel()
        reconnectJob = null
        connectJob?.cancel()
        connectJob = null
        try {
            Session.cancelPendingRemoteConnect()
        } catch (_: Throwable) {
        }
        disposeActiveSessionOnly()
        pauseDiscoveryForStream()

        val targetAddr = when (route) {
            ConnectionRoute.LAN -> overrideAddr?.takeIf { it.isNotBlank() } ?: host.hostAddr
            ConnectionRoute.DIRECT_WAN -> overrideAddr?.takeIf { it.isNotBlank() } ?: host.remoteAddr
            ConnectionRoute.PSN_CLOUD -> "PSN 云端远程"
        }

        if (route != ConnectionRoute.PSN_CLOUD && targetAddr.isBlank()) {
            _streamPhase.value = StreamPhase.Error(
                if (route == ConnectionRoute.DIRECT_WAN) "尚未填写公网 IP / DDNS / Tailscale 地址" else "主机局域网 IP 为空"
            )
            return
        }

        if (route == ConnectionRoute.LAN && overrideAddr != null && overrideAddr != host.hostAddr) {
            _savedHosts.value = repository.upsertHost(host.copy(hostAddr = overrideAddr))
        }
        repository.saveLastConnectedHostId(host.id)

        userRequestedStop = false
        reconnectAttempt = retryIndex
        activeHost = host
        activeHostAddr = targetAddr
        activeRoute = route
        _streamPhase.value = StreamPhase.Connecting(
            hostName = host.name,
            hostAddr = targetAddr,
            retryAttempt = retryIndex,
            route = route,
            statusDetail = when (route) {
                ConnectionRoute.LAN -> "局域网低延迟直连..."
                ConnectionRoute.DIRECT_WAN -> "公网 / 异地组网直连 $targetAddr..."
                ConnectionRoute.PSN_CLOUD -> "正在通过 PSN 云端唤醒并建立 NAT 穿透隧道..."
            }
        )

        acquireLowLatencyWifiLock()

        val curSettings = _settings.value
        applyNativeJitterMode(curSettings.smoothnessMode)
        val preset = ConnectVideoProfile.preset(curSettings.resolution, curSettings.fps, curSettings.codec)
        val effectiveBitrate = if (route == ConnectionRoute.PSN_CLOUD) {
            curSettings.bitrateKbps.coerceAtMost(25000)
        } else {
            curSettings.bitrateKbps
        }
        val videoProfile = preset.copy(bitrate = effectiveBitrate)
        val connectInfo = ConnectInfo(
            ps5 = host.isPs5,
            host = if (route == ConnectionRoute.PSN_CLOUD) "" else targetAddr,
            registKey = host.rpRegistKeyBytes(),
            morning = host.rpKeyBytes(),
            videoProfile = videoProfile
        )

        connectJob = scope.launch {
            try {
                val session = if (route == ConnectionRoute.PSN_CLOUD) {
                    val caPath = PsnAccountIdHelper.ensureAndroidCaBundleFile(appContext)
                    if (!caPath.isNullOrBlank()) {
                        Session.setHolepunchCaBundlePath(caPath)
                    }
                    val token = ensureFreshPsnAccessToken().getOrElse { err ->
                        _streamPhase.value = StreamPhase.Error("PSN 登录凭据已过期或未登录：${err.message}")
                        releaseLowLatencyWifiLock()
                        return@launch
                    }
                    var consoleDuid = host.psnConsoleDuid
                    if (consoleDuid.isBlank()) {
                        _streamPhase.value = StreamPhase.Connecting(
                            hostName = host.name,
                            hostAddr = targetAddr,
                            retryAttempt = retryIndex,
                            route = route,
                            statusDetail = "正在从 PSN 云端检索主机标识..."
                        )
                        val cloudList = Session.listPsnCloudDevices(token, host.isPs5)
                        _psnCloudDevices.value = cloudList
                        val match = cloudList.firstOrNull { it.name.equals(host.name, ignoreCase = true) }
                            ?: cloudList.firstOrNull()
                        if (match == null || match.duidHex.isBlank()) {
                            _streamPhase.value = StreamPhase.Error("PSN 云端未找到已开启远程游玩的 ${host.name}，请在 PS5 设置中确认已启用远程游玩。")
                            releaseLowLatencyWifiLock()
                            return@launch
                        }
                        consoleDuid = match.duidHex
                        _savedHosts.value = repository.updateHostRemoteConfig(host.id, host.remoteAddr, consoleDuid)
                    }
                    if (userRequestedStop) return@launch
                    _streamPhase.value = StreamPhase.Connecting(
                        hostName = host.name,
                        hostAddr = targetAddr,
                        retryAttempt = retryIndex,
                        route = route,
                        statusDetail = "正在与 Sony PSN 服务器协商 UDP NAT 打洞..."
                    )
                    val accountIdBytes = PsnAccountIdHelper.decodeAccountIdBase64(host.psnAccountIdBase64)
                    var remoteAttempt = 0
                    var createdSession: Session? = null
                    while (createdSession == null) {
                        try {
                            createdSession = Session.createRemote(
                                connectInfo = connectInfo,
                                psnAccessToken = token,
                                consoleDuidHex = consoleDuid,
                                psnAccountId = accountIdBytes,
                                logFile = null,
                                logVerbose = false
                            )
                        } catch (e: CreateError) {
                            val errText = e.errorCode.toString()
                            val transientErr = errText.contains("Network", ignoreCase = true) ||
                                errText.contains("Timeout", ignoreCase = true)
                            if (remoteAttempt == 0 && transientErr && !userRequestedStop) {
                                remoteAttempt++
                                _streamPhase.value = StreamPhase.Connecting(
                                    hostName = host.name,
                                    hostAddr = targetAddr,
                                    retryAttempt = retryIndex,
                                    route = route,
                                    statusDetail = "PSN 云端节点响应较慢，正在自动重试..."
                                )
                                delay(800L)
                            } else {
                                throw e
                            }
                        }
                    }
                    createdSession
                } else {
                    Session(connectInfo, null, false)
                }

                if (userRequestedStop) {
                    try {
                        session.dispose()
                    } catch (_: Exception) {
                    }
                    return@launch
                }

                session.eventCallback = { event -> handleSessionEvent(event) }
                activeSession = session
                val initialSurface = synchronized(surfaceLock) {
                    val preferred = if (_panoramicMode.value) panoramicSurface else planarSurface
                    val chosen = preferred?.takeIf { it.isValid }
                        ?: planarSurface?.takeIf { it.isValid }
                        ?: panoramicSurface?.takeIf { it.isValid }
                        ?: currentSurface?.takeIf { it.isValid }
                    boundSurface = chosen
                    currentSurface = chosen
                    chosen
                }
                initialSurface?.let { session.setSurface(it) }
                controllerInput.reset()
                val err = session.start()
                if (!err.isSuccess) {
                    _streamPhase.value = StreamPhase.Error("启动串流失败: $err")
                    releaseLowLatencyWifiLock()
                    disposeActiveSessionOnly()
                }
            } catch (e: CreateError) {
                if (!userRequestedStop) {
                    val hint = if (route == ConnectionRoute.PSN_CLOUD) {
                        "PSN 远程穿透失败 (${e.errorCode})：请确认 PS5 处于开机或待机联网状态；若运营商为严格对称 NAT，可改用公网 IP / Tailscale 直连。"
                    } else {
                        "无法创建串流会话: ${e.errorCode}"
                    }
                    _streamPhase.value = StreamPhase.Error(hint)
                }
                releaseLowLatencyWifiLock()
            } catch (e: Exception) {
                if (!userRequestedStop) {
                    _streamPhase.value = StreamPhase.Error("串流连接异常: ${e.message}")
                }
                releaseLowLatencyWifiLock()
            }
        }
    }

    fun attachSurface(surface: Surface?) {
        registerSurface(VideoSurfaceOwner.PLANAR, surface)
    }

    /**
     * Registers a planar or 3D panoramic output Surface and hot-swaps Chiaki's MediaCodec output
     * via AMediaCodec_setOutputSurface without ever passing null during a live session switch.
     */
    fun registerSurface(owner: VideoSurfaceOwner, surface: Surface?) {
        val targetToBind: Surface?
        synchronized(surfaceLock) {
            when (owner) {
                VideoSurfaceOwner.PLANAR -> planarSurface = surface
                VideoSurfaceOwner.PANORAMIC -> panoramicSurface = surface
            }
            val desiredOwner = if (_panoramicMode.value) VideoSurfaceOwner.PANORAMIC else VideoSurfaceOwner.PLANAR
            val candidate = when (desiredOwner) {
                VideoSurfaceOwner.PLANAR -> planarSurface
                VideoSurfaceOwner.PANORAMIC -> panoramicSurface
            }
            if (candidate != null && candidate.isValid && candidate !== boundSurface) {
                boundSurface = candidate
                currentSurface = candidate
                targetToBind = candidate
            } else if (surface == null && candidate == null && _streamPhase.value is StreamPhase.Idle) {
                boundSurface = null
                currentSurface = null
                targetToBind = null
            } else {
                targetToBind = null
            }
        }
        if (targetToBind != null) {
            Log.i(TAG, "Hot-swapping decoder surface -> $owner (valid=${targetToBind.isValid})")
            activeSession?.setSurface(targetToBind)
        }
    }

    fun setPanoramicMode(enabled: Boolean) {
        val targetToBind: Surface?
        synchronized(surfaceLock) {
            if (_panoramicMode.value == enabled) return
            _panoramicMode.value = enabled
            val candidate = if (enabled) panoramicSurface else planarSurface
            if (candidate != null && candidate.isValid && candidate !== boundSurface) {
                boundSurface = candidate
                currentSurface = candidate
                targetToBind = candidate
            } else {
                targetToBind = null
            }
        }
        if (targetToBind != null) {
            Log.i(TAG, "setPanoramicMode($enabled): immediately bound valid target surface")
            activeSession?.setSurface(targetToBind)
        }
    }

    fun clearAllSurfaces() {
        synchronized(surfaceLock) {
            planarSurface = null
            panoramicSurface = null
            boundSurface = null
            currentSurface = null
        }
    }

    fun submitLoginPin(pin: String) {
        activeSession?.setLoginPin(pin)
    }

    fun pulseVirtualButton(buttonMask: UInt) {
        controllerInput.pulseVirtualButton(buttonMask)
    }

    fun setControllerMonitorEnabled(enabled: Boolean) {
        controllerMonitorEnabled = enabled
        if (!enabled && activeSession == null && _streamPhase.value !is StreamPhase.DemoPreview) {
            controllerInput.reset()
        }
    }

    fun startCinemaDemo() {
        cancelAutoConnect()
        reconnectJob?.cancel()
        reconnectJob = null
        connectJob?.cancel()
        connectJob = null
        disposeActiveSessionOnly()
        pauseDiscoveryForStream()
        userRequestedStop = false
        _telemetry.value = VideoTelemetry(
            sourceFps = 60f,
            displayFps = 90f,
            jitterMs = 0.2f,
            stuttersPerSec = 0,
            surfaceWidth = 1920,
            surfaceHeight = 1080
        )
        _streamPhase.value = StreamPhase.DemoPreview
    }

    fun stopStream() {
        userRequestedStop = true
        reconnectJob?.cancel()
        reconnectJob = null
        connectJob?.cancel()
        connectJob = null
        try {
            Session.cancelPendingRemoteConnect()
        } catch (_: Throwable) {
        }
        stopPicoControllers()
        _panoramicMode.value = false
        disposeActiveSessionOnly()
        releaseLowLatencyWifiLock()
        _telemetry.value = VideoTelemetry()
        _streamPhase.value = StreamPhase.Idle
        startDiscovery()
    }

    private fun pauseDiscoveryForStream() {
        try {
            discoveryService?.dispose()
            discoveryService = null
        } catch (_: Exception) {
        }
        try {
            if (multicastLock?.isHeld == true) {
                multicastLock?.release()
                Log.i(TAG, "Paused LAN discovery & released MulticastLock during stream")
            }
        } catch (_: Exception) {
        }
    }

    private fun disposeActiveSessionOnly() {
        val session = activeSession
        activeSession = null
        synchronized(surfaceLock) {
            boundSurface = null
        }
        controllerInput.reset()
        if (session != null) {
            scope.launch {
                try {
                    session.setSurface(null)
                    session.stop()
                    session.dispose()
                } catch (e: Exception) {
                    Log.w(TAG, "Error disposing session", e)
                }
            }
        }
    }

    fun onKeyEvent(event: KeyEvent): Boolean {
        if (activeSession == null && !controllerMonitorEnabled && _streamPhase.value !is StreamPhase.DemoPreview) return false
        return controllerInput.onKeyEvent(event)
    }

    fun onGenericMotionEvent(event: MotionEvent): Boolean {
        if (activeSession == null && !controllerMonitorEnabled && _streamPhase.value !is StreamPhase.DemoPreview) return false
        return controllerInput.onGenericMotionEvent(event)
    }

    fun onTouchpadPointerEvent(event: MotionEvent) {
        if (activeSession == null && !controllerMonitorEnabled && _streamPhase.value !is StreamPhase.DemoPreview) return
        controllerInput.onTouchpadPointerEvent(event)
    }

    private fun handleSessionEvent(event: Event) {
        when (event) {
            is ConnectedEvent -> {
                Log.i(TAG, "PS5 session connected via $activeRoute!")
                reconnectAttempt = 0
                _streamPhase.value = StreamPhase.Streaming(
                    hostName = activeHost?.name ?: "PS5",
                    hostAddr = activeHostAddr,
                    route = activeRoute
                )
            }
            is LoginPinRequestEvent -> {
                _streamPhase.value = StreamPhase.NeedLoginPin(
                    activeHost?.name ?: "PS5",
                    activeHostAddr,
                    event.pinIncorrect
                )
            }
            is RumbleEvent -> {
                controllerInput.applyRumble(event.left, event.right)
            }
            is QuitEvent -> {
                Log.i(TAG, "Session quit: ${event.reason} / ${event.reasonString}")
                val isErr = event.reason.isError
                val msg = buildString {
                    append("串流已结束 (${event.reason})")
                    if (!event.reasonString.isNullOrBlank()) {
                        append(": ${event.reasonString}")
                    }
                }
                val s = activeSession
                activeSession = null
                controllerInput.reset()
                if (s != null) {
                    scope.launch {
                        try {
                            s.setSurface(null)
                            s.dispose()
                        } catch (_: Exception) {
                        }
                    }
                }

                val targetHost = activeHost
                val retryRoute = activeRoute
                if (!userRequestedStop && isErr && _settings.value.autoReconnect &&
                    targetHost != null && reconnectAttempt < MAX_RECONNECT_ATTEMPTS
                ) {
                    val nextAttempt = reconnectAttempt + 1
                    _streamPhase.value = StreamPhase.Connecting(
                        hostName = targetHost.name,
                        hostAddr = activeHostAddr,
                        retryAttempt = nextAttempt,
                        route = retryRoute,
                        statusDetail = "连接中断，正在自动重连 ($nextAttempt/$MAX_RECONNECT_ATTEMPTS)..."
                    )
                    reconnectJob = scope.launch {
                        delay(1800L)
                        if (!userRequestedStop) {
                            startStream(
                                host = targetHost,
                                overrideAddr = if (retryRoute == ConnectionRoute.PSN_CLOUD) null else activeHostAddr,
                                retryIndex = nextAttempt,
                                route = retryRoute
                            )
                        }
                    }
                } else {
                    stopPicoControllers()
                    _panoramicMode.value = false
                    releaseLowLatencyWifiLock()
                    _streamPhase.value = if (isErr && !userRequestedStop) StreamPhase.Error(msg) else StreamPhase.Idle
                    if (!isErr || userRequestedStop) {
                        startDiscovery()
                    }
                }
            }
        }
    }

    private fun acquireLowLatencyWifiLock() {
        try {
            val wm = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
            if (lowLatencyWifiLock == null) {
                @Suppress("DEPRECATION")
                lowLatencyWifiLock = wm.createWifiLock(
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY,
                    "ps5stream_low_latency"
                ).apply {
                    setReferenceCounted(false)
                }
            }
            if (lowLatencyWifiLock?.isHeld == false) {
                lowLatencyWifiLock?.acquire()
                Log.i(TAG, "Acquired WIFI_MODE_FULL_LOW_LATENCY lock")
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to acquire low-latency Wi-Fi lock", e)
        }
    }

    private fun releaseLowLatencyWifiLock() {
        try {
            if (lowLatencyWifiLock?.isHeld == true) {
                lowLatencyWifiLock?.release()
                Log.i(TAG, "Released WIFI_MODE_FULL_LOW_LATENCY lock")
            }
        } catch (_: Exception) {
        }
    }

    private fun findLanBroadcastAddress(): String? {
        return try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
            for (iface in interfaces) {
                if (!iface.isUp || iface.isLoopback) continue
                for (ia in iface.interfaceAddresses) {
                    val broadcast: InetAddress = ia.broadcast ?: continue
                    val host = broadcast.hostAddress ?: continue
                    if (!host.contains(":")) {
                        return host
                    }
                }
            }
            null
        } catch (_: Exception) {
            null
        }
    }
}
