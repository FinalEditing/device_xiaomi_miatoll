/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.settings.haptics

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import android.view.animation.DecelerateInterpolator
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin
import org.lineageos.settings.R

/**
 * Animated Material 3 damped LRA harmonic waveform visualizer.
 *
 * Amplitude reflects Master Gain × active intensity; ring-down damping envelope visually
 * tightens as Active Braking Cycles (`cont_num_brk`) increase.
 */
class HapticsWaveformView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    private val primaryColor = context.getColor(R.color.settingslib_materialColorPrimary)
    private val secondaryColor = context.getColor(R.color.settingslib_materialColorTertiary)
    private val trackColor = context.getColor(R.color.settingslib_materialColorOutlineVariant)

    private val baselinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1f)
        color = trackColor
        alpha = 110
    }

    private val envelopePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1.25f)
        color = secondaryColor
        alpha = 90
    }

    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        strokeWidth = dp(7f)
        color = primaryColor
        alpha = 42
    }

    private val wavePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        strokeWidth = dp(2.6f)
        color = primaryColor
    }

    private val wavePath = Path()
    private val upperEnvPath = Path()
    private val lowerEnvPath = Path()

    private var masterEnabled: Boolean = true
    private var amplitudeFraction: Float = 0.75f
    private var brakeCycles: Int = 3
    private var pulseEnergy: Float = 0f
    private var phaseOffset: Float = 0f

    private var pulseAnimator: ValueAnimator? = null

    fun setMotorParameters(enabled: Boolean, amplitude: Float, brake: Int) {
        masterEnabled = enabled
        amplitudeFraction = amplitude.coerceIn(0f, 1.35f)
        brakeCycles = brake.coerceIn(0, 7)
        invalidate()
    }

    fun triggerPulse(strength: Float = amplitudeFraction) {
        pulseAnimator?.cancel()
        val peak = strength.coerceIn(0.25f, 1.4f)
        pulseAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 680L
            interpolator = DecelerateInterpolator(1.3f)
            addUpdateListener { anim ->
                val t = anim.animatedValue as Float
                pulseEnergy = peak * (1f - t)
                phaseOffset = t * (4.5f * PI.toFloat())
                invalidate()
            }
            start()
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w > 0) {
            wavePaint.shader = LinearGradient(
                0f,
                0f,
                w.toFloat(),
                0f,
                intArrayOf(
                    withAlpha(primaryColor, 55),
                    primaryColor,
                    secondaryColor,
                    primaryColor,
                    withAlpha(primaryColor, 55),
                ),
                floatArrayOf(0f, 0.25f, 0.5f, 0.75f, 1f),
                Shader.TileMode.CLAMP,
            )
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val padX = dp(8f)
        val usableW = (w - padX * 2f).coerceAtLeast(1f)
        val centerY = h / 2f
        val maxAmp = (h * 0.40f)

        // Subtle center reference axis
        canvas.drawLine(padX, centerY, w - padX, centerY, baselinePaint)

        val effectiveAmp = if (!masterEnabled) {
            0.03f
        } else {
            ((amplitudeFraction * 0.65f) + (pulseEnergy * 0.42f)).coerceIn(0.06f, 1.0f)
        }

        // Higher brake cycles produce a tighter, sharper center impulse with faster ring-down
        val dampingSigma = (0.34f - (brakeCycles * 0.024f)).coerceIn(0.15f, 0.36f)
        val carrierCycles = 7.5f + (brakeCycles * 0.45f)

        wavePath.reset()
        upperEnvPath.reset()
        lowerEnvPath.reset()

        val steps = 140
        for (i in 0..steps) {
            val u = i.toFloat() / steps // 0..1
            val x = padX + u * usableW
            val centered = (u - 0.5f) / dampingSigma
            val gaussian = exp((-0.5f * centered * centered).toDouble()).toFloat()
            val edgeFade = sin(u * PI).toFloat()
            val env = maxAmp * effectiveAmp * gaussian * edgeFade

            val carrier = sin((u * carrierCycles * 2f * PI.toFloat()) - phaseOffset)
            val y = centerY - (env * carrier)

            if (i == 0) {
                wavePath.moveTo(x, y)
                upperEnvPath.moveTo(x, centerY - env)
                lowerEnvPath.moveTo(x, centerY + env)
            } else {
                wavePath.lineTo(x, y)
                upperEnvPath.lineTo(x, centerY - env)
                lowerEnvPath.lineTo(x, centerY + env)
            }
        }

        envelopePaint.alpha = if (masterEnabled) 75 else 30
        canvas.drawPath(upperEnvPath, envelopePaint)
        canvas.drawPath(lowerEnvPath, envelopePaint)

        glowPaint.alpha = if (masterEnabled) {
            (28 + (pulseEnergy * 48f).toInt()).coerceAtMost(95)
        } else {
            12
        }
        canvas.drawPath(wavePath, glowPaint)

        wavePaint.alpha = if (masterEnabled) 255 else 95
        canvas.drawPath(wavePath, wavePaint)
    }

    override fun onDetachedFromWindow() {
        pulseAnimator?.cancel()
        pulseAnimator = null
        super.onDetachedFromWindow()
    }

    private fun dp(value: Float): Float = value * resources.displayMetrics.density

    private fun withAlpha(color: Int, alpha: Int): Int =
        (color and 0x00FFFFFF) or ((alpha.coerceIn(0, 255)) shl 24)
}
