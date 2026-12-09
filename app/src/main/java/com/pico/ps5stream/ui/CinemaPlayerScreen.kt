package com.pico.ps5stream.ui

import android.util.Log
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.metallic.chiaki.lib.Codec
import com.metallic.chiaki.lib.ControllerState
import com.metallic.chiaki.lib.VideoResolutionPreset
import com.pico.ps5stream.data.ConnectionRoute
import com.pico.ps5stream.data.PicoControllerMode
import com.pico.ps5stream.data.SmoothnessMode
import com.pico.ps5stream.data.StreamSettings
import com.pico.ps5stream.data.UpscaleMode
import com.pico.ps5stream.input.PicoControllerLinkState
import com.pico.ps5stream.render.CinemaGlView
import com.pico.ps5stream.render.CinemaRenderParams
import com.pico.ps5stream.render.VideoTelemetry
import com.pico.ps5stream.stream.Ps5StreamCoordinator
import com.pico.ps5stream.stream.StreamPhase
import com.pico.ps5stream.stream.VideoSurfaceOwner
import com.pico.spatial.ui.design.Button
import com.pico.spatial.ui.design.ButtonDefaults
import com.pico.spatial.ui.design.CircularProgressIndicator
import com.pico.spatial.ui.design.HorizontalDivider
import com.pico.spatial.ui.design.Icon
import com.pico.spatial.ui.design.IconButton
import com.pico.spatial.ui.design.IconButtonDefaults
import com.pico.spatial.ui.design.ListItem
import com.pico.spatial.ui.design.PicoTheme
import com.pico.spatial.ui.design.Slider
import com.pico.spatial.ui.design.Switch
import com.pico.spatial.ui.design.Text
import com.pico.spatial.ui.design.TextField
import com.pico.spatial.ui.design.TitleAlignment
import com.pico.spatial.ui.design.TitleBar
import com.pico.spatial.ui.design.ToggleButton
import com.pico.spatial.ui.design.ToggleableChip
import com.pico.spatial.ui.design.VerticalDivider
import com.pico.spatial.ui.design.windows.Subwindow
import com.pico.spatial.ui.design.windows.SubwindowPlacement
import com.pico.spatial.ui.design.windows.Toolbar
import com.pico.spatial.ui.foundation.geometry.DpOffset3D
import com.pico.spatial.ui.foundation.geometry.NormalizedPoint3D
import com.pico.spatial.ui.foundation.geometry.Rotation3D
import com.pico.spatial.ui.foundation.geometry.RotationAxis3D
import com.pico.spatial.ui.foundation.hover.spatialHoverEffect
import com.pico.spatial.ui.foundation.window.Augment
import com.pico.spatial.ui.foundation.window.AugmentContentAlignment
import com.pico.spatial.ui.platform.containers.LocalSpatialNavigator
import com.pico.spatial.ui.platform.containers.OpenStageResult
import com.pico.spatial.ui.platform.containers.StageStyle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.roundToInt

private enum class CinemaSidePanel {
    NONE,
    TUNING,
    KEYMAP
}

/**
 * Unobstructed 16:9 curved Spatial Cinema experience.
 *
 * Spatial layout:
 * - Main Window: pure edge-to-edge OpenGL ES curved cinema canvas ([CinemaGlView])
 * - Attached bottom [Toolbar]: floats outside the 16:9 video frame with zero visual obstruction
 * - Attached right [Subwindow]: live cinema optics tuning & interactive keymap beside the screen
 */
