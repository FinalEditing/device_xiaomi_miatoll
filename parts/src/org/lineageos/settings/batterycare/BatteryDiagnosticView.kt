/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.settings.batterycare

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import kotlin.math.abs
import kotlin.math.min
import org.lineageos.settings.R

/**
 * Live Material 3 Expressive canvas visualizer for Battery Care & Diagnostics.
 *
 * Renders a split diagnostic dashboard:
 * - Left: Animated circular health / progress gauge ring with semantic status color.
 * - Right: Live scrolling current (mA) waveform trace with zero-line reference so users can
 *   visually spot unstable / fake charging jitter vs steady fast charging.
 */
class BatteryDiagnosticView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    enum class VisualStatus {
        HEALTHY,
        WARNING,
        DANGER,
        ACTIVE_TEST,
    }

    private val primaryColor = context.getColor(R.color.settingslib_materialColorPrimary)
    private val tertiaryColor = context.getColor(R.color.settingslib_materialColorTertiary)
    private val trackColor = context.getColor(R.color.settingslib_materialColorOutlineVariant)
    private val onSurfaceColor = context.getColor(R.color.settingslib_materialColorOnSurface)
    private val onSurfaceVarColor = context.getColor(R.color.settingslib_materialColorOnSurfaceVariant)
    private val healthyColor = Color.parseColor("#2E9E5B")
    private val warningColor = Color.parseColor("#E39A17")
    private val dangerColor = Color.parseColor("#D9423E")

    private val ringTrackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = dp(7f)
        color = trackColor
        alpha = 120
    }

    private val ringProgressPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = dp(7f)
        color = primaryColor
    }

    private val centerValuePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = onSurfaceColor
        textSize = sp(18f)
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }

    private val centerLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = onSurfaceVarColor
        textSize = sp(10f)
        textAlign = Paint.Align.CENTER
    }

    private val axisPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1f)
        color = trackColor
        alpha = 115
    }

    private val waveGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        strokeWidth = dp(6f)
        color = primaryColor
        alpha = 38
    }

    private val wavePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        strokeWidth = dp(2.4f)
        color = primaryColor
    }

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = primaryColor
    }

    private val ringRect = RectF()
    private val wavePath = Path()
    private val fillPath = Path()

    private val maxHistory = 36
    private val currentHistoryMa = ArrayDeque<Int>(maxHistory)

    private var ringFraction: Float = 0.85f
    private var ringValueText: String = "--%"
    private var ringLabelText: String = ""
    private var status: VisualStatus = VisualStatus.HEALTHY

    fun updateLiveSample(
        ringProgress: Float,
        ringText: String,
        ringSubLabel: String,
        currentMa: Int?,
        visualStatus: VisualStatus,
    ) {
        ringFraction = ringProgress.coerceIn(0f, 1f)
        ringValueText = ringText
        ringLabelText = ringSubLabel
        status = visualStatus

        if (currentMa != null) {
            if (currentHistoryMa.size >= maxHistory) {
                currentHistoryMa.removeFirst()
            }
            currentHistoryMa.addLast(currentMa)
        }
        invalidate()
    }

    fun resetWaveform() {
        currentHistoryMa.clear()
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val accent = when (status) {
            VisualStatus.HEALTHY -> healthyColor
            VisualStatus.WARNING -> warningColor
            VisualStatus.DANGER -> dangerColor
            VisualStatus.ACTIVE_TEST -> primaryColor
        }
        ringProgressPaint.color = accent
        wavePaint.color = accent
        waveGlowPaint.color = withAlpha(accent, 42)
        dotPaint.color = accent

        val isRtl = layoutDirection == LAYOUT_DIRECTION_RTL
        val ringDiameter = min(h - dp(12f), w * 0.34f).coerceAtLeast(dp(64f))
        val ringRadius = ringDiameter / 2f
        val ringCx = if (isRtl) w - dp(12f) - ringRadius else dp(12f) + ringRadius
        val ringCy = h / 2f

        // 1. Draw circular diagnostic ring
        ringRect.set(
            ringCx - ringRadius + dp(4f),
            ringCy - ringRadius + dp(4f),
            ringCx + ringRadius - dp(4f),
            ringCy + ringRadius - dp(4f),
        )
        canvas.drawArc(ringRect, 135f, 270f, false, ringTrackPaint)
        canvas.drawArc(ringRect, 135f, 270f * ringFraction, false, ringProgressPaint)

        val valueY = ringCy + (centerValuePaint.textSize * 0.28f)
        canvas.drawText(ringValueText, ringCx, valueY, centerValuePaint)
        if (ringLabelText.isNotEmpty()) {
            canvas.drawText(ringLabelText, ringCx, valueY + dp(15f), centerLabelPaint)
        }

        // 2. Draw live current waveform trace
        val waveLeft = if (isRtl) dp(10f) else ringCx + ringRadius + dp(16f)
        val waveRight = if (isRtl) ringCx - ringRadius - dp(16f) else w - dp(10f)
        val waveWidth = (waveRight - waveLeft).coerceAtLeast(dp(40f))
        val topY = dp(14f)
        val bottomY = h - dp(14f)
        val midY = (topY + bottomY) / 2f
        val halfSpan = (bottomY - topY) / 2f

        // Zero-current horizontal axis + upper/lower guides
        canvas.drawLine(waveLeft, midY, waveRight, midY, axisPaint)
        axisPaint.alpha = 55
        canvas.drawLine(waveLeft, topY, waveRight, topY, axisPaint)
        canvas.drawLine(waveLeft, bottomY, waveRight, bottomY, axisPaint)
        axisPaint.alpha = 115

        if (currentHistoryMa.isEmpty()) return

        // Auto-scale vertical axis to keep both 300 mA discharge and 5500 mA turbo charge crisp
        val maxAbs = currentHistoryMa.maxOf { abs(it) }.coerceAtLeast(1000).toFloat() * 1.15f
        val count = currentHistoryMa.size
        val stepX = waveWidth / (maxHistory - 1).coerceAtLeast(1)
        val startIdx = maxHistory - count

        wavePath.reset()
        fillPath.reset()
        var firstX = waveLeft
        var lastX = waveLeft
        var lastY = midY

        for (i in 0 until count) {
            val sample = currentHistoryMa[i].toFloat()
            val x = waveLeft + (startIdx + i) * stepX
            val normalized = (sample / maxAbs).coerceIn(-1f, 1f)
            val y = midY - (normalized * halfSpan)
            if (i == 0) {
                firstX = x
                wavePath.moveTo(x, y)
                fillPath.moveTo(x, midY)
                fillPath.lineTo(x, y)
            } else {
                wavePath.lineTo(x, y)
                fillPath.lineTo(x, y)
            }
            lastX = x
            lastY = y
        }
        fillPath.lineTo(lastX, midY)
        fillPath.close()

        fillPaint.shader = LinearGradient(
            0f,
            topY,
            0f,
            bottomY,
            intArrayOf(
                withAlpha(accent, 48),
                withAlpha(tertiaryColor, 10),
                withAlpha(accent, 36),
            ),
            floatArrayOf(0f, 0.5f, 1f),
            Shader.TileMode.CLAMP,
        )
        if (count >= 2) {
            canvas.drawPath(fillPath, fillPaint)
            canvas.drawPath(wavePath, waveGlowPaint)
            canvas.drawPath(wavePath, wavePaint)
        } else {
            canvas.drawLine(firstX, lastY, waveRight, lastY, wavePaint)
        }
        canvas.drawCircle(lastX, lastY, dp(3.6f), dotPaint)
    }

    private fun dp(value: Float): Float = value * resources.displayMetrics.density
    private fun sp(value: Float): Float = value * resources.displayMetrics.scaledDensity
    private fun withAlpha(color: Int, alpha: Int): Int =
        (color and 0x00FFFFFF) or ((alpha.coerceIn(0, 255)) shl 24)
}
