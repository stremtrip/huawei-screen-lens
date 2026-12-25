package com.huaweigms.screenlens

import android.content.Context
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.view.View

class GameOverlayView(context: Context) : View(context) {

    private val dp = resources.displayMetrics.density
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        maskFilter = BlurMaskFilter(3.5f * dp, BlurMaskFilter.Blur.NORMAL)
    }
    private val zonePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#DD00D2FF")
        style = Paint.Style.STROKE
        strokeWidth = 2.5f * dp
    }
    private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        isFakeBoldText = true
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }
    private val loc = IntArray(2)

    private var blocks: List<TextBlock> = emptyList()
    private var zoneHintRect: Rect? = null
    var translationsVisible = true
        set(value) {
            field = value
            syncVisibility()
            invalidate()
        }

    init {
        setLayerType(LAYER_TYPE_SOFTWARE, null)
    }

    fun hasVisibleContent(): Boolean =
        (translationsVisible && blocks.isNotEmpty()) || zoneHintRect != null

    fun updateBlocks(newBlocks: List<TextBlock>) {
        blocks = newBlocks
        syncVisibility()
        invalidate()
    }

    fun showZoneHint(rect: Rect?) {
        zoneHintRect = rect
        syncVisibility()
        invalidate()
    }

    private fun syncVisibility() {
        visibility = if (hasVisibleContent()) View.VISIBLE else View.GONE
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        getLocationOnScreen(loc)
        val offX = loc[0].toFloat()
        val offY = loc[1].toFloat()

        zoneHintRect?.let { zr ->
            canvas.drawRect(zr.left - offX, zr.top - offY, zr.right - offX, zr.bottom - offY, zonePaint)
        }

        if (!translationsVisible || blocks.isEmpty()) return

        val padX = 4f * dp
        val padY = 2.5f * dp
        for (b in blocks) {
            val txt = b.translatedText
            if (txt.isBlank()) continue

            val origR = Color.red(b.bgColor)
            val origG = Color.green(b.bgColor)
            val origB = Color.blue(b.bgColor)
            val luma = (origR * 299 + origG * 587 + origB * 114) / 1000
            val sat = maxOf(origR, maxOf(origG, origB)) - minOf(origR, minOf(origG, origB))
            val isLightNeutralPanel = luma > 208 && sat < 35

            val r = RectF(
                b.rect.left - offX - padX,
                b.rect.top - offY - padY,
                b.rect.right - offX + padX,
                b.rect.bottom - offY + padY
            )
            val availW = (r.width() - padX).toInt().coerceAtLeast((44f * dp).toInt())

            var size = (b.rect.height() * 0.62f).coerceIn(10f * dp, 20f * dp)
            var layout = buildLayout(txt, availW, size)
            while (layout.height > r.height() * 1.20f && size > 8.5f * dp) {
                size -= 1.0f * dp
                layout = buildLayout(txt, availW, size)
            }
            if (layout.height + padY * 2 > r.height()) {
                val extra = (layout.height + padY * 2 - r.height()) / 2f
                r.top -= extra
                r.bottom += extra
            }

            // Мягкая подложка строго в цвет кнопки/панели БЕЗ каких-либо рамок
            bgPaint.color = Color.rgb(origR, origG, origB)
            canvas.drawRoundRect(r, 5f * dp, 5f * dp, bgPaint)

            val ty = r.top + ((r.height() - layout.height) / 2f).coerceAtLeast(padY)
            canvas.save()
            canvas.translate(r.left + padX * 0.5f, ty)

            if (isLightNeutralPanel) {
                textPaint.style = Paint.Style.FILL
                textPaint.color = Color.rgb(24, 28, 40)
                layout.draw(canvas)
            } else {
                // Игровой стиль: чёткий контур + белый текст
                textPaint.style = Paint.Style.STROKE
                textPaint.strokeWidth = (size * 0.16f).coerceIn(2.0f * dp, 3.6f * dp)
                textPaint.color = Color.argb(235, 0, 0, 0)
                layout.draw(canvas)

                textPaint.style = Paint.Style.FILL
                textPaint.color = Color.WHITE
                layout.draw(canvas)
            }
            canvas.restore()
        }
    }

    private fun buildLayout(text: String, width: Int, textSizePx: Float): StaticLayout {
        textPaint.textSize = textSizePx
        val align = if (text.length <= 32 && !text.contains('\n')) {
            Layout.Alignment.ALIGN_CENTER
        } else {
            Layout.Alignment.ALIGN_NORMAL
        }
        return StaticLayout.Builder.obtain(text, 0, text.length, textPaint, width)
            .setAlignment(align)
            .setLineSpacing(0f, 0.96f)
            .setIncludePad(false)
            .build()
    }
}
