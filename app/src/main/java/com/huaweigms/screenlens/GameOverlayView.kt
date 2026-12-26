package com.huaweigms.screenlens

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.view.View

class GameOverlayView(context: Context) : View(context) {

    private class CachedDrawItem(
        val layout: StaticLayout,
        val boxW: Float,
        val boxH: Float,
        val bgColor: Int,
        val isLight: Boolean,
        val textSize: Float
    )

    private val dp = resources.displayMetrics.density
    private val spaceRegex = Regex("""\s+""")

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 0.9f * dp
    }
    private val zonePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#DD00D2FF")
        style = Paint.Style.STROKE
        strokeWidth = 2.2f * dp
    }
    private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }
    private val shadowPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }

    private val loc = IntArray(2)
    private val drawRect = RectF()
    private val layoutCache = HashMap<String, CachedDrawItem>(64)

    @Volatile private var blocks: List<TextBlock> = emptyList()
    @Volatile private var renderedScreenRects: List<Rect> = emptyList()
    private var zoneHintRect: Rect? = null

    var overlayStyle: Int = 0
        set(value) {
            if (field != value) {
                field = value.coerceIn(0, 2)
                layoutCache.clear()
                invalidate()
            }
        }

    var translationsVisible = true
        set(value) {
            field = value
            if (!value) renderedScreenRects = emptyList()
            syncVisibility()
            invalidate()
        }

    fun hasVisibleContent(): Boolean =
        (translationsVisible && blocks.isNotEmpty()) || zoneHintRect != null

    // Точные экранные координаты ВСЕХ нарисованных плашек — для идеальной маскировки в трекере!
    fun getRenderedMasksScreen(): List<Rect> =
        if (visibility == View.VISIBLE && translationsVisible) renderedScreenRects else emptyList()

    fun updateBlocks(newBlocks: List<TextBlock>) {
        blocks = newBlocks
        if (newBlocks.isEmpty()) renderedScreenRects = emptyList()
        if (layoutCache.size > 110) layoutCache.clear()
        syncVisibility()
        postInvalidateOnAnimation()
    }

    fun showZoneHint(rect: Rect?) {
        zoneHintRect = rect
        syncVisibility()
        invalidate()
    }

    private fun syncVisibility() {
        visibility = if (hasVisibleContent()) View.VISIBLE else View.GONE
    }

    private fun getOrBuildItem(b: TextBlock, viewW: Float): CachedDrawItem {
        val style = overlayStyle
        val rw = b.rect.width().coerceAtLeast(16)
        val rh = b.rect.height().coerceAtLeast(12)
        val key = "$style|${b.translatedText}|${rw / 4}|${rh / 4}|${b.bgColor}"
        layoutCache[key]?.let { return it }

        val txt = b.translatedText
        val padX = when (style) { 2 -> 5f * dp; 1 -> 6f * dp; else -> 7f * dp }
        val padY = when (style) { 2 -> 2f * dp; else -> 3f * dp }

        val words = txt.split(spaceRegex).filter { it.isNotEmpty() }
        val longestWord = words.maxByOrNull { it.length } ?: txt

        val maxFont = if (style == 2) 15.5f * dp else 17f * dp
        val minFont = 8.5f * dp
        var size = (rh * 0.56f).coerceIn(10f * dp, maxFont)

        val maxBoxW = (viewW - 12f * dp).coerceAtLeast(80f * dp)
        var targetW = (rw + padX * 2f).coerceIn(44f * dp, maxBoxW)
        var availW = (targetW - padX * 2f).coerceAtLeast(36f * dp)

        textPaint.textSize = size
        var wordW = textPaint.measureText(longestWord)
        if (wordW > availW) {
            targetW = (wordW + padX * 2f + 2f * dp).coerceAtMost(maxBoxW)
            availW = (targetW - padX * 2f).coerceAtLeast(36f * dp)
        }
        while (wordW > availW && size > minFont) {
            size -= 0.7f * dp
            textPaint.textSize = size
            wordW = textPaint.measureText(longestWord)
        }

        var layout = buildLayout(txt, availW.toInt(), size)
        val maxAllowedH = (rh * 1.28f + padY * 2f).coerceAtLeast(size * 1.55f)
        while (layout.height > maxAllowedH && size > minFont) {
            size -= 0.7f * dp
            layout = buildLayout(txt, availW.toInt(), size)
        }

        var maxLineW = 0f
        for (i in 0 until layout.lineCount) {
            val lw = layout.getLineWidth(i)
            if (lw > maxLineW) maxLineW = lw
        }
        val tightW = (maxLineW + padX * 2f).coerceAtLeast(if (style == 1) rw.toFloat() else 36f * dp)
        val finalBoxW = tightW.coerceAtMost(maxBoxW)
        val finalBoxH = maxOf(layout.height + padY * 2f, if (style == 1) rh.toFloat() else (layout.height + padY * 2f))

        val r = Color.red(b.bgColor); val g = Color.green(b.bgColor); val bl = Color.blue(b.bgColor)
        val luma = (r * 299 + g * 587 + bl * 114) / 1000
        val isLight = luma > 188

        val item = CachedDrawItem(layout, finalBoxW, finalBoxH, b.bgColor, isLight, size)
        layoutCache[key] = item
        return item
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        getLocationOnScreen(loc)
        val offX = loc[0].toFloat()
        val offY = loc[1].toFloat()
        val viewW = width.toFloat().coerceAtLeast(100f)
        val viewH = height.toFloat().coerceAtLeast(100f)

        zoneHintRect?.let { zr ->
            canvas.drawRect(zr.left - offX, zr.top - offY, zr.right - offX, zr.bottom - offY, zonePaint)
        }

        val currentBlocks = blocks
        if (!translationsVisible || currentBlocks.isEmpty()) {
            renderedScreenRects = emptyList()
            return
        }

        val style = overlayStyle
        val radius = when (style) { 2 -> 6f * dp; 1 -> 6f * dp; else -> 9f * dp }
        val newMasks = ArrayList<Rect>(currentBlocks.size)

        for (i in currentBlocks.indices) {
            val b = currentBlocks[i]
            if (b.translatedText.isBlank()) continue

            val item = getOrBuildItem(b, viewW)
            val cx = (b.rect.left + b.rect.right) * 0.5f - offX
            val cy = (b.rect.top + b.rect.bottom) * 0.5f - offY

            var left = cx - item.boxW * 0.5f
            var top = cy - item.boxH * 0.5f
            if (left < 3f * dp) left = 3f * dp
            if (left + item.boxW > viewW - 3f * dp) left = (viewW - 3f * dp - item.boxW).coerceAtLeast(3f * dp)
            if (top < 2f * dp) top = 2f * dp
            if (top + item.boxH > viewH - 2f * dp) top = (viewH - 2f * dp - item.boxH).coerceAtLeast(2f * dp)

            drawRect.set(left, top, left + item.boxW, top + item.boxH)
            newMasks.add(
                Rect(
                    (drawRect.left + offX).toInt(),
                    (drawRect.top + offY).toInt(),
                    (drawRect.right + offX).toInt(),
                    (drawRect.bottom + offY).toInt()
                )
            )

            when (style) {
                0 -> {
                    fillPaint.color = Color.argb(246, 15, 19, 30)
                    canvas.drawRoundRect(drawRect, radius, radius, fillPaint)
                    borderPaint.color = Color.argb(72, 180, 210, 255)
                    canvas.drawRoundRect(drawRect, radius, radius, borderPaint)
                    drawTextCentered(canvas, item, drawRect, Color.WHITE, drawSoftShadow = true)
                }
                1 -> {
                    val r = Color.red(item.bgColor); val g = Color.green(item.bgColor); val bl = Color.blue(item.bgColor)
                    fillPaint.color = Color.rgb(r, g, bl)
                    canvas.drawRoundRect(drawRect, radius, radius, fillPaint)
                    borderPaint.color = if (item.isLight) Color.argb(55, 0, 0, 0) else Color.argb(55, 255, 255, 255)
                    canvas.drawRoundRect(drawRect, radius, radius, borderPaint)
                    val txtCol = if (item.isLight) Color.rgb(18, 22, 34) else Color.WHITE
                    drawTextCentered(canvas, item, drawRect, txtCol, drawSoftShadow = !item.isLight)
                }
                else -> {
                    fillPaint.color = Color.argb(215, 10, 12, 18)
                    canvas.drawRoundRect(drawRect, radius, radius, fillPaint)
                    drawTextCentered(canvas, item, drawRect, Color.rgb(245, 248, 255), drawSoftShadow = true)
                }
            }
        }
        renderedScreenRects = newMasks
    }

    private fun drawTextCentered(
        canvas: Canvas,
        item: CachedDrawItem,
        box: RectF,
        color: Int,
        drawSoftShadow: Boolean
    ) {
        val tx = box.left + (box.width() - item.layout.width) * 0.5f
        val ty = box.top + (box.height() - item.layout.height) * 0.5f
        if (drawSoftShadow) {
            shadowPaint.textSize = item.textSize
            shadowPaint.color = Color.argb(145, 0, 0, 0)
            canvas.save()
            canvas.translate(tx, ty + 1.1f * dp)
            item.layout.paint.color = shadowPaint.color
            item.layout.draw(canvas)
            canvas.restore()
        }
        canvas.save()
        canvas.translate(tx, ty)
        item.layout.paint.color = color
        item.layout.draw(canvas)
        canvas.restore()
    }

    private fun buildLayout(text: String, width: Int, textSizePx: Float): StaticLayout {
        val paint = TextPaint(textPaint).apply { textSize = textSizePx }
        val align = if (text.length <= 36 && !text.contains('\n')) {
            Layout.Alignment.ALIGN_CENTER
        } else {
            Layout.Alignment.ALIGN_NORMAL
        }
        return StaticLayout.Builder.obtain(text, 0, text.length, paint, width.coerceAtLeast(16))
            .setAlignment(align)
            .setBreakStrategy(Layout.BREAK_STRATEGY_SIMPLE)
            .setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NONE)
            .setLineSpacing(0f, 0.96f)
            .setIncludePad(false)
            .build()
    }
}
