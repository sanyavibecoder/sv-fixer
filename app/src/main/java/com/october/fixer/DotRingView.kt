package com.october.fixer

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View
import android.view.animation.LinearInterpolator
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin
import kotlin.random.Random

/**
 * A blue glow and ring of particles around the main button. The hardware layer caches both so
 * rotation only changes the transform.
 */
class DotRingView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {

    private class Dot(val x: Float, val y: Float, val radius: Float, val alpha: Int)

    private val density = resources.displayMetrics.density
    private var dots = emptyList<Dot>()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(0x5B, 0x9B, 0xFF) }
    private var spin: ObjectAnimator? = null
    private var motionEnabled = false
    private var shown = false

    fun setMotionEnabled(enabled: Boolean) {
        motionEnabled = enabled
        updateSpin()
    }

    private fun updateSpin() {
        if (shown && motionEnabled) {
            if (spin == null) startSpin()
        } else if (spin != null) {
            spin?.cancel()
            spin = null
            setLayerType(LAYER_TYPE_NONE, null)
        }
    }

    private fun startSpin() {
        setLayerType(LAYER_TYPE_HARDWARE, null)
        val from = rotation % 360f
        spin = ObjectAnimator.ofFloat(this, ROTATION, from, from + 360f).apply {
            duration = 36_000L
            interpolator = LinearInterpolator()
            repeatCount = ValueAnimator.INFINITE
            start()
        }
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        shown = isVisible
        updateSpin()
    }

    override fun onDetachedFromWindow() {
        shown = false
        updateSpin()
        super.onDetachedFromWindow()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val centerX = w / 2f
        val centerY = h / 2f
        val outer = (min(centerX, centerY) - 4 * density).coerceAtLeast(0f)
        val innerFraction = 0.55f
        val fullAlphaFraction = 0.82f
        val random = Random(7)
        dots = List(80) {
            val angle = random.nextDouble() * 2 * PI
            val radialFraction = innerFraction + (1f - innerFraction) * random.nextFloat()
            val distance = outer * radialFraction
            val fade = ((radialFraction - innerFraction) / (fullAlphaFraction - innerFraction)).coerceIn(0f, 1f)
            val opacity = fade * fade * (3f - 2f * fade)
            Dot(
                x = centerX + distance * cos(angle).toFloat(),
                y = centerY + distance * sin(angle).toFloat(),
                radius = (0.6f + random.nextFloat() * 0.85f) * density,
                alpha = ((60 + random.nextInt(170)) * opacity).toInt(),
            )
        }
    }

    override fun onDraw(canvas: Canvas) {
        for (dot in dots) {
            paint.alpha = dot.alpha
            canvas.drawCircle(dot.x, dot.y, dot.radius, paint)
        }
    }
}
