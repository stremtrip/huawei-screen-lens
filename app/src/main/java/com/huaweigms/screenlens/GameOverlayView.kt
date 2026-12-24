package com.huaweigms.screenlens

import android.content.Context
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
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#8800D2FF"); style = Paint.Style.STROKE; strokeWidth = 1f * dp
    }
    private val zonePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#DD00D2FF"); style = Paint.Style.STROKE; strokeWidth = 2.5f * dp
    }
    private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private val loc = IntArray(2)

    private var blocks: List<TextBlock> = emptyList()
    private var zoneHintRect: Rect? = null
    var translationsVisible = true
        set(value) {
            field = value
            syncVisibility()
            invalidate()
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

        val pad = 5f * dp
        for (b in blocks) {
            val txt = b.translatedText
            if (txt.isBlank()) continue
            val r = RectF(
                b.rect.left - offX - pad,
                b.rect.top - offY - pad,
                b.rect.right - offX + pad,
                b.rect.bottom - offY + pad
            )
            val availW = (r.width() - pad * 2).toInt().coerceAtLeast((44f * dp).toInt())
            val luma = (Color.red(b.bgColor) * 299 + Color.green(b.bgColor) * 587 + Color.blue(b.bgColor) * 114) / 1000
            textPaint.color = if (luma < 140) Color.WHITE else Color.parseColor("#111111")
            textPaint.isFakeBoldText = true

            var size = (r.height() * 0.52f).coerceIn(10f * dp, 20f * dp)
            var layout = buildLayout(txt, availW, size)
            while (layout.height > r.height() * 1.15f && size > 9f * dp) {
                size -= 1.5f * dp
                layout = buildLayout(txt, availW, size)
            }
            if (layout.height + pad * 2 > r.height()) {
                r.bottom = r.top + layout.height + pad * 2
            }

            // Полная непрозрачность внутри view (окно само имеет alpha = 0.78 для пропуска касаний)
            bgPaint.color = Color.rgb(Color.red(b.bgColor), Color.green(b.bgColor), Color.blue(b.bgColor))
            canvas.drawRoundRect(r, 6f * dp, 6f * dp, bgPaint)
            canvas.drawRoundRect(r, 6f * dp, 6f * dp, borderPaint)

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
