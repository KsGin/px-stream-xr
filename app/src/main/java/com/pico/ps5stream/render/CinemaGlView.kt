package com.pico.ps5stream.render

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.graphics.Typeface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.opengl.GLUtils
import android.opengl.Matrix
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.Choreographer
import android.view.InputDevice
import android.view.MotionEvent
import android.view.PointerIcon
import android.view.Surface
import android.view.SurfaceHolder
import com.pico.ps5stream.data.SmoothnessMode
import com.pico.ps5stream.data.UpscaleMode
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.ShortBuffer
import java.util.Locale
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

data class VideoTelemetry(
    val sourceFps: Float = 0f,
    val displayFps: Float = 0f,
    val jitterMs: Float = 0f,
    val stuttersPerSec: Int = 0,
    val surfaceWidth: Int = 0,
    val surfaceHeight: Int = 0
)

data class CinemaRenderParams(
    val upscaleMode: UpscaleMode = UpscaleMode.ULTRA_RECONSTRUCT,
    val smoothnessMode: SmoothnessMode = SmoothnessMode.VSYNC_PACER_90HZ,
    val casSharpening: Float = 0.78f,
    val hdrToneMapping: Boolean = false,
    val vibrance: Float = 0.10f,
    val curvature: Float = 0.30f,
    val screenScale: Float = 1.0f,
    val showTelemetryHud: Boolean = false,
    val bitrateMbps: Int = 25,
    val videoWidth: Int = 1920,
    val videoHeight: Int = 1080,
    val demoMode: Boolean = false,
    val environmentDimming: Float = 0.75f
)

class CinemaGlView(
    context: Context,
    private val onSurfaceReady: (Surface?) -> Unit,
    private val onTelemetry: (VideoTelemetry) -> Unit,
    private val onTouchpadPointer: (MotionEvent) -> Unit
) : GLSurfaceView(context) {

    private val renderer = CinemaGlRenderer(
        onSurfaceCreated = { surface -> onSurfaceReady(surface) },
        onTelemetry = onTelemetry,
        onFrameReady = { requestRender() }
    )

    private var vsyncRunning = false
    private var attachedToWindowFlag = false
    private var wantPointerCapture = true
    private var needVsyncLoop = false

    private val vsyncCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!vsyncRunning) return
            if (renderer.shouldRenderInterpolatedFrame(frameTimeNanos)) {
                requestRender()
            }
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    init {
        setEGLContextClientVersion(2)
        // Zero depth/stencil buffer: saves tile memory & bandwidth on Adreno VR GPUs
        setEGLConfigChooser(8, 8, 8, 8, 0, 0)
        holder.setFormat(PixelFormat.TRANSLUCENT)
        setZOrderOnTop(false)
        setRenderer(renderer)
        renderMode = RENDERMODE_WHEN_DIRTY
        keepScreenOn = true
        isFocusable = true
        isFocusableInTouchMode = true
        defaultFocusHighlightEnabled = false
        pointerIcon = PointerIcon.getSystemIcon(context, PointerIcon.TYPE_NULL)
        setOnCapturedPointerListener { _, event ->
            handlePossibleTouchpadEvent(event)
        }
    }

    fun setPointerCaptureDesired(desired: Boolean) {
        wantPointerCapture = desired
        post {
            try {
                if (desired && hasWindowFocus()) {
                    requestFocus()
                    if (!hasPointerCapture()) requestPointerCapture()
                } else if (!desired && hasPointerCapture()) {
                    releasePointerCapture()
                }
            } catch (_: Exception) {
            }
        }
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (hasWindowFocus && wantPointerCapture) {
            post {
                try {
                    requestFocus()
                    if (!hasPointerCapture()) requestPointerCapture()
                } catch (_: Exception) {
                }
            }
        }
    }

    override fun onCapturedPointerEvent(event: MotionEvent?): Boolean {
        if (event != null && handlePossibleTouchpadEvent(event)) {
            return true
        }
        return super.onCapturedPointerEvent(event)
    }

    private fun handlePossibleTouchpadEvent(ev: MotionEvent): Boolean {
        val dev = ev.device
        val name = dev?.name ?: ""
        val isPs = dev != null && (
            dev.vendorId == 0x054C ||
                name.contains("DualSense", ignoreCase = true) ||
                name.contains("DualShock", ignoreCase = true) ||
                name.contains("Wireless Controller", ignoreCase = true) ||
                name.contains("Touchpad", ignoreCase = true)
            )
        val isMouseLike = (ev.source and InputDevice.SOURCE_MOUSE) == InputDevice.SOURCE_MOUSE ||
            (ev.source and InputDevice.SOURCE_MOUSE_RELATIVE) == InputDevice.SOURCE_MOUSE_RELATIVE ||
            (ev.source and InputDevice.SOURCE_TOUCHPAD) == InputDevice.SOURCE_TOUCHPAD
        if (isPs || isMouseLike) {
            onTouchpadPointer(ev)
            return true
        }
        return false
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        super.surfaceCreated(holder)
        lockSurfaceTo90Hz(holder.surface)
    }

    private fun lockSurfaceTo90Hz(surface: Surface?) {
        if (surface == null || !surface.isValid) return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                surface.setFrameRate(
                    90f,
                    Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE,
                    Surface.CHANGE_FRAME_RATE_ALWAYS
                )
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                surface.setFrameRate(90f, Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE)
            }
        } catch (_: Exception) {
        }
    }

    private fun syncVsyncLoopState() {
        val shouldRun = attachedToWindowFlag && needVsyncLoop
        if (shouldRun && !vsyncRunning) {
            vsyncRunning = true
            Choreographer.getInstance().postFrameCallback(vsyncCallback)
        } else if (!shouldRun && vsyncRunning) {
            vsyncRunning = false
            Choreographer.getInstance().removeFrameCallback(vsyncCallback)
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        attachedToWindowFlag = true
        syncVsyncLoopState()
    }

    override fun onDetachedFromWindow() {
        attachedToWindowFlag = false
        syncVsyncLoopState()
        try {
            if (hasPointerCapture()) releasePointerCapture()
        } catch (_: Exception) {
        }
        super.onDetachedFromWindow()
    }

    override fun onResolvePointerIcon(event: MotionEvent?, pointerIndex: Int): PointerIcon {
        return PointerIcon.getSystemIcon(context, PointerIcon.TYPE_NULL)
    }

    fun updateParams(params: CinemaRenderParams) {
        renderer.updateParams(params)
        val wantLoop = params.demoMode || params.smoothnessMode == SmoothnessMode.OPTICAL_FLOW_90FPS
        if (wantLoop != needVsyncLoop) {
            needVsyncLoop = wantLoop
            post { syncVsyncLoopState() }
        }
        requestRender()
    }

    fun releaseRenderer() {
        attachedToWindowFlag = false
        needVsyncLoop = false
        vsyncRunning = false
        Choreographer.getInstance().removeFrameCallback(vsyncCallback)
        try {
            if (hasPointerCapture()) releasePointerCapture()
        } catch (_: Exception) {
        }
        queueEvent { renderer.release() }
    }
}

