/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.settings.resolution

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import kotlin.math.roundToInt
import org.lineageos.settings.R

/**
 * Renders a calibrated 9:20 device outline illustrating pixel grid density, notch cutout proportionality,
 * and scale factor for the active miatoll resolution mode.
 */
class ResolutionComparisonView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    private var scaleFactor: Float = 1.0f
    private var compositorPath: CompositorPath = CompositorPath.PANEL_NATIVE

    private val density = resources.displayMetrics.density

    private val bezelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.2f * density
        color = context.getColor(R.color.settingslib_materialColorOutline)
    }

    private val screenFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = context.getColor(R.color.settingslib_materialColorSurfaceContainerLowest)
    }

    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 0.8f * density
    }

    private val blockPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val accentBlockPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val cutoutPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = context.getColor(R.color.settingslib_materialColorOnSurface)
    }

    private val phoneRect = RectF()
    private val uiBlockRect = RectF()

    fun setState(scaleFactor: Float, compositorPath: CompositorPath) {
        if (this.scaleFactor != scaleFactor || this.compositorPath != compositorPath) {
            this.scaleFactor = scaleFactor.coerceIn(0.45f, 1.5f)
            this.compositorPath = compositorPath
            invalidate()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        val pad = 8f * density
        val availH = (height - pad * 2f).coerceAtLeast(40f)
        // Strict 9:20 proportion matching physical FT8756/NT36675 panel
        val phoneW = (availH * (9f / 20f)).coerceAtMost((width - pad * 2f))
        val phoneH = phoneW * (20f / 9f)

        val left = (width - phoneW) / 2f
        val top = (height - phoneH) / 2f
        val cornerRadius = phoneW * (93f / 1080f) * 1.15f

        phoneRect.set(left, top, left + phoneW, top + phoneH)
        canvas.drawRoundRect(phoneRect, cornerRadius, cornerRadius, screenFillPaint)

        val primaryColor = context.getColor(
            when (compositorPath) {
                CompositorPath.GPU_SUPERSAMPLED -> R.color.settingslib_materialColorTertiary
                CompositorPath.PANEL_NATIVE -> R.color.settingslib_materialColorPrimary
                CompositorPath.MDP_HARDWARE,
                CompositorPath.HARDWARE_PANEL_MODE -> R.color.settingslib_materialColorSecondary
            },
        )

        gridPaint.color = primaryColor
        gridPaint.alpha = 52
        blockPaint.color = context.getColor(R.color.settingslib_materialColorSurfaceVariant)
        accentBlockPaint.color = primaryColor
        accentBlockPaint.alpha = 185

        canvas.save()
        val clipPath = android.graphics.Path().apply {
            addRoundRect(phoneRect, cornerRadius, cornerRadius, android.graphics.Path.Direction.CW)
        }
        canvas.clipPath(clipPath)

        // Draw dynamic density pixel-grid representing resolution fineness
        val cols = (6 * scaleFactor).roundToInt().coerceIn(3, 12)
        val step = phoneW / cols
        var x = left + step
        while (x < left + phoneW - 1f) {
            canvas.drawLine(x, top, x, top + phoneH, gridPaint)
            x += step
        }
        var y = top + step
        while (y < top + phoneH - 1f) {
            canvas.drawLine(left, y, left + phoneW, y, gridPaint)
            y += step
        }

        // Draw stylized Expressive UI cards inside screen preview (constant physical scale)
        val innerPad = phoneW * 0.11f
        val cardTop1 = top + phoneH * 0.16f
        uiBlockRect.set(left + innerPad, cardTop1, left + phoneW - innerPad, cardTop1 + phoneH * 0.22f)
        canvas.drawRoundRect(uiBlockRect, 6f * density, 6f * density, accentBlockPaint)

        val cardTop2 = cardTop1 + phoneH * 0.27f
        val halfW = (phoneW - innerPad * 2.6f) / 2f
        uiBlockRect.set(left + innerPad, cardTop2, left + innerPad + halfW, cardTop2 + phoneH * 0.20f)
        canvas.drawRoundRect(uiBlockRect, 5f * density, 5f * density, blockPaint)

        uiBlockRect.set(left + phoneW - innerPad - halfW, cardTop2, left + phoneW - innerPad, cardTop2 + phoneH * 0.20f)
        canvas.drawRoundRect(uiBlockRect, 5f * density, 5f * density, blockPaint)

        val cardTop3 = cardTop2 + phoneH * 0.25f
        uiBlockRect.set(left + innerPad, cardTop3, left + phoneW - innerPad, cardTop3 + phoneH * 0.13f)
        canvas.drawRoundRect(uiBlockRect, 5f * density, 5f * density, blockPaint)

        canvas.restore()

        canvas.drawRoundRect(phoneRect, cornerRadius, cornerRadius, bezelPaint)

        // Draw center top punch-hole cutout matching miatoll config_mainBuiltInDisplayCutout
        val cutoutRadius = (phoneW * 0.038f).coerceAtLeast(2.2f * density)
        canvas.drawCircle(
            left + phoneW / 2f,
            top + phoneH * 0.048f,
            cutoutRadius,
            cutoutPaint,
        )
    }
}
