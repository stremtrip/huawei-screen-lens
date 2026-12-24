package com.huaweigms.screenlens

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View

class CropOverlayView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : View(context, attrs) {

    private val dimPaint = Paint().apply { color = Color.parseColor("#88000000") }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#00D2FF")
        style = Paint.Style.STROKE
        strokeWidth = 5f
    }
    private val cornerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#00D2FF")
        style = Paint.Style.FILL
    }

    val selection = RectF()
    private var startX = 0f
    private var startY = 0f
    private var initialized = false

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (!initialized && w > 0 && h > 0) {
            selection.set(w * 0.08f, h * 0.25f, w * 0.92f, h * 0.62f)
            initialized = true
        }
    }

    fun selectAll() {
        selection.set(0f, 0f, width.toFloat(), height.toFloat())
        invalidate()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val x = event.x.coerceIn(0f, width.toFloat())
        val y = event.y.coerceIn(0f, height.toFloat())
        when (event.action) {
            MotionEvent.ACTION_DOWN -> {
                startX = x; startY = y
                selection.set(x, y, x, y)
                invalidate()
                return true
            }
            MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP -> {
                selection.set(minOf(startX, x), minOf(startY, y), maxOf(startX, x), maxOf(startY, y))
                if (event.action == MotionEvent.ACTION_UP && (selection.width() < 24f || selection.height() < 24f)) {
                    selection.set(width * 0.08f, height * 0.25f, width * 0.92f, height * 0.62f)
                }
                invalidate()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        canvas.drawRect(0f, 0f, w, selection.top, dimPaint)
        canvas.drawRect(0f, selection.bottom, w, h, dimPaint)
        canvas.drawRect(0f, selection.top, selection.left, selection.bottom, dimPaint)
        canvas.drawRect(selection.right, selection.top, w, selection.bottom, dimPaint)
        canvas.drawRect(selection, borderPaint)
        val r = 10f
        canvas.drawCircle(selection.left, selection.top, r, cornerPaint)
        canvas.drawCircle(selection.right, selection.top, r, cornerPaint)
        canvas.drawCircle(selection.left, selection.bottom, r, cornerPaint)
        canvas.drawCircle(selection.right, selection.bottom, r, cornerPaint)
    }
}
