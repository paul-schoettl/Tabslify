package com.tabslify.widget

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import androidx.core.graphics.createBitmap
import androidx.core.graphics.toColorInt
import kotlin.math.cos
import kotlin.math.sin

object UsageRingRenderer {

    private const val SIZE = 128

    private val track = "#33FFFFFF".toColorInt()
    private val inRange = "#22C55E".toColorInt()
    private val warn = "#F59E0B".toColorInt()
    private val over = "#EF4444".toColorInt()
    private val muted = "#66FFFFFF".toColorInt()
    private val paceEdge = "#99000000".toColorInt()
    private val paceLine = "#FFFFFFFF".toColorInt()

    fun render(ring: UsageRing): Bitmap {
        val bitmap = createBitmap(SIZE, SIZE)
        val canvas = Canvas(bitmap)
        val stroke = SIZE / 9f
        val inset = stroke / 2f + SIZE / 80f
        val bounds = RectF(inset, inset, SIZE - inset, SIZE - inset)
        val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = stroke
        }
        strokePaint.color = track
        canvas.drawArc(bounds, 0f, 360f, false, strokePaint)

        val center = SIZE / 2f
        when (ring.state) {
            RingState.DATA, RingState.STALE -> {
                strokePaint.strokeCap = Paint.Cap.ROUND
                strokePaint.color = when {
                    ring.pct >= 100.0 -> over
                    ring.overPace -> warn
                    else -> inRange
                }
                canvas.drawArc(bounds, -90f, arcSweep(ring.pct), false, strokePaint)
                ring.pacePct?.let { pace -> drawPaceTick(canvas, center, bounds, pace) }
            }

            RingState.MISSING, RingState.EXPIRED, RingState.BLOCKED, RingState.ERROR -> {
                strokePaint.strokeCap = Paint.Cap.ROUND
                strokePaint.color = muted
                canvas.drawArc(bounds, -90f, 96f, false, strokePaint)
            }
        }

        if (ring.state == RingState.STALE) {
            val veil = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = "#66000000".toColorInt() }
            canvas.drawCircle(center, center, center, veil)
        }
        return bitmap
    }

    private fun arcSweep(pct: Double): Float = (pct.coerceIn(0.0, 100.0) * 3.6).toFloat()

    private fun drawPaceTick(canvas: Canvas, center: Float, bounds: RectF, pacePct: Double) {
        val theta = Math.toRadians((arcSweep(pacePct) - 90.0))
        val cosTheta = cos(theta).toFloat()
        val sinTheta = sin(theta).toFloat()
        val radius = bounds.width() / 2f
        val innerRadius = radius - SIZE / 16f
        val outerRadius = radius + SIZE / 28f
        val startX = center + innerRadius * cosTheta
        val startY = center + innerRadius * sinTheta
        val endX = center + outerRadius * cosTheta
        val endY = center + outerRadius * sinTheta
        val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = paceEdge
            strokeWidth = SIZE / 14f
            strokeCap = Paint.Cap.ROUND
        }
        val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = paceLine
            strokeWidth = SIZE / 26f
            strokeCap = Paint.Cap.ROUND
        }
        canvas.drawLine(startX, startY, endX, endY, edge)
        canvas.drawLine(startX, startY, endX, endY, line)
    }
}
