package com.october.fixer

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View
import android.view.animation.LinearInterpolator
import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random

internal class SnowView(context: Context, attrs: AttributeSet) : View(context, attrs) {
    private class Flake(
        val x: Float,
        val phase: Float,
        val fallsPerCycle: Int,
        val radius: Float,
        val sway: Float,
        val alpha: Int,
    )

    private val density = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(0xDE, 0xEE, 0xFF) }
    private val flakes by lazy {
        val random = Random(19)
        List(64) {
            Flake(
                x = random.nextFloat(),
                phase = random.nextFloat(),
                fallsPerCycle = 2 + random.nextInt(4),
                radius = (0.85f + random.nextFloat() * 1.8f) * density,
                sway = (4f + random.nextFloat() * 13f) * density,
                alpha = 75 + random.nextInt(150),
            )
        }
    }
    private var animation: ValueAnimator? = null
    private var phase = 0f
    private var shown = false
    private var motionEnabled = false

    fun setMotionEnabled(enabled: Boolean) {
        motionEnabled = enabled
        updateAnimation()
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        shown = isVisible
        updateAnimation()
    }

    override fun onDetachedFromWindow() {
        shown = false
        updateAnimation()
        super.onDetachedFromWindow()
    }

    private fun updateAnimation() {
        if (shown && motionEnabled) {
            if (animation == null) startSnow()
        } else {
            animation?.cancel()
            animation = null
        }
    }

    private fun startSnow() {
        var lastFrame = 0L
        animation = ValueAnimator.ofFloat(phase, phase + 1f).apply {
            duration = 48_000L
            interpolator = LinearInterpolator()
            repeatCount = ValueAnimator.INFINITE
            addUpdateListener {
                val now = SystemClock.uptimeMillis()
                if (now - lastFrame >= 30) {
                    phase = (it.animatedValue as Float) % 1f
                    lastFrame = now
                    invalidate()
                }
            }
            start()
        }
    }

    override fun onDraw(canvas: Canvas) {
        val margin = 20 * density
        for (flake in flakes) {
            val fall = (flake.phase + phase * flake.fallsPerCycle) % 1f
            val drift = sin((fall + flake.phase) * (2 * PI)).toFloat() * flake.sway
            val x = flake.x * width + drift
            val y = fall * (height + 2 * margin) - margin
            paint.alpha = flake.alpha
            canvas.drawCircle(x, y, flake.radius, paint)
        }
    }
}
