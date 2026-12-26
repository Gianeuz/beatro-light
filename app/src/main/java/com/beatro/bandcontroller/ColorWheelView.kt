package com.beatro.bandcontroller

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ComposeShader
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.RadialGradient
import android.graphics.Shader
import android.graphics.SweepGradient
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin

class ColorWheelView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    var onColorChanged: ((color: Int, fromUser: Boolean) -> Unit)? = null

    private var wheelBitmap: Bitmap? = null
    private var centerX = 0f
    private var centerY = 0f
    private var radius = 0f

    private var selectedHue = 350f
    private var selectedSat = 0.92f
    private var selectedColor = Color.HSVToColor(floatArrayOf(selectedHue, selectedSat, 1f))

    private val density = resources.displayMetrics.density

    private val auraPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.5f * density
        color = Color.parseColor("#2A3045")
    }
    private val thumbFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val thumbStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3.5f * density
        color = Color.WHITE
    }
    private val thumbShadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 6f * density
        color = Color.parseColor("#66000000")
    }

    fun getSelectedColor(): Int = selectedColor

    fun setColor(color: Int, notify: Boolean = false) {
        val hsv = FloatArray(3)
        Color.colorToHSV(color, hsv)
        selectedHue = hsv[0]
        selectedSat = hsv[1].coerceIn(0f, 1f)
        selectedColor = Color.HSVToColor(floatArrayOf(selectedHue, selectedSat, 1f))
        invalidate()
        if (notify) {
            onColorChanged?.invoke(selectedColor, false)
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0) return
        centerX = w / 2f
        centerY = h / 2f
        val padding = 18f * density
        radius = (min(w, h) / 2f - padding).coerceAtLeast(24f)
        rebuildWheelBitmap(w, h)
    }

    private fun rebuildWheelBitmap(w: Int, h: Int) {
        wheelBitmap?.recycle()
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)

        val hueColors = intArrayOf(
            Color.RED,
            Color.YELLOW,
            Color.GREEN,
            Color.CYAN,
            Color.BLUE,
            Color.MAGENTA,
            Color.RED
        )
        val sweep = SweepGradient(centerX, centerY, hueColors, null)
        val radial = RadialGradient(
            centerX,
            centerY,
            radius,
            Color.WHITE,
            0x00FFFFFF,
            Shader.TileMode.CLAMP
        )
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = ComposeShader(sweep, radial, PorterDuff.Mode.SRC_OVER)
        }
        c.drawCircle(centerX, centerY, radius, paint)
        wheelBitmap = bmp
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (radius <= 0f) return

        // Subtle outer glow matching selected color
        val glowColor = Color.argb(
            68,
            Color.red(selectedColor),
            Color.green(selectedColor),
            Color.blue(selectedColor)
        )
        auraPaint.shader = RadialGradient(
            centerX,
            centerY,
            radius + 16f * density,
            intArrayOf(glowColor, Color.TRANSPARENT),
            floatArrayOf(0.72f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(centerX, centerY, radius + 16f * density, auraPaint)

        wheelBitmap?.let { canvas.drawBitmap(it, 0f, 0f, null) }
        canvas.drawCircle(centerX, centerY, radius, rimPaint)

        // Draw selector thumb
        val angleRad = Math.toRadians(selectedHue.toDouble())
        val dist = selectedSat * radius
        val tx = centerX + (cos(angleRad) * dist).toFloat()
        val ty = centerY + (sin(angleRad) * dist).toFloat()
        val thumbR = 13f * density

        thumbFillPaint.color = selectedColor
        canvas.drawCircle(tx, ty, thumbR, thumbShadowPaint)
        canvas.drawCircle(tx, ty, thumbR, thumbFillPaint)
        canvas.drawCircle(tx, ty, thumbR, thumbStrokePaint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                updateFromTouch(event.x, event.y)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                updateFromTouch(event.x, event.y)
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                performClick()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean = super.performClick()

    private fun updateFromTouch(x: Float, y: Float) {
        if (radius <= 0f) return
        val dx = x - centerX
        val dy = y - centerY
        val dist = hypot(dx.toDouble(), dy.toDouble()).toFloat()
        val sat = (dist / radius).coerceIn(0f, 1f)
        var angle = Math.toDegrees(atan2(dy.toDouble(), dx.toDouble())).toFloat()
        if (angle < 0f) angle += 360f

        selectedHue = angle
        selectedSat = sat
        selectedColor = Color.HSVToColor(floatArrayOf(selectedHue, selectedSat, 1f))
        invalidate()
        onColorChanged?.invoke(selectedColor, true)
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        wheelBitmap?.recycle()
        wheelBitmap = null
    }
}
