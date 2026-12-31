package com.example.my_app

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.view.View
import android.view.animation.LinearInterpolator
import androidx.core.content.ContextCompat
import kotlin.math.PI
import kotlin.math.sin

/**
 * Crisp, zero-allocation icon & animation indicator rendered inside the floating bubble.
 * Replaces confusing red/blue/green ring colors with unmistakable visual states:
 * - IDLE: Microphone icon
 * - LISTENING: 3 oscillating audio waveform bars
 * - THINKING: 3 smooth animated processing dots (• • •)
 * - AWAITING_CONFIRMATION: Checkmark/prompt icon
 * - ERROR: Exclamation alert icon
 */
class BubbleIndicatorView(context: Context) : View(context) {

    private var state: BubbleState = BubbleState.IDLE
    private var phase: Float = 0f
    private var rmsBoost: Float = 0f
    private var animator: ValueAnimator? = null

    private val micDrawable: Drawable? = ContextCompat.getDrawable(context, R.drawable.ic_bubble_mic)
    private val confirmDrawable: Drawable? = ContextCompat.getDrawable(context, R.drawable.ic_bubble_confirm)
    private val errorDrawable: Drawable? = ContextCompat.getDrawable(context, R.drawable.ic_bubble_error)

    private val whitePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }
    private val barRect = RectF()

    fun setRmsLevel(rmsdB: Float) {
        // Normalize typical SpeechRecognizer rmsdB (-2..10) into [0.0, 1.0]
        rmsBoost = ((rmsdB + 2f) / 10f).coerceIn(0f, 1f)
    }

    fun setBubbleState(newState: BubbleState) {
        if (state == newState) return
        state = newState
        if (newState != BubbleState.LISTENING) rmsBoost = 0f
        updateAnimation()
        invalidate()
    }

    private fun updateAnimation() {
        val needsAnim = (state == BubbleState.LISTENING || state == BubbleState.THINKING)
        if (needsAnim) {
            if (animator == null) {
                animator = ValueAnimator.ofFloat(0f, 1f).apply {
                    duration = 900L
                    repeatCount = ValueAnimator.INFINITE
                    interpolator = LinearInterpolator()
                    addUpdateListener {
                        phase = it.animatedValue as Float
                        invalidate()
                    }
                    start()
                }
            } else if (animator?.isRunning == false) {
                animator?.start()
            }
        } else {
            animator?.cancel()
            animator = null
            phase = 0f
        }
    }

    override fun onDetachedFromWindow() {
        animator?.cancel()
        animator = null
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        val minDim = minOf(width, height).toFloat()

        when (state) {
            BubbleState.IDLE -> drawCenteredIcon(canvas, micDrawable, cx, cy, (minDim * 0.48f).toInt())
            BubbleState.AWAITING_CONFIRMATION -> drawCenteredIcon(canvas, confirmDrawable, cx, cy, (minDim * 0.48f).toInt())
            BubbleState.ERROR -> drawCenteredIcon(canvas, errorDrawable, cx, cy, (minDim * 0.48f).toInt())
            BubbleState.LISTENING -> drawWaveformBars(canvas, cx, cy, minDim)
            BubbleState.THINKING -> drawThreeDots(canvas, cx, cy, minDim)
        }
    }

    private fun drawCenteredIcon(canvas: Canvas, drawable: Drawable?, cx: Float, cy: Float, size: Int) {
        if (drawable == null) return
        val half = size / 2
        drawable.setBounds(cx.toInt() - half, cy.toInt() - half, cx.toInt() + half, cy.toInt() + half)
        drawable.draw(canvas)
    }

    private fun drawWaveformBars(canvas: Canvas, cx: Float, cy: Float, minDim: Float) {
        val barWidth = minDim * 0.085f
        val spacing = minDim * 0.16f
        val corner = barWidth / 2f
        val baseH = minDim * 0.18f
        val maxExtraH = minDim * (0.22f + 0.18f * rmsBoost)

        whitePaint.alpha = 255
        for (i in -1..1) {
            val offset = (i + 1) * 0.28f
            val wave = ((sin((phase + offset) * 2.0 * PI) + 1.0) / 2.0).toFloat()
            val h = baseH + maxExtraH * wave
            val x = cx + i * spacing
            barRect.set(x - barWidth / 2f, cy - h / 2f, x + barWidth / 2f, cy + h / 2f)
            canvas.drawRoundRect(barRect, corner, corner, whitePaint)
        }
    }

    private fun drawThreeDots(canvas: Canvas, cx: Float, cy: Float, minDim: Float) {
        val radius = minDim * 0.068f
        val spacing = minDim * 0.20f
        val bounce = minDim * 0.07f

        for (i in -1..1) {
            val offset = (i + 1) * 0.22f
            val wave = ((sin((phase - offset) * 2.0 * PI) + 1.0) / 2.0).toFloat()
            val x = cx + i * spacing
            val y = cy - bounce * wave
            whitePaint.alpha = (110 + (145 * wave)).toInt().coerceIn(110, 255)
            canvas.drawCircle(x, y, radius, whitePaint)
        }
        whitePaint.alpha = 255
    }
}
