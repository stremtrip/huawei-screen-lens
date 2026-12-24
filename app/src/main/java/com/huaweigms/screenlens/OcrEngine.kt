package com.huaweigms.screenlens

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import com.googlecode.tesseract.android.TessBaseAPI
import java.io.File
import java.io.FileOutputStream

data class OcrResult(
    val text: String,
    val usedLang: String,
    val confidence: Int
)

object OcrEngine {

    private const val MODEL_MARKER = "tessdata_best_v2.flag"
    private val wordRegex = Regex("[A-Za-zА-Яа-яЁё]+")
    private val latToCyr = mapOf(
        'a' to 'а', 'e' to 'е', 'o' to 'о', 'p' to 'р', 'c' to 'с', 'x' to 'х', 'y' to 'у', 'k' to 'к',
        'A' to 'А', 'B' to 'В', 'E' to 'Е', 'K' to 'К', 'M' to 'М', 'H' to 'Н', 'O' to 'О', 'P' to 'Р', 'C' to 'С', 'T' to 'Т', 'X' to 'Х'
    )
    private val cyrToLat = latToCyr.entries.associate { (k, v) -> v to k }

    fun ensureTessdata(context: Context) {
        val dir = File(context.filesDir, "tessdata")
        if (!dir.exists()) dir.mkdirs()
        val marker = File(dir, MODEL_MARKER)
        val forceCopy = !marker.exists()

        for (name in listOf("eng.traineddata", "rus.traineddata")) {
            val out = File(dir, name)
            if (forceCopy || !out.exists() || out.length() < 1_000_000L) {
                context.assets.open("tessdata/$name").use { input ->
                    FileOutputStream(out).use { output -> input.copyTo(output) }
                }
            }
        }
        if (forceCopy) marker.writeText("v2-best")
    }

    fun recognize(context: Context, bitmap: Bitmap, lang: String): OcrResult {
        ensureTessdata(context)
        val processed = preprocessForOcr(bitmap)
        val dataPath = context.filesDir.absolutePath
        val isSingleLine = bitmap.width > bitmap.height * 4 && bitmap.height < 180

        return try {
            if (lang == "auto") {
                recognizeAuto(dataPath, processed, isSingleLine)
            } else {
                val (text, conf) = runPass(dataPath, processed, lang, isSingleLine)
                val finalText = if (lang == "eng+rus") fixMixedWords(text) else text
                OcrResult(finalText, lang, conf)
            }
        } finally {
            if (processed !== bitmap) processed.recycle()
        }
    }

    private fun recognizeAuto(dataPath: String, processed: Bitmap, isSingleLine: Boolean): OcrResult {
        val (mixText, mixConf) = runPass(dataPath, processed, "eng+rus", isSingleLine)
        val (lat, cyr) = countScripts(mixText)
        val total = lat + cyr

        // Если смешанный проход дал слабый результат — сравниваем чистые eng и rus
        if (total == 0 || mixConf < 45) {
            val (engText, engConf) = runPass(dataPath, processed, "eng", isSingleLine)
            val (rusText, rusConf) = runPass(dataPath, processed, "rus", isSingleLine)
            val candidates = listOf(
                OcrResult(engText, "eng", engConf),
                OcrResult(rusText, "rus", rusConf),
                OcrResult(fixMixedWords(mixText), "eng+rus", mixConf)
            )
            return candidates.maxByOrNull { scoreResult(it.text, it.confidence) } ?: candidates.first()
        }

        val latRatio = lat.toFloat() / total
        val cyrRatio = cyr.toFloat() / total

        if (latRatio >= 0.80f) {
            if (mixConf < 85 || hasMixedScriptWord(mixText)) {
                val (engText, engConf) = runPass(dataPath, processed, "eng", isSingleLine)
                if (scoreResult(engText, engConf) >= scoreResult(mixText, mixConf) - 4) {
                    return OcrResult(engText, "eng", engConf)
                }
            }
            return OcrResult(fixMixedWords(mixText), "eng", mixConf)
        }

        if (cyrRatio >= 0.80f) {
            if (mixConf < 85 || hasMixedScriptWord(mixText)) {
                val (rusText, rusConf) = runPass(dataPath, processed, "rus", isSingleLine)
                if (scoreResult(rusText, rusConf) >= scoreResult(mixText, mixConf) - 4) {
                    return OcrResult(rusText, "rus", rusConf)
                }
            }
            return OcrResult(fixMixedWords(mixText), "rus", mixConf)
        }

        return OcrResult(fixMixedWords(mixText), "eng+rus", mixConf)
    }

    private fun runPass(dataPath: String, processed: Bitmap, lang: String, isSingleLine: Boolean): Pair<String, Int> {
        val tess = TessBaseAPI()
        return try {
            val ok = tess.init(dataPath, lang)
            if (!ok) throw RuntimeException("Не удалось инициализировать OCR ($lang)")
            tess.setVariable("user_defined_dpi", "300")
            tess.setImage(processed)

            val primaryPsm = if (isSingleLine) {
                TessBaseAPI.PageSegMode.PSM_SINGLE_LINE
            } else {
                TessBaseAPI.PageSegMode.PSM_SINGLE_BLOCK
            }

            tess.setPageSegMode(primaryPsm)
            val text1 = tess.getUTF8Text()?.trim().orEmpty()
            val conf1 = tess.meanConfidence()

            val (bestRaw, bestConf) = if (text1.length < 3 || conf1 < 60) {
                tess.setPageSegMode(TessBaseAPI.PageSegMode.PSM_SPARSE_TEXT)
                val text2 = tess.getUTF8Text()?.trim().orEmpty()
                val conf2 = tess.meanConfidence()
                if (text2.isNotBlank() && (text1.isBlank() || conf2 > conf1 + 5)) {
                    text2 to conf2
                } else {
                    text1 to conf1
                }
            } else {
                text1 to conf1
            }

            cleanOcrText(bestRaw) to bestConf
        } finally {
            tess.recycle()
        }
    }

