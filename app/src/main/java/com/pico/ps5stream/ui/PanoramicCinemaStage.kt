package com.pico.ps5stream.ui

import android.util.Log
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.metallic.chiaki.lib.ControllerState
import com.metallic.chiaki.lib.VideoResolutionPreset
import com.pico.ps5stream.data.StreamSettings
import com.pico.ps5stream.render.CurvedCinemaMesh
import com.pico.ps5stream.stream.Ps5StreamCoordinator
import com.pico.ps5stream.stream.StreamPhase
import com.pico.ps5stream.stream.VideoSurfaceOwner
import com.pico.spatial.core.ecs.CollisionComponent
import com.pico.spatial.core.ecs.Entity
import com.pico.spatial.core.ecs.InteractableComponent
import com.pico.spatial.core.ecs.ModelComponent
import com.pico.spatial.core.ecs.TransformComponent
import com.pico.spatial.core.ecs.VideoComponent
import com.pico.spatial.core.ecs.resource.BlendingMode
import com.pico.spatial.core.ecs.resource.MaterialCullingMode
import com.pico.spatial.core.ecs.resource.MeshResource
import com.pico.spatial.core.ecs.resource.PhysicsMaterialResource
import com.pico.spatial.core.ecs.resource.ShapeResource
import com.pico.spatial.core.ecs.resource.SurfaceRenderTexture
import com.pico.spatial.core.ecs.resource.UnlitMaterial
import com.pico.spatial.core.ecs.resource.VideoMaterial
import com.pico.spatial.core.ecs.video.VideoDimensionMode
import com.pico.spatial.core.math.Color4
import com.pico.spatial.core.math.EulerAngles
import com.pico.spatial.core.math.Quat
import com.pico.spatial.core.math.Vector3
import com.pico.spatial.tracking.hmd.HMDPose
import com.pico.spatial.tracking.hmd.HMDTrackingProvider
import com.pico.spatial.ui.design.Button
import com.pico.spatial.ui.design.ButtonDefaults
import com.pico.spatial.ui.design.Icon
import com.pico.spatial.ui.design.PicoTheme
import com.pico.spatial.ui.design.Slider
import com.pico.spatial.ui.design.Text
import com.pico.spatial.ui.design.ToggleButton
import com.pico.spatial.ui.design.VerticalDivider
import com.pico.spatial.ui.foundation.content.SpatialView
import com.pico.spatial.ui.foundation.gesture.TargetEntity
import com.pico.spatial.ui.foundation.gesture.detectSpatialDragGesture
import com.pico.spatial.ui.foundation.gesture.detectSpatialScaleGesture
import com.pico.spatial.ui.foundation.hover.spatialHoverEffect
import com.pico.spatial.ui.platform.LengthUnit
import com.pico.spatial.ui.platform.LocalHandControllerHaptic
import com.pico.spatial.ui.platform.LocalPhysicalLengthConverter
import com.pico.spatial.ui.platform.containers.LocalSpatialNavigator
import kotlinx.coroutines.delay
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.roundToInt

internal const val MAIN_WINDOW_CONTAINER_ID = "PXStreamWindow"
private const val PANORAMIC_CONTROL_PANEL_ID = "px_panoramic_controls"
private const val TAG = "PXPanoCinema"

/**
 * Unified Stage host supporting:
 * 1) True physical 3D curved panoramic IMAX screen ([PanoramicCinemaStageView])
 * 2) PICO 6DoF dual controller PS5 simulation ([PicoControllerStageBridge])
 * Both can run independently or simultaneously inside PICO OS 6's single active Stage.
 */
@Composable
internal fun UnifiedCinemaStageHost() {
    val phase by Ps5StreamCoordinator.streamPhase.collectAsStateWithLifecycle()
    val settings by Ps5StreamCoordinator.settings.collectAsStateWithLifecycle()
    val gamepads by Ps5StreamCoordinator.connectedGamepads.collectAsStateWithLifecycle()
    val panoramicMode by Ps5StreamCoordinator.panoramicMode.collectAsStateWithLifecycle()
    val haptic = LocalHandControllerHaptic.current

    val isLiveStreaming = phase is StreamPhase.Streaming
    val isActiveCinema = isLiveStreaming || phase is StreamPhase.DemoPreview
    val wantPicoControllers = isLiveStreaming && Ps5StreamCoordinator.shouldUsePicoControllers(settings, gamepads)

    // Keep 3D Stage scene mounted briefly (180ms) after panoramicMode turns false so MediaCodec
    // finishes migrating back to the planar window Surface before SurfaceRenderTexture closes.
    var mountPanoramicView by remember { mutableStateOf(panoramicMode && isActiveCinema) }
    LaunchedEffect(panoramicMode, isActiveCinema) {
        if (panoramicMode && isActiveCinema) {
            mountPanoramicView = true
        } else if (mountPanoramicView) {
            delay(180L)
            mountPanoramicView = false
        }
    }

    DisposableEffect(haptic, wantPicoControllers) {
        if (wantPicoControllers) {
            Ps5StreamCoordinator.attachPicoHaptic(haptic)
            Ps5StreamCoordinator.startPicoControllers()
        }
        onDispose {
            if (wantPicoControllers) {
                Ps5StreamCoordinator.stopPicoControllers()
                Ps5StreamCoordinator.attachPicoHaptic(null)
            }
        }
    }

    LaunchedEffect(wantPicoControllers) {
        if (wantPicoControllers) {
            delay(250L)
            Ps5StreamCoordinator.refreshPicoControllerState()
        }
    }

    if (mountPanoramicView) {
        PanoramicCinemaStageView(
            phase = phase,
            settings = settings,
            panoramicActive = panoramicMode && isActiveCinema,
            wantPicoControllers = wantPicoControllers
        )
    } else {
        Box(modifier = Modifier.size(1.dp))
    }
}