@Composable
internal fun CinemaPlayerScreen(phase: StreamPhase) {
    val settings by Ps5StreamCoordinator.settings.collectAsStateWithLifecycle()
    val gamepads by Ps5StreamCoordinator.connectedGamepads.collectAsStateWithLifecycle()
    val picoLinkState by Ps5StreamCoordinator.picoLinkState.collectAsStateWithLifecycle()
    val picoDpadMode by Ps5StreamCoordinator.picoDpadMode.collectAsStateWithLifecycle()
    val liveController by Ps5StreamCoordinator.liveControllerState.collectAsStateWithLifecycle()
    val telemetry by Ps5StreamCoordinator.telemetry.collectAsStateWithLifecycle()
    val panoramicMode by Ps5StreamCoordinator.panoramicMode.collectAsStateWithLifecycle()
    val spatialNavigator = LocalSpatialNavigator.current
    val coroutineScope = rememberCoroutineScope()

    val isDemoMode = phase is StreamPhase.DemoPreview
    val isLiveStreaming = phase is StreamPhase.Streaming
    val isActiveCinema = isLiveStreaming || isDemoMode

    var sidePanelName by rememberSaveable { mutableStateOf(CinemaSidePanel.NONE.name) }
    val activeSidePanel = runCatching { CinemaSidePanel.valueOf(sidePanelName) }.getOrDefault(CinemaSidePanel.NONE)
    var dockExpanded by rememberSaveable { mutableStateOf(false) }
    var dockInteractionTick by remember { mutableIntStateOf(0) }
    var loginPinInput by remember { mutableStateOf("") }
    var streamStalled by remember { mutableStateOf(false) }

    // Monitor real decoded frame freshness in planar mode too (catches sleep/network stall cleanly)
    LaunchedEffect(isLiveStreaming, panoramicMode) {
        if (!isLiveStreaming || panoramicMode) {
            streamStalled = false
            return@LaunchedEffect
        }
        while (true) {
            val ageMs = Ps5StreamCoordinator.getLastVideoFrameAgeMs()
            streamStalled = ageMs > 5_000L
            delay(1_500L)
        }
    }

    // Auto-collapse the expanded control bar back to the subtle bottom pill after 5s of idle
    LaunchedEffect(dockExpanded, dockInteractionTick, activeSidePanel, isDemoMode) {
        if (dockExpanded && activeSidePanel == CinemaSidePanel.NONE && !isDemoMode) {
            delay(5_000L)
            dockExpanded = false
        }
    }
    var glViewRef by remember { mutableStateOf<CinemaGlView?>(null) }
    var stageOpened by remember { mutableStateOf(false) }

    val wantPicoControllers = Ps5StreamCoordinator.shouldUsePicoControllers(settings, gamepads)
    // V1.0.0 ships pure Shared Space planar window; Stage is only opened when user explicitly enables PICO dual controllers
    val wantStageOpen = isLiveStreaming && wantPicoControllers

    // Open mixed-reality Stage only when PICO dual controllers are explicitly enabled for live PS5 gameplay
    LaunchedEffect(wantStageOpen) {
        Log.i("Ps5PicoCtrl", "CinemaPlayerScreen wantStageOpen=$wantStageOpen stageOpened=$stageOpened")
        if (wantStageOpen && !stageOpened) {
            try {
                val res = spatialNavigator.openStage(PICO_CONTROLLER_STAGE_ID, StageStyle.Mixed)
                if (res is OpenStageResult.Allowed) {
                    stageOpened = true
                } else {
                    Log.w("Ps5PicoCtrl", "openStage rejected: $res")
                }
            } catch (e: Exception) {
                Log.w("Ps5PicoCtrl", "openStage failed", e)
            }
        } else if (!wantStageOpen && stageOpened) {
            Ps5StreamCoordinator.stopPicoControllers()
            try {
                spatialNavigator.closeStage()
            } catch (_: Exception) {
            }
            stageOpened = false
        }
    }

    // Pause PICO controller game forwarding whenever the side Subwindow inspector is open (in planar mode)
    val forwardPicoInputs = isLiveStreaming && wantPicoControllers && !panoramicMode && activeSidePanel == CinemaSidePanel.NONE
    LaunchedEffect(forwardPicoInputs) {
        if (!panoramicMode) {
            Ps5StreamCoordinator.setPicoControllerForwarding(forwardPicoInputs)
        }
    }

    val captureTouchpad = isLiveStreaming && activeSidePanel == CinemaSidePanel.NONE && gamepads.any { it.isPlayStation }

    val renderParams = remember(settings, phase) {
        val (vw, vh) = when (settings.resolution) {
            VideoResolutionPreset.RES_1080P -> 1920 to 1080
            VideoResolutionPreset.RES_720P -> 1280 to 720
            VideoResolutionPreset.RES_540P -> 960 to 540
            VideoResolutionPreset.RES_360P -> 640 to 360
        }
        CinemaRenderParams(
            upscaleMode = settings.upscaleMode,
            smoothnessMode = settings.smoothnessMode,
            casSharpening = settings.casSharpening,
            hdrToneMapping = settings.hdrToneMapping,
            vibrance = 0.08f,
            curvature = 0.0f,
            screenScale = 1.0f,
            // Telemetry is rendered as a crisp external TopFront Augment pill instead of an embedded GL texture
            showTelemetryHud = false,
            bitrateMbps = settings.bitrateKbps / 1000,
            videoWidth = vw,
            videoHeight = vh,
            demoMode = isDemoMode,
            environmentDimming = settings.environmentDimming
        )
    }

    DisposableEffect(Unit) {
        onDispose {
            Ps5StreamCoordinator.setPicoControllerForwarding(false)
            Ps5StreamCoordinator.stopPicoControllers()
            Ps5StreamCoordinator.setPanoramicMode(false)
            Ps5StreamCoordinator.clearAllSurfaces()
            glViewRef?.releaseRenderer()
            if (stageOpened) {
                coroutineScope.launch(Dispatchers.Main.immediate) {
                    runCatching { spatialNavigator.restoreWindowContainer(MAIN_WINDOW_CONTAINER_ID) }
                    try {
                        spatialNavigator.closeStage()
                    } catch (_: Exception) {
                    }
                }
            }
        }
    }

    // Main 16:9 Cinema Canvas (zero opaque background over DefaultWindowContainer glass; dimming is rendered in GL)
    Box(
        modifier = Modifier.fillMaxSize(),
        contentAlignment = Alignment.Center
    ) {
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
                CinemaGlView(
                    context = ctx,
                    onSurfaceReady = { surface ->
                        Ps5StreamCoordinator.registerSurface(VideoSurfaceOwner.PLANAR, surface)
                    },
                    onTelemetry = { t -> Ps5StreamCoordinator.updateTelemetry(t) },
                    onTouchpadPointer = { ev -> Ps5StreamCoordinator.onTouchpadPointerEvent(ev) }
                ).apply {
                    glViewRef = this
                    updateParams(renderParams)
                    setPointerCaptureDesired(captureTouchpad)
                    requestFocus()
                    setOnKeyListener { _, _, event -> Ps5StreamCoordinator.onKeyEvent(event) }
                    setOnGenericMotionListener { _, event -> Ps5StreamCoordinator.onGenericMotionEvent(event) }
                }
            },
            update = { view ->
                view.updateParams(renderParams)
                view.setPointerCaptureDesired(captureTouchpad)
            }
        )

        // Subtle demo badge (non-blocking, top-left inside cinema corner)
        if (isDemoMode) {
            Row(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(20.dp)
                    .clip(RoundedCornerShape(999.dp))
                    .background(cinemaOverlayScrim)
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(cinemaAccentBlue)
                )
                Text(
                    text = "画质预览 · 可点击「画质」实时调节锐化与超分",
                    style = PicoTheme.typography.bodySmall,
                    color = PicoTheme.colorScheme.labelPrimaryLight
                )
            }
        }

        // Non-blocking stream stall alert (e.g. headset woke from sleep and PS5 UDP session timed out)
        if (isLiveStreaming && streamStalled && !panoramicMode) {
            Row(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 18.dp)
                    .clip(RoundedCornerShape(999.dp))
                    .background(cinemaOverlayScrim)
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text = "串流画面已暂停（休眠或网络超时）",
                    style = PicoTheme.typography.bodySmall,
                    color = cinemaStatusStandby
                )
                Button(
                    onClick = {
                        streamStalled = false
                        Ps5StreamCoordinator.reconnectActiveStream()
                    },
                    size = ButtonDefaults.Small,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = cinemaAccentBlue,
                        contentColor = PicoTheme.colorScheme.labelPrimaryLight
                    ),
                    leadingIcon = { Icon(SpatialIcons.Refresh, contentDescription = null, modifier = Modifier.size(15.dp)) }
                ) {
                    Text("一键重连")
                }
            }
        }

        // Subtle D-Pad mode indicator pill when PICO Left Stick is switched to D-Pad
        if (isLiveStreaming && wantPicoControllers && picoDpadMode) {
            Row(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 18.dp)
                    .clip(RoundedCornerShape(999.dp))
                    .background(cinemaOverlayScrim)
                    .padding(horizontal = 16.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(cinemaAccentBlue)
                )
                Text(
                    text = "十字键模式（左摇杆 = ↑↓←→ · 双摇杆下压 L3+R3 切回移动）",
                    style = PicoTheme.typography.bodySmall,
                    color = PicoTheme.colorScheme.labelPrimaryLight
                )
            }
        }

        // Clean connection / PIN / error overlays centered inside the cinema stage
        when (phase) {
            is StreamPhase.Connecting -> {
                Column(
                    modifier = Modifier
                        .widthIn(min = 380.dp, max = 540.dp)
                        .clip(RoundedCornerShape(24.dp))
                        .background(cinemaOverlayScrim)
                        .padding(horizontal = 36.dp, vertical = 28.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(34.dp))
                    Text(
                        text = if (phase.retryAttempt > 0) {
                            "正在重连 ${phase.hostName}（${phase.retryAttempt}/3）"
                        } else {
                            "正在连接 ${phase.hostName}"
                        },
                        style = PicoTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        color = PicoTheme.colorScheme.labelPrimaryLight
                    )
                    if (phase.statusDetail.isNotBlank()) {
                        Text(
                            text = phase.statusDetail,
                            style = PicoTheme.typography.bodySmall,
                            color = PicoTheme.colorScheme.labelPrimaryLight.copy(alpha = 0.78f)
                        )
                    }
                    Button(
                        onClick = { Ps5StreamCoordinator.stopStream() },
                        size = ButtonDefaults.Small,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = PicoTheme.colorScheme.fillLight,
                            contentColor = PicoTheme.colorScheme.labelPrimaryLight
                        )
                    ) {
                        Text("取消连接")
                    }
                }
            }

            is StreamPhase.Error -> {
                Column(
                    modifier = Modifier
                        .widthIn(min = 380.dp, max = 580.dp)
                        .clip(RoundedCornerShape(24.dp))
                        .background(cinemaOverlayScrim)
                        .padding(horizontal = 34.dp, vertical = 28.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    Text(
                        text = "连接未能建立",
                        style = PicoTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        color = cinemaStatusDanger
                    )
                    Text(
                        text = phase.message,
                        style = PicoTheme.typography.bodyMedium,
                        color = PicoTheme.colorScheme.labelPrimaryLight
                    )
                    Button(
                        onClick = { Ps5StreamCoordinator.stopStream() },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = cinemaAccentBlue,
                            contentColor = PicoTheme.colorScheme.labelPrimaryLight
                        )
                    ) {
                        Text("返回主机中心")
                    }
                }
            }

            is StreamPhase.NeedLoginPin -> {
                Column(
                    modifier = Modifier
                        .widthIn(min = 360.dp, max = 460.dp)
                        .clip(RoundedCornerShape(24.dp))
                        .background(cinemaOverlayScrim)
                        .padding(28.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    Text(
                        text = if (phase.pinIncorrect) "密码错误，请重新输入 4 位登录 PIN" else "请输入主机账户 4 位登录密码",
                        style = PicoTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        color = PicoTheme.colorScheme.labelPrimaryLight
                    )
                    TextField(
                        value = loginPinInput,
                        onValueChange = { loginPinInput = it.filter { ch -> ch.isDigit() }.take(4) },
                        modifier = Modifier.width(240.dp),
                        placeholder = { Text("4 位数字") }
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Button(
                            onClick = {
                                Ps5StreamCoordinator.submitLoginPin(loginPinInput)
                                loginPinInput = ""
                            },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = cinemaAccentBlue,
                                contentColor = PicoTheme.colorScheme.labelPrimaryLight
                            )
                        ) {
                            Text("确认")
                        }
                        Button(
                            onClick = { Ps5StreamCoordinator.stopStream() },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = PicoTheme.colorScheme.fillLight,
                                contentColor = PicoTheme.colorScheme.labelPrimaryLight
                            )
                        ) {
                            Text("退出")
                        }
                    }
                }
            }

            else -> Unit
        }

        // Subtle unobtrusive bottom pill bar when control dock is collapsed (tap to expand controls)
        if (isActiveCinema && !dockExpanded && activeSidePanel == CinemaSidePanel.NONE) {
            Box(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 10.dp)
                    .clip(RoundedCornerShape(999.dp))
                    .spatialHoverEffect()
                    .clickable {
                        dockInteractionTick++
                        dockExpanded = true
                    }
                    .padding(horizontal = 24.dp, vertical = 10.dp),
                contentAlignment = Alignment.Center
            ) {
                Box(
                    modifier = Modifier
                        .width(96.dp)
                        .height(5.dp)
                        .clip(RoundedCornerShape(999.dp))
                        .background(PicoTheme.colorScheme.labelPrimaryLight.copy(alpha = 0.48f))
                )
            }
        }
    }

    // Crisp external floating Telemetry Pill cleanly ABOVE the 16:9 cinema window (zero screen overlap, zero truncation)
    if (isActiveCinema && (settings.showTelemetryHud || isDemoMode)) {
        Augment(
            anchor = NormalizedPoint3D.TopFront,
            alignment = AugmentContentAlignment.BottomCenter,
            offset = DpOffset3D(0.dp, (-14).dp, 0.dp),
            cornerRadius = 999.dp,
            focusable = false
        ) {
            CinemaTelemetryPill(
                telemetry = telemetry,
                settings = settings,
                isDemoMode = isDemoMode
            )
        }
    }

    // On-demand SpatialUI Bottom Toolbar: only shown when user taps the tiny bottom bar (auto-hides after 5s)
    if (isActiveCinema && (dockExpanded || activeSidePanel != CinemaSidePanel.NONE || isDemoMode)) {
        Toolbar {
            if (isLiveStreaming) {
                Button(
                    onClick = {
                        dockInteractionTick++
                        Ps5StreamCoordinator.pulseVirtualButton(ControllerState.BUTTON_PS)
                    },
                    size = ButtonDefaults.Small,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = PicoTheme.colorScheme.fillTertiary,
                        contentColor = PicoTheme.colorScheme.labelPrimary
                    )
                ) {
                    Text("PS")
                }
                Button(
                    onClick = {
                        dockInteractionTick++
                        Ps5StreamCoordinator.pulseVirtualButton(ControllerState.BUTTON_TOUCHPAD)
                    },
                    size = ButtonDefaults.Small,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = PicoTheme.colorScheme.fillTertiary,
                        contentColor = PicoTheme.colorScheme.labelPrimary
                    )
                ) {
                    Text("触控板")
                }
                Button(
                    onClick = {
                        dockInteractionTick++
                        Ps5StreamCoordinator.pulseVirtualButton(ControllerState.BUTTON_OPTIONS)
                    },
                    size = ButtonDefaults.Small,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = PicoTheme.colorScheme.fillTertiary,
                        contentColor = PicoTheme.colorScheme.labelPrimary
                    )
                ) {
                    Text("Options")
                }
                if (wantPicoControllers) {
                    ToggleButton(
                        checked = picoDpadMode,
                        onCheckedChange = {
                            dockInteractionTick++
                            Ps5StreamCoordinator.togglePicoDpadMode()
                        },
                        size = ButtonDefaults.Small,
                        leadingIcon = { Icon(SpatialIcons.Dpad, contentDescription = null, modifier = Modifier.size(16.dp)) }
                    ) {
                        Text("十字键")
                    }
                }
                VerticalDivider(modifier = Modifier.height(22.dp))
            }

            ToggleButton(
                checked = activeSidePanel == CinemaSidePanel.TUNING,
                onCheckedChange = { open ->
                    dockInteractionTick++
                    sidePanelName = if (open) CinemaSidePanel.TUNING.name else CinemaSidePanel.NONE.name
                },
                size = ButtonDefaults.Small,
                leadingIcon = { Icon(SpatialIcons.Sliders, contentDescription = null, modifier = Modifier.size(16.dp)) }
            ) {
                Text("画质")
            }

            ToggleButton(
                checked = activeSidePanel == CinemaSidePanel.KEYMAP,
                onCheckedChange = { open ->
                    dockInteractionTick++
                    sidePanelName = if (open) CinemaSidePanel.KEYMAP.name else CinemaSidePanel.NONE.name
                },
                size = ButtonDefaults.Small,
                leadingIcon = { Icon(SpatialIcons.Gamepad, contentDescription = null, modifier = Modifier.size(16.dp)) }
            ) {
                Text("手柄")
            }

            if (!isDemoMode) {
                Button(
                    onClick = {
                        sidePanelName = CinemaSidePanel.NONE.name
                        dockExpanded = false
                    },
                    size = ButtonDefaults.Small,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = PicoTheme.colorScheme.fillTertiary,
                        contentColor = PicoTheme.colorScheme.labelSecondary
                    )
                ) {
                    Text("收起")
                }
            }

            VerticalDivider(modifier = Modifier.height(22.dp))

            Button(
                onClick = {
                    sidePanelName = CinemaSidePanel.NONE.name
                    dockExpanded = false
                    Ps5StreamCoordinator.stopStream()
                },
                size = ButtonDefaults.Small,
                colors = ButtonDefaults.buttonColors(
                    containerColor = PicoTheme.colorScheme.error,
                    contentColor = PicoTheme.colorScheme.labelPrimaryLight
                ),
                leadingIcon = { Icon(SpatialIcons.Exit, contentDescription = null, modifier = Modifier.size(16.dp)) }
            ) {
                Text(if (isDemoMode) "结束" else "退出")
            }
        }
    }

    // Native SpatialUI Floating Side Subwindow (tailored for SpatialUI fixed 360dp width, angled inward 20° toward user)
    if (isActiveCinema && activeSidePanel != CinemaSidePanel.NONE) {
        Subwindow(
            placement = SubwindowPlacement.Right,
            rotation3D = Rotation3D(
                degree = -20f,
                axis = RotationAxis3D.Y,
                pivot = NormalizedPoint3D.LeftFront
            ),
            offset = DpOffset3D(24.dp, 0.dp, 16.dp)
        ) {
            Column(
                modifier = Modifier
                    .width(360.dp)
                    .fillMaxHeight()
            ) {
                TitleBar(
                    modifier = Modifier.fillMaxWidth(),
                    titleAlignment = TitleAlignment.CenterInBar,
                    title = {
                        Text(
                            text = if (activeSidePanel == CinemaSidePanel.TUNING) "画质调校" else "手柄控制",
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    },
                    trailingActions = {
                        IconButton(
                            onClick = { sidePanelName = CinemaSidePanel.NONE.name },
                            size = IconButtonDefaults.Small
                        ) {
                            Icon(SpatialIcons.Close, contentDescription = "关闭侧边栏", modifier = Modifier.size(18.dp))
                        }
                    }
                )

                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 18.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    if (activeSidePanel == CinemaSidePanel.TUNING) {
                        CinemaTuningControls(
                            settings = settings,
                            onUpdate = { fn -> Ps5StreamCoordinator.updateSettings(fn(settings)) },
                            compact = true
                        )
                    } else {
                        val btStatus = if (gamepads.isNotEmpty()) {
                            "蓝牙手柄已连接：${gamepads.joinToString("、") { it.name }}"
                        } else {
                            "未检测到蓝牙手柄（当前为多窗口共享空间）"
                        }
                        Text(
                            text = btStatus,
                            style = PicoTheme.typography.bodySmall,
                            color = PicoTheme.colorScheme.labelSecondary
                        )

                        CompactSwitchRow(
                            title = "PICO 双手柄模拟",
                            subtitle = "开启后切入独占空间接管手柄",
                            checked = settings.picoControllerMode != PicoControllerMode.OFF,
                            onCheckedChange = { enabled ->
                                Ps5StreamCoordinator.updateSettings(
                                    settings.copy(
                                        picoControllerMode = if (enabled) PicoControllerMode.ALWAYS_ON else PicoControllerMode.OFF
                                    )
                                )
                            }
                        )

                        CompactSwitchRow(
                            title = "交换 ✕ / ○",
                            subtitle = "适配不同区服确认取消习惯",
                            checked = settings.swapCrossCircle,
                            onCheckedChange = { checked ->
                                Ps5StreamCoordinator.updateSettings(settings.copy(swapCrossCircle = checked))
                            }
                        )

                        CompactSwitchRow(
                            title = "反转摇杆 Y 轴",
                            subtitle = "上下视角反向操作习惯",
                            checked = settings.picoInvertStickY,
                            onCheckedChange = { checked ->
                                Ps5StreamCoordinator.updateSettings(settings.copy(picoInvertStickY = checked))
                            }
                        )

                        if (wantPicoControllers) {
                            HorizontalDivider()

                            val picoDesc = when (picoLinkState) {
                                PicoControllerLinkState.ACTIVE -> "PICO 双手柄 90Hz 已激活"
                                PicoControllerLinkState.WAITING_FULL_SPACE -> "正在切入独占空间..."
                                else -> "PICO 双手柄待机"
                            }
                            Text(
                                text = picoDesc,
                                style = PicoTheme.typography.labelMedium,
                                color = cinemaAccentBlue
                            )

                            CompactSwitchRow(
                                title = "左摇杆切十字键",
                                subtitle = "双摇杆下压 L3+R3 也可瞬切",
                                checked = picoDpadMode,
                                onCheckedChange = { Ps5StreamCoordinator.togglePicoDpadMode() }
                            )

                            LiveControllerMiniTelemetry(snapshot = liveController)

                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(
                                    text = "快捷组合键速查",
                                    style = PicoTheme.typography.labelMedium,
                                    color = PicoTheme.colorScheme.labelSecondary
                                )
                                KeymapSpecRow("扳机 · 握键", "L2/R2 · L1/R1")
                                KeymapSpecRow("A/B · X/Y", "✕/○ · □/△")
                                KeymapSpecRow("L3 + R3", "切换左摇杆 / 十字键")
                                KeymapSpecRow("X + Y", "短按触控板 · 长按 PS")
                                KeymapSpecRow("A + B", "短按 Options · 长按截图")
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CinemaTelemetryPill(
    telemetry: VideoTelemetry,
    settings: StreamSettings,
    isDemoMode: Boolean
) {
    val modeTag = when (settings.upscaleMode) {
        UpscaleMode.ULTRA_RECONSTRUCT -> "锐化超分"
        UpscaleMode.FSR_CLASSIC -> "FSR 1.0"
        UpscaleMode.NATIVE -> "原生"
    }
    val smoothTag = when (settings.smoothnessMode) {
        SmoothnessMode.VSYNC_PACER_90HZ -> "直出"
        SmoothnessMode.ADAPTIVE_SMOOTH -> "轻稳"
        SmoothnessMode.OPTICAL_FLOW_90FPS -> "90Hz"
    }
    val dotColor = when {
        isDemoMode -> cinemaAccentBlue
        telemetry.stuttersPerSec > 0 -> cinemaStatusStandby
        else -> cinemaStatusOnline
    }

    Row(
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Box(
            modifier = Modifier
                .size(8.dp)
                .clip(CircleShape)
                .background(dotColor)
        )
        if (isDemoMode) {
            Text(
                text = "画质预览",
                style = PicoTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                color = PicoTheme.colorScheme.labelPrimary,
                maxLines = 1
            )
            VerticalDivider(modifier = Modifier.height(14.dp))
            Text(
                text = "锐化 ${(settings.casSharpening * 100f).roundToInt()}%",
                style = PicoTheme.typography.labelMedium,
                color = PicoTheme.colorScheme.labelSecondary,
                maxLines = 1
            )
            VerticalDivider(modifier = Modifier.height(14.dp))
            Text(
                text = modeTag,
                style = PicoTheme.typography.labelMedium,
                color = PicoTheme.colorScheme.labelSecondary,
                maxLines = 1
            )
        } else {
            val fpsText = String.format(Locale.US, "%.0f→%.1f FPS", telemetry.sourceFps, telemetry.displayFps)
            val jitterText = String.format(Locale.US, "抖动 %.1fms", telemetry.jitterMs)
            Text(
                text = fpsText,
                style = PicoTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                color = PicoTheme.colorScheme.labelPrimary,
                maxLines = 1
            )
            VerticalDivider(modifier = Modifier.height(14.dp))
            Text(
                text = jitterText,
                style = PicoTheme.typography.labelMedium,
                color = PicoTheme.colorScheme.labelSecondary,
                maxLines = 1
            )
            VerticalDivider(modifier = Modifier.height(14.dp))
            Text(
                text = "丢帧 ${telemetry.stuttersPerSec}",
                style = PicoTheme.typography.labelMedium,
                color = if (telemetry.stuttersPerSec > 0) cinemaStatusStandby else PicoTheme.colorScheme.labelSecondary,
                maxLines = 1
            )
            VerticalDivider(modifier = Modifier.height(14.dp))
            Text(
                text = "${settings.bitrateKbps / 1000}M · $modeTag/$smoothTag",
                style = PicoTheme.typography.labelMedium,
                color = PicoTheme.colorScheme.labelSecondary,
                maxLines = 1
            )
        }
    }
}

/**
 * Shared SpatialUI cinema tuning controls used both in the Hub Settings tab and the live Cinema Subwindow.
 */
@Composable
internal fun CinemaTuningControls(
    settings: StreamSettings,
    onUpdate: ((StreamSettings) -> StreamSettings) -> Unit,
    compact: Boolean = false
) {
    Column(verticalArrangement = Arrangement.spacedBy(if (compact) 11.dp else 16.dp)) {
        ChipSelectorSection(title = "帧率策略") {
            ToggleableChip(
                label = { Text("极速直出", maxLines = 1) },
                isToggleOn = settings.smoothnessMode == SmoothnessMode.VSYNC_PACER_90HZ,
                onClick = { onUpdate { it.copy(smoothnessMode = SmoothnessMode.VSYNC_PACER_90HZ) } }
            )
            ToggleableChip(
                label = { Text("轻柔稳帧", maxLines = 1) },
                isToggleOn = settings.smoothnessMode == SmoothnessMode.ADAPTIVE_SMOOTH,
                onClick = { onUpdate { it.copy(smoothnessMode = SmoothnessMode.ADAPTIVE_SMOOTH) } }
            )
            ToggleableChip(
                label = { Text("90Hz 插帧", maxLines = 1) },
                isToggleOn = settings.smoothnessMode == SmoothnessMode.OPTICAL_FLOW_90FPS,
                onClick = { onUpdate { it.copy(smoothnessMode = SmoothnessMode.OPTICAL_FLOW_90FPS) } }
            )
        }

        ChipSelectorSection(title = "画面增强") {
            ToggleableChip(
                label = { Text("锐化超分", maxLines = 1) },
                isToggleOn = settings.upscaleMode == UpscaleMode.ULTRA_RECONSTRUCT,
                onClick = { onUpdate { it.copy(upscaleMode = UpscaleMode.ULTRA_RECONSTRUCT) } }
            )
            ToggleableChip(
                label = { Text("FSR 1.0", maxLines = 1) },
                isToggleOn = settings.upscaleMode == UpscaleMode.FSR_CLASSIC,
                onClick = { onUpdate { it.copy(upscaleMode = UpscaleMode.FSR_CLASSIC) } }
            )
            ToggleableChip(
                label = { Text("原生", maxLines = 1) },
                isToggleOn = settings.upscaleMode == UpscaleMode.NATIVE,
                onClick = { onUpdate { it.copy(upscaleMode = UpscaleMode.NATIVE) } }
            )
        }

        SliderSettingRow(
            title = "锐化强度 (CAS)",
            valueLabel = "${(settings.casSharpening * 100f).roundToInt()}%",
            value = settings.casSharpening.coerceIn(0f, 1f),
            valueRange = 0f..1f,
            onValueChange = { v -> onUpdate { it.copy(casSharpening = v) } }
        )

        HorizontalDivider()

        if (compact) {
            CompactSwitchRow(
                title = "HDR 色调映射",
                subtitle = "仅 HDR 串流编码时开启",
                checked = settings.hdrToneMapping,
                onCheckedChange = { checked -> onUpdate { it.copy(hdrToneMapping = checked) } }
            )
            CompactSwitchRow(
                title = "性能调试浮层",
                subtitle = "画面正上方显示帧率与抖动",
                checked = settings.showTelemetryHud,
                onCheckedChange = { checked -> onUpdate { it.copy(showTelemetryHud = checked) } }
            )
        } else {
            SwitchSettingRow(
                title = "HDR 色调映射",
                subtitle = "仅 HDR 串流编码时开启，SDR 下建议关闭",
                checked = settings.hdrToneMapping,
                onCheckedChange = { checked -> onUpdate { it.copy(hdrToneMapping = checked) } }
            )
            SwitchSettingRow(
                title = "性能调试浮层",
                subtitle = "在画面正上方悬浮显示帧率、抖动与码率",
                checked = settings.showTelemetryHud,
                onCheckedChange = { checked -> onUpdate { it.copy(showTelemetryHud = checked) } }
            )
        }
    }
}

@Composable
internal fun CompactSwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(PicoTheme.colorScheme.fillTertiary)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Text(
                text = title,
                style = PicoTheme.typography.bodyMedium,
                color = PicoTheme.colorScheme.labelPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = subtitle,
                style = PicoTheme.typography.bodySmall,
                color = PicoTheme.colorScheme.labelSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange
        )
    }
}

@Composable
internal fun ChipSelectorSection(
    title: String,
    content: @Composable () -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = title,
            style = PicoTheme.typography.bodySmall,
            color = PicoTheme.colorScheme.labelSecondary
        )
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            content()
        }
    }
}

@Composable
internal fun SliderSettingRow(
    title: String,
    valueLabel: String,
    value: Float,
    valueRange: ClosedFloatingPointRange<Float>,
    onValueChange: (Float) -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = title,
                style = PicoTheme.typography.bodyMedium,
                color = PicoTheme.colorScheme.labelPrimary
            )
            Text(
                text = valueLabel,
                style = PicoTheme.typography.labelMedium,
                color = PicoTheme.colorScheme.labelSecondary
            )
        }
        Slider(
            value = value,
            onValueChange = onValueChange,
            valueRange = valueRange,
            modifier = Modifier.fillMaxWidth()
        )
    }
}