private class CinemaGlRenderer(
    private val onSurfaceCreated: (Surface?) -> Unit,
    private val onTelemetry: (VideoTelemetry) -> Unit,
    private val onFrameReady: () -> Unit
) : GLSurfaceView.Renderer {

    @Volatile
    private var params = CinemaRenderParams()
    @Volatile
    private var paramsDirty = true
    private var meshCurvature = -1f
    private var meshScale = -1f
    private var meshViewportAspect = -1f

    private var oesTextureId = 0
    private var surfaceTexture: SurfaceTexture? = null
    private var surface: Surface? = null
    private var frameWakeThread: HandlerThread? = null
    private var frameWakeHandler: Handler? = null

    @Volatile
    private var framePending = false
    @Volatile
    private var lastFrameArrivalNs = 0L
    @Volatile
    private var decodedFramesTotal = 0L

    // Real decoded frame timing (measured directly in OnFrameAvailableListener)
    private val timingLock = Any()
    private var realLastArrivalNs = 0L
    private var realFramesInWindow = 0
    private var realSumJitterMs = 0.0
    private var realPrevDeltaMs = 16.67
    private var realDropsInWindow = 0

    // 5-second Ps5Perf diagnostic counters (GL thread only)
    private var perfWinStartNs = 0L
    private var perfDrawCount = 0
    private var perfDrawTotalUs = 0L
    private var perfDrawMaxUs = 0L
    private var perfLastDrawNs = 0L
    private var perfGapMaxUs = 0L
    private var perfGapsGt35 = 0

    // Lean 1920x1080 double-buffered history ring (only allocated/used for FSR 1.0 or 90Hz Optical Flow)
    private val histWidth = 1920
    private val histHeight = 1080
    private val histFbos = IntArray(2)
    private val histTexs = IntArray(2)
    private var currIdx = 0
    private var prevIdx = 1

    // Curved-screen embedded telemetry HUD texture (bends seamlessly WITH the curved cinema screen)
    private var hudTexId = 0
    private val hudBmpWidth = 960
    private val hudBmpHeight = 76
    private var hudBitmap: Bitmap? = null
    private var hudCanvas: Canvas? = null
    private var hudDirty = true
    private var latestTelemetry = VideoTelemetry()

    private val hudBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(178, 12, 15, 22)
        style = Paint.Style.FILL
    }
    private val hudStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(72, 255, 255, 255)
        style = Paint.Style.STROKE
        strokeWidth = 2.5f
    }
    private val hudDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val hudTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(242, 245, 248, 255)
        textSize = 31f
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
    }

    private var emaSrcPeriodNs = 16_666_667.0

    private var easuProgram = 0
    private var rcasPresentProgram = 0
    private var directScreenProgram = 0
    private var demoScreenProgram = 0
    private var demoStartNs = 0L

    private var demoAPos = -1
    private var demoAUv = -1
    private var demoUMvpMatrix = -1
    private var demoUHudTex = -1
    private var demoUTime = -1
    private var demoUSharpness = -1
    private var demoUHdrToneMap = -1
    private var demoUVibrance = -1
    private var demoUUpscaleMode = -1
    private var demoUShowHud = -1

    // Cached GL attribute & uniform locations (zero per-frame string lookups)
    private var easuAPos = -1
    private var easuAUv = -1
    private var easuUStMatrix = -1
    private var easuUTexture = -1
    private var easuUSrcSize = -1
    private var easuUHdrToneMap = -1
    private var easuUEdgeRefine = -1

    private var rcasAPos = -1
    private var rcasAUv = -1
    private var rcasUMvpMatrix = -1
    private var rcasUCurrTex = -1
    private var rcasUPrevTex = -1
    private var rcasUHudTex = -1
    private var rcasUTexelSize = -1
    private var rcasUSharpness = -1
    private var rcasUVibrance = -1
    private var rcasUInterpAlpha = -1
    private var rcasUShowHud = -1

    private var directAPos = -1
    private var directAUv = -1
    private var directUMvpMatrix = -1
    private var directUStMatrix = -1
    private var directUTexture = -1
    private var directUHudTex = -1
    private var directUTexelSize = -1
    private var directUSharpness = -1
    private var directUEdgeBoost = -1
    private var directUHdrToneMap = -1
    private var directUVibrance = -1
    private var directUShowHud = -1

    private val stMatrix = FloatArray(16)
    private val mvpMatrix = FloatArray(16)
    private val projMatrix = FloatArray(16)
    private val viewMatrix = FloatArray(16)

    private var screenVertexBuf: FloatBuffer? = null
    private var screenIndexBuf: ShortBuffer? = null
    private var screenIndexCount = 0
    private var fullQuadBuf: FloatBuffer? = null

    private var viewportWidth = 1920
    private var viewportHeight = 1080

    private var windowStartMs = 0L
    private var srcFramesInWindow = 0
    private var dispFramesInWindow = 0

    private fun needsHistoryFbo(cur: CinemaRenderParams): Boolean {
        return cur.upscaleMode == UpscaleMode.FSR_CLASSIC ||
            cur.smoothnessMode == SmoothnessMode.OPTICAL_FLOW_90FPS
    }

    fun updateParams(newParams: CinemaRenderParams) {
        if (newParams.showTelemetryHud != params.showTelemetryHud ||
            newParams.upscaleMode != params.upscaleMode ||
            newParams.smoothnessMode != params.smoothnessMode ||
            newParams.bitrateMbps != params.bitrateMbps
        ) {
            hudDirty = true
        }
        params = newParams
        paramsDirty = true
    }

    // Called ONLY by Choreographer when OPTICAL_FLOW_90FPS is enabled (real frames wake GLThread directly!)
    fun shouldRenderInterpolatedFrame(vsyncNs: Long): Boolean {
        val cur = params
        if (cur.demoMode) return true
        if (cur.smoothnessMode != SmoothnessMode.OPTICAL_FLOW_90FPS) return false
        if (framePending || paramsDirty) return true
        if (decodedFramesTotal < 2L) return false
        val ageNs = SystemClock.elapsedRealtimeNanos() - lastFrameArrivalNs
        return ageNs in 4_500_000L..26_000_000L
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY)
        } catch (_: Exception) {
        }

        GLES20.glClearColor(0f, 0f, 0f, 0f)
        GLES20.glDisable(GLES20.GL_DEPTH_TEST)
        GLES20.glDisable(GLES20.GL_CULL_FACE)
        GLES20.glDisable(GLES20.GL_BLEND)

        easuProgram = createProgram(QUAD_VERTEX_SHADER, FSR_EASU_FRAGMENT_SHADER)
        rcasPresentProgram = createProgram(SCREEN_VERTEX_SHADER, RCAS_OPTICAL_FLOW_FRAGMENT_SHADER)
        directScreenProgram = createProgram(SCREEN_DIRECT_VERTEX_SHADER, DIRECT_SGSR_FRAGMENT_SHADER)
        demoScreenProgram = createProgram(SCREEN_VERTEX_SHADER, DEMO_CINEMA_FRAGMENT_SHADER)
        demoStartNs = SystemClock.elapsedRealtimeNanos()

        cacheShaderLocations()

        val texIds = IntArray(1)
        GLES20.glGenTextures(1, texIds, 0)
        oesTextureId = texIds[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        initHistoryRingFbos()
        initHudTexture()

        Matrix.setIdentityM(stMatrix, 0)
        buildFullQuad()
        rebuildScreenMesh(params.curvature, params.screenScale, 16f / 9f)

        frameWakeHandler?.removeCallbacksAndMessages(null)
        frameWakeThread?.quitSafely()
        val wakeThread = HandlerThread("Ps5FrameWake", Process.THREAD_PRIORITY_URGENT_DISPLAY).apply { start() }
        val wakeHandler = Handler(wakeThread.looper)
        frameWakeThread = wakeThread
        frameWakeHandler = wakeHandler

        val st = SurfaceTexture(oesTextureId).apply {
            setDefaultBufferSize(params.videoWidth, params.videoHeight)
            // Deliver frame-available callbacks on a dedicated urgent-priority HandlerThread so
            // decoded frames wake GLThread in <0.05ms without waiting on the Main/Compose UI thread!
            setOnFrameAvailableListener({
                val arriveNs = SystemClock.elapsedRealtimeNanos()
                synchronized(timingLock) {
                    if (realLastArrivalNs > 0L) {
                        val deltaMs = (arriveNs - realLastArrivalNs) / 1_000_000.0
                        if (deltaMs in 1.0..500.0) {
                            realFramesInWindow++
                            realSumJitterMs += abs(deltaMs - realPrevDeltaMs)
                            if (deltaMs > 39.0) {
                                realDropsInWindow++
                            }
                            realPrevDeltaMs = deltaMs
                        }
                    }
                    realLastArrivalNs = arriveNs
                }
                framePending = true
                onFrameReady()
            }, wakeHandler)
        }
        surfaceTexture = st
        val s = Surface(st)
        surface = s
        onSurfaceCreated(s)
    }

    private fun cacheShaderLocations() {
        easuAPos = GLES20.glGetAttribLocation(easuProgram, "aPosition")
        easuAUv = GLES20.glGetAttribLocation(easuProgram, "aTexCoord")
        easuUStMatrix = GLES20.glGetUniformLocation(easuProgram, "uStMatrix")
        easuUTexture = GLES20.glGetUniformLocation(easuProgram, "uTexture")
        easuUSrcSize = GLES20.glGetUniformLocation(easuProgram, "uSrcSize")
        easuUHdrToneMap = GLES20.glGetUniformLocation(easuProgram, "uHdrToneMap")
        easuUEdgeRefine = GLES20.glGetUniformLocation(easuProgram, "uEdgeRefine")

        rcasAPos = GLES20.glGetAttribLocation(rcasPresentProgram, "aPosition")
        rcasAUv = GLES20.glGetAttribLocation(rcasPresentProgram, "aTexCoord")
        rcasUMvpMatrix = GLES20.glGetUniformLocation(rcasPresentProgram, "uMvpMatrix")
        rcasUCurrTex = GLES20.glGetUniformLocation(rcasPresentProgram, "uCurrTex")
        rcasUPrevTex = GLES20.glGetUniformLocation(rcasPresentProgram, "uPrevTex")
        rcasUHudTex = GLES20.glGetUniformLocation(rcasPresentProgram, "uHudTex")
        rcasUTexelSize = GLES20.glGetUniformLocation(rcasPresentProgram, "uTexelSize")
        rcasUSharpness = GLES20.glGetUniformLocation(rcasPresentProgram, "uSharpness")
        rcasUVibrance = GLES20.glGetUniformLocation(rcasPresentProgram, "uVibrance")
        rcasUInterpAlpha = GLES20.glGetUniformLocation(rcasPresentProgram, "uInterpAlpha")
        rcasUShowHud = GLES20.glGetUniformLocation(rcasPresentProgram, "uShowHud")

        directAPos = GLES20.glGetAttribLocation(directScreenProgram, "aPosition")
        directAUv = GLES20.glGetAttribLocation(directScreenProgram, "aTexCoord")
        directUMvpMatrix = GLES20.glGetUniformLocation(directScreenProgram, "uMvpMatrix")
        directUStMatrix = GLES20.glGetUniformLocation(directScreenProgram, "uStMatrix")
        directUTexture = GLES20.glGetUniformLocation(directScreenProgram, "uTexture")
        directUHudTex = GLES20.glGetUniformLocation(directScreenProgram, "uHudTex")
        directUTexelSize = GLES20.glGetUniformLocation(directScreenProgram, "uTexelSize")
        directUSharpness = GLES20.glGetUniformLocation(directScreenProgram, "uSharpness")
        directUEdgeBoost = GLES20.glGetUniformLocation(directScreenProgram, "uEdgeBoost")
        directUHdrToneMap = GLES20.glGetUniformLocation(directScreenProgram, "uHdrToneMap")
        directUVibrance = GLES20.glGetUniformLocation(directScreenProgram, "uVibrance")
        directUShowHud = GLES20.glGetUniformLocation(directScreenProgram, "uShowHud")

        demoAPos = GLES20.glGetAttribLocation(demoScreenProgram, "aPosition")
        demoAUv = GLES20.glGetAttribLocation(demoScreenProgram, "aTexCoord")
        demoUMvpMatrix = GLES20.glGetUniformLocation(demoScreenProgram, "uMvpMatrix")
        demoUHudTex = GLES20.glGetUniformLocation(demoScreenProgram, "uHudTex")
        demoUTime = GLES20.glGetUniformLocation(demoScreenProgram, "uTime")
        demoUSharpness = GLES20.glGetUniformLocation(demoScreenProgram, "uSharpness")
        demoUHdrToneMap = GLES20.glGetUniformLocation(demoScreenProgram, "uHdrToneMap")
        demoUVibrance = GLES20.glGetUniformLocation(demoScreenProgram, "uVibrance")
        demoUUpscaleMode = GLES20.glGetUniformLocation(demoScreenProgram, "uUpscaleMode")
        demoUShowHud = GLES20.glGetUniformLocation(demoScreenProgram, "uShowHud")
    }

    private fun initHudTexture() {
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        hudTexId = ids[0]
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, hudTexId)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        hudBitmap = Bitmap.createBitmap(hudBmpWidth, hudBmpHeight, Bitmap.Config.ARGB_8888)
        hudCanvas = Canvas(hudBitmap!!)
        hudDirty = true
    }

    private fun refreshHudTextureIfNeeded(curParams: CinemaRenderParams) {
        if (!curParams.showTelemetryHud || !hudDirty || hudTexId == 0) return
        val bmp = hudBitmap ?: return
        val canvas = hudCanvas ?: return
        hudDirty = false

        bmp.eraseColor(Color.TRANSPARENT)
        val rect = RectF(4f, 4f, hudBmpWidth - 4f, hudBmpHeight - 4f)
        val radius = (hudBmpHeight - 8f) * 0.5f
        canvas.drawRoundRect(rect, radius, radius, hudBgPaint)
        canvas.drawRoundRect(rect, radius, radius, hudStrokePaint)

        val t = latestTelemetry
        hudDotPaint.color = if (t.stuttersPerSec > 0) Color.rgb(255, 180, 30) else Color.rgb(48, 209, 88)
        canvas.drawCircle(36f, hudBmpHeight * 0.5f, 10f, hudDotPaint)

        val srcStr = String.format(Locale.US, "%.0f", t.sourceFps)
        val dispStr = String.format(Locale.US, "%.1f", t.displayFps)
        val jitterStr = String.format(Locale.US, "%.1f", t.jitterMs)
        val modeTag = when (curParams.upscaleMode) {
            UpscaleMode.ULTRA_RECONSTRUCT -> "锐化超分"
            UpscaleMode.FSR_CLASSIC -> "FSR"
            UpscaleMode.NATIVE -> "原生"
        }
        val smoothTag = when (curParams.smoothnessMode) {
            SmoothnessMode.VSYNC_PACER_90HZ -> "直出"
            SmoothnessMode.ADAPTIVE_SMOOTH -> "轻稳"
            SmoothnessMode.OPTICAL_FLOW_90FPS -> "90Hz"
        }
        val text = if (curParams.demoMode) {
            "演示 60→${dispStr}Hz · 曲面${(curParams.curvature * 100).toInt()}% · 锐化${(curParams.casSharpening * 100).toInt()}% · ${modeTag}/${smoothTag}"
        } else {
            "${srcStr}→${dispStr}Hz · 抖动${jitterStr}ms · 丢帧${t.stuttersPerSec} · ${modeTag}/${smoothTag} · ${curParams.bitrateMbps}M"
        }
        val fm = hudTextPaint.fontMetrics
        val textY = hudBmpHeight * 0.5f - (fm.ascent + fm.descent) * 0.5f
        canvas.drawText(text, 62f, textY, hudTextPaint)

        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, hudTexId)
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bmp, 0)
    }

    private fun initHistoryRingFbos() {
        GLES20.glGenFramebuffers(2, histFbos, 0)
        GLES20.glGenTextures(2, histTexs, 0)
        for (i in 0..1) {
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, histTexs[i])
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexImage2D(
                GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA,
                histWidth, histHeight, 0,
                GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null
            )
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, histFbos[i])
            GLES20.glFramebufferTexture2D(
                GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0,
                GLES20.GL_TEXTURE_2D, histTexs[i], 0
            )
        }
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        viewportWidth = width.coerceAtLeast(1)
        viewportHeight = height.coerceAtLeast(1)
        GLES20.glViewport(0, 0, viewportWidth, viewportHeight)
        val aspect = viewportWidth.toFloat() / viewportHeight.toFloat()
        Matrix.perspectiveM(projMatrix, 0, 50f, aspect, 0.1f, 20f)
        Matrix.setLookAtM(viewMatrix, 0, 0f, 0f, 1.88f, 0f, 0f, 0f, 0f, 1f, 0f)
        Matrix.multiplyMM(mvpMatrix, 0, projMatrix, 0, viewMatrix, 0)
        paramsDirty = true
    }

    override fun onDrawFrame(gl: GL10?) {
        val st = surfaceTexture ?: return
        val curParams = params
        paramsDirty = false

        val drawStartNs = SystemClock.elapsedRealtimeNanos()
        val useFboPipeline = needsHistoryFbo(curParams) && histFbos[0] != 0

        var gotNewFrame = false
        if (framePending) {
            framePending = false
            try {
                st.updateTexImage()
                st.getTransformMatrix(stMatrix)
                gotNewFrame = true
            } catch (_: Exception) {
            }
        }

        if (gotNewFrame) {
            val deltaNs = if (lastFrameArrivalNs > 0L) (drawStartNs - lastFrameArrivalNs) else 16_666_667L
            if (deltaNs in 10_000_000L..40_000_000L) {
                emaSrcPeriodNs = emaSrcPeriodNs * 0.90 + deltaNs * 0.10
            }
            lastFrameArrivalNs = drawStartNs
            decodedFramesTotal++

            if (useFboPipeline) {
                val writeIdx = 1 - currIdx
                runEasuReconstructPass(curParams, histFbos[writeIdx])
                prevIdx = currIdx
                currIdx = writeIdx
            }
        }

        recordTiming(drawStartNs, gotNewFrame)
        refreshHudTextureIfNeeded(curParams)

        val curAspect = viewportWidth.toFloat() / viewportHeight.toFloat()
        if (abs(curParams.curvature - meshCurvature) > 0.005f ||
            abs(curParams.screenScale - meshScale) > 0.005f ||
            abs(curAspect - meshViewportAspect) > 0.005f
        ) {
            rebuildScreenMesh(curParams.curvature, curParams.screenScale, curAspect)
        }

        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        GLES20.glViewport(0, 0, viewportWidth, viewportHeight)
        GLES20.glClearColor(0f, 0f, 0f, curParams.environmentDimming.coerceIn(0f, 0.96f))
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

        if (curParams.demoMode) {
            drawDemoCurvedScreen(curParams, drawStartNs)
        } else if (useFboPipeline && histTexs[currIdx] != 0) {
            val useOpticalFlow = curParams.smoothnessMode == SmoothnessMode.OPTICAL_FLOW_90FPS &&
                decodedFramesTotal >= 2L &&
                !gotNewFrame
            val interpAlpha = if (useOpticalFlow) {
                val elapsed = (drawStartNs - lastFrameArrivalNs).toDouble()
                val rawPhase = (elapsed / emaSrcPeriodNs).toFloat()
                if (rawPhase in 0.18f..0.86f) rawPhase.coerceIn(0.32f, 0.68f) else 0f
            } else {
                0f
            }
            drawRcasAndFlowScreen(curParams, interpAlpha)
        } else {
            drawDirectCurvedScreen(curParams)
        }

        val drawEndNs = SystemClock.elapsedRealtimeNanos()
        recordGlPerf(drawStartNs, drawEndNs, curParams)
    }

    private fun recordGlPerf(startNs: Long, endNs: Long, curParams: CinemaRenderParams) {
        if (perfWinStartNs == 0L) perfWinStartNs = startNs
        val drawUs = (endNs - startNs) / 1000L
        perfDrawCount++
        perfDrawTotalUs += drawUs
        if (drawUs > perfDrawMaxUs) perfDrawMaxUs = drawUs
        if (perfLastDrawNs > 0L && startNs > perfLastDrawNs) {
            val gapUs = (startNs - perfLastDrawNs) / 1000L
            if (gapUs < 5_000_000L) {
                if (gapUs > perfGapMaxUs) perfGapMaxUs = gapUs
                if (gapUs > 35_000L) perfGapsGt35++
            }
        }
        perfLastDrawNs = startNs
        val winNs = endNs - perfWinStartNs
        if (winNs >= 5_000_000_000L) {
            val secs = winNs / 1_000_000_000.0
            val avgUs = if (perfDrawCount > 0) perfDrawTotalUs.toDouble() / perfDrawCount else 0.0
            Log.i(
                "Ps5Perf",
                String.format(
                    Locale.US,
                    "GL dispFps=%.1f cpuDrawAvg=%.2fms cpuDrawMax=%.2fms gapMax=%.1fms gaps>35ms=%d mode=%s/%s hdr=%b vp=%dx%d",
                    perfDrawCount / secs,
                    avgUs / 1000.0,
                    perfDrawMaxUs / 1000.0,
                    perfGapMaxUs / 1000.0,
                    perfGapsGt35,
                    curParams.upscaleMode.name,
                    curParams.smoothnessMode.name,
                    curParams.hdrToneMapping,
                    viewportWidth,
                    viewportHeight
                )
            )
            perfWinStartNs = endNs
            perfDrawCount = 0
            perfDrawTotalUs = 0L
            perfDrawMaxUs = 0L
            perfGapMaxUs = 0L
            perfGapsGt35 = 0
        }
    }

    private fun runEasuReconstructPass(curParams: CinemaRenderParams, targetFbo: Int) {
        val qb = fullQuadBuf ?: return
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, targetFbo)
        GLES20.glViewport(0, 0, histWidth, histHeight)

        GLES20.glUseProgram(easuProgram)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)

        GLES20.glUniformMatrix4fv(easuUStMatrix, 1, false, stMatrix, 0)
        GLES20.glUniform1i(easuUTexture, 0)
        GLES20.glUniform2f(easuUSrcSize, curParams.videoWidth.toFloat(), curParams.videoHeight.toFloat())
        GLES20.glUniform1f(easuUHdrToneMap, if (curParams.hdrToneMapping) 1f else 0f)
        GLES20.glUniform1f(easuUEdgeRefine, if (curParams.upscaleMode != UpscaleMode.NATIVE) 1f else 0f)

        qb.position(0)
        GLES20.glEnableVertexAttribArray(easuAPos)
        GLES20.glVertexAttribPointer(easuAPos, 2, GLES20.GL_FLOAT, false, 16, qb)

        qb.position(2)
        GLES20.glEnableVertexAttribArray(easuAUv)
        GLES20.glVertexAttribPointer(easuAUv, 2, GLES20.GL_FLOAT, false, 16, qb)

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

        GLES20.glDisableVertexAttribArray(easuAPos)
        GLES20.glDisableVertexAttribArray(easuAUv)
    }

    private fun drawRcasAndFlowScreen(curParams: CinemaRenderParams, interpAlpha: Float) {
        val vb = screenVertexBuf ?: return
        val ib = screenIndexBuf ?: return

        GLES20.glUseProgram(rcasPresentProgram)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, histTexs[currIdx])
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, histTexs[prevIdx])
        GLES20.glActiveTexture(GLES20.GL_TEXTURE2)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, hudTexId)

        GLES20.glUniformMatrix4fv(rcasUMvpMatrix, 1, false, mvpMatrix, 0)
        GLES20.glUniform1i(rcasUCurrTex, 0)
        GLES20.glUniform1i(rcasUPrevTex, 1)
        GLES20.glUniform1i(rcasUHudTex, 2)
        GLES20.glUniform2f(rcasUTexelSize, 1f / histWidth.toFloat(), 1f / histHeight.toFloat())
        GLES20.glUniform1f(rcasUSharpness, curParams.casSharpening.coerceIn(0f, 1f))
        GLES20.glUniform1f(rcasUVibrance, curParams.vibrance.coerceIn(0f, 0.5f))
        GLES20.glUniform1f(rcasUInterpAlpha, interpAlpha)
        GLES20.glUniform1f(rcasUShowHud, if (curParams.showTelemetryHud) 1f else 0f)

        vb.position(0)
        GLES20.glEnableVertexAttribArray(rcasAPos)
        GLES20.glVertexAttribPointer(rcasAPos, 3, GLES20.GL_FLOAT, false, 20, vb)

        vb.position(3)
        GLES20.glEnableVertexAttribArray(rcasAUv)
        GLES20.glVertexAttribPointer(rcasAUv, 2, GLES20.GL_FLOAT, false, 20, vb)

        ib.position(0)
        GLES20.glDrawElements(GLES20.GL_TRIANGLES, screenIndexCount, GLES20.GL_UNSIGNED_SHORT, ib)

        GLES20.glDisableVertexAttribArray(rcasAPos)
        GLES20.glDisableVertexAttribArray(rcasAUv)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
    }

    private fun drawDirectCurvedScreen(curParams: CinemaRenderParams) {
        val vb = screenVertexBuf ?: return
        val ib = screenIndexBuf ?: return

        GLES20.glUseProgram(directScreenProgram)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, hudTexId)

        val effSharpness = if (curParams.upscaleMode == UpscaleMode.NATIVE) {
            curParams.casSharpening.coerceIn(0f, 1f) * 0.55f
        } else {
            curParams.casSharpening.coerceIn(0f, 1f)
        }
        val edgeBoost = if (curParams.upscaleMode == UpscaleMode.ULTRA_RECONSTRUCT) 1f else 0f

        GLES20.glUniformMatrix4fv(directUMvpMatrix, 1, false, mvpMatrix, 0)
        GLES20.glUniformMatrix4fv(directUStMatrix, 1, false, stMatrix, 0)
        GLES20.glUniform1i(directUTexture, 0)
        GLES20.glUniform1i(directUHudTex, 1)
        GLES20.glUniform2f(directUTexelSize, 1f / curParams.videoWidth.toFloat(), 1f / curParams.videoHeight.toFloat())
        GLES20.glUniform1f(directUSharpness, effSharpness)
        GLES20.glUniform1f(directUEdgeBoost, edgeBoost)
        GLES20.glUniform1f(directUHdrToneMap, if (curParams.hdrToneMapping) 1f else 0f)
        GLES20.glUniform1f(directUVibrance, curParams.vibrance.coerceIn(0f, 0.5f))
        GLES20.glUniform1f(directUShowHud, if (curParams.showTelemetryHud) 1f else 0f)

        vb.position(0)
        GLES20.glEnableVertexAttribArray(directAPos)
        GLES20.glVertexAttribPointer(directAPos, 3, GLES20.GL_FLOAT, false, 20, vb)

        vb.position(3)
        GLES20.glEnableVertexAttribArray(directAUv)
        GLES20.glVertexAttribPointer(directAUv, 2, GLES20.GL_FLOAT, false, 20, vb)

        ib.position(0)
        GLES20.glDrawElements(GLES20.GL_TRIANGLES, screenIndexCount, GLES20.GL_UNSIGNED_SHORT, ib)

        GLES20.glDisableVertexAttribArray(directAPos)
        GLES20.glDisableVertexAttribArray(directAUv)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
    }

    private fun drawDemoCurvedScreen(curParams: CinemaRenderParams, nowNs: Long) {
        val vb = screenVertexBuf ?: return
        val ib = screenIndexBuf ?: return
        val elapsedSec = ((nowNs - demoStartNs).coerceAtLeast(0L) / 1_000_000_000.0).toFloat()

        GLES20.glUseProgram(demoScreenProgram)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, hudTexId)

        GLES20.glUniformMatrix4fv(demoUMvpMatrix, 1, false, mvpMatrix, 0)
        GLES20.glUniform1i(demoUHudTex, 0)
        GLES20.glUniform1f(demoUTime, elapsedSec)
        GLES20.glUniform1f(demoUSharpness, curParams.casSharpening.coerceIn(0f, 1f))
        GLES20.glUniform1f(demoUHdrToneMap, if (curParams.hdrToneMapping) 1f else 0f)
        GLES20.glUniform1f(demoUVibrance, curParams.vibrance.coerceIn(0f, 0.5f))
        GLES20.glUniform1f(demoUUpscaleMode, curParams.upscaleMode.value.toFloat())
        GLES20.glUniform1f(demoUShowHud, if (curParams.showTelemetryHud) 1f else 0f)

        vb.position(0)
        GLES20.glEnableVertexAttribArray(demoAPos)
        GLES20.glVertexAttribPointer(demoAPos, 3, GLES20.GL_FLOAT, false, 20, vb)

        vb.position(3)
        GLES20.glEnableVertexAttribArray(demoAUv)
        GLES20.glVertexAttribPointer(demoAUv, 2, GLES20.GL_FLOAT, false, 20, vb)

        ib.position(0)
        GLES20.glDrawElements(GLES20.GL_TRIANGLES, screenIndexCount, GLES20.GL_UNSIGNED_SHORT, ib)

        GLES20.glDisableVertexAttribArray(demoAPos)
        GLES20.glDisableVertexAttribArray(demoAUv)
    }

    private fun rebuildScreenMesh(curvature: Float, scale: Float, viewportAspect: Float) {
        meshCurvature = curvature
        meshScale = scale
        meshViewportAspect = viewportAspect

        val cols = 1
        val rows = 1
        val aspect = 16f / 9f
        val fitScale = if (viewportAspect < aspect) (viewportAspect / aspect).coerceIn(0.25f, 1f) else 1f
        // Exact frustum height at z=0 for fovY=50deg & eyeZ=1.88 is 2 * 1.88 * tan(25deg) = 1.75332.
        // Fill 100% edge-to-edge on the native Planar WindowContainer with zero distortion or dark borders.
        val baseHeight = 1.7534f * scale * fitScale
        val arcWidth = baseHeight * aspect
        val maxAngleRad = 0f

        val vertexCount = (cols + 1) * (rows + 1)
        val vertices = FloatArray(vertexCount * 5)
        var vIdx = 0
        for (r in 0..rows) {
            val v = r.toFloat() / rows.toFloat()
            val y = (0.5f - v) * baseHeight
            for (c in 0..cols) {
                val u = c.toFloat() / cols.toFloat()
                val x: Float
                val z: Float
                if (maxAngleRad < 0.01f) {
                    x = (u - 0.5f) * arcWidth
                    z = 0f
                } else {
                    val radius = arcWidth / maxAngleRad
                    val theta = (u - 0.5f) * maxAngleRad
                    x = radius * sin(theta)
                    val zEdge = radius * (1f - cos(maxAngleRad * 0.5f))
                    z = radius * (1f - cos(theta)) - zEdge * 0.45f
                }
                vertices[vIdx++] = x
                vertices[vIdx++] = y
                vertices[vIdx++] = z
                vertices[vIdx++] = u
                vertices[vIdx++] = 1f - v
            }
        }

        val indices = ShortArray(cols * rows * 6)
        var iIdx = 0
        for (r in 0 until rows) {
            for (c in 0 until cols) {
                val tl = (r * (cols + 1) + c).toShort()
                val tr = (tl + 1).toShort()
                val bl = ((r + 1) * (cols + 1) + c).toShort()
                val br = (bl + 1).toShort()
                indices[iIdx++] = tl
                indices[iIdx++] = bl
                indices[iIdx++] = tr
                indices[iIdx++] = tr
                indices[iIdx++] = bl
                indices[iIdx++] = br
            }
        }

        screenVertexBuf = ByteBuffer.allocateDirect(vertices.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply { put(vertices); position(0) }

        screenIndexBuf = ByteBuffer.allocateDirect(indices.size * 2)
            .order(ByteOrder.nativeOrder())
            .asShortBuffer()
            .apply { put(indices); position(0) }
        screenIndexCount = indices.size
    }

    private fun buildFullQuad() {
        val quad = floatArrayOf(
            -1f, -1f, 0f, 0f,
            1f, -1f, 1f, 0f,
            -1f, 1f, 0f, 1f,
            1f, 1f, 1f, 1f
        )
        fullQuadBuf = ByteBuffer.allocateDirect(quad.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply { put(quad); position(0) }
    }

    private fun recordTiming(nowNs: Long, gotNewFrame: Boolean) {
        val nowMs = nowNs / 1_000_000L
        if (windowStartMs == 0L) {
            windowStartMs = nowMs
            return
        }
        dispFramesInWindow++
        if (gotNewFrame) {
            srcFramesInWindow++
        }
        val elapsedMs = nowMs - windowStartMs
        if (elapsedMs >= 1000L) {
            val rFrames: Int
            val rJitterSum: Double
            val rDrops: Int
            synchronized(timingLock) {
                rFrames = realFramesInWindow
                rJitterSum = realSumJitterMs
                rDrops = realDropsInWindow
                realFramesInWindow = 0
                realSumJitterMs = 0.0
                realDropsInWindow = 0
            }
            val srcFps = (if (rFrames > 0) rFrames else srcFramesInWindow) * 1000f / elapsedMs.toFloat()
            val dispFps = dispFramesInWindow * 1000f / elapsedMs.toFloat()
            val jitter = if (rFrames > 0) (rJitterSum / rFrames).toFloat() else 0f
            val updated = VideoTelemetry(
                sourceFps = srcFps,
                displayFps = dispFps,
                jitterMs = jitter,
                stuttersPerSec = rDrops,
                surfaceWidth = viewportWidth,
                surfaceHeight = viewportHeight
            )
            latestTelemetry = updated
            hudDirty = true
            onTelemetry(updated)
            windowStartMs = nowMs
            srcFramesInWindow = 0
            dispFramesInWindow = 0
        }
    }

    fun release() {
        onSurfaceCreated(null)
        surfaceTexture?.setOnFrameAvailableListener(null)
        frameWakeHandler?.removeCallbacksAndMessages(null)
        frameWakeHandler = null
        frameWakeThread?.quitSafely()
        frameWakeThread = null
        surface?.release()
        surface = null
        surfaceTexture?.release()
        surfaceTexture = null
        hudBitmap?.recycle()
        hudBitmap = null
        hudCanvas = null
        if (hudTexId != 0) {
            GLES20.glDeleteTextures(1, intArrayOf(hudTexId), 0)
            hudTexId = 0
        }
        if (histFbos[0] != 0 || histFbos[1] != 0) {
            GLES20.glDeleteFramebuffers(2, histFbos, 0)
            histFbos[0] = 0
            histFbos[1] = 0
        }
        if (histTexs[0] != 0 || histTexs[1] != 0) {
            GLES20.glDeleteTextures(2, histTexs, 0)
            histTexs[0] = 0
            histTexs[1] = 0
        }
        if (oesTextureId != 0) {
            GLES20.glDeleteTextures(1, intArrayOf(oesTextureId), 0)
            oesTextureId = 0
        }
    }

    private fun createProgram(vs: String, fs: String): Int {
        val vShader = compileShader(GLES20.GL_VERTEX_SHADER, vs)
        val fShader = compileShader(GLES20.GL_FRAGMENT_SHADER, fs)
        val prog = GLES20.glCreateProgram()
        GLES20.glAttachShader(prog, vShader)
        GLES20.glAttachShader(prog, fShader)
        GLES20.glLinkProgram(prog)
        GLES20.glDeleteShader(vShader)
        GLES20.glDeleteShader(fShader)
        return prog
    }

    private fun compileShader(type: Int, src: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, src)
        GLES20.glCompileShader(shader)
        return shader
    }

    companion object {
        private const val QUAD_VERTEX_SHADER = """
            uniform mat4 uStMatrix;
            attribute vec2 aPosition;
            attribute vec2 aTexCoord;
            varying vec2 vStUv;
            void main() {
                gl_Position = vec4(aPosition, 0.0, 1.0);
                vStUv = (uStMatrix * vec4(aTexCoord, 0.0, 1.0)).xy;
            }
        """

        // Fast 1920x1080 FSR 1.0 EASU pass: HDR PQ tone-mapping runs ONCE per pixel (12x fewer pow() ops!)
        private const val FSR_EASU_FRAGMENT_SHADER = """
            #extension GL_OES_EGL_image_external : require
            precision highp float;
            uniform samplerExternalOES uTexture;
            uniform vec2 uSrcSize;
            uniform float uHdrToneMap;
            uniform float uEdgeRefine;
            varying vec2 vStUv;

            float lumaOf(vec3 c) {
                return dot(c, vec3(0.299, 0.587, 0.114));
            }

            vec3 mapHdrToDisplay(vec3 pq) {
                const float m1 = 0.1593017578125;
                const float m2 = 78.84375;
                const float c1 = 0.8359375;
                const float c2 = 18.8515625;
                const float c3 = 18.6875;
                vec3 p = pow(max(pq, vec3(0.0)), vec3(1.0 / m2));
                vec3 num = max(p - vec3(c1), vec3(0.0));
                vec3 den = max(vec3(c2) - c3 * p, vec3(1e-5));
                vec3 lin2020 = pow(num / den, vec3(1.0 / m1)) * 44.44;
                const mat3 bt2020To709 = mat3(
                     1.6605, -0.1246, -0.0182,
                    -0.5876,  1.1329, -0.1006,
                    -0.0728, -0.0083,  1.1187
                );
                vec3 lin709 = max(bt2020To709 * lin2020, vec3(0.0));
                float luma = dot(lin709, vec3(0.2126, 0.7152, 0.0722));
                float mappedLuma = (luma * (1.0 + luma / 16.0)) / (1.0 + luma);
                vec3 mapped = (luma > 1e-4) ? (lin709 * (mappedLuma / luma)) : vec3(0.0);
                return pow(clamp(mapped, 0.0, 1.0), vec3(1.0 / 2.2));
            }

            void easuSet(inout vec2 dir, inout float len, vec2 pp, bool biS, bool biT, bool biU, bool biV,
                         float lA, float lB, float lC, float lD, float lE) {
                float w = 0.0;
                if (biS) w = (1.0 - pp.x) * (1.0 - pp.y);
                if (biT) w = pp.x * (1.0 - pp.y);
                if (biU) w = (1.0 - pp.x) * pp.y;
                if (biV) w = pp.x * pp.y;

                float dc = lD - lC;
                float cb = lC - lB;
                float lenX = max(abs(dc), abs(cb));
                lenX = (lenX > 1e-4) ? (1.0 / lenX) : 0.0;
                float dirX = lD - lB;
                dir.x += dirX * w;
                lenX = clamp(abs(dirX) * lenX, 0.0, 1.0);
                len += (lenX * lenX) * w;

                float ec = lE - lC;
                float ca = lC - lA;
                float lenY = max(abs(ec), abs(ca));
                lenY = (lenY > 1e-4) ? (1.0 / lenY) : 0.0;
                float dirY = lE - lA;
                dir.y += dirY * w;
                lenY = clamp(abs(dirY) * lenY, 0.0, 1.0);
                len += (lenY * lenY) * w;
            }

            void easuTap(inout vec3 aC, inout float aW, vec2 off, vec2 dir, vec2 len, float lob, float clp, vec3 c) {
                vec2 v;
                v.x = (off.x * dir.x) + (off.y * dir.y);
                v.y = (off.x * (-dir.y)) + (off.y * dir.x);
                v *= len;
                float d2 = min(dot(v, v), clp);
                float wB = 0.4 * d2 - 1.0;
                float wA = lob * d2 - 1.0;
                wB = 1.5625 * (wB * wB) - 0.5625;
                float w = wB * (wA * wA);
                aC += c * w;
                aW += w;
            }

            void main() {
                vec2 invSrc = 1.0 / uSrcSize;
                vec2 pp = vStUv * uSrcSize - vec2(0.5);
                vec2 fp = floor(pp);
                pp -= fp;
                vec2 base = (fp + vec2(0.5)) * invSrc;

                vec3 b = texture2D(uTexture, clamp(base + vec2( 0.0, -1.0) * invSrc, vec2(0.0), vec2(1.0))).rgb;
                vec3 c = texture2D(uTexture, clamp(base + vec2( 1.0, -1.0) * invSrc, vec2(0.0), vec2(1.0))).rgb;
                vec3 e = texture2D(uTexture, clamp(base + vec2(-1.0,  0.0) * invSrc, vec2(0.0), vec2(1.0))).rgb;
                vec3 f = texture2D(uTexture, clamp(base + vec2( 0.0,  0.0) * invSrc, vec2(0.0), vec2(1.0))).rgb;
                vec3 g = texture2D(uTexture, clamp(base + vec2( 1.0,  0.0) * invSrc, vec2(0.0), vec2(1.0))).rgb;
                vec3 h = texture2D(uTexture, clamp(base + vec2( 2.0,  0.0) * invSrc, vec2(0.0), vec2(1.0))).rgb;
                vec3 i = texture2D(uTexture, clamp(base + vec2(-1.0,  1.0) * invSrc, vec2(0.0), vec2(1.0))).rgb;
                vec3 j = texture2D(uTexture, clamp(base + vec2( 0.0,  1.0) * invSrc, vec2(0.0), vec2(1.0))).rgb;
                vec3 k = texture2D(uTexture, clamp(base + vec2( 1.0,  1.0) * invSrc, vec2(0.0), vec2(1.0))).rgb;
                vec3 l = texture2D(uTexture, clamp(base + vec2( 2.0,  1.0) * invSrc, vec2(0.0), vec2(1.0))).rgb;
                vec3 n = texture2D(uTexture, clamp(base + vec2( 0.0,  2.0) * invSrc, vec2(0.0), vec2(1.0))).rgb;
                vec3 o = texture2D(uTexture, clamp(base + vec2( 1.0,  2.0) * invSrc, vec2(0.0), vec2(1.0))).rgb;

                float bL = lumaOf(b); float cL = lumaOf(c);
                float eL = lumaOf(e); float fL = lumaOf(f); float gL = lumaOf(g); float hL = lumaOf(h);
                float iL = lumaOf(i); float jL = lumaOf(j); float kL = lumaOf(k); float lL = lumaOf(l);
                float nL = lumaOf(n); float oL = lumaOf(o);

                vec2 dir = vec2(0.0);
                float len = 0.0;
                easuSet(dir, len, pp, true,  false, false, false, bL, eL, fL, gL, jL);
                easuSet(dir, len, pp, false, true,  false, false, cL, fL, gL, hL, kL);
                easuSet(dir, len, pp, false, false, true,  false, fL, iL, jL, kL, nL);
                easuSet(dir, len, pp, false, false, false, true,  gL, jL, kL, lL, oL);

                float dirR = dot(dir, dir);
                dir = (dirR < (1.0 / 32768.0)) ? vec2(1.0, 0.0) : (dir * inversesqrt(dirR));

                len *= 0.5;
                len *= len;
                float stretch = 1.0 / max(abs(dir.x), abs(dir.y));
                vec2 len2 = vec2(1.0 + (stretch - 1.0) * len, 1.0 - 0.5 * len);
                float lob = 0.5 + ((1.0 / 4.0 - 0.04) - 0.5) * len;
                float clp = 1.0 / lob;

                vec3 min4 = min(min(f, g), min(j, k));
                vec3 max4 = max(max(f, g), max(j, k));

                vec3 aC = vec3(0.0);
                float aW = 0.0;
                easuTap(aC, aW, vec2( 0.0, -1.0) - pp, dir, len2, lob, clp, b);
                easuTap(aC, aW, vec2( 1.0, -1.0) - pp, dir, len2, lob, clp, c);
                easuTap(aC, aW, vec2(-1.0,  0.0) - pp, dir, len2, lob, clp, e);
                easuTap(aC, aW, vec2( 0.0,  0.0) - pp, dir, len2, lob, clp, f);
                easuTap(aC, aW, vec2( 1.0,  0.0) - pp, dir, len2, lob, clp, g);
                easuTap(aC, aW, vec2( 2.0,  0.0) - pp, dir, len2, lob, clp, h);
                easuTap(aC, aW, vec2(-1.0,  1.0) - pp, dir, len2, lob, clp, i);
                easuTap(aC, aW, vec2( 0.0,  1.0) - pp, dir, len2, lob, clp, j);
                easuTap(aC, aW, vec2( 1.0,  1.0) - pp, dir, len2, lob, clp, k);
                easuTap(aC, aW, vec2( 2.0,  1.0) - pp, dir, len2, lob, clp, l);
                easuTap(aC, aW, vec2( 0.0,  2.0) - pp, dir, len2, lob, clp, n);
                easuTap(aC, aW, vec2( 1.0,  2.0) - pp, dir, len2, lob, clp, o);

                vec3 outCol = clamp(aC / max(aW, 1e-4), min4, max4);

                if (uEdgeRefine > 0.5) {
                    vec3 avg4 = (f + g + j + k) * 0.25;
                    float edgeWeight = smoothstep(0.02, 0.14, length(max4 - min4));
                    outCol = clamp(outCol + (outCol - avg4) * (0.28 * edgeWeight), min4, max4);
                }

                // Single HDR PQ + BT.2020 -> sRGB tone-mapping evaluation per pixel
                if (uHdrToneMap > 0.5) {
                    outCol = mapHdrToDisplay(outCol);
                }

                gl_FragColor = vec4(outCol, 1.0);
            }
        """

        private const val SCREEN_VERTEX_SHADER = """
            uniform mat4 uMvpMatrix;
            attribute vec3 aPosition;
            attribute vec2 aTexCoord;
            varying vec2 vTexCoord;
            void main() {
                gl_Position = uMvpMatrix * vec4(aPosition, 1.0);
                vTexCoord = aTexCoord;
            }
        """

        private const val RCAS_OPTICAL_FLOW_FRAGMENT_SHADER = """
            precision highp float;
            uniform sampler2D uCurrTex;
            uniform sampler2D uPrevTex;
            uniform sampler2D uHudTex;
            uniform vec2 uTexelSize;
            uniform float uSharpness;
            uniform float uVibrance;
            uniform float uInterpAlpha;
            uniform float uShowHud;
            varying vec2 vTexCoord;

            float lumaOf(vec3 c) {
                return dot(c, vec3(0.299, 0.587, 0.114));
            }

            vec3 sampleWithOpticalFlow(vec2 uv) {
                vec3 c1 = texture2D(uCurrTex, uv).rgb;
                if (uInterpAlpha <= 0.01) {
                    return c1;
                }
                vec3 c0 = texture2D(uPrevTex, uv).rgb;
                float rawDiff = length(c1 - c0);
                if (rawDiff < 0.008 || rawDiff > 0.36) {
                    return c1;
                }

                vec2 stepUv = uTexelSize * 2.0;
                float l1L = lumaOf(texture2D(uCurrTex, uv + vec2(-stepUv.x, 0.0)).rgb);
                float l1R = lumaOf(texture2D(uCurrTex, uv + vec2( stepUv.x, 0.0)).rgb);
                float l1U = lumaOf(texture2D(uCurrTex, uv + vec2(0.0, -stepUv.y)).rgb);
                float l1D = lumaOf(texture2D(uCurrTex, uv + vec2(0.0,  stepUv.y)).rgb);

                float l0L = lumaOf(texture2D(uPrevTex, uv + vec2(-stepUv.x, 0.0)).rgb);
                float l0R = lumaOf(texture2D(uPrevTex, uv + vec2( stepUv.x, 0.0)).rgb);
                float l0U = lumaOf(texture2D(uPrevTex, uv + vec2(0.0, -stepUv.y)).rgb);
                float l0D = lumaOf(texture2D(uPrevTex, uv + vec2(0.0,  stepUv.y)).rgb);

                float ix = 0.25 * ((l1R - l1L) + (l0R - l0L));
                float iy = 0.25 * ((l1D - l1U) + (l0D - l0U));
                float it = lumaOf(c1) - lumaOf(c0);

                float denom = ix * ix + iy * iy + 0.0045;
                vec2 flowPx = vec2(-it * ix, -it * iy) / denom;
                float mag = length(flowPx);
                if (mag > 4.5) {
                    flowPx *= (4.5 / mag);
                }
                vec2 flowUv = flowPx * stepUv;

                vec2 uvPrev = clamp(uv - flowUv * uInterpAlpha, vec2(0.001), vec2(0.999));
                vec2 uvCurr = clamp(uv + flowUv * (1.0 - uInterpAlpha), vec2(0.001), vec2(0.999));
                vec3 w0 = texture2D(uPrevTex, uvPrev).rgb;
                vec3 w1 = texture2D(uCurrTex, uvCurr).rgb;

                float warpErr = length(w1 - w0);
                float confidence = 1.0 - smoothstep(0.06, 0.20, warpErr);
                vec3 blended = mix(w0, w1, uInterpAlpha);
                return mix(c1, blended, confidence);
            }

            void main() {
                vec2 uv = vTexCoord;
                vec3 e = sampleWithOpticalFlow(uv);

                if (uSharpness > 0.005) {
                    vec3 b = texture2D(uCurrTex, uv + vec2(0.0, -uTexelSize.y)).rgb;
                    vec3 d = texture2D(uCurrTex, uv + vec2(-uTexelSize.x, 0.0)).rgb;
                    vec3 f = texture2D(uCurrTex, uv + vec2(uTexelSize.x, 0.0)).rgb;
                    vec3 h = texture2D(uCurrTex, uv + vec2(0.0, uTexelSize.y)).rgb;

                    float effSharp = (uInterpAlpha > 0.01) ? (uSharpness * 0.55) : uSharpness;
                    vec3 mn4 = min(min(b, d), min(f, h));
                    vec3 mx4 = max(max(b, d), max(f, h));

                    vec3 hitMin = min(mn4, e) / max(4.0 * mx4, vec3(1e-4));
                    vec3 hitMax = (1.0 - max(mx4, e)) / max(4.0 * mn4 - 4.0, vec3(-1e-4));
                    vec3 lobeRGB = max(-hitMin, hitMax);
                    float lobe = max(-0.1875, min(max(lobeRGB.r, max(lobeRGB.g, lobeRGB.b)), 0.0)) * effSharp;
                    e = clamp((lobe * (b + d + f + h) + e) / (4.0 * lobe + 1.0), 0.0, 1.0);
                }

                if (uVibrance > 0.005) {
                    float luma = dot(e, vec3(0.2126, 0.7152, 0.0722));
                    float boost = uVibrance * (1.0 - (max(e.r, max(e.g, e.b)) - min(e.r, min(e.g, e.b))));
                    e = clamp(mix(vec3(luma), e, 1.0 + boost), 0.0, 1.0);
                }

                if (uShowHud > 0.5) {
                    const vec2 hudMin = vec2(0.26, 0.916);
                    const vec2 hudMax = vec2(0.74, 0.974);
                    if (vTexCoord.x >= hudMin.x && vTexCoord.x <= hudMax.x &&
                        vTexCoord.y >= hudMin.y && vTexCoord.y <= hudMax.y) {
                        vec2 hUv = vec2(
                            (vTexCoord.x - hudMin.x) / (hudMax.x - hudMin.x),
                            1.0 - (vTexCoord.y - hudMin.y) / (hudMax.y - hudMin.y)
                        );
                        vec4 hud = texture2D(uHudTex, hUv);
                        e = mix(e, hud.rgb, hud.a);
                    }
                }

                gl_FragColor = vec4(e, 1.0);
            }
        """

        private const val SCREEN_DIRECT_VERTEX_SHADER = """
            uniform mat4 uMvpMatrix;
            uniform mat4 uStMatrix;
            attribute vec3 aPosition;
            attribute vec2 aTexCoord;
            varying vec2 vRawUv;
            varying vec2 vTexCoord;
            void main() {
                gl_Position = uMvpMatrix * vec4(aPosition, 1.0);
                vRawUv = aTexCoord;
                vTexCoord = (uStMatrix * vec4(aTexCoord, 0.0, 1.0)).xy;
            }
        """

        // Ultra-lean single-pass Snapdragon GSR / Edge-Adaptive CAS + single-evaluation calibrated PQ HDR
        private const val DIRECT_SGSR_FRAGMENT_SHADER = """
            #extension GL_OES_EGL_image_external : require
            precision highp float;
            uniform samplerExternalOES uTexture;
            uniform sampler2D uHudTex;
            uniform vec2 uTexelSize;
            uniform float uSharpness;
            uniform float uEdgeBoost;
            uniform float uHdrToneMap;
            uniform float uVibrance;
            uniform float uShowHud;
            varying vec2 vRawUv;
            varying vec2 vTexCoord;

            vec3 mapHdrToDisplay(vec3 pq) {
                const float m1 = 0.1593017578125;
                const float m2 = 78.84375;
                const float c1 = 0.8359375;
                const float c2 = 18.8515625;
                const float c3 = 18.6875;
                vec3 p = pow(max(pq, vec3(0.0)), vec3(1.0 / m2));
                vec3 num = max(p - vec3(c1), vec3(0.0));
                vec3 den = max(vec3(c2) - c3 * p, vec3(1e-5));
                vec3 lin2020 = pow(num / den, vec3(1.0 / m1)) * 44.44;
                const mat3 bt2020To709 = mat3(
                     1.6605, -0.1246, -0.0182,
                    -0.5876,  1.1329, -0.1006,
                    -0.0728, -0.0083,  1.1187
                );
                vec3 lin709 = max(bt2020To709 * lin2020, vec3(0.0));
                float luma = dot(lin709, vec3(0.2126, 0.7152, 0.0722));
                float mappedLuma = (luma * (1.0 + luma / 16.0)) / (1.0 + luma);
                vec3 mapped = (luma > 1e-4) ? (lin709 * (mappedLuma / luma)) : vec3(0.0);
                return pow(clamp(mapped, 0.0, 1.0), vec3(1.0 / 2.2));
            }

            void main() {
                vec3 e = texture2D(uTexture, vTexCoord).rgb;

                if (uSharpness > 0.005) {
                    vec3 b = texture2D(uTexture, vTexCoord + vec2(0.0, -uTexelSize.y)).rgb;
                    vec3 d = texture2D(uTexture, vTexCoord + vec2(-uTexelSize.x, 0.0)).rgb;
                    vec3 f = texture2D(uTexture, vTexCoord + vec2(uTexelSize.x, 0.0)).rgb;
                    vec3 h = texture2D(uTexture, vTexCoord + vec2(0.0, uTexelSize.y)).rgb;

                    vec3 mnRGB = min(min(min(d, e), min(f, b)), h);
                    vec3 mxRGB = max(max(max(d, e), max(f, b)), h);

                    // Contrast-Adaptive Sharpening in perceptual space with strict min/max anti-ringing
                    vec3 amp = sqrt(clamp(min(mnRGB, 1.0 - mxRGB) / max(mxRGB, vec3(1e-4)), 0.0, 1.0));
                    vec3 w = amp * (-1.0 / mix(8.0, 4.6, uSharpness));
                    vec3 sharp = clamp(((b + d + f + h) * w + e) / (1.0 + 4.0 * w), mnRGB, mxRGB);

                    if (uEdgeBoost > 0.5) {
                        // Subtle edge micro-contrast boost (SGSR-style) bounded strictly inside [mnRGB, mxRGB]
                        vec3 avg4 = (b + d + f + h) * 0.25;
                        float edgeMask = smoothstep(0.015, 0.12, length(mxRGB - mnRGB));
                        sharp = clamp(sharp + (sharp - avg4) * (0.18 * uSharpness * edgeMask), mnRGB, mxRGB);
                    }
                    e = sharp;
                }

                // Single HDR PQ + BT.2020 -> sRGB tone-mapping evaluation per pixel
                if (uHdrToneMap > 0.5) {
                    e = mapHdrToDisplay(e);
                }

                if (uVibrance > 0.005) {
                    float luma = dot(e, vec3(0.2126, 0.7152, 0.0722));
                    float boost = uVibrance * (1.0 - (max(e.r, max(e.g, e.b)) - min(e.r, min(e.g, e.b))));
                    e = clamp(mix(vec3(luma), e, 1.0 + boost), 0.0, 1.0);
                }

                if (uShowHud > 0.5) {
                    const vec2 hudMin = vec2(0.26, 0.916);
                    const vec2 hudMax = vec2(0.74, 0.974);
                    if (vRawUv.x >= hudMin.x && vRawUv.x <= hudMax.x &&
                        vRawUv.y >= hudMin.y && vRawUv.y <= hudMax.y) {
                        vec2 hUv = vec2(
                            (vRawUv.x - hudMin.x) / (hudMax.x - hudMin.x),
                            1.0 - (vRawUv.y - hudMin.y) / (hudMax.y - hudMin.y)
                        );
                        vec4 hud = texture2D(uHudTex, hUv);
                        e = mix(e, hud.rgb, hud.a);
                    }
                }

                gl_FragColor = vec4(e, 1.0);
            }
        """

        // Interactive 16:9 Spatial Cinema calibration & showcase shader for Demo Preview mode
        // Demonstrates live curvature, sharpening micro-contrast, HDR tone-mapping, and curved HUD without a console
        private const val DEMO_CINEMA_FRAGMENT_SHADER = """
            precision highp float;
            uniform sampler2D uHudTex;
            uniform float uTime;
            uniform float uSharpness;
            uniform float uHdrToneMap;
            uniform float uVibrance;
            uniform float uUpscaleMode;
            uniform float uShowHud;
            varying vec2 vTexCoord;

            float hash21(vec2 p) {
                p = fract(p * vec2(123.34, 456.21));
                p += dot(p, p + 45.32);
                return fract(p.x * p.y);
            }

            void main() {
                vec2 uv = vTexCoord;
                vec2 aspectUv = vec2((uv.x - 0.5) * 1.7778, uv.y - 0.5);

                // Deep nocturnal horizon gradient
                vec3 skyTop = vec3(0.025, 0.045, 0.115);
                vec3 skyMid = vec3(0.055, 0.115, 0.255);
                vec3 horizonGlow = vec3(0.09, 0.34, 0.68);
                vec3 col = mix(skyMid, skyTop, smoothstep(0.32, 0.95, uv.y));
                float hBand = exp(-abs(uv.y - 0.36) * 10.5);
                col += horizonGlow * hBand * 0.72;

                // Subtle sweeping aurora wave ribbons across upper cinema field
                float wave1 = sin(uv.x * 5.2 + uTime * 0.45 + sin(uv.y * 4.0) * 0.5);
                float ribbon1 = exp(-abs((uv.y - 0.64) - wave1 * 0.065) * 26.0);
                col += vec3(0.08, 0.58, 0.95) * ribbon1 * 0.52;

                float wave2 = cos(uv.x * 3.8 - uTime * 0.32 + uv.y * 2.5);
                float ribbon2 = exp(-abs((uv.y - 0.54) - wave2 * 0.055) * 30.0);
                col += vec3(0.42, 0.28, 0.96) * ribbon2 * 0.38;

                // Crisp central luminous spatial ring + drifting horizon sun
                float rDist = length(aspectUv - vec2(0.0, 0.06));
                float ring = exp(-abs(rDist - 0.21) * mix(55.0, 120.0, uSharpness));
                float coreGlow = exp(-rDist * 4.8);
                col += vec3(0.28, 0.72, 1.0) * ring * (0.85 + 0.35 * uUpscaleMode * 0.5);
                col += vec3(0.14, 0.42, 0.92) * coreGlow * 0.32;

                // Perspective spatial floor grid below horizon (y < 0.36)
                if (uv.y < 0.36) {
                    float depth = 0.38 - uv.y;
                    vec2 g = vec2((uv.x - 0.5) / max(depth, 0.025), 0.18 / max(depth, 0.025) + uTime * 0.65);
                    vec2 gf = abs(fract(g * 1.8) - 0.5);
                    float lineW = mix(0.032, 0.014, uSharpness);
                    float gx = smoothstep(lineW, 0.0, gf.x);
                    float gy = smoothstep(lineW, 0.0, gf.y);
                    float grid = max(gx, gy) * smoothstep(0.0, 0.26, depth) * (1.0 - smoothstep(0.28, 0.36, uv.y));
                    vec3 floorBase = mix(vec3(0.02, 0.03, 0.07), vec3(0.05, 0.10, 0.22), smoothstep(0.0, 0.36, uv.y));
                    col = floorBase + vec3(0.12, 0.68, 1.0) * grid * (0.55 + 0.45 * uSharpness);
                }

                // High-frequency sharpness calibration micro-bars in bottom-left & bottom-right corners
                vec2 cornerL = uv - vec2(0.045, 0.065);
                if (cornerL.x >= 0.0 && cornerL.x <= 0.14 && cornerL.y >= 0.0 && cornerL.y <= 0.085) {
                    float bars = 0.5 + 0.5 * sin(cornerL.x * 460.0);
                    float contrast = mix(0.18, 0.85, uSharpness);
                    float crisp = smoothstep(0.5 - (0.45 - 0.32 * uSharpness), 0.5 + (0.45 - 0.32 * uSharpness), bars);
                    col = mix(col, vec3(0.75, 0.88, 1.0) * (0.15 + crisp * contrast), 0.72);
                }

                // Crisp starfield above horizon
                if (uv.y > 0.38) {
                    vec2 starCell = floor(uv * vec2(120.0, 68.0));
                    float rnd = hash21(starCell);
                    if (rnd > 0.985) {
                        vec2 f = fract(uv * vec2(120.0, 68.0)) - 0.5;
                        float twinkle = 0.65 + 0.35 * sin(uTime * 2.5 + rnd * 60.0);
                        float star = exp(-dot(f, f) * mix(28.0, 72.0, uSharpness)) * twinkle;
                        col += vec3(0.82, 0.92, 1.0) * star;
                    }
                }

                // HDR Peak Filmic contrast boost when HDR tone-mapping toggle is active
                if (uHdrToneMap > 0.5) {
                    vec3 boosted = col * 1.48;
                    col = (boosted * (2.51 * boosted + 0.03)) / (boosted * (2.43 * boosted + 0.59) + 0.14);
                }

                // Subtle cinema screen bezel vignette
                float vig = smoothstep(0.0, 0.035, uv.x) * smoothstep(0.0, 0.035, 1.0 - uv.x) *
                            smoothstep(0.0, 0.05, uv.y) * smoothstep(0.0, 0.05, 1.0 - uv.y);
                col *= mix(0.62, 1.0, vig);

                if (uVibrance > 0.005) {
                    float luma = dot(col, vec3(0.2126, 0.7152, 0.0722));
                    col = clamp(mix(vec3(luma), col, 1.0 + uVibrance * 1.2), 0.0, 1.0);
                }

                if (uShowHud > 0.5) {
                    const vec2 hudMin = vec2(0.22, 0.916);
                    const vec2 hudMax = vec2(0.78, 0.974);
                    if (vTexCoord.x >= hudMin.x && vTexCoord.x <= hudMax.x &&
                        vTexCoord.y >= hudMin.y && vTexCoord.y <= hudMax.y) {
                        vec2 hUv = vec2(
                            (vTexCoord.x - hudMin.x) / (hudMax.x - hudMin.x),
                            1.0 - (vTexCoord.y - hudMin.y) / (hudMax.y - hudMin.y)
                        );
                        vec4 hud = texture2D(uHudTex, hUv);
                        col = mix(col, hud.rgb, hud.a);
                    }
                }

                gl_FragColor = vec4(clamp(col, 0.0, 1.0), 1.0);
            }
        """
    }
}