private class PanoramicSceneResources(
    val sceneOriginEntity: Entity,
    val domeRootEntity: Entity,
    val rootEntity: Entity,
    val videoEntity: Entity,
    val dragTargetEntity: Entity,
    val curvedMesh: CurvedCinemaMesh,
    val videoMaterial: VideoMaterial,
    val surfaceRenderTexture: SurfaceRenderTexture,
    val dimDomeEntity: Entity,
    val blackDomeEntity: Entity,
    val domeMesh: MeshResource
) {
    fun release() {
        try {
            videoMaterial.unbindSurfaceRenderTexture()
        } catch (_: Exception) {
        }
        try {
            surfaceRenderTexture.close()
        } catch (_: Exception) {
        }
        try {
            curvedMesh.close()
        } catch (_: Exception) {
        }
        try {
            domeMesh.close()
        } catch (_: Exception) {
        }
        try {
            videoEntity.destroy()
        } catch (_: Exception) {
        }
        try {
            dragTargetEntity.destroy()
        } catch (_: Exception) {
        }
        try {
            dimDomeEntity.destroy()
        } catch (_: Exception) {
        }
        try {
            blackDomeEntity.destroy()
        } catch (_: Exception) {
        }
        try {
            domeRootEntity.destroy()
        } catch (_: Exception) {
        }
        try {
            rootEntity.destroy()
        } catch (_: Exception) {
        }
        try {
            sceneOriginEntity.destroy()
        } catch (_: Exception) {
        }
    }
}

