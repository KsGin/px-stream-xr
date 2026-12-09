package com.pico.ps5stream.render

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.view.Surface
import com.pico.spatial.core.ecs.BoundingBox
import com.pico.spatial.core.ecs.resource.MeshResource
import com.pico.spatial.core.ecs.resource.MeshVertexAttribute
import com.pico.spatial.core.ecs.resource.MeshVertexAttributeType
import com.pico.spatial.core.ecs.resource.RawMesh
import com.pico.spatial.core.ecs.resource.RawMeshDescriptorBuilder
import com.pico.spatial.core.ecs.resource.RawMeshStreamAttribute
import com.pico.spatial.core.ecs.resource.RawMeshStreamLayout
import com.pico.spatial.core.math.Vector3
import java.nio.ByteBuffer
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Dynamic physical 3D curved cylindrical 16:9 cinema screen mesh for PICO Spatial SDK [VideoComponent].
 *
 * - Center of the curved screen sits at local origin `(0, 0, 0)`.
 * - Left and right edges wrap forward (`+Z`) toward the viewer around a vertical cylinder axis,
 *   providing true physical panoramic IMAX immersion at 90Hz with real stereo depth.
 * - Supports zero-allocation real-time width & curvature updates via [updateGeometry].
 */
internal class CurvedCinemaMesh(
    initialWidthMeters: Float = DEFAULT_WIDTH_METERS,
    initialSweepDegrees: Float = DEFAULT_SWEEP_DEGREES
) {
    val meshResource: MeshResource

    private var lastWidthMeters: Float = -1f
    private var lastSweepDegrees: Float = -1f

    private val cols = GRID_COLS
    private val rows = GRID_ROWS
    private val vertexCount = (cols + 1) * (rows + 1)
    private val indexCount = cols * rows * 6

    init {
        meshResource = buildDynamicMesh(initialWidthMeters, initialSweepDegrees)
        lastWidthMeters = initialWidthMeters
        lastSweepDegrees = initialSweepDegrees
    }

    fun updateGeometry(widthMeters: Float, sweepDegrees: Float) {
        val clampedWidth = widthMeters.coerceIn(MIN_WIDTH_METERS, MAX_WIDTH_METERS)
        val clampedSweep = sweepDegrees.coerceIn(MIN_SWEEP_DEGREES, MAX_SWEEP_DEGREES)
        if (kotlin.math.abs(clampedWidth - lastWidthMeters) < 0.005f &&
            kotlin.math.abs(clampedSweep - lastSweepDegrees) < 0.1f
        ) {
            return
        }
        lastWidthMeters = clampedWidth
        lastSweepDegrees = clampedSweep
        meshResource.updateRawMeshVertexBuffer(0) { buf ->
            fillCylindricalVertices(buf, clampedWidth, clampedSweep)
            true
        }
    }

    fun close() {
        try {
            meshResource.close()
        } catch (_: Exception) {
        }
    }

    private fun buildDynamicMesh(widthMeters: Float, sweepDegrees: Float): MeshResource {
        val desc = RawMeshDescriptorBuilder()
            .streamLayout(RawMeshStreamLayout(bufferSlot = 0, baseOffset = 0, stride = STRIDE))
            .streamAttribute(
                RawMeshStreamAttribute(
                    MeshVertexAttribute.POSITION,
                    MeshVertexAttributeType.FLOAT3,
                    false,
                    OFF_POS,
                    0
                )
            )
            .streamAttribute(
                RawMeshStreamAttribute(
                    MeshVertexAttribute.NORMAL,
                    MeshVertexAttributeType.FLOAT3,
                    false,
                    OFF_NRM,
                    0
                )
            )
            .streamAttribute(
                RawMeshStreamAttribute(
                    MeshVertexAttribute.UV0,
                    MeshVertexAttributeType.FLOAT2,
                    false,
                    OFF_UV,
                    0
                )
            )
            .vertexCount(vertexCount)
            .indexCount(indexCount)
            .isDynamic(true)
            // Generous fixed bounds covering max screen width & deep wrap-around curvature so frustum
            // culling never clips the edges when resizing or curving live.
            .boundingBox(BoundingBox(center = Vector3(0f, 0f, 1.0f), halfExtent = Vector3(3.6f, 2.2f, 2.6f)))
            .addSubMesh(0, indexCount, 0, "panoramic_cinema")
            .build()

        val rawMesh = RawMesh.create(desc)
        rawMesh.populateIndicesBuffer { buf ->
            val strideCols = cols + 1
            for (r in 0 until rows) {
                for (c in 0 until cols) {
                    val i00 = (r * strideCols + c).toShort()
                    val i10 = (r * strideCols + c + 1).toShort()
                    val i01 = ((r + 1) * strideCols + c).toShort()
                    val i11 = ((r + 1) * strideCols + c + 1).toShort()
                    // CCW winding when viewed from +Z (inward facing viewer)
                    buf.putShort(i00)
                    buf.putShort(i10)
                    buf.putShort(i11)

                    buf.putShort(i00)
                    buf.putShort(i11)
                    buf.putShort(i01)
                }
            }
            true
        }
        rawMesh.populateVertexBuffer(0) { buf ->
            fillCylindricalVertices(
                buf,
                widthMeters.coerceIn(MIN_WIDTH_METERS, MAX_WIDTH_METERS),
                sweepDegrees.coerceIn(MIN_SWEEP_DEGREES, MAX_SWEEP_DEGREES)
            )
            true
        }
        return MeshResource.createWithRawMesh(rawMesh, "PXPanoramicCurvedCinema")
    }

    private fun fillCylindricalVertices(buf: ByteBuffer, widthMeters: Float, sweepDegrees: Float) {
        val heightMeters = widthMeters * (9f / 16f)
        val sweepRad = (sweepDegrees * PI / 180.0).toFloat()
        val curved = sweepRad > 0.01f
        val radius = if (curved) widthMeters / sweepRad else 0f

        var idx = 0
        for (r in 0..rows) {
            val v = r.toFloat() / rows.toFloat() // 0 = bottom, 1 = top (matches SDK VideoComponent convention)
            val y = (v - 0.5f) * heightMeters
            for (c in 0..cols) {
                val u = c.toFloat() / cols.toFloat() // 0 = left, 1 = right
                val x: Float
                val z: Float
                val nx: Float
                val nz: Float
                if (curved) {
                    val theta = (u - 0.5f) * sweepRad
                    val s = sin(theta)
                    val cs = cos(theta)
                    x = radius * s
                    // Edges curve forward (+Z) wrapping gently around the viewer
                    z = radius * (1f - cs)
                    nx = -s
                    nz = cs
                } else {
                    x = (u - 0.5f) * widthMeters
                    z = 0f
                    nx = 0f
                    nz = 1f
                }

                val o = idx * STRIDE
                buf.putFloat(o + OFF_POS, x)
                buf.putFloat(o + OFF_POS + 4, y)
                buf.putFloat(o + OFF_POS + 8, z)
                buf.putFloat(o + OFF_NRM, nx)
                buf.putFloat(o + OFF_NRM + 4, 0f)
                buf.putFloat(o + OFF_NRM + 8, nz)
                buf.putFloat(o + OFF_UV, u)
                buf.putFloat(o + OFF_UV + 4, v)
                idx++
            }
        }
    }

    companion object {
        const val MIN_WIDTH_METERS = 2.6f
        const val MAX_WIDTH_METERS = 5.6f
        const val DEFAULT_WIDTH_METERS = 4.2f

        const val MIN_SWEEP_DEGREES = 0f
        const val MAX_SWEEP_DEGREES = 85f
        const val DEFAULT_SWEEP_DEGREES = 56f

        const val MIN_DISTANCE_METERS = 2.2f
        const val MAX_DISTANCE_METERS = 4.6f
        const val DEFAULT_DISTANCE_METERS = 3.2f

        private const val GRID_COLS = 48
        private const val GRID_ROWS = 8
        private const val STRIDE = 32
        private const val OFF_POS = 0
        private const val OFF_NRM = 12
        private const val OFF_UV = 24

        /**
         * Renders a clean 1920x1080 dark cinema calibration frame onto a [Surface] ONLY during
         * offline DemoPreview mode (never called when Chiaki MediaCodec owns the surface).
         */
        fun drawDemoPreviewCard(surface: Surface) {
            if (!surface.isValid) return
            var canvas: Canvas? = null
            try {
                canvas = surface.lockHardwareCanvas()
                val w = canvas.width.toFloat().coerceAtLeast(1920f)
                val h = canvas.height.toFloat().coerceAtLeast(1080f)

                val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    shader = LinearGradient(
                        0f, 0f, w, h,
                        intArrayOf(
                            Color.rgb(8, 13, 26),
                            Color.rgb(16, 26, 52),
                            Color.rgb(9, 14, 28)
                        ),
                        floatArrayOf(0f, 0.5f, 1f),
                        Shader.TileMode.CLAMP
                    )
                }
                canvas.drawRect(0f, 0f, w, h, bgPaint)

                val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.argb(46, 120, 175, 255)
                    strokeWidth = 2f
                    style = Paint.Style.STROKE
                }
                for (i in 1..11) {
                    val x = w * i / 12f
                    canvas.drawLine(x, 0f, x, h, gridPaint)
                }
                for (j in 1..5) {
                    val y = h * j / 6f
                    canvas.drawLine(0f, y, w, y, gridPaint)
                }

                val framePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.argb(120, 90, 165, 255)
                    strokeWidth = 6f
                    style = Paint.Style.STROKE
                }
                canvas.drawRoundRect(RectF(36f, 36f, w - 36f, h - 36f), 28f, 28f, framePaint)

                val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.WHITE
                    textSize = 92f
                    textAlign = Paint.Align.CENTER
                    typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
                }
                val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.argb(200, 188, 212, 248)
                    textSize = 42f
                    textAlign = Paint.Align.CENTER
                    typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
                }
                canvas.drawText("PX 串流 · 全景环绕巨幕", w * 0.5f, h * 0.46f, titlePaint)
                canvas.drawText("可点击下方悬浮条实时调节屏幕尺寸、环绕弧度与暗场环境", w * 0.5f, h * 0.56f, subPaint)
            } catch (_: Exception) {
            } finally {
                if (canvas != null) {
                    try {
                        surface.unlockCanvasAndPost(canvas)
                    } catch (_: Exception) {
                    }
                }
            }
        }
    }
}
