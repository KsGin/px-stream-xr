package com.pico.ps5stream.input

import android.content.Context
import android.hardware.input.InputManager
import android.os.CombinedVibration
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.os.VibrationEffect
import android.util.Log
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import com.metallic.chiaki.lib.ControllerState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

data class ConnectedGamepadInfo(
    val deviceId: Int,
    val name: String,
    val vendorId: Int,
    val productId: Int,
    val isPlayStation: Boolean
)

class PsControllerInput(
    context: Context,
    private val onStateChanged: (ControllerState) -> Unit
) {
    private val appContext = context.applicationContext
    private val inputManager = appContext.getSystemService(Context.INPUT_SERVICE) as InputManager
    private val mainHandler = Handler(Looper.getMainLooper())

    // Offload Bluetooth HID rumble Binder IPC off the native Takion UDP receive thread
    private val rumbleThread = HandlerThread("Ps5Rumble", Process.THREAD_PRIORITY_BACKGROUND).apply { start() }
    private val rumbleHandler = Handler(rumbleThread.looper)
    private val pendingRumblePacked = AtomicInteger(0)
    private val rumbleScheduled = AtomicBoolean(false)
    private var lastAppliedLeft = -1
    private var lastAppliedRight = -1
    private var lastAppliedRumbleMs = 0L

    private val rumbleRunnable = Runnable {
        rumbleScheduled.set(false)
        val packed = pendingRumblePacked.get()
        val leftAmp = (packed ushr 8) and 0xFF
        val rightAmp = packed and 0xFF
        applyRumbleOnWorker(leftAmp, rightAmp)
    }

    private val keyState = ControllerState()
    private val motionState = ControllerState()
    private val picoState = ControllerState()
    private val virtualState = ControllerState()
    private val stateLock = Any()

    @Volatile
    private var picoHapticBridge: ((Int, Int) -> Unit)? = null
    private var touchpadTouchId: UByte? = null
    private var touchpadClickDownMs: Long = 0L
    private var touchpadRelX: Float = 0.5f
    private var touchpadRelY: Float = 0.5f

    @Volatile
    var swapCrossCircle: Boolean = false

    private val _connectedGamepads = MutableStateFlow<List<ConnectedGamepadInfo>>(emptyList())
    val connectedGamepads: StateFlow<List<ConnectedGamepadInfo>> = _connectedGamepads.asStateFlow()

    private val deviceListener = object : InputManager.InputDeviceListener {
        override fun onInputDeviceAdded(deviceId: Int) = refreshConnectedGamepads()
        override fun onInputDeviceRemoved(deviceId: Int) = refreshConnectedGamepads()
        override fun onInputDeviceChanged(deviceId: Int) = refreshConnectedGamepads()
    }

    init {
        refreshConnectedGamepads()
        inputManager.registerInputDeviceListener(deviceListener, mainHandler)
    }

    fun refreshConnectedGamepads() {
        val devices = InputDevice.getDeviceIds().toList().mapNotNull { id ->
            val dev = InputDevice.getDevice(id) ?: return@mapNotNull null
            if (!isGamepadDevice(dev)) return@mapNotNull null
            val isPs = dev.vendorId == SONY_VENDOR_ID ||
                dev.name.contains("DualSense", ignoreCase = true) ||
                dev.name.contains("DualShock", ignoreCase = true) ||
                dev.name.contains("Wireless Controller", ignoreCase = true)
            ConnectedGamepadInfo(
                deviceId = id,
                name = dev.name ?: "Gamepad #$id",
                vendorId = dev.vendorId,
                productId = dev.productId,
                isPlayStation = isPs
            )
        }
        _connectedGamepads.value = devices
        Log.i(TAG, "Refreshed real external gamepads: count=${devices.size} names=${devices.map { "${it.name}(vid=0x${it.vendorId.toString(16)})" }}")
    }

    fun setPicoHapticBridge(bridge: ((Int, Int) -> Unit)?) {
        picoHapticBridge = bridge
    }

    fun updatePicoControllerState(state: ControllerState) {
        synchronized(stateLock) {
            picoState.buttons = state.buttons
            picoState.l2State = state.l2State
            picoState.r2State = state.r2State
            picoState.leftX = state.leftX
            picoState.leftY = state.leftY
            picoState.rightX = state.rightX
            picoState.rightY = state.rightY
            picoState.touches = state.touches
            emitCombinedStateLocked()
        }
    }

    fun reset() {
        synchronized(stateLock) {
            keyState.buttons = 0U
            keyState.l2State = 0U
            keyState.r2State = 0U
            motionState.buttons = 0U
            motionState.l2State = 0U
            motionState.r2State = 0U
            motionState.leftX = 0
            motionState.leftY = 0
            motionState.rightX = 0
            motionState.rightY = 0
            picoState.buttons = 0U
            picoState.l2State = 0U
            picoState.r2State = 0U
            picoState.leftX = 0
            picoState.leftY = 0
            picoState.rightX = 0
            picoState.rightY = 0
            virtualState.buttons = 0U
            touchpadTouchId?.let { keyState.stopTouch(it) }
            touchpadTouchId = null
            emitCombinedStateLocked()
        }
    }

    fun pulseVirtualButton(buttonMask: UInt, holdMs: Long = 120L) {
        virtualState.buttons = virtualState.buttons or buttonMask
        val tid = if (buttonMask == ControllerState.BUTTON_TOUCHPAD) {
            virtualState.startTouch(960U, 471U)
        } else null
        emitCombinedState()
        mainHandler.postDelayed({
            virtualState.buttons = virtualState.buttons and buttonMask.inv()
            tid?.let { virtualState.stopTouch(it) }
            emitCombinedState()
        }, holdMs)
    }

    fun applyRumble(left: UByte, right: UByte) {
        val leftAmp = left.toInt().coerceIn(0, 255)
        val rightAmp = right.toInt().coerceIn(0, 255)
        pendingRumblePacked.set((leftAmp shl 8) or rightAmp)
        if (rumbleScheduled.compareAndSet(false, true)) {
            rumbleHandler.post(rumbleRunnable)
        }
    }

    private fun applyRumbleOnWorker(leftAmp: Int, rightAmp: Int) {
        val nowMs = SystemClock.elapsedRealtime()
        if (leftAmp == 0 && rightAmp == 0 && lastAppliedLeft == 0 && lastAppliedRight == 0) {
            return
        }
        if (leftAmp == lastAppliedLeft && rightAmp == lastAppliedRight && (nowMs - lastAppliedRumbleMs) < 100L) {
            return
        }

        lastAppliedLeft = leftAmp
        lastAppliedRight = rightAmp
        lastAppliedRumbleMs = nowMs

        // Mirror rumble to PICO 6DoF controllers if active
        if (leftAmp > 0 || rightAmp > 0) {
            picoHapticBridge?.invoke(leftAmp, rightAmp)
        }

        val targetDeviceId = _connectedGamepads.value.firstOrNull { it.isPlayStation }?.deviceId
            ?: _connectedGamepads.value.firstOrNull()?.deviceId
            ?: return
        val device = InputDevice.getDevice(targetDeviceId) ?: return
        val vm = device.vibratorManager
        val ids = vm.vibratorIds
        if (ids.isEmpty()) return

        if (leftAmp == 0 && rightAmp == 0) {
            vm.cancel()
            return
        }

        try {
            val builder = CombinedVibration.startParallel()
            if (ids.size >= 2) {
                if (leftAmp > 0) {
                    builder.addVibrator(ids[0], VibrationEffect.createOneShot(180, leftAmp))
                }
                if (rightAmp > 0) {
                    builder.addVibrator(ids[1], VibrationEffect.createOneShot(180, rightAmp))
                }
            } else {
                val maxAmp = maxOf(leftAmp, rightAmp)
                builder.addVibrator(ids[0], VibrationEffect.createOneShot(180, maxAmp))
            }
            vm.vibrate(builder.combine())
        } catch (_: Exception) {
            // Some BT controllers do not expose full parallel vibrator effects.
        }
    }

    fun onKeyEvent(event: KeyEvent): Boolean {
        if (!isFromGamepad(event.device, event.source)) return false
        if (event.action != KeyEvent.ACTION_DOWN && event.action != KeyEvent.ACTION_UP) return false
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount > 0) return true

        val isDown = event.action == KeyEvent.ACTION_DOWN
        when (event.keyCode) {
            KeyEvent.KEYCODE_BUTTON_L2 -> {
                keyState.l2State = if (isDown) UByte.MAX_VALUE else 0U
                emitCombinedState()
                return true
            }
            KeyEvent.KEYCODE_BUTTON_R2 -> {
                keyState.r2State = if (isDown) UByte.MAX_VALUE else 0U
                emitCombinedState()
                return true
            }
        }

        val mask: UInt = when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT -> ControllerState.BUTTON_DPAD_LEFT
            KeyEvent.KEYCODE_DPAD_RIGHT -> ControllerState.BUTTON_DPAD_RIGHT
            KeyEvent.KEYCODE_DPAD_UP -> ControllerState.BUTTON_DPAD_UP
            KeyEvent.KEYCODE_DPAD_DOWN -> ControllerState.BUTTON_DPAD_DOWN
            KeyEvent.KEYCODE_BUTTON_A -> if (swapCrossCircle) ControllerState.BUTTON_MOON else ControllerState.BUTTON_CROSS
            KeyEvent.KEYCODE_BUTTON_B -> if (swapCrossCircle) ControllerState.BUTTON_CROSS else ControllerState.BUTTON_MOON
            KeyEvent.KEYCODE_BUTTON_X -> if (swapCrossCircle) ControllerState.BUTTON_PYRAMID else ControllerState.BUTTON_BOX
            KeyEvent.KEYCODE_BUTTON_Y -> if (swapCrossCircle) ControllerState.BUTTON_BOX else ControllerState.BUTTON_PYRAMID
            KeyEvent.KEYCODE_BUTTON_L1 -> ControllerState.BUTTON_L1
            KeyEvent.KEYCODE_BUTTON_R1 -> ControllerState.BUTTON_R1
            KeyEvent.KEYCODE_BUTTON_THUMBL -> ControllerState.BUTTON_L3
            KeyEvent.KEYCODE_BUTTON_THUMBR -> ControllerState.BUTTON_R3
            KeyEvent.KEYCODE_BUTTON_SELECT, KeyEvent.KEYCODE_BACK -> ControllerState.BUTTON_SHARE
            KeyEvent.KEYCODE_BUTTON_START -> ControllerState.BUTTON_OPTIONS
            KeyEvent.KEYCODE_BUTTON_MODE, KeyEvent.KEYCODE_BUTTON_C -> ControllerState.BUTTON_PS
            KeyEvent.KEYCODE_BUTTON_14, KeyEvent.KEYCODE_BUTTON_15, KeyEvent.KEYCODE_BUTTON_16 -> ControllerState.BUTTON_TOUCHPAD
            else -> {
                if (event.scanCode == 272 || event.scanCode == 317) {
                    ControllerState.BUTTON_TOUCHPAD
                } else {
                    Log.d("Ps5Input", "Unhandled gamepad keyCode=${event.keyCode} scanCode=${event.scanCode} dev=${event.device?.name}")
                    return false
                }
            }
        }

        keyState.buttons = if (isDown) {
            keyState.buttons or mask
        } else {
            keyState.buttons and mask.inv()
        }
        emitCombinedState()
        return true
    }

    fun onGenericMotionEvent(event: MotionEvent): Boolean {
        val isJoystick = (event.source and InputDevice.SOURCE_CLASS_JOYSTICK) == InputDevice.SOURCE_CLASS_JOYSTICK ||
            (event.source and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD
        if (!isJoystick) return false

        val dev = event.device
        motionState.leftX = applyDeadzone(event.getAxisValue(MotionEvent.AXIS_X)).toSignedShort()
        motionState.leftY = applyDeadzone(event.getAxisValue(MotionEvent.AXIS_Y)).toSignedShort()

        val rx = axisWithFallback(event, dev, MotionEvent.AXIS_Z, MotionEvent.AXIS_RX)
        val ry = axisWithFallback(event, dev, MotionEvent.AXIS_RZ, MotionEvent.AXIS_RY)
        motionState.rightX = applyDeadzone(rx).toSignedShort()
        motionState.rightY = applyDeadzone(ry).toSignedShort()

        val l2 = maxOf(
            event.getAxisValue(MotionEvent.AXIS_LTRIGGER),
            event.getAxisValue(MotionEvent.AXIS_BRAKE)
        ).coerceIn(0f, 1f)
        val r2 = maxOf(
            event.getAxisValue(MotionEvent.AXIS_RTRIGGER),
            event.getAxisValue(MotionEvent.AXIS_GAS)
        ).coerceIn(0f, 1f)
        motionState.l2State = (l2 * 255f).toInt().coerceIn(0, 255).toUByte()
        motionState.r2State = (r2 * 255f).toInt().coerceIn(0, 255).toUByte()

        val hatX = event.getAxisValue(MotionEvent.AXIS_HAT_X)
        val hatY = event.getAxisValue(MotionEvent.AXIS_HAT_Y)
        val dpadMask =
            (if (hatX > 0.5f) ControllerState.BUTTON_DPAD_RIGHT else 0U) or
                (if (hatX < -0.5f) ControllerState.BUTTON_DPAD_LEFT else 0U) or
                (if (hatY > 0.5f) ControllerState.BUTTON_DPAD_DOWN else 0U) or
                (if (hatY < -0.5f) ControllerState.BUTTON_DPAD_UP else 0U)
        val clearDpad = (ControllerState.BUTTON_DPAD_RIGHT or
            ControllerState.BUTTON_DPAD_LEFT or
            ControllerState.BUTTON_DPAD_DOWN or
            ControllerState.BUTTON_DPAD_UP).inv()
        motionState.buttons = (motionState.buttons and clearDpad) or dpadMask

        emitCombinedState()
        return true
    }

    fun onTouchpadPointerEvent(event: MotionEvent) {
        val action = event.actionMasked
        val isCapturedRelative = (event.source and InputDevice.SOURCE_MOUSE_RELATIVE) == InputDevice.SOURCE_MOUSE_RELATIVE
        if (isCapturedRelative) {
            touchpadRelX = (touchpadRelX + event.x / 960f).coerceIn(0.05f, 0.95f)
            touchpadRelY = (touchpadRelY + event.y / 471f).coerceIn(0.05f, 0.95f)
        } else {
            // Map DualSense touchpad raw range (0..1919 x 0..1079) or screen coords safely
            val rangeX = event.device?.getMotionRange(MotionEvent.AXIS_X, event.source)?.max?.takeIf { it > 1f } ?: 1920f
            val rangeY = event.device?.getMotionRange(MotionEvent.AXIS_Y, event.source)?.max?.takeIf { it > 1f } ?: 1080f
            touchpadRelX = (event.x / rangeX).coerceIn(0.05f, 0.95f)
            touchpadRelY = (event.y / rangeY).coerceIn(0.05f, 0.95f)
        }
        val tx = (touchpadRelX * 1919f).toInt().coerceIn(0, 1919).toUShort()
        val ty = (touchpadRelY * 941f).toInt().coerceIn(0, 941).toUShort()

        val buttonPrimaryDown = (event.buttonState and MotionEvent.BUTTON_PRIMARY) != 0
        val mask = ControllerState.BUTTON_TOUCHPAD

        when (action) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_BUTTON_PRESS -> {
                Log.i("Ps5Input", "DualSense touchpad CLICK DOWN action=$action btn=${event.buttonState} src=${event.source} dev=${event.device?.name}")
                touchpadClickDownMs = SystemClock.elapsedRealtime()
                keyState.buttons = keyState.buttons or mask
                val tid = touchpadTouchId
                if (tid == null) {
                    touchpadTouchId = keyState.startTouch(tx, ty)
                } else {
                    keyState.setTouchPos(tid, tx, ty)
                }
                emitCombinedState()
            }
            MotionEvent.ACTION_MOVE -> {
                if (buttonPrimaryDown) {
                    if ((keyState.buttons and mask) == 0U) {
                        touchpadClickDownMs = SystemClock.elapsedRealtime()
                        keyState.buttons = keyState.buttons or mask
                    }
                }
                val tid = touchpadTouchId
                if (tid != null) {
                    keyState.setTouchPos(tid, tx, ty)
                    emitCombinedState()
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_BUTTON_RELEASE, MotionEvent.ACTION_CANCEL -> {
                if ((keyState.buttons and mask) != 0U || touchpadTouchId != null) {
                    val elapsed = SystemClock.elapsedRealtime() - touchpadClickDownMs
                    val holdRemain = (75L - elapsed).coerceAtLeast(0L)
                    Log.i("Ps5Input", "DualSense touchpad CLICK UP action=$action holdRemain=${holdRemain}ms")
                    val releaseAction = Runnable {
                        keyState.buttons = keyState.buttons and mask.inv()
                        touchpadTouchId?.let { keyState.stopTouch(it) }
                        touchpadTouchId = null
                        emitCombinedState()
                    }
                    if (holdRemain > 0L) {
                        mainHandler.postDelayed(releaseAction, holdRemain)
                    } else {
                        releaseAction.run()
                    }
                }
            }
            MotionEvent.ACTION_HOVER_MOVE -> {
                // Forward light finger swipe on DualSense touchpad (for Ghost of Tsushima wind, etc.)
                val tid = touchpadTouchId ?: keyState.startTouch(tx, ty).also { touchpadTouchId = it }
                if (tid != null && keyState.setTouchPos(tid, tx, ty)) {
                    emitCombinedState()
                }
            }
            MotionEvent.ACTION_HOVER_EXIT -> {
                if ((keyState.buttons and mask) == 0U) {
                    touchpadTouchId?.let { keyState.stopTouch(it) }
                    touchpadTouchId = null
                    emitCombinedState()
                }
            }
        }
    }

    private fun emitCombinedState() {
        synchronized(stateLock) {
            emitCombinedStateLocked()
        }
    }

    private fun emitCombinedStateLocked() {
        val combined = ((keyState or motionState) or picoState) or virtualState
        val l2 = maxOf(keyState.l2State, motionState.l2State, picoState.l2State)
        val r2 = maxOf(keyState.r2State, motionState.r2State, picoState.r2State)
        combined.l2State = l2
        combined.r2State = r2
        onStateChanged(combined)
    }

    private fun axisWithFallback(event: MotionEvent, device: InputDevice?, primary: Int, fallback: Int): Float {
        if (device != null) {
            if (device.getMotionRange(primary, event.source) != null) {
                return event.getAxisValue(primary)
            }
            if (device.getMotionRange(fallback, event.source) != null) {
                return event.getAxisValue(fallback)
            }
        }
        val p = event.getAxisValue(primary)
        return if (abs(p) > 0.001f) p else event.getAxisValue(fallback)
    }

    private fun applyDeadzone(value: Float): Float {
        if (abs(value) < STICK_DEADZONE) return 0f
        return value.coerceIn(-1f, 1f)
    }

    private fun Float.toSignedShort(): Short =
        (this.coerceIn(-1f, 1f) * Short.MAX_VALUE.toFloat()).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()

    private fun isFromGamepad(device: InputDevice?, source: Int): Boolean {
        if (device != null && isInternalVirtualPicoDevice(device)) return false
        val isGamepadSrc = (source and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD ||
            (source and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK
        return isGamepadSrc || (device != null && isGamepadDevice(device))
    }

    private fun isInternalVirtualPicoDevice(dev: InputDevice): Boolean {
        if (dev.isVirtual) return true
        val name = dev.name.orEmpty()
        if (name.startsWith("pvr-virtual", ignoreCase = true) ||
            name.startsWith("pico-virtual", ignoreCase = true)
        ) {
            return true
        }
        // Built-in virtual uinput devices (e.g. pvr-virtual-input-0) report isExternal=false and vid/pid=0
        if (!dev.isExternal) return true
        if (dev.vendorId == 0 && dev.productId == 0) return true
        return false
    }

    private fun isGamepadDevice(dev: InputDevice): Boolean {
        if (isInternalVirtualPicoDevice(dev)) return false
        val src = dev.sources
        val hasGamepad = (src and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD
        val hasJoystick = (src and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK
        return hasGamepad || hasJoystick
    }

    companion object {
        private const val TAG = "Ps5Input"
        private const val SONY_VENDOR_ID = 0x054C
        private const val STICK_DEADZONE = 0.05f
    }
}
