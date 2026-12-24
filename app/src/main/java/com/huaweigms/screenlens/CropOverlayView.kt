package com.huaweigms.screenlens

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs
import kotlin.math.hypot

class CropOverlayView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : View(context, attrs) {

    private enum class DragMode { NONE, NEW_BOX, MOVE, TL, TR, BL, BR, L, R, T, B }

    private val dp = resources.displayMetrics.density
    private val minSize = 52f * dp
    private val cornerHit = 34f * dp
    private val edgeHit = 24f * dp

    private val dimPaint = Paint().apply { color = Color.parseColor("#8C000000") }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#00D2FF"); style = Paint.Style.STROKE; strokeWidth = 2f * dp
    }
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#55FFFFFF"); style = Paint.Style.STROKE; strokeWidth = 1f * dp
    }
    private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#00D2FF"); style = Paint.Style.STROKE
        strokeWidth = 4.5f * dp; strokeCap = Paint.Cap.ROUND
    }
    private val boxBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val boxBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#5500D2FF"); style = Paint.Style.STROKE; strokeWidth = 1f * dp
    }
    private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG)

    val selection = RectF()
    var onSelectionFinished: (() -> Unit)? = null

    private var arBlocks: List<TextBlock> = emptyList()
    private var arOffsetX = 0f
    private var arOffsetY = 0f
    private var arMatrix: Matrix? = null
    var showArOverlay = false
        set(value) { field = value; invalidate() }

    private var dragMode = DragMode.NONE
    private var lastX = 0f
    private var lastY = 0f
    private var anchorX = 0f
    private var anchorY = 0f
    private var initialized = false

    fun setArOverlayData(blocks: List<TextBlock>, cropLeft: Int, cropTop: Int, imageMatrix: Matrix) {
        arBlocks = blocks
        arOffsetX = cropLeft.toFloat()
        arOffsetY = cropTop.toFloat()
        arMatrix = Matrix(imageMatrix)
        invalidate()
    }

    fun clearArOverlay() {
        arBlocks = emptyList()
        showArOverlay = false
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (!initialized && w > 0 && h > 0) {
            selection.set(w * 0.08f, h * 0.24f, w * 0.92f, h * 0.60f)
            initialized = true
        }
    }

    fun selectAll() {
        selection.set(0f, 0f, width.toFloat(), height.toFloat())
        clearArOverlay()
        invalidate()
        onSelectionFinished?.invoke()
    }

    private fun hitTest(x: Float, y: Float): DragMode {
        if (hypot(x - selection.left, y - selection.top) <= cornerHit) return DragMode.TL
        if (hypot(x - selection.right, y - selection.top) <= cornerHit) return DragMode.TR
        if (hypot(x - selection.left, y - selection.bottom) <= cornerHit) return DragMode.BL
        if (hypot(x - selection.right, y - selection.bottom) <= cornerHit) return DragMode.BR

        if (y in selection.top..selection.bottom) {
            if (abs(x - selection.left) <= edgeHit) return DragMode.L
            if (abs(x - selection.right) <= edgeHit) return DragMode.R
        }
        if (x in selection.left..selection.right) {
            if (abs(y - selection.top) <= edgeHit) return DragMode.T
            if (abs(y - selection.bottom) <= edgeHit) return DragMode.B
        }
        if (selection.contains(x, y)) return DragMode.MOVE
        return DragMode.NEW_BOX
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val x = event.x.coerceIn(0f, width.toFloat())
        val y = event.y.coerceIn(0f, height.toFloat())
        when (event.action) {
            MotionEvent.ACTION_DOWN -> {
                dragMode = hitTest(x, y)
                lastX = x; lastY = y; anchorX = x; anchorY = y
                showArOverlay = false
                if (dragMode == DragMode.NEW_BOX) selection.set(x, y, x, y)
                invalidate()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = x - lastX
                val dy = y - lastY
                val w = width.toFloat()
                val h = height.toFloat()
                when (dragMode) {
                    DragMode.NEW_BOX -> selection.set(minOf(anchorX, x), minOf(anchorY, y), maxOf(anchorX, x), maxOf(anchorY, y))
                    DragMode.MOVE -> {
                        val bw = selection.width(); val bh = selection.height()
                        val nl = (selection.left + dx).coerceIn(0f, w - bw)
                        val nt = (selection.top + dy).coerceIn(0f, h - bh)
                        selection.set(nl, nt, nl + bw, nt + bh)
                    }
                    DragMode.TL -> { selection.left = x.coerceIn(0f, selection.right - minSize); selection.top = y.coerceIn(0f, selection.bottom - minSize) }
                    DragMode.TR -> { selection.right = x.coerceIn(selection.left + minSize, w); selection.top = y.coerceIn(0f, selection.bottom - minSize) }
                    DragMode.BL -> { selection.left = x.coerceIn(0f, selection.right - minSize); selection.bottom = y.coerceIn(selection.top + minSize, h) }
                    DragMode.BR -> { selection.right = x.coerceIn(selection.left + minSize, w); selection.bottom = y.coerceIn(selection.top + minSize, h) }
                    DragMode.L -> selection.left = x.coerceIn(0f, selection.right - minSize)
                    DragMode.R -> selection.right = x.coerceIn(selection.left + minSize, w)
                    DragMode.T -> selection.top = y.coerceIn(0f, selection.bottom - minSize)
                    DragMode.B -> selection.bottom = y.coerceIn(selection.top + minSize, h)
                    DragMode.NONE -> {}
                }
                lastX = x; lastY = y
                invalidate()
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (selection.width() < minSize || selection.height() < minSize) {
                    val cx = selection.centerX().coerceIn(minSize, width - minSize)
                    val cy = selection.centerY().coerceIn(minSize, height - minSize)
                    selection.set(cx - 120f * dp, cy - 55f * dp, cx + 120f * dp, cy + 55f * dp)
                    selection.intersect(0f, 0f, width.toFloat(), height.toFloat())
                }
                dragMode = DragMode.NONE
                invalidate()
                onSelectionFinished?.invoke()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat(); val h = height.toFloat()

        canvas.drawRect(0f, 0f, w, selection.top, dimPaint)
        canvas.drawRect(0f, selection.bottom, w, h, dimPaint)
        canvas.drawRect(0f, selection.top, selection.left, selection.bottom, dimPaint)
        canvas.drawRect(selection.right, selection.top, w, selection.bottom, dimPaint)

        if (showArOverlay && arBlocks.isNotEmpty() && arMatrix != null) {
            drawTranslatedBlocks(canvas, arMatrix!!)
        }

        if (dragMode != DragMode.NONE) {
            val thirdW = selection.width() / 3f
            val thirdH = selection.height() / 3f
            canvas.drawLine(selection.left + thirdW, selection.top, selection.left + thirdW, selection.bottom, gridPaint)
            canvas.drawLine(selection.left + thirdW * 2, selection.top, selection.left + thirdW * 2, selection.bottom, gridPaint)
            canvas.drawLine(selection.left, selection.top + thirdH, selection.right, selection.top + thirdH, gridPaint)
            canvas.drawLine(selection.left, selection.top + thirdH * 2, selection.right, selection.top + thirdH * 2, gridPaint)
        }

        canvas.drawRect(selection, borderPaint)

        val cl = minOf(22f * dp, selection.width() / 3f, selection.height() / 3f)
        // L-уголки
        canvas.drawLine(selection.left, selection.top, selection.left + cl, selection.top, handlePaint)
        canvas.drawLine(selection.left, selection.top, selection.left, selection.top + cl, handlePaint)
        canvas.drawLine(selection.right, selection.top, selection.right - cl, selection.top, handlePaint)
        canvas.drawLine(selection.right, selection.top, selection.right, selection.top + cl, handlePaint)
        canvas.drawLine(selection.left, selection.bottom, selection.left + cl, selection.bottom, handlePaint)
        canvas.drawLine(selection.left, selection.bottom, selection.left, selection.bottom - cl, handlePaint)
        canvas.drawLine(selection.right, selection.bottom, selection.right - cl, selection.bottom, handlePaint)
        canvas.drawLine(selection.right, selection.bottom, selection.right, selection.bottom - cl, handlePaint)

        // Маркеры на серединах сторон
        val ml = 12f * dp
        val cx = selection.centerX(); val cy = selection.centerY()
        canvas.drawLine(cx - ml, selection.top, cx + ml, selection.top, handlePaint)
        canvas.drawLine(cx - ml, selection.bottom, cx + ml, selection.bottom, handlePaint)
        canvas.drawLine(selection.left, cy - ml, selection.left, cy + ml, handlePaint)
        canvas.drawLine(selection.right, cy - ml, selection.right, cy + ml, handlePaint)
    }

    private fun drawTranslatedBlocks(canvas: Canvas, matrix: Matrix) {
        val pad = 4f * dp
        for (b in arBlocks) {
            val txt = b.translatedText; if (txt.isBlank()) continue
            val r = RectF(
                b.rect.left + arOffsetX, b.rect.top + arOffsetY,
                b.rect.right + arOffsetX, b.rect.bottom + arOffsetY
            )
            matrix.mapRect(r)
            r.inset(-pad, -pad)

            val availW = (r.width() - pad * 2).toInt().coerceAtLeast((36f * dp).toInt())
            val luma = (Color.red(b.bgColor) * 299 + Color.green(b.bgColor) * 587 + Color.blue(b.bgColor) * 114) / 1000
            textPaint.color = if (luma < 140) Color.WHITE else Color.parseColor("#111111")
            textPaint.isFakeBoldText = true

            var size = (r.height() * 0.52f).coerceIn(10f * dp, 22f * dp)
            var layout = buildLayout(txt, availW, size)
            while (layout.height > r.height() * 1.15f && size > 9f * dp) {
                size -= 1.5f * dp
                layout = buildLayout(txt, availW, size)
            }
            if (layout.height + pad * 2 > r.height()) {
                r.bottom = r.top + layout.height + pad * 2
            }

            boxBgPaint.color = b.bgColor
            canvas.drawRoundRect(r, 6f * dp, 6f * dp, boxBgPaint)
            canvas.drawRoundRect(r, 6f * dp, 6f * dp, boxBorderPaint)

            canvas.save()
            val ty = r.top + ((r.height() - layout.height) / 2f).coerceAtLeast(pad)
            canvas.translate(r.left + pad, ty)
            layout.draw(canvas)
            canvas.restore()
        }
    }

    private fun buildLayout(text: String, width: Int, textSizePx: Float): StaticLayout {
        textPaint.textSize = textSizePx
        return StaticLayout.Builder.obtain(text, 0, text.length, textPaint, width)
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .setLineSpacing(0f, 1.0f)
            .setIncludePad(false)
            .build()
    }
}
