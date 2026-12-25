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
    private val spaceRegex = Regex("""\s+""")
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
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
    private val tmpRect = RectF()
    private val haloRect = RectF()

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
        val viewW = width.toFloat().coerceAtLeast(100f)

        zoneHintRect?.let { zr ->
            canvas.drawRect(zr.left - offX, zr.top - offY, zr.right - offX, zr.bottom - offY, zonePaint)
        }

        if (!translationsVisible || blocks.isEmpty()) return

        val corePadX = 5.5f * dp
        val corePadY = 2.5f * dp
        val halo1 = 2.2f * dp
        val halo2 = 4.2f * dp

        for (b in blocks) {
            val txt = b.translatedText
            if (txt.isBlank()) continue

            val origR = Color.red(b.bgColor)
            val origG = Color.green(b.bgColor)
            val origB = Color.blue(b.bgColor)
            val luma = (origR * 299 + origG * 587 + origB * 114) / 1000
            val sat = maxOf(origR, maxOf(origG, origB)) - minOf(origR, minOf(origG, origB))
            val isLightNeutralPanel = luma > 204 && sat < 36

            tmpRect.set(
                b.rect.left - offX - corePadX,
                b.rect.top - offY - corePadY,
                b.rect.right - offX + corePadX,
                b.rect.bottom - offY + corePadY
            )

            val words = txt.split(spaceRegex).filter { it.isNotEmpty() }
            val longestWord = words.maxByOrNull { it.length } ?: txt

            var size = (b.rect.height() * 0.58f).coerceIn(9.5f * dp, 18.5f * dp)
            var availW = (tmpRect.width() - 4f * dp).coerceAtLeast(44f * dp)

            textPaint.textSize = size
            var wordW = textPaint.measureText(longestWord)
            if (wordW > availW) {
                val need = ((wordW - availW) / 2f + 2f * dp).coerceAtMost(14f * dp)
                tmpRect.left = (tmpRect.left - need).coerceAtLeast(2f * dp)
                tmpRect.right = (tmpRect.right + need).coerceAtMost(viewW - 2f * dp)
                availW = (tmpRect.width() - 4f * dp).coerceAtLeast(44f * dp)
            }

            while (wordW > availW && size > 7.5f * dp) {
                size -= 0.7f * dp
                textPaint.textSize = size
                wordW = textPaint.measureText(longestWord)
            }

            var layout = buildLayout(txt, availW.toInt(), size)
            while (layout.height > tmpRect.height() * 1.12f && size > 7.5f * dp) {
                size -= 0.8f * dp
                layout = buildLayout(txt, availW.toInt(), size)
            }

            if (layout.height + corePadY * 2 > tmpRect.height()) {
                val extra = ((layout.height + corePadY * 2 - tmpRect.height()) / 2f).coerceAtMost(6f * dp)
                tmpRect.top -= extra
                tmpRect.bottom += extra
            }

            bgPaint.color = Color.argb(95, origR, origG, origB)
            haloRect.set(tmpRect.left - halo2, tmpRect.top - halo2, tmpRect.right + halo2, tmpRect.bottom + halo2)
            canvas.drawRoundRect(haloRect, 7f * dp, 7f * dp, bgPaint)

            bgPaint.color = Color.argb(195, origR, origG, origB)
            haloRect.set(tmpRect.left - halo1, tmpRect.top - halo1, tmpRect.right + halo1, tmpRect.bottom + halo1)
            canvas.drawRoundRect(haloRect, 5.5f * dp, 5.5f * dp, bgPaint)

            bgPaint.color = Color.rgb(origR, origG, origB)
            canvas.drawRoundRect(tmpRect, 4f * dp, 4f * dp, bgPaint)

            val ty = tmpRect.top + (tmpRect.height() - layout.height) / 2f
            canvas.save()
            canvas.translate(tmpRect.left + (tmpRect.width() - layout.width) / 2f, ty)

            if (isLightNeutralPanel) {
                textPaint.style = Paint.Style.FILL
                textPaint.color = Color.rgb(22, 26, 38)
                layout.draw(canvas)
            } else {
                textPaint.style = Paint.Style.STROKE
                textPaint.strokeWidth = (size * 0.16f).coerceIn(1.8f * dp, 3.2f * dp)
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
        val align = if (text.length <= 34 && !text.contains('\n')) {
            Layout.Alignment.ALIGN_CENTER
        } else {
            Layout.Alignment.ALIGN_NORMAL
        }
        return StaticLayout.Builder.obtain(text, 0, text.length, textPaint, width.coerceAtLeast(16))
            .setAlignment(align)
            .setBreakStrategy(Layout.BREAK_STRATEGY_SIMPLE)
            .setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NONE)
            .setLineSpacing(0f, 0.95f)
            .setIncludePad(false)
            .build()
    }
}
