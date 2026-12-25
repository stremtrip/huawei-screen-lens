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
        style = Paint.Style.STROKE; strokeWidth = 0.8f * dp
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

        val padX = 6f * dp
        val padY = 4f * dp
        for (b in blocks) {
            val txt = b.translatedText
            if (txt.isBlank()) continue
            val r = RectF(
                b.rect.left - offX - padX,
                b.rect.top - offY - padY,
                b.rect.right - offX + padX,
                b.rect.bottom - offY + padY
            )
            val availW = (r.width() - padX * 2).toInt().coerceAtLeast((48f * dp).toInt())
            val origR = Color.red(b.bgColor)
            val origG = Color.green(b.bgColor)
            val origB = Color.blue(b.bgColor)
            val luma = (origR * 299 + origG * 587 + origB * 114) / 1000
            val isLightPanel = luma > 200

            if (isLightPanel) {
                bgPaint.color = Color.rgb(244, 246, 250)
                borderPaint.color = Color.argb(90, 140, 150, 170)
                textPaint.color = Color.rgb(18, 22, 34)
                textPaint.clearShadowLayer()
            } else {
                bgPaint.color = Color.rgb(
                    (origR * 0.82f).toInt().coerceIn(14, 210),
                    (origG * 0.82f).toInt().coerceIn(14, 210),
                    (origB * 0.82f).toInt().coerceIn(14, 210)
                )
                borderPaint.color = Color.argb(110, 255, 255, 255)
                textPaint.color = Color.WHITE
                textPaint.setShadowLayer(2.2f * dp, 0f, 1f * dp, Color.argb(210, 0, 0, 0))
            }
            textPaint.isFakeBoldText = true

            var size = (r.height() * 0.50f).coerceIn(10f * dp, 19f * dp)
            var layout = buildLayout(txt, availW, size)
            while (layout.height > r.height() * 1.12f && size > 8.5f * dp) {
                size -= 1.2f * dp
                layout = buildLayout(txt, availW, size)
            }
            if (layout.height + padY * 2 > r.height()) {
                val extra = (layout.height + padY * 2 - r.height()) / 2f
                r.top -= extra
                r.bottom += extra
            }

            canvas.drawRoundRect(r, 6f * dp, 6f * dp, bgPaint)
            canvas.drawRoundRect(r, 6f * dp, 6f * dp, borderPaint)

            canvas.save()
            val ty = r.top + ((r.height() - layout.height) / 2f).coerceAtLeast(padY)
            canvas.translate(r.left + padX, ty)
            layout.draw(canvas)
            canvas.restore()
        }
    }

    private fun buildLayout(text: String, width: Int, textSizePx: Float): StaticLayout {
        textPaint.textSize = textSizePx
        val align = if (text.length <= 28 && !text.contains('\n')) {
            Layout.Alignment.ALIGN_CENTER
        } else {
            Layout.Alignment.ALIGN_NORMAL
        }
        return StaticLayout.Builder.obtain(text, 0, text.length, textPaint, width)
            .setAlignment(align)
            .setLineSpacing(0f, 1.0f)
            .setIncludePad(false)
            .build()
    }
}
