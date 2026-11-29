/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.settings.antiflicker

import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import kotlin.math.sin
import org.lineageos.settings.R

/**
 * Custom Material 3 Expressive comparison graphic visualizing backlight current stability:
 * Regular mode (low-duty CABC/PWM ripple in dim conditions) vs Low Light (flat DC backlight current).
 */
class AntiFlickerWaveformView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    private var mode: AntiFlickerMode = AntiFlickerMode.REGULAR
    private var thresholdPct: Int = AntiFlickerNode.THRESHOLD_PCT_DEFAULT

    private val density = resources.displayMetrics.density

    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
        color = context.getColor(R.color.settingslib_materialColorOutlineVariant)
        alpha = 110
    }

    private val thresholdPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * density
        pathEffect = DashPathEffect(floatArrayOf(5f * density, 4f * density), 0f)
        color = context.getColor(R.color.settingslib_materialColorTertiary)
    }

    private val zoneFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = context.getColor(R.color.settingslib_materialColorPrimaryContainer)
        alpha = 95
    }

    private val wavePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.8f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val waveSecondaryPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
        strokeCap = Paint.Cap.ROUND
        color = context.getColor(R.color.settingslib_materialColorOutline)
        alpha = 140
    }

    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 10.5f * resources.displayMetrics.scaledDensity
        color = context.getColor(R.color.settingslib_materialColorOnSurfaceVariant)
        isFakeBoldText = true
    }

    private val wavePath = Path()
    private val secondaryPath = Path()
    private val frameRect = RectF()

    fun setState(mode: AntiFlickerMode, thresholdPct: Int) {
        if (this.mode != mode || this.thresholdPct != thresholdPct) {
            this.mode = mode
            this.thresholdPct = thresholdPct.coerceIn(
                AntiFlickerNode.THRESHOLD_PCT_MIN,
                AntiFlickerNode.THRESHOLD_PCT_MAX,
            )
            invalidate()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        val padH = 10f * density
        val padTop = 18f * density
        val padBottom = 16f * density
        val left = padH
        val right = (width - padH).coerceAtLeast(left + 1f)
        val top = padTop
        val bottom = (height - padBottom).coerceAtLeast(top + 1f)
        val w = right - left
        val h = bottom - top

        // Highlight low-light region on the left of the brightness axis (0%..threshold%)
        val frac = ((thresholdPct.toFloat() / 100f).coerceIn(0.1f, 0.55f))
        val cutoffX = left + w * frac

        frameRect.set(left, top, cutoffX, bottom)
        canvas.drawRoundRect(frameRect, 10f * density, 10f * density, zoneFillPaint)

        // Horizontal reference guides (0%, 50%, 100% current)
        for (i in 0..2) {
            val y = top + (h * i / 2f)
            canvas.drawLine(left, y, right, y, gridPaint)
        }

        // Threshold dashed marker line
        canvas.drawLine(cutoffX, top - 4f * density, cutoffX, bottom + 2f * density, thresholdPaint)

        val steps = 96
        wavePath.reset()
        secondaryPath.reset()

        val floorY = bottom - h * (0.28f + 0.35f * frac)
        val topY = top + h * 0.12f

        for (i in 0..steps) {
            val t = i / steps.toFloat()
            val x = left + w * t

            // Regular curve (modulated low-brightness ripple below ~30%, ramping to top)
            val baseLinearY = bottom - h * (0.14f + 0.74f * t)
            val rippleAmp = if (t < frac + 0.12f) {
                h * 0.10f * (1f - (t / (frac + 0.12f))).coerceIn(0f, 1f)
            } else {
                0f
            }
            val ripple = sin(t * 68.0).toFloat() * rippleAmp
            val regY = (baseLinearY + ripple).coerceIn(topY, bottom - 2f * density)

            // Low-light DC curve: flat flicker-free hardware floor inside [0..threshold], then merges seamlessly
            val dcY = if (x <= cutoffX) {
                floorY
            } else {
                val u = ((x - cutoffX) / (right - cutoffX).coerceAtLeast(1f)).coerceIn(0f, 1f)
                floorY - (floorY - topY) * u
            }

            val primaryY = if (mode == AntiFlickerMode.LOW_LIGHT) dcY else regY
            val mutedY = if (mode == AntiFlickerMode.LOW_LIGHT) regY else dcY

            if (i == 0) {
                wavePath.moveTo(x, primaryY)
                secondaryPath.moveTo(x, mutedY)
            } else {
                wavePath.lineTo(x, primaryY)
                secondaryPath.lineTo(x, mutedY)
            }
        }

        wavePaint.color = if (mode == AntiFlickerMode.LOW_LIGHT) {
            context.getColor(R.color.settingslib_materialColorPrimary)
        } else {
            context.getColor(R.color.settingslib_materialColorSecondary)
        }

        canvas.drawPath(secondaryPath, waveSecondaryPaint)
        canvas.drawPath(wavePath, wavePaint)

        // Subtle axis label indicating threshold percentage
        val badgeText = "${thresholdPct}%"
        canvas.drawText(
            badgeText,
            (cutoffX + 5f * density).coerceAtMost(right - 28f * density),
            top + 11f * density,
            labelPaint,
        )

        // Axis min/max annotations
        canvas.drawText("0%", left, bottom + 12f * density, labelPaint)
        val maxText = "100%"
        val maxWidth = labelPaint.measureText(maxText)
        canvas.drawText(maxText, (right - maxWidth).coerceAtLeast(left), bottom + 12f * density, labelPaint)
    }
}