    private fun countScripts(text: String): Pair<Int, Int> {
        var lat = 0
        var cyr = 0
        for (ch in text) {
            when {
                ch in 'A'..'Z' || ch in 'a'..'z' -> lat++
                ch in 'А'..'Я' || ch in 'а'..'я' || ch == 'Ё' || ch == 'ё' -> cyr++
            }
        }
        return lat to cyr
    }

    private fun hasMixedScriptWord(text: String): Boolean {
        for (m in wordRegex.findAll(text)) {
            val (lat, cyr) = countScripts(m.value)
            if (lat > 0 && cyr > 0) return true
        }
        return false
    }

    private fun fixMixedWords(text: String): String {
        return wordRegex.replace(text) { m ->
            val word = m.value
            val (lat, cyr) = countScripts(word)
            when {
                cyr > lat && lat in 1..2 -> word.map { latToCyr[it] ?: it }.joinToString("")
                lat > cyr && cyr in 1..2 -> word.map { cyrToLat[it] ?: it }.joinToString("")
                else -> word
            }
        }
    }

    private fun scoreResult(text: String, conf: Int): Int {
        if (text.isBlank()) return -100
        var nonWs = 0
        var valid = 0
        for (ch in text) {
            if (!ch.isWhitespace()) {
                nonWs++
                if (ch.isLetterOrDigit() || ch in ".,!?:;()-—\"'«»%") valid++
            }
        }
        if (nonWs == 0) return -100
        val validRatio = (valid * 100) / nonWs
        val mixedPenalty = if (hasMixedScriptWord(text)) 8 else 0
        return conf + (validRatio / 3) - mixedPenalty
    }

    private fun preprocessForOcr(src: Bitmap): Bitmap {
        val minDim = minOf(src.width, src.height).coerceAtLeast(1)
        val maxDim = maxOf(src.width, src.height).coerceAtLeast(1)
        val rawScale = when {
            minDim < 220 -> 3.0f
            minDim < 500 -> 2.0f
            maxDim < 1200 -> 1.5f
            else -> 1.0f
        }
        val scale = minOf(rawScale, 2400f / maxDim).coerceAtLeast(1.0f)
        val w = (src.width * scale).toInt().coerceAtLeast(1)
        val h = (src.height * scale).toInt().coerceAtLeast(1)
        val scaled = if (scale > 1.05f) Bitmap.createScaledBitmap(src, w, h, true) else src

        val pixels = IntArray(w * h)
        scaled.getPixels(pixels, 0, w, 0, 0, w, h)
        if (scaled !== src) scaled.recycle()

        val luma = IntArray(pixels.size)
        var borderSum = 0L
        var borderCount = 0

        for (y in 0 until h) {
            val rowOff = y * w
            val isBorderY = y < 4 || y >= h - 4
            for (x in 0 until w) {
                val p = pixels[rowOff + x]
                val g = (((p shr 16) and 0xFF) * 77 + ((p shr 8) and 0xFF) * 150 + (p and 0xFF) * 29) shr 8
                luma[rowOff + x] = g
                if (isBorderY || x < 4 || x >= w - 4) {
                    borderSum += g
                    borderCount++
                }
            }
        }

        val isDarkBg = borderCount > 0 && (borderSum / borderCount) < 128
        val hist = IntArray(256)
        for (i in luma.indices) {
            val v = if (isDarkBg) 255 - luma[i] else luma[i]
            luma[i] = v
            hist[v]++
        }

        val total = luma.size
        val lowTarget = (total * 0.02).toInt()
        val highTarget = (total * 0.98).toInt()
        var acc = 0
        var lo = 0
        var hi = 255
        for (v in 0..255) { acc += hist[v]; if (acc >= lowTarget) { lo = v; break } }
        acc = 0
        for (v in 0..255) { acc += hist[v]; if (acc >= highTarget) { hi = v; break } }
        val span = (hi - lo).coerceAtLeast(1)

        for (i in pixels.indices) {
            val v = if (span > 15) (((luma[i] - lo) * 255) / span).coerceIn(0, 255) else luma[i]
            pixels[i] = Color.rgb(v, v, v)
        }

        val core = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        core.setPixels(pixels, 0, w, 0, 0, w, h)

        val pad = 36
        val padded = Bitmap.createBitmap(w + pad * 2, h + pad * 2, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(padded)
        canvas.drawColor(Color.WHITE)
        canvas.drawBitmap(core, pad.toFloat(), pad.toFloat(), null)
        core.recycle()
        return padded
    }

    private fun cleanOcrText(raw: String): String {
        val normalized = raw
            .replace("\r\n", "\n")
            .replace("-\n", "")
            .replace(Regex("[ \t]+"), " ")
            .trim()
        if (normalized.isEmpty()) return ""

        val paragraphs = normalized.split(Regex("\n{2,}"))
        return paragraphs.joinToString("\n\n") { para ->
            val lines = para.lines().map { it.trim() }.filter { it.isNotEmpty() }
            buildString {
                for (i in lines.indices) {
                    val line = lines[i]
                    if (i > 0) {
                        val prev = lines[i - 1]
                        val endsSentence = prev.endsWith(".") || prev.endsWith("!") ||
                            prev.endsWith("?") || prev.endsWith(":") || prev.endsWith("…")
                        append(if (endsSentence) "\n" else " ")
                    }
                    append(line)
                }
            }
        }
    }
}