@Composable
private fun PanoramicCinemaStageView(
    phase: StreamPhase,
    settings: StreamSettings,
    panoramicActive: Boolean,
    wantPicoControllers: Boolean
) {
    val context = LocalContext.current
    val navigator = LocalSpatialNavigator.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val density = LocalDensity.current
    val lengthConverter = LocalPhysicalLengthConverter.current
    val picoDpadMode by Ps5StreamCoordinator.picoDpadMode.collectAsStateWithLifecycle()

    val isDemoMode = phase is StreamPhase.DemoPreview
    val isLiveStreaming = phase is StreamPhase.Streaming

    // Keep videoEntity strictly dedicated to VideoComponent; bind drag/scale to a dedicated sibling Entity
    val dragTargetEntity = remember { Entity() }

    // Never auto-boot panoramic mode into pitch-black opaque dome (2); start in passthrough/dim and let user toggle to pure black
    var theaterEnv by remember { mutableIntStateOf(settings.panoramicTheaterEnv.coerceIn(0, 1)) }
    var streamStalled by remember { mutableStateOf(false) }

    // Monitor live native decoded-frame freshness so waking from standby/network drop never shows a silent black screen
    LaunchedEffect(isLiveStreaming) {
        if (!isLiveStreaming) {
            streamStalled = false
            return@LaunchedEffect
        }
        while (true) {
            val ageMs = Ps5StreamCoordinator.getLastVideoFrameAgeMs()
            streamStalled = ageMs > 4_000L
            delay(1_200L)
        }
    }

    // Floating control bar starts briefly visible on first entry so user immediately sees controls,
    // then auto-collapses into a subtle bottom pill after 5s of idle.
    var controlsExpanded by remember { mutableStateOf(true) }
    var tuningDrawerOpen by remember { mutableStateOf(false) }
    var interactionTick by remember { mutableIntStateOf(0) }
    var windowMinimized by remember { mutableStateOf(false) }

    // Head-aligned placement anchor + spherical drag angles (yaw around head, pitch for vertical/lie-down)
    var anchorPos by remember { mutableStateOf(Vector3(0f, 1.25f, 0f)) }
    var anchorYawDeg by remember { mutableFloatStateOf(0f) }
    var anchorPitchDeg by remember { mutableFloatStateOf(0f) }
    var liveWidthMeters by remember { mutableFloatStateOf(settings.panoramicWidthMeters) }
    var liveDistanceMeters by remember { mutableFloatStateOf(settings.panoramicDistanceMeters) }
    var gesturePersistTick by remember { mutableIntStateOf(0) }

    // Keep live geometry synced when user drags the UI sliders in the bottom drawer
    LaunchedEffect(settings.panoramicWidthMeters) {
        if (kotlin.math.abs(liveWidthMeters - settings.panoramicWidthMeters) > 0.01f) {
            liveWidthMeters = settings.panoramicWidthMeters
        }
    }
    LaunchedEffect(settings.panoramicDistanceMeters) {
        if (kotlin.math.abs(liveDistanceMeters - settings.panoramicDistanceMeters) > 0.01f) {
            liveDistanceMeters = settings.panoramicDistanceMeters
        }
    }

    // Debounced persist after pinch-drag depth / pinch-scale gesture finishes (zero disk writes at 90Hz)
    LaunchedEffect(gesturePersistTick) {
        if (gesturePersistTick <= 0) return@LaunchedEffect
        delay(350L)
        val latest = Ps5StreamCoordinator.settings.value
        val w = liveWidthMeters.coerceIn(CurvedCinemaMesh.MIN_WIDTH_METERS, CurvedCinemaMesh.MAX_WIDTH_METERS)
        val d = liveDistanceMeters.coerceIn(CurvedCinemaMesh.MIN_DISTANCE_METERS, CurvedCinemaMesh.MAX_DISTANCE_METERS)
        if (kotlin.math.abs(latest.panoramicWidthMeters - w) > 0.02f ||
            kotlin.math.abs(latest.panoramicDistanceMeters - d) > 0.02f
        ) {
            Ps5StreamCoordinator.updateSettings(
                latest.copy(panoramicWidthMeters = w, panoramicDistanceMeters = d)
            )
        }
    }

    val latestHmdPoseRef = remember { AtomicReference<HMDPose?>(null) }
    var initialAlignCount by remember { mutableIntStateOf(0) }
    var recenterTick by remember { mutableIntStateOf(0) }

    val hmdProvider = remember { HMDTrackingProvider() }
    var sceneRef by remember { mutableStateOf<PanoramicSceneResources?>(null) }
    var panelEntityRef by remember { mutableStateOf<Entity?>(null) }

    val restorePlanarWindow: () -> Unit = remember(navigator, lifecycleOwner) {
        {
            if (windowMinimized && lifecycleOwner.lifecycle.currentState != Lifecycle.State.DESTROYED) {
                if (runCatching { navigator.restoreWindowContainer(MAIN_WINDOW_CONTAINER_ID) }.getOrDefault(false)) {
                    windowMinimized = false
                }
            }
        }
    }

    val exitToPlanarWindow: () -> Unit = remember(restorePlanarWindow) {
        {
            Log.i(TAG, "Switching Panoramic Curved IMAX -> Shared Space Planar Window")
            // 1. Restore planar 2D window first so its surface is visible immediately
            restorePlanarWindow()
            // 2. Synchronously hand Chiaki MediaCodec output back to planar Surface BEFORE tearing down SurfaceRenderTexture
            Ps5StreamCoordinator.setPanoramicMode(false)
        }
    }

    val exitStreamCompletely: () -> Unit = remember(restorePlanarWindow) {
        {
            Log.i(TAG, "Stopping PS5 stream from Panoramic Stage")
            restorePlanarWindow()
            Ps5StreamCoordinator.stopStream()
        }
    }

    // Pause PICO controller game forwarding while adjusting the floating panoramic sliders
    LaunchedEffect(wantPicoControllers, tuningDrawerOpen) {
        if (wantPicoControllers) {
            Ps5StreamCoordinator.setPicoControllerForwarding(!tuningDrawerOpen)
        }
    }

    // Auto-collapse control bar to subtle pill after 5s idle when slider drawer is closed and stream is healthy
    LaunchedEffect(controlsExpanded, tuningDrawerOpen, interactionTick, isDemoMode, streamStalled) {
        if (streamStalled) {
            controlsExpanded = true
        } else if (controlsExpanded && !tuningDrawerOpen && !isDemoMode) {
            delay(5_000L)
            controlsExpanded = false
        }
    }

    // Start HMD tracking for initial user-facing spawn & one-tap recenter
    DisposableEffect(hmdProvider) {
        runCatching { hmdProvider.start() }
        onDispose {
            runCatching { hmdProvider.stop() }
        }
    }

    // Stream real HMD poses into AtomicReference (zero 90Hz Compose recomposition!)
    LaunchedEffect(hmdProvider) {
        hmdProvider.dataFlow.collect { trackingData ->
            val pose = trackingData.hmdPose
            if (isValidHmdPose(pose)) {
                latestHmdPoseRef.set(pose)
            }
        }
    }

    // Apply initial eye-level alignment once SpatialView sceneOriginEntity is mounted & HMD emits valid pose
    LaunchedEffect(sceneRef) {
        val res = sceneRef ?: return@LaunchedEffect
        if (initialAlignCount > 0) return@LaunchedEffect
        for (attempt in 0 until 40) {
            val pose = latestHmdPoseRef.get()
                ?: runCatching { hmdProvider.latestData?.hmdPose }.getOrNull()?.takeIf { isValidHmdPose(it) }
            if (pose != null) {
                val localPos = res.sceneOriginEntity.convertPositionFrom(pose.position, null)
                val localRot = res.sceneOriginEntity.convertRotationFrom(pose.rotation, null)
                anchorPos = localPos
                anchorYawDeg = extractHorizontalYawDeg(localRot)
                initialAlignCount = 1
                Log.i(
                    TAG,
                    "Initial HMD align (attempt=$attempt): rawY=${pose.position.y} local=(${localPos.x}, ${localPos.y}, ${localPos.z}) yaw=$anchorYawDeg"
                )
                break
            }
            delay(50L)
        }
    }

    // Secondary settle pass after warm-resume / recenter reference-frame transition (~450ms)
    LaunchedEffect(initialAlignCount) {
        if (initialAlignCount == 1) {
            delay(450L)
            val res = sceneRef ?: return@LaunchedEffect
            val settled = latestHmdPoseRef.get() ?: return@LaunchedEffect
            val localPos = res.sceneOriginEntity.convertPositionFrom(settled.position, null)
            val localRot = res.sceneOriginEntity.convertRotationFrom(settled.rotation, null)
            if (kotlin.math.abs(localPos.y - anchorPos.y) > 0.04f) {
                anchorPos = localPos
                anchorYawDeg = extractHorizontalYawDeg(localRot)
                Log.i(
                    TAG,
                    "Settled HMD align: local=(${localPos.x}, ${localPos.y}, ${localPos.z}) yaw=$anchorYawDeg"
                )
            }
            initialAlignCount = 2
        }
    }

    // Explicit one-tap recenter to current gaze (also clears drag vertical tilt)
    LaunchedEffect(recenterTick) {
        if (recenterTick <= 0) return@LaunchedEffect
        val res = sceneRef ?: return@LaunchedEffect
        val pose = latestHmdPoseRef.get()
            ?: runCatching { hmdProvider.latestData?.hmdPose }.getOrNull()?.takeIf { isValidHmdPose(it) }
            ?: return@LaunchedEffect
        val localPos = res.sceneOriginEntity.convertPositionFrom(pose.position, null)
        val localRot = res.sceneOriginEntity.convertRotationFrom(pose.rotation, null)
        anchorPos = localPos
        anchorYawDeg = extractHorizontalYawDeg(localRot)
        anchorPitchDeg = 0f
        Log.i(TAG, "Recentered panoramic cinema: local=(${localPos.x}, ${localPos.y}, ${localPos.z}) yaw=$anchorYawDeg")
    }

    // Restore planar window if OS dismisses the Stage externally or lifecycle stops
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) {
                Ps5StreamCoordinator.setPanoramicMode(false)
                restorePlanarWindow()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            Ps5StreamCoordinator.registerSurface(VideoSurfaceOwner.PANORAMIC, null)
            restorePlanarWindow()
            sceneRef?.release()
            sceneRef = null
        }
    }

    val panelSizePx = remember(density) {
        with(density) { IntSize(980.dp.roundToPx(), 320.dp.roundToPx()) }
    }

    val (videoWidthPx, videoHeightPx) = remember(settings.resolution) {
        when (settings.resolution) {
            VideoResolutionPreset.RES_1080P -> 1920 to 1080
            VideoResolutionPreset.RES_720P -> 1280 to 720
            VideoResolutionPreset.RES_540P -> 960 to 540
            VideoResolutionPreset.RES_360P -> 640 to 360
        }
    }

    SpatialView(
        modifier = Modifier
            .fillMaxSize()
            .pointerInput(dragTargetEntity) {
                detectSpatialDragGesture(
                    context = context,
                    targetedToEntity = TargetEntity.hit(dragTargetEntity)
                ) { dragValue ->
                    val dxMeters = with(density) {
                        lengthConverter.dpToLength(dragValue.dragAmount.x.toDp(), LengthUnit.Meters)
                    }.coerceIn(-0.35f, 0.35f)
                    // Invert Y: Compose Y is downward, 3D world Y is upward
                    val dyMeters = -with(density) {
                        lengthConverter.dpToLength(dragValue.dragAmount.y.toDp(), LengthUnit.Meters)
                    }.coerceIn(-0.35f, 0.35f)
                    val dzMeters = with(density) {
                        lengthConverter.dpToLength(dragValue.dragAmount.z.toDp(), LengthUnit.Meters)
                    }.coerceIn(-0.35f, 0.35f)

                    // Project world-space drag delta onto the screen's current horizontal facing basis
                    // so dragging left/right and pull/push feels 1:1 from ANY 360° direction in the room.
                    val yawRad = anchorYawDeg * PI / 180.0
                    val cosY = kotlin.math.cos(yawRad).toFloat()
                    val sinY = kotlin.math.sin(yawRad).toFloat()
                    val localDx = dxMeters * cosY - dzMeters * sinY
                    val localDz = dxMeters * sinY + dzMeters * cosY

                    val dist = liveDistanceMeters.coerceIn(
                        CurvedCinemaMesh.MIN_DISTANCE_METERS,
                        CurvedCinemaMesh.MAX_DISTANCE_METERS
                    )
                    // Smooth spherical orbit around viewer so the curved screen always wraps toward eyes:
                    // drag right -> yaw decreases; drag up -> pitch increases (even overhead for lying down!)
                    val degPerMeter = (180.0 / (PI * dist)).toFloat() * 1.15f
                    anchorYawDeg -= localDx * degPerMeter
                    anchorPitchDeg = (anchorPitchDeg + dyMeters * degPerMeter).coerceIn(-35f, 65f)
                    if (kotlin.math.abs(localDz) > 0.002f) {
                        liveDistanceMeters = (liveDistanceMeters - localDz).coerceIn(
                            CurvedCinemaMesh.MIN_DISTANCE_METERS,
                            CurvedCinemaMesh.MAX_DISTANCE_METERS
                        )
                        gesturePersistTick++
                    }
                }
            }
            .pointerInput(dragTargetEntity) {
                detectSpatialScaleGesture(
                    context = context,
                    targetedToEntity = TargetEntity.hit(dragTargetEntity)
                ) { scaleValue ->
                    val factor = scaleValue.scaleValue.coerceIn(0.88f, 1.12f)
                    liveWidthMeters = (liveWidthMeters * factor).coerceIn(
                        CurvedCinemaMesh.MIN_WIDTH_METERS,
                        CurvedCinemaMesh.MAX_WIDTH_METERS
                    )
                    gesturePersistTick++
                }
            },
        attachments = {
            AttachmentPanel(PANORAMIC_CONTROL_PANEL_ID, size = panelSizePx) {
                PicoTheme {
                    PanoramicFloatingConsole(
                        settings = settings,
                        theaterEnv = theaterEnv,
                        streamStalled = streamStalled,
                        isLiveStreaming = isLiveStreaming,
                        isDemoMode = isDemoMode,
                        wantPicoControllers = wantPicoControllers,
                        picoDpadMode = picoDpadMode,
                        expanded = controlsExpanded,
                        tuningOpen = tuningDrawerOpen,
                        onCycleEnv = {
                            interactionTick++
                            val next = (theaterEnv + 1) % 3
                            theaterEnv = next
                            // Only persist passthrough(0) or soft dim(1) so next entry never starts pitch-black
                            Ps5StreamCoordinator.updateSettings(
                                settings.copy(panoramicTheaterEnv = next.coerceAtMost(1))
                            )
                        },
                        onReconnect = {
                            interactionTick++
                            streamStalled = false
                            Ps5StreamCoordinator.reconnectActiveStream()
                        },
                        onExpand = {
                            interactionTick++
                            controlsExpanded = true
                        },
                        onCollapse = {
                            tuningDrawerOpen = false
                            controlsExpanded = false
                        },
                        onToggleTuning = { open ->
                            interactionTick++
                            tuningDrawerOpen = open
                        },
                        onInteraction = { interactionTick++ },
                        onRecenter = {
                            interactionTick++
                            recenterTick++
                        },
                        onReturnPlanar = exitToPlanarWindow,
                        onExitStream = exitStreamCompletely
                    )
                }
            }
        },
        update = { _, _ ->
            val res = sceneRef ?: return@SpatialView
            res.curvedMesh.updateGeometry(liveWidthMeters, settings.panoramicCurvatureDeg)

            res.domeRootEntity.components[TransformComponent::class.java]?.setPosition(anchorPos)
            res.rootEntity.components[TransformComponent::class.java]?.apply {
                setPosition(anchorPos)
                setEulerAngles(EulerAngles(pitch = anchorPitchDeg, yaw = anchorYawDeg))
            }
            res.videoEntity.enabled = panoramicActive
            res.videoEntity.components[TransformComponent::class.java]?.apply {
                setPosition(Vector3(0f, 0.04f, -liveDistanceMeters))
            }
            res.dragTargetEntity.enabled = panoramicActive
            res.dragTargetEntity.components[TransformComponent::class.java]?.apply {
                setPosition(Vector3(0f, 0.04f, -liveDistanceMeters))
            }
            res.dimDomeEntity.enabled = panoramicActive && theaterEnv == 1
            res.blackDomeEntity.enabled = panoramicActive && theaterEnv == 2

            panelEntityRef?.let { panel ->
                panel.enabled = panoramicActive
                panel.components[TransformComponent::class.java]?.apply {
                    // Position below the curved screen rim and tilt UPWARD (-18° around +X) to face viewer's eyes
                    val screenHalfH = liveWidthMeters * (9f / 16f) * 0.5f
                    val panelDist = (liveDistanceMeters * 0.52f).coerceIn(1.40f, 1.85f)
                    val panelY = (-screenHalfH * (panelDist / liveDistanceMeters) - 0.14f)
                        .coerceIn(-0.78f, -0.48f)
                    setPosition(Vector3(0f, panelY, -panelDist))
                    setEulerAngles(EulerAngles(pitch = -18f))
                    setScaleVector(Vector3(1.42f))
                }
            }
        },
        initial = { content, attachments ->
            val sceneOriginEntity = Entity()
            val domeRootEntity = Entity().apply {
                components[TransformComponent::class.java]?.setPosition(anchorPos)
            }
            val rootEntity = Entity()
            rootEntity.components[TransformComponent::class.java]?.apply {
                setPosition(anchorPos)
                setEulerAngles(EulerAngles(pitch = anchorPitchDeg, yaw = anchorYawDeg))
            }
            sceneOriginEntity.addChild(domeRootEntity)
            sceneOriginEntity.addChild(rootEntity)

            val curvedMesh = CurvedCinemaMesh(
                initialWidthMeters = liveWidthMeters,
                initialSweepDegrees = settings.panoramicCurvatureDeg
            )
            val videoMaterial = VideoMaterial(
                BlendingMode.OPAQUE,
                VideoDimensionMode.MONO,
                MaterialCullingMode.BACK
            )
            val srt = SurfaceRenderTexture(videoWidthPx, videoHeightPx, 3)
            srt.toGlobal()
            var acquiredSurface: android.view.Surface? = null
            if (srt.valid) {
                videoMaterial.bindSurfaceRenderTexture(srt)
                acquiredSurface = srt.acquireSurface()
            } else {
                Log.e(TAG, "SurfaceRenderTexture is invalid after toGlobal()")
            }

            // Pure VideoComponent Entity (zero physics/collider components attached to videoEntity itself)
            val videoEntity = Entity().apply {
                components[VideoComponent::class.java] = VideoComponent(curvedMesh.meshResource, videoMaterial)
                components[TransformComponent::class.java]?.setPosition(
                    Vector3(0f, 0.04f, -liveDistanceMeters)
                )
            }

            // Dedicated sibling Entity for pinch-drag & two-hand pinch-scale gestures
            val initialH = liveWidthMeters * (9f / 16f)
            dragTargetEntity.apply {
                components[CollisionComponent::class.java] = CollisionComponent(
                    collisionShape = listOf(
                        ShapeResource.createBox(Vector3(liveWidthMeters, initialH, 0.95f))
                    ),
                    physicsMaterial = PhysicsMaterialResource()
                )
                components[InteractableComponent::class.java] = InteractableComponent()
                components[TransformComponent::class.java]?.setPosition(
                    Vector3(0f, 0.04f, -liveDistanceMeters)
                )
            }

            // Optional instant surround dimming / dark theater domes (zero Stage reload on toggle!)
            val domeMesh = MeshResource.createSphere(12f)
            val dimMaterial = UnlitMaterial.create(BlendingMode.TRANSPARENT).apply {
                setBaseColor(Color4(0.012f, 0.016f, 0.028f, 1f))
                setOpacity(0.76f)
                setCullingMode(MaterialCullingMode.FRONT)
                setDepthWrite(false)
            }
            val blackMaterial = UnlitMaterial.create(BlendingMode.OPAQUE).apply {
                setBaseColor(Color4(0.008f, 0.010f, 0.018f, 1f))
                setCullingMode(MaterialCullingMode.FRONT)
            }
            val dimDomeEntity = Entity().apply {
                components[ModelComponent::class.java] = ModelComponent(domeMesh, dimMaterial)
                enabled = theaterEnv == 1
            }
            val blackDomeEntity = Entity().apply {
                components[ModelComponent::class.java] = ModelComponent(domeMesh, blackMaterial)
                enabled = theaterEnv == 2
            }

            domeRootEntity.addChild(dimDomeEntity)
            domeRootEntity.addChild(blackDomeEntity)
            rootEntity.addChild(videoEntity)
            rootEntity.addChild(dragTargetEntity)

            val controlPanelEntity = attachments.entity(PANORAMIC_CONTROL_PANEL_ID)
            if (controlPanelEntity != null) {
                controlPanelEntity.components[TransformComponent::class.java]?.apply {
                    setPosition(Vector3(0f, -0.66f, -1.65f))
                    setEulerAngles(EulerAngles(pitch = -18f))
                    setScaleVector(Vector3(1.42f))
                }
                rootEntity.addChild(controlPanelEntity)
                panelEntityRef = controlPanelEntity
            }

            content.addEntity(sceneOriginEntity)

            sceneRef = PanoramicSceneResources(
                sceneOriginEntity = sceneOriginEntity,
                domeRootEntity = domeRootEntity,
                rootEntity = rootEntity,
                videoEntity = videoEntity,
                dragTargetEntity = dragTargetEntity,
                curvedMesh = curvedMesh,
                videoMaterial = videoMaterial,
                surfaceRenderTexture = srt,
                dimDomeEntity = dimDomeEntity,
                blackDomeEntity = blackDomeEntity,
                domeMesh = domeMesh
            )

            // Hot-swap Chiaki MediaCodec directly onto the 3D curved screen surface (zero stream drop!)
            if (acquiredSurface != null && acquiredSurface.isValid) {
                if (isDemoMode) {
                    CurvedCinemaMesh.drawDemoPreviewCard(acquiredSurface)
                } else {
                    Ps5StreamCoordinator.registerSurface(VideoSurfaceOwner.PANORAMIC, acquiredSurface)
                }
            }

            // Hide the flat 2D window ONLY AFTER the 3D giant screen is mounted and bound
            if (!windowMinimized) {
                windowMinimized = runCatching {
                    navigator.minimizeWindowContainer(MAIN_WINDOW_CONTAINER_ID)
                }.getOrDefault(false)
                Log.i(TAG, "Minimized planar window ($MAIN_WINDOW_CONTAINER_ID): $windowMinimized")
            }
        }
    )
}

