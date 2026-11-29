/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.settings.clearspeaker

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View
import kotlin.math.min
import kotlin.math.sin
import org.lineageos.settings.R

/**
 * Animated concentric acoustic pulse visualizer for the Clear Speaker hero card.
 * Only schedules animation frames while actively cleaning to stay zero-overhead when idle.
 */
class SpeakerWaveView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }

    private val corePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val pulseColor = context.getColor(R.color.settingslib_materialColorPrimary)
    private val sweepColor = context.getColor(R.color.settingslib_materialColorTertiary)
    private val idleRingColor = context.getColor(R.color.settingslib_materialColorOutlineVariant)

    private var active = false
    private var sweepStage = false
    private var envelopeLevel = 0f
    private var currentHz = 0f
    private var startTimeMs = 0L

    fun updateState(
        isRunning: Boolean,
        isSweepStage: Boolean,
        envelope: Float,
        freqHz: Float,
    ) {
        val wasActive = active
        active = isRunning
        sweepStage = isSweepStage
        envelopeLevel = envelope.coerceIn(0f, 1f)
        currentHz = freqHz
        if (isRunning && !wasActive) {
            startTimeMs = SystemClock.uptimeMillis()
        }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width * 0.5f
        val cy = height * 0.5f
        val maxRadius = min(width, height) * 0.48f
        val baseRadius = maxRadius * 0.44f
        if (maxRadius <= 0f) return

        val density = resources.displayMetrics.density

        if (!active) {
            corePaint.color = idleRingColor
            corePaint.alpha = 32
            canvas.drawCircle(cx, cy, baseRadius, corePaint)

            ringPaint.color = idleRingColor
            ringPaint.strokeWidth = 1.5f * density
            ringPaint.alpha = 90
            canvas.drawCircle(cx, cy, maxRadius * 0.72f, ringPaint)
            ringPaint.alpha = 45
            canvas.drawCircle(cx, cy, maxRadius * 0.92f, ringPaint)
            return
        }

        val now = SystemClock.uptimeMillis()
        val elapsedSec = (now - startTimeMs) / 1000f
        val accent = if (sweepStage) sweepColor else pulseColor
        val cycleSpeed = if (sweepStage) 1.55f else 1.15f

        // Core glowing halo pulsing with acoustic amplitude envelope
        val coreBoost = 1f + 0.08f * envelopeLevel
        corePaint.color = accent
        corePaint.alpha = (40 + 46 * envelopeLevel).toInt()
        canvas.drawCircle(cx, cy, baseRadius * coreBoost, corePaint)

        // Concentric expanding ripple rings
        for (i in 0 until RING_COUNT) {
            val phase = ((elapsedSec * cycleSpeed) + i.toFloat() / RING_COUNT) % 1f
            val radius = baseRadius + (maxRadius - baseRadius) * phase
            val fade = (1f - phase) * (0.45f + 0.55f * envelopeLevel)
            val freqRipple = 1f + 0.2f * sin(phase * 6.283f + (currentHz * 0.002f))

            ringPaint.color = accent
            ringPaint.strokeWidth = (2.8f - 1.6f * phase) * density * freqRipple
            ringPaint.alpha = (fade * 190f).toInt().coerceIn(0, 255)
            canvas.drawCircle(cx, cy, radius, ringPaint)
        }

        postInvalidateOnAnimation()
    }

    companion object {
        private const val RING_COUNT = 3
    }
}
