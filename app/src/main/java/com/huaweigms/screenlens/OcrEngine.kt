package com.huaweigms.screenlens

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import com.googlecode.tesseract.android.TessBaseAPI
import java.io.File
import java.io.FileOutputStream

object OcrEngine {

    fun ensureTessdata(context: Context) {
        val dir = File(context.filesDir, "tessdata")
        if (!dir.exists()) dir.mkdirs()
        for (name in listOf("eng.traineddata", "rus.traineddata")) {
            val out = File(dir, name)
            if (!out.exists() || out.length() < 100_000L) {
                context.assets.open("tessdata/$name").use { input ->
                    FileOutputStream(out).use { output -> input.copyTo(output) }
                }
            }
        }
    }

    fun recognize(context: Context, bitmap: Bitmap, lang: String): String {
        ensureTessdata(context)
        val processed = preprocessForOcr(bitmap)
        val tess = TessBaseAPI()
        return try {
            val ok = tess.init(context.filesDir.absolutePath, lang)
            if (!ok) throw RuntimeException("Не удалось инициализировать OCR ($lang)")
            tess.setPageSegMode(TessBaseAPI.PageSegMode.PSM_AUTO)
            tess.setImage(processed)
            tess.getUTF8Text()?.trim().orEmpty()
        } finally {
            tess.recycle()
            if (processed !== bitmap) processed.recycle()
        }
    }

    private fun preprocessForOcr(src: Bitmap): Bitmap {
        val minDim = minOf(src.width, src.height)
        val scale = if (minDim < 500) 2.0f else if (minDim < 800) 1.5f else 1.0f
        val w = (src.width * scale).toInt().coerceAtMost(2400).coerceAtLeast(1)
        val h = (src.height * scale).toInt().coerceAtMost(2400).coerceAtLeast(1)
        val scaled = if (scale > 1.0f) Bitmap.createScaledBitmap(src, w, h, true) else src

        // Определяем яркость фона: если тёмная тема — инвертируем для лучшего OCR
        var lumaSum = 0L
        var samples = 0
        val stepX = (scaled.width / 20).coerceAtLeast(1)
        val stepY = (scaled.height / 20).coerceAtLeast(1)
        var y = 0
        while (y < scaled.height) {
            var x = 0
            while (x < scaled.width) {
                val p = scaled.getPixel(x, y)
                lumaSum += (Color.red(p) * 30 + Color.green(p) * 59 + Color.blue(p) * 11) / 100
                samples++
                x += stepX
            }
            y += stepY
        }
        val isDark = samples > 0 && (lumaSum / samples) < 115

        val out = Bitmap.createBitmap(scaled.width, scaled.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        val cm = ColorMatrix().apply { setSaturation(0f) }
        if (isDark) {
            val inv = ColorMatrix(floatArrayOf(
                -1f, 0f, 0f, 0f, 255f,
                0f, -1f, 0f, 0f, 255f,
                0f, 0f, -1f, 0f, 255f,
                0f, 0f, 0f, 1f, 0f
            ))
            cm.postConcat(inv)
        }
        paint.colorFilter = ColorMatrixColorFilter(cm)
        canvas.drawBitmap(scaled, 0f, 0f, paint)
        if (scaled !== src) scaled.recycle()
        return out
    }
}
