package com.pico.ps5stream.input

import android.os.SystemClock
import android.util.Log
import com.metallic.chiaki.lib.ControllerState
import com.pico.spatial.tracking.DataProvider
import com.pico.spatial.tracking.controller.ControllerActionData
import com.pico.spatial.tracking.controller.ControllerTrackingProvider
import com.pico.spatial.ui.platform.HandController
import com.pico.spatial.ui.platform.HandControllerHapticType
import com.pico.spatial.ui.platform.SpatialHandControllerHaptic
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.abs

enum class PicoControllerLinkState {
    IDLE,
    WAITING_FULL_SPACE,
    ACTIVE,
    UNAVAILABLE
}

/**
 * Maps PICO OS 6 Left + Right 6DoF VR Controllers into a complete PlayStation DualSense gamepad
 * at native controller rate (~90Hz) via Spatial SDK's [ControllerTrackingProvider], including
 * independent Left/Right controller haptic rumble feedback.
 *
 * Ergonomic DualSense mapping:
 *  - Left / Right Thumbstick       -> Left / Right Stick (or D-Pad on Left Stick when D-Pad mode is ON)
 *  - Left / Right Trigger (analog) -> L2 / R2 (0..255 full analog)
 *  - Left / Right Grip             -> L1 / R1
 *  - Right A / B                   -> Cross (✕) / Circle (○)
 *  - Left X / Y                    -> Square (□) / Triangle (△)
 *  - Left / Right Thumbstick Click -> L3 / R3
 *  - X + Y chord                   -> Short: Touchpad Click | Long (≥0.55s): PS Button
 *  - A + B chord                   -> Short: Options        | Long (≥0.55s): Create / Share
 *  - L3 + R3 simultaneous click    -> Toggle Left Stick <-> D-Pad (↑↓←→) mode with haptic cue
 */