@Composable
internal fun SwitchSettingRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    ListItem(
        modifier = Modifier.fillMaxWidth(),
        padding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        headlineContent = { Text(title) },
        supportingContent = { Text(subtitle) },
        trailingContent = {
            Switch(
                checked = checked,
                onCheckedChange = onCheckedChange
            )
        }
    )
}

@Composable
internal fun KeymapSpecRow(picoInput: String, targetAction: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(PicoTheme.colorScheme.fillTertiary)
            .padding(horizontal = 14.dp, vertical = 9.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = picoInput,
            style = PicoTheme.typography.bodySmall,
            color = PicoTheme.colorScheme.labelPrimary
        )
        Text(
            text = targetAction,
            style = PicoTheme.typography.bodySmall,
            color = PicoTheme.colorScheme.labelSecondary
        )
    }
}

@Composable
internal fun LiveControllerMiniTelemetry(snapshot: com.pico.ps5stream.stream.LiveControllerSnapshot) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        MiniAnalogMeter("L2", snapshot.l2, Modifier.weight(1f))
        MiniAnalogMeter("R2", snapshot.r2, Modifier.weight(1f))
    }
}

@Composable
private fun MiniAnalogMeter(label: String, fraction: Float, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(PicoTheme.colorScheme.fillTertiary)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(label, style = PicoTheme.typography.labelSmall, color = PicoTheme.colorScheme.labelSecondary)
            Text("${(fraction * 100f).roundToInt()}%", style = PicoTheme.typography.labelSmall, color = PicoTheme.colorScheme.labelPrimary)
        }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(6.dp)
                .clip(RoundedCornerShape(999.dp))
                .background(PicoTheme.colorScheme.fillSecondary)
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(fraction.coerceIn(0f, 1f))
                    .fillMaxHeight()
                    .clip(RoundedCornerShape(999.dp))
                    .background(cinemaAccentBlue)
            )
        }
    }
}
