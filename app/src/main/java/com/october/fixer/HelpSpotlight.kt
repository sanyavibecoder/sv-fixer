package com.october.fixer

import android.app.Activity
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView

internal class HelpSpotlight(
    private val activity: Activity,
    private val host: FrameLayout,
    private val anchor: View,
    private val openHelp: () -> Unit,
) {
    private val prefs = activity.getSharedPreferences("help_report", Context.MODE_PRIVATE)
    private val home = host.getChildAt(0)
    private var overlay: FrameLayout? = null
    private var previousAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_AUTO

    fun showIfNeeded() {
        if (overlay != null || prefs.getBoolean(KEY_DISMISSED, false) || !anchor.isShown || anchor.width == 0) return
        val anchorLocation = IntArray(2).also(anchor::getLocationInWindow)
        val hostLocation = IntArray(2).also(host::getLocationInWindow)
        val x = anchorLocation[0] - hostLocation[0] + anchor.width / 2f
        val y = anchorLocation[1] - hostLocation[1] + anchor.height / 2f
        val radius = anchor.width / 2f + dp(5)
        val blue = activity.getColor(R.color.settings_blue)
        val shade = Shade(activity, x, y, radius, blue).apply {
            setOnClickListener {
                dismiss()
                openHelp()
            }
        }
        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.card)
            setPadding(dp(18), dp(14), dp(18), dp(12))
            addView(TextView(activity).apply {
                setText(R.string.help_intro_title)
                setTextColor(activity.getColor(R.color.text_primary))
                textSize = 19f
                isAccessibilityHeading = true
            })
            addView(TextView(activity).apply {
                setText(R.string.help_intro_body)
                setTextColor(activity.getColor(R.color.text_primary))
                textSize = 15f
                setPadding(0, dp(7), 0, dp(8))
            })
            addView(Button(ContextThemeWrapper(activity, R.style.SettingsButton_Secondary)).apply {
                setText(R.string.help_intro_dismiss)
                setOnClickListener { dismiss() }
            }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(52)).apply {
                gravity = Gravity.END
            })
        }
        overlay = FrameLayout(activity).apply {
            accessibilityPaneTitle = activity.getText(R.string.help_intro_title)
            addView(shade, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
            addView(card, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(18)
                marginEnd = dp(18)
                topMargin = (y + radius).toInt() + dp(12)
            })
        }.also {
            previousAccessibility = home.importantForAccessibility
            home.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            host.addView(it, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        }
    }

    fun dismiss(): Boolean {
        val view = overlay ?: return false
        prefs.edit().putBoolean(KEY_DISMISSED, true).apply()
        host.removeView(view)
        home.importantForAccessibility = previousAccessibility
        overlay = null
        anchor.requestFocus()
        return true
    }

    private fun dp(value: Int) = (value * activity.resources.displayMetrics.density + 0.5f).toInt()

    private class Shade(
        context: Context,
        private val centerX: Float,
        private val centerY: Float,
        private val radius: Float,
        color: Int,
    ) : View(context) {
        private val mask = Path()
        private val dim = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = 0xC4000000.toInt() }
        private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            style = Paint.Style.STROKE
            strokeWidth = 2f * resources.displayMetrics.density
        }
        private var pressedInHole = false

        init {
            contentDescription = context.getText(R.string.help_report_title)
            isFocusable = true
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            mask.reset()
            mask.fillType = Path.FillType.EVEN_ODD
            mask.addRect(0f, 0f, w.toFloat(), h.toFloat(), Path.Direction.CW)
            mask.addCircle(centerX, centerY, radius, Path.Direction.CW)
        }

        override fun onDraw(canvas: Canvas) {
            canvas.drawPath(mask, dim)
            canvas.drawCircle(centerX, centerY, radius, ring)
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            val x = event.x - centerX
            val y = event.y - centerY
            val inHole = x * x + y * y <= radius * radius
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> pressedInHole = inHole
                MotionEvent.ACTION_UP -> {
                    if (pressedInHole && inHole) performClick()
                    pressedInHole = false
                }
                MotionEvent.ACTION_CANCEL -> pressedInHole = false
            }
            return true
        }

        override fun performClick(): Boolean = super.performClick()
    }

    private companion object {
        const val KEY_DISMISSED = "intro_dismissed"
    }
}
