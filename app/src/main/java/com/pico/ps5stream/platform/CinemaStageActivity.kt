package com.pico.ps5stream.platform

import android.os.Build
import android.os.Bundle
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.PointerIcon
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import com.pico.ps5stream.stream.Ps5StreamCoordinator
import com.pico.ps5stream.stream.StreamPhase
import com.pico.spatial.ui.platform.stub.SpatialStubActivity

internal object Ps5InputDispatchHelper {
    fun isPlayStationTouchpadPointerEvent(ev: MotionEvent): Boolean {
        val dev = ev.device ?: return false
        val name = dev.name ?: ""
        val isPsController = dev.vendorId == 0x054C ||
            name.contains("DualSense", ignoreCase = true) ||
            name.contains("DualShock", ignoreCase = true) ||
            name.contains("Wireless Controller", ignoreCase = true)
        if (!isPsController) return false

        if (name.contains("Touchpad", ignoreCase = true)) {
            return true
        }
        return (ev.source and InputDevice.SOURCE_MOUSE) == InputDevice.SOURCE_MOUSE ||
            (ev.source and InputDevice.SOURCE_TOUCHPAD) == InputDevice.SOURCE_TOUCHPAD ||
            (ev.source and InputDevice.SOURCE_MOUSE_RELATIVE) == InputDevice.SOURCE_MOUSE_RELATIVE
    }
}

/**
 * Dedicated host Activity for the unified Spatial Stage (Panoramic Curved IMAX Screen & PICO Dual Controllers).
 *
 * Ensures Bluetooth DualSense / DualShock / USB gamepad KeyEvents, MotionEvents, and Touchpad gestures
 * continue reaching PS5 with zero interruption even while the 2D planar window is minimized in panoramic mode.
 */
class CinemaStageActivity : SpatialStubActivity() {

    private val backGuardCallback = OnBackInvokedCallback {
        when (Ps5StreamCoordinator.streamPhase.value) {
            is StreamPhase.DemoPreview -> Ps5StreamCoordinator.setPanoramicMode(false)
            is StreamPhase.Idle -> finish()
            else -> Unit // Consume Back during live gameplay so Circle/B never kicks out of game
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        hideSystemMousePointer()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(
                OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                backGuardCallback
            )
        }
    }

    override fun onDestroy() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            try {
                onBackInvokedDispatcher.unregisterOnBackInvokedCallback(backGuardCallback)
            } catch (_: Exception) {
            }
        }
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        hideSystemMousePointer()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            hideSystemMousePointer()
        }
    }

    private fun hideSystemMousePointer() {
        val blankPointer = PointerIcon.getSystemIcon(this, PointerIcon.TYPE_NULL)
        window?.decorView?.apply {
            pointerIcon = blankPointer
            defaultFocusHighlightEnabled = false
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_BACK && Ps5StreamCoordinator.streamPhase.value !is StreamPhase.Idle) {
            if (event.action == KeyEvent.ACTION_UP && Ps5StreamCoordinator.streamPhase.value is StreamPhase.DemoPreview) {
                Ps5StreamCoordinator.setPanoramicMode(false)
            }
            return true
        }
        if (Ps5StreamCoordinator.onKeyEvent(event)) {
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun dispatchGenericMotionEvent(ev: MotionEvent): Boolean {
        if (Ps5InputDispatchHelper.isPlayStationTouchpadPointerEvent(ev)) {
            Ps5StreamCoordinator.onTouchpadPointerEvent(ev)
            return true
        }
        if (Ps5StreamCoordinator.onGenericMotionEvent(ev)) {
            return true
        }
        return super.dispatchGenericMotionEvent(ev)
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (Ps5InputDispatchHelper.isPlayStationTouchpadPointerEvent(ev)) {
            Ps5StreamCoordinator.onTouchpadPointerEvent(ev)
            return true
        }
        return super.dispatchTouchEvent(ev)
    }
}
