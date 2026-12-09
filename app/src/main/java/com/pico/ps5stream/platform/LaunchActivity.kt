package com.pico.ps5stream.platform

import android.content.pm.ActivityInfo
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.PointerIcon
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import com.pico.ps5stream.stream.Ps5StreamCoordinator
import com.pico.ps5stream.stream.StreamPhase
import com.pico.spatial.ui.platform.stub.SpatialLaunchActivity

class LaunchActivity : SpatialLaunchActivity() {

    private val backGuardCallback = OnBackInvokedCallback {
        // While streaming, PICO Right B / Left Y map to Android Back in Full Space;
        // consume it so pressing Circle/Triangle in PS5 games never exits the cinema!
        when (Ps5StreamCoordinator.streamPhase.value) {
            is StreamPhase.Idle -> finish()
            is StreamPhase.DemoPreview -> Ps5StreamCoordinator.stopStream()
            else -> Unit
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableWideColorAndHdr()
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

    override fun onStart() {
        super.onStart()
        Ps5StreamCoordinator.onAppForeground()
    }

    override fun onStop() {
        Ps5StreamCoordinator.onAppBackground()
        super.onStop()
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

    private fun enableWideColorAndHdr() {
        try {
            window?.colorMode = ActivityInfo.COLOR_MODE_HDR
        } catch (_: Exception) {
            try {
                window?.colorMode = ActivityInfo.COLOR_MODE_WIDE_COLOR_GAMUT
            } catch (_: Exception) {
            }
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
                Ps5StreamCoordinator.stopStream()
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