class PicoControllerBridge(
    private val onMappedState: (ControllerState) -> Unit
) {
    private val provider = ControllerTrackingProvider()

    @Volatile
    private var started = false

    @Volatile
    private var forwardingEnabled = false

    @Volatile
    var swapCrossCircle: Boolean = false

    @Volatile
    var invertStickY: Boolean = false

    @Volatile
    private var hapticTarget: SpatialHandControllerHaptic? = null

    private val _linkState = MutableStateFlow(PicoControllerLinkState.IDLE)
    val linkState: StateFlow<PicoControllerLinkState> = _linkState.asStateFlow()

    private val _dpadMode = MutableStateFlow(false)
    val dpadMode: StateFlow<Boolean> = _dpadMode.asStateFlow()

    // Chord & delta state (only touched inside synchronized(stateLock))
    private val stateLock = Any()
    private var prevL3R3Chord = false
    private var xyChordStartMs = 0L
    private var xyLongFired = false
    private var abChordStartMs = 0L
    private var abLongFired = false
    private var lastEmittedButtons: UInt = 0U
    private var lastEmittedL2: UByte = 0U
    private var lastEmittedR2: UByte = 0U
    private var lastEmittedLx: Short = 0
    private var lastEmittedLy: Short = 0
    private var lastEmittedRx: Short = 0
    private var lastEmittedRy: Short = 0
    private var lastTouchActive = false
    private var hasReceivedAnyCallback = false

    private val actionListener = ControllerTrackingProvider.ControllerActionListener { data ->
        handleControllerAction(data)
    }

    fun attachHaptic(haptic: SpatialHandControllerHaptic?) {
        hapticTarget = haptic
    }

    fun start() {
        if (started) {
            refreshSupportState()
            return
        }
        started = true
        hasReceivedAnyCallback = false
        try {
            provider.addControllerActionListener(actionListener)
            provider.start()
            refreshSupportState()
            Log.i(TAG, "Started PICO ControllerTrackingProvider, supportState=${provider.supportState}")
        } catch (e: Exception) {
            Log.w(TAG, "Failed to start ControllerTrackingProvider", e)
            _linkState.value = PicoControllerLinkState.UNAVAILABLE
        }
    }

    fun stop() {
        if (!started) return
        started = false
        forwardingEnabled = false
        try {
            provider.removeControllerActionListener(actionListener)
            provider.stop()
        } catch (_: Exception) {
        }
        _dpadMode.value = false
        _linkState.value = PicoControllerLinkState.IDLE
        emitIdleIfNeeded()
    }

    fun refreshSupportState() {
        if (!started) {
            _linkState.value = PicoControllerLinkState.IDLE
            return
        }
        val state = try {
            provider.supportState
        } catch (_: Exception) {
            null
        }
        val nextLink = when (state) {
            DataProvider.SupportState.SUPPORTED -> PicoControllerLinkState.ACTIVE
            DataProvider.SupportState.NOT_IN_FULL_SPACE -> PicoControllerLinkState.WAITING_FULL_SPACE
            else -> if (hasReceivedAnyCallback) PicoControllerLinkState.ACTIVE else PicoControllerLinkState.UNAVAILABLE
        }
        if (_linkState.value != nextLink) {
            Log.i(TAG, "refreshSupportState: supportState=$state -> linkState=$nextLink")
        }
        _linkState.value = nextLink
    }

    fun setForwardingEnabled(enabled: Boolean) {
        if (forwardingEnabled == enabled) return
        forwardingEnabled = enabled
        Log.i(TAG, "setForwardingEnabled($enabled) started=$started linkState=${_linkState.value}")
        if (!enabled) {
            emitIdleIfNeeded()
        }
    }

    fun toggleDpadMode() {
        val next = !_dpadMode.value
        _dpadMode.value = next
        pulseCueHaptic(strong = next)
    }

    fun setDpadMode(enabled: Boolean) {
        if (_dpadMode.value != enabled) {
            _dpadMode.value = enabled
            pulseCueHaptic(strong = enabled)
        }
    }

    fun applyRumble(leftAmp: Int, rightAmp: Int) {
        if (!started || _linkState.value != PicoControllerLinkState.ACTIVE) return
        val haptic = hapticTarget ?: return
        try {
            if (leftAmp > 8) {
                val type = HandControllerHapticType(leftAmp.coerceIn(1, 255), 95, 140).coerceToValidRange()
                haptic.feedback(type, HandController.Left)
            }
            if (rightAmp > 8) {
                val type = HandControllerHapticType(rightAmp.coerceIn(1, 255), 185, 120).coerceToValidRange()
                haptic.feedback(type, HandController.Right)
            }
        } catch (_: Exception) {
        }
    }

    private fun pulseCueHaptic(strong: Boolean) {
        val haptic = hapticTarget ?: return
        try {
            val type = HandControllerHapticType(if (strong) 180 else 110, if (strong) 220 else 140, 45).coerceToValidRange()
            haptic.feedback(type, HandController.Left)
            haptic.feedback(type, HandController.Right)
        } catch (_: Exception) {
        }
    }

    private fun emitIdleIfNeeded() {
        synchronized(stateLock) {
            prevL3R3Chord = false
            xyChordStartMs = 0L
            xyLongFired = false
            abChordStartMs = 0L
            abLongFired = false
            val wasNonIdle = lastEmittedButtons != 0U || lastEmittedL2 != 0U.toUByte() ||
                lastEmittedR2 != 0U.toUByte() || lastEmittedLx != 0.toShort() ||
                lastEmittedLy != 0.toShort() || lastEmittedRx != 0.toShort() ||
                lastEmittedRy != 0.toShort() || lastTouchActive
            if (wasNonIdle) {
                lastEmittedButtons = 0U
                lastEmittedL2 = 0U
                lastEmittedR2 = 0U
                lastEmittedLx = 0
                lastEmittedLy = 0
                lastEmittedRx = 0
                lastEmittedRy = 0
                lastTouchActive = false
                onMappedState(ControllerState())
            }
        }
    }

    private fun handleControllerAction(data: ControllerActionData) {
        if (!hasReceivedAnyCallback) {
            hasReceivedAnyCallback = true
            Log.i(TAG, "First PICO controller action callback received! forwarding=$forwardingEnabled")
            if (_linkState.value != PicoControllerLinkState.ACTIVE) {
                _linkState.value = PicoControllerLinkState.ACTIVE
            }
        }
        if (!forwardingEnabled) return

        val left = data.left
        val right = data.right
        val nowMs = SystemClock.elapsedRealtime()

        synchronized(stateLock) {
            // 1. L3 + R3 simultaneous click -> toggle Left Stick <-> D-Pad mode
            val l3r3Chord = left.thumbstickPressed && right.thumbstickPressed
            if (l3r3Chord && !prevL3R3Chord) {
                val nextDpad = !_dpadMode.value
                _dpadMode.value = nextDpad
                pulseCueHaptic(strong = nextDpad)
            }
            prevL3R3Chord = l3r3Chord

            var buttons = 0U
            var touchpadActive = false

            // 2. Left X + Y chord -> Short: Touchpad Click, Long (>=550ms): PS Button
            val xyChord = left.xButtonPressed && left.yButtonPressed
            if (xyChord) {
                if (xyChordStartMs == 0L) {
                    xyChordStartMs = nowMs
                    xyLongFired = false
                }
                if (nowMs - xyChordStartMs >= LONG_CHORD_MS) {
                    buttons = buttons or ControllerState.BUTTON_PS
                    if (!xyLongFired) {
                        xyLongFired = true
                        pulseCueHaptic(strong = true)
                    }
                } else {
                    buttons = buttons or ControllerState.BUTTON_TOUCHPAD
                    touchpadActive = true
                }
            } else {
                xyChordStartMs = 0L
                xyLongFired = false
                if (left.xButtonPressed) buttons = buttons or ControllerState.BUTTON_BOX
                if (left.yButtonPressed) buttons = buttons or ControllerState.BUTTON_PYRAMID
            }

            // 3. Right A + B chord -> Short: Options, Long (>=550ms): Create/Share
            val abChord = right.aButtonPressed && right.bButtonPressed
            if (abChord) {
                if (abChordStartMs == 0L) {
                    abChordStartMs = nowMs
                    abLongFired = false
                }
                if (nowMs - abChordStartMs >= LONG_CHORD_MS) {
                    buttons = buttons or ControllerState.BUTTON_SHARE
                    if (!abLongFired) {
                        abLongFired = true
                        pulseCueHaptic(strong = false)
                    }
                } else {
                    buttons = buttons or ControllerState.BUTTON_OPTIONS
                }
            } else {
                abChordStartMs = 0L
                abLongFired = false
                if (right.aButtonPressed) {
                    buttons = buttons or (if (swapCrossCircle) ControllerState.BUTTON_MOON else ControllerState.BUTTON_CROSS)
                }
                if (right.bButtonPressed) {
                    buttons = buttons or (if (swapCrossCircle) ControllerState.BUTTON_CROSS else ControllerState.BUTTON_MOON)
                }
            }

            // 4. Grips -> L1 / R1
            if (left.gripPressed || left.gripValue > GRIP_THRESHOLD) {
                buttons = buttons or ControllerState.BUTTON_L1
            }
            if (right.gripPressed || right.gripValue > GRIP_THRESHOLD) {
                buttons = buttons or ControllerState.BUTTON_R1
            }

            // 5. Stick clicks -> L3 / R3 (suppressed while toggling L3+R3 chord)
            if (!l3r3Chord) {
                if (left.thumbstickPressed) buttons = buttons or ControllerState.BUTTON_L3
                if (right.thumbstickPressed) buttons = buttons or ControllerState.BUTTON_R3
            }

            // 6. Triggers -> full analog L2 / R2 (0..255)
            val lTrig = maxOf(left.triggerValue, if (left.triggerPressed) 1f else 0f).coerceIn(0f, 1f)
            val rTrig = maxOf(right.triggerValue, if (right.triggerPressed) 1f else 0f).coerceIn(0f, 1f)
            val l2 = (if (lTrig < TRIGGER_DEADZONE) 0f else lTrig * 255f).toInt().coerceIn(0, 255).toUByte()
            val r2 = (if (rTrig < TRIGGER_DEADZONE) 0f else rTrig * 255f).toInt().coerceIn(0, 255).toUByte()

            // 7. Thumbsticks -> Left/Right stick (or Left Stick -> D-Pad when D-Pad mode is active)
            val rawLx = applyDeadzone(left.thumbstickValue.x)
            val rawLy = applyDeadzone(left.thumbstickValue.y)
            val rawRx = applyDeadzone(right.thumbstickValue.x)
            val rawRy = applyDeadzone(right.thumbstickValue.y)

            val ySign = if (invertStickY) 1f else -1f
            val lxShort: Short
            val lyShort: Short
            if (_dpadMode.value) {
                if (rawLx < -DPAD_THRESHOLD) buttons = buttons or ControllerState.BUTTON_DPAD_LEFT
                if (rawLx > DPAD_THRESHOLD) buttons = buttons or ControllerState.BUTTON_DPAD_RIGHT
                // OpenXR thumbstick up is +Y (inverted if user flips Y)
                val upAxis = rawLy * (-ySign)
                if (upAxis > DPAD_THRESHOLD) buttons = buttons or ControllerState.BUTTON_DPAD_UP
                if (upAxis < -DPAD_THRESHOLD) buttons = buttons or ControllerState.BUTTON_DPAD_DOWN
                lxShort = 0
                lyShort = 0
            } else {
                lxShort = rawLx.toSignedShort()
                lyShort = (rawLy * ySign).toSignedShort()
            }
            val rxShort = rawRx.toSignedShort()
            val ryShort = (rawRy * ySign).toSignedShort()

            // 8. Delta check so idle hands emit zero redundant packets
            val changed = buttons != lastEmittedButtons ||
                l2 != lastEmittedL2 ||
                r2 != lastEmittedR2 ||
                lxShort != lastEmittedLx ||
                lyShort != lastEmittedLy ||
                rxShort != lastEmittedRx ||
                ryShort != lastEmittedRy ||
                touchpadActive != lastTouchActive

            if (!changed) return

            lastEmittedButtons = buttons
            lastEmittedL2 = l2
            lastEmittedR2 = r2
            lastEmittedLx = lxShort
            lastEmittedLy = lyShort
            lastEmittedRx = rxShort
            lastEmittedRy = ryShort
            lastTouchActive = touchpadActive

            val mapped = ControllerState(
                buttons = buttons,
                l2State = l2,
                r2State = r2,
                leftX = lxShort,
                leftY = lyShort,
                rightX = rxShort,
                rightY = ryShort
            )
            if (touchpadActive) {
                mapped.startTouch(960U, 471U)
            }
            onMappedState(mapped)
        }
    }

    private fun applyDeadzone(v: Float): Float {
        if (abs(v) < STICK_DEADZONE) return 0f
        return v.coerceIn(-1f, 1f)
    }

    private fun Float.toSignedShort(): Short =
        (this.coerceIn(-1f, 1f) * Short.MAX_VALUE.toFloat()).toInt()
            .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            .toShort()

    companion object {
        private const val TAG = "Ps5PicoCtrl"
        private const val STICK_DEADZONE = 0.08f
        private const val TRIGGER_DEADZONE = 0.04f
        private const val GRIP_THRESHOLD = 0.55f
        private const val DPAD_THRESHOLD = 0.45f
        private const val LONG_CHORD_MS = 550L
    }
}