@Composable
private fun PanoramicFloatingConsole(
    settings: StreamSettings,
    theaterEnv: Int,
    streamStalled: Boolean,
    isLiveStreaming: Boolean,
    isDemoMode: Boolean,
    wantPicoControllers: Boolean,
    picoDpadMode: Boolean,
    expanded: Boolean,
    tuningOpen: Boolean,
    onCycleEnv: () -> Unit,
    onReconnect: () -> Unit,
    onExpand: () -> Unit,
    onCollapse: () -> Unit,
    onToggleTuning: (Boolean) -> Unit,
    onInteraction: () -> Unit,
    onRecenter: () -> Unit,
    onReturnPlanar: () -> Unit,
    onExitStream: () -> Unit
) {
    val envLabel = when (theaterEnv) {
        1 -> "暗场"
        2 -> "纯黑"
        else -> "透视"
    }

    Box(
        modifier = Modifier.fillMaxSize(),
        contentAlignment = Alignment.BottomCenter
    ) {
        if (!expanded) {
            // Minimalist bottom pill — stays unobtrusive under the giant curved screen until tapped
            Box(
                modifier = Modifier
                    .padding(bottom = 14.dp)
                    .clip(RoundedCornerShape(999.dp))
                    .background(cinemaOverlayScrim.copy(alpha = 0.72f))
                    .spatialHoverEffect()
                    .clickable(onClick = onExpand)
                    .padding(horizontal = 26.dp, vertical = 10.dp),
                contentAlignment = Alignment.Center
            ) {
                Box(
                    modifier = Modifier
                        .width(104.dp)
                        .height(5.dp)
                        .clip(RoundedCornerShape(999.dp))
                        .background(PicoTheme.colorScheme.labelPrimaryLight.copy(alpha = 0.65f))
                )
            }
        } else {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 10.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                if (streamStalled && isLiveStreaming) {
                    Row(
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .background(cinemaOverlayScrim)
                            .padding(horizontal = 18.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Text(
                            text = "串流画面已暂停（休眠或网络中断）",
                            style = PicoTheme.typography.bodySmall,
                            color = cinemaStatusStandby
                        )
                        Button(
                            onClick = onReconnect,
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

                if (tuningOpen) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(24.dp))
                            .background(cinemaOverlayScrim)
                            .padding(horizontal = 22.dp, vertical = 14.dp),
                        horizontalArrangement = Arrangement.spacedBy(20.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(modifier = Modifier.weight(1f)) {
                            PanoramicSliderItem(
                                title = "巨幕尺寸",
                                valueLabel = String.format(Locale.US, "%.1fm", settings.panoramicWidthMeters),
                                value = settings.panoramicWidthMeters.coerceIn(
                                    CurvedCinemaMesh.MIN_WIDTH_METERS,
                                    CurvedCinemaMesh.MAX_WIDTH_METERS
                                ),
                                valueRange = CurvedCinemaMesh.MIN_WIDTH_METERS..CurvedCinemaMesh.MAX_WIDTH_METERS,
                                onValueChange = { w ->
                                    onInteraction()
                                    Ps5StreamCoordinator.updateSettings(settings.copy(panoramicWidthMeters = w))
                                }
                            )
                        }
                        Box(modifier = Modifier.weight(1f)) {
                            PanoramicSliderItem(
                                title = "环绕弧度",
                                valueLabel = "${settings.panoramicCurvatureDeg.roundToInt()}°",
                                value = settings.panoramicCurvatureDeg.coerceIn(
                                    CurvedCinemaMesh.MIN_SWEEP_DEGREES,
                                    CurvedCinemaMesh.MAX_SWEEP_DEGREES
                                ),
                                valueRange = CurvedCinemaMesh.MIN_SWEEP_DEGREES..CurvedCinemaMesh.MAX_SWEEP_DEGREES,
                                onValueChange = { deg ->
                                    onInteraction()
                                    Ps5StreamCoordinator.updateSettings(settings.copy(panoramicCurvatureDeg = deg))
                                }
                            )
                        }
                        Box(modifier = Modifier.weight(1f)) {
                            PanoramicSliderItem(
                                title = "观看距离",
                                valueLabel = String.format(Locale.US, "%.1fm", settings.panoramicDistanceMeters),
                                value = settings.panoramicDistanceMeters.coerceIn(
                                    CurvedCinemaMesh.MIN_DISTANCE_METERS,
                                    CurvedCinemaMesh.MAX_DISTANCE_METERS
                                ),
                                valueRange = CurvedCinemaMesh.MIN_DISTANCE_METERS..CurvedCinemaMesh.MAX_DISTANCE_METERS,
                                onValueChange = { d ->
                                    onInteraction()
                                    Ps5StreamCoordinator.updateSettings(settings.copy(panoramicDistanceMeters = d))
                                }
                            )
                        }
                    }
                }

                // Main floating panoramic theater bar
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(cinemaOverlayScrim)
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (isLiveStreaming) {
                        Button(
                            onClick = {
                                onInteraction()
                                Ps5StreamCoordinator.pulseVirtualButton(ControllerState.BUTTON_PS)
                            },
                            size = ButtonDefaults.Small,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = PicoTheme.colorScheme.fillTertiary,
                                contentColor = PicoTheme.colorScheme.labelPrimaryLight
                            )
                        ) {
                            Text("PS")
                        }
                        Button(
                            onClick = {
                                onInteraction()
                                Ps5StreamCoordinator.pulseVirtualButton(ControllerState.BUTTON_TOUCHPAD)
                            },
                            size = ButtonDefaults.Small,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = PicoTheme.colorScheme.fillTertiary,
                                contentColor = PicoTheme.colorScheme.labelPrimaryLight
                            )
                        ) {
                            Text("触控板")
                        }
                        Button(
                            onClick = {
                                onInteraction()
                                Ps5StreamCoordinator.pulseVirtualButton(ControllerState.BUTTON_OPTIONS)
                            },
                            size = ButtonDefaults.Small,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = PicoTheme.colorScheme.fillTertiary,
                                contentColor = PicoTheme.colorScheme.labelPrimaryLight
                            )
                        ) {
                            Text("Options")
                        }
                        if (wantPicoControllers) {
                            ToggleButton(
                                checked = picoDpadMode,
                                onCheckedChange = {
                                    onInteraction()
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

                    Button(
                        onClick = onCycleEnv,
                        size = ButtonDefaults.Small,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = PicoTheme.colorScheme.fillTertiary,
                            contentColor = PicoTheme.colorScheme.labelPrimaryLight
                        )
                    ) {
                        Text(envLabel)
                    }

                    ToggleButton(
                        checked = tuningOpen,
                        onCheckedChange = onToggleTuning,
                        size = ButtonDefaults.Small,
                        leadingIcon = { Icon(SpatialIcons.Sliders, contentDescription = null, modifier = Modifier.size(16.dp)) }
                    ) {
                        Text("调节")
                    }

                    Button(
                        onClick = onRecenter,
                        size = ButtonDefaults.Small,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = PicoTheme.colorScheme.fillTertiary,
                            contentColor = PicoTheme.colorScheme.labelPrimaryLight
                        ),
                        leadingIcon = { Icon(SpatialIcons.Refresh, contentDescription = null, modifier = Modifier.size(15.dp)) }
                    ) {
                        Text("回正")
                    }

                    Button(
                        onClick = onReturnPlanar,
                        size = ButtonDefaults.Small,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = cinemaAccentBlue,
                            contentColor = PicoTheme.colorScheme.labelPrimaryLight
                        ),
                        leadingIcon = { Icon(SpatialIcons.Console, contentDescription = null, modifier = Modifier.size(15.dp)) }
                    ) {
                        Text("平面窗口")
                    }

                    if (!isDemoMode) {
                        Button(
                            onClick = onCollapse,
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
                        onClick = onExitStream,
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
        }
    }
}

@Composable
private fun PanoramicSliderItem(
    title: String,
    valueLabel: String,
    value: Float,
    valueRange: ClosedFloatingPointRange<Float>,
    onValueChange: (Float) -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = title,
                style = PicoTheme.typography.bodySmall,
                fontWeight = FontWeight.Medium,
                color = PicoTheme.colorScheme.labelPrimaryLight
            )
            Text(
                text = valueLabel,
                style = PicoTheme.typography.labelMedium,
                color = PicoTheme.colorScheme.labelPrimaryLight.copy(alpha = 0.76f)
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

private fun isValidHmdPose(pose: HMDPose): Boolean {
    val p = pose.position
    // Uninitialized default HMD pose is exact (0, 0, 0); valid seated/standing eye height is always > 0.15m
    return p.y > 0.15f && p.y.isFinite() && p.x.isFinite() && p.z.isFinite()
}

private fun extractHorizontalYawDeg(q: Quat): Float {
    // OpenXR forward = (0, 0, -1) rotated by unit quaternion q
    val fx = -2f * (q.x * q.z + q.w * q.y)
    val fz = 2f * (q.x * q.x + q.y * q.y) - 1f
    val yawRad = atan2(-fx.toDouble(), -fz.toDouble())
    return (yawRad * 180.0 / PI).toFloat()
}
