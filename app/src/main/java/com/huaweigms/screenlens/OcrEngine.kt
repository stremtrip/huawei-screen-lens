package com.huaweigms.screenlens

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import com.googlecode.tesseract.android.TessBaseAPI
import java.io.File
import java.io.FileOutputStream
import kotlin.math.abs

data class OcrResult(val text: String, val usedLang: String, val confidence: Int)

data class TextBlock(
    val rect: Rect,
    val originalText: String,
    val bgColor: Int,
    var translatedText: String = ""
)

private data class PreprocessedImage(val bitmap: Bitmap, val scale: Float, val pad: Int)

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
        val prep = preprocessForOcr(bitmap, fastMode = false)
        val dataPath = context.filesDir.absolutePath
        val isSingleLine = bitmap.width > bitmap.height * 4 && bitmap.height < 180
        return try {
            if (lang == "auto") {
                recognizeAuto(dataPath, prep.bitmap, isSingleLine)
            } else {
                val (text, conf) = runPass(dataPath, prep.bitmap, lang, isSingleLine)
                OcrResult(if (lang == "eng+rus") fixMixedWords(text) else text, lang, conf)
            }
        } finally {
            if (prep.bitmap !== bitmap) prep.bitmap.recycle()
        }
    }

    fun recognizeBlocks(
        context: Context,
        bitmap: Bitmap,
        lang: String = "eng",
        fastMode: Boolean = true,
        onlyEnglish: Boolean = false
    ): List<TextBlock> {
        ensureTessdata(context)
        val actualLang = if (lang == "auto") "eng" else lang
        val prep = preprocessForOcr(bitmap, fastMode = fastMode)
        val tess = TessBaseAPI()
        return try {
            val ok = tess.init(context.filesDir.absolutePath, actualLang)
            if (!ok) return emptyList()
            tess.setVariable("user_defined_dpi", "300")
            tess.setImage(prep.bitmap)
            tess.setPageSegMode(if (fastMode) TessBaseAPI.PageSegMode.PSM_SPARSE_TEXT else TessBaseAPI.PageSegMode.PSM_AUTO)
            tess.getUTF8Text()

            val rawLines = extractLines(tess, bitmap, prep, onlyEnglish)
            if (rawLines.isEmpty() && fastMode) {
                tess.setPageSegMode(TessBaseAPI.PageSegMode.PSM_AUTO)
                tess.getUTF8Text()
                mergeLinesToBlocks(extractLines(tess, bitmap, prep, onlyEnglish), bitmap)
            } else {
                mergeLinesToBlocks(rawLines, bitmap)
            }
        } finally {
            tess.recycle()
            if (prep.bitmap !== bitmap) prep.bitmap.recycle()
        }
    }

    private fun extractLines(
        tess: TessBaseAPI,
        src: Bitmap,
        prep: PreprocessedImage,
        onlyEnglish: Boolean
    ): List<Pair<Rect, String>> {
        val iter = tess.resultIterator ?: return emptyList()
        val lines = mutableListOf<Pair<Rect, String>>()
        val level = TessBaseAPI.PageIteratorLevel.RIL_TEXTLINE
        try {
            iter.begin()
            do {
                val conf = iter.confidence(level)
                val raw = iter.getUTF8Text(level)?.replace("\n", " ")?.replace(Regex("\\s+"), " ")?.trim().orEmpty()
                if (conf < 42f || raw.length < 2) continue
                val (lat, cyr) = countScripts(raw)
                if (onlyEnglish && lat < 2) continue
                if (!onlyEnglish && (lat + cyr) < 2) continue

                val box = iter.getBoundingRect(level) ?: continue
                val l = ((box.left - prep.pad) / prep.scale).toInt().coerceIn(0, src.width - 1)
                val t = ((box.top - prep.pad) / prep.scale).toInt().coerceIn(0, src.height - 1)
                val r = ((box.right - prep.pad) / prep.scale).toInt().coerceIn(l + 1, src.width)
                val b = ((box.bottom - prep.pad) / prep.scale).toInt().coerceIn(t + 1, src.height)
                if (r - l < 12 || b - t < 10) continue
                lines.add(Rect(l, t, r, b) to raw)
            } while (iter.next(level))
        } finally {
            iter.delete()
        }
        return lines
    }

    private fun mergeLinesToBlocks(lines: List<Pair<Rect, String>>, src: Bitmap): List<TextBlock> {
        if (lines.isEmpty()) return emptyList()
        val sorted = lines.sortedWith(compareBy<Pair<Rect, String>> { it.first.top }.thenBy { it.first.left })
        val groups = mutableListOf<MutableList<Pair<Rect, String>>>()

        for (item in sorted) {
            val (rect, _) = item
            var matched = false
            for (g in groups) {
                val lastRect = g.last().first
                val avgH = g.map { it.first.height() }.average().toFloat().coerceAtLeast(16f)
                val vGap = rect.top - lastRect.bottom
                val overlapX = minOf(rect.right, lastRect.right) - maxOf(rect.left, lastRect.left)
                val closeLeft = abs(rect.left - lastRect.left) < avgH * 3.5f
                if (vGap in (-avgH * 0.4f).toInt()..(avgH * 1.15f).toInt() && (overlapX > 0 || closeLeft)) {
                    g.add(item)
                    matched = true
                    break
                }
            }
            if (!matched) groups.add(mutableListOf(item))
        }

        return groups.map { g ->
            val union = Rect(g[0].first)
            for (i in 1 until g.size) union.union(g[i].first)
            val text = g.joinToString(" ") { it.second }.replace(Regex("\\s+"), " ").trim()
            TextBlock(union, text, sampleBackgroundColor(src, union))
        }
    }

    private fun sampleBackgroundColor(src: Bitmap, rect: Rect): Int {
        var rSum = 0L; var gSum = 0L; var bSum = 0L; var cnt = 0
        val pad = 4
        val xs = intArrayOf(
            (rect.left - pad).coerceIn(0, src.width - 1),
            rect.centerX().coerceIn(0, src.width - 1),
            (rect.right + pad).coerceIn(0, src.width - 1)
        )
        val ys = intArrayOf(
            (rect.top - pad).coerceIn(0, src.height - 1),
            (rect.bottom + pad).coerceIn(0, src.height - 1)
        )
        for (x in xs) for (y in ys) {
            val p = src.getPixel(x, y)
            rSum += Color.red(p); gSum += Color.green(p); bSum += Color.blue(p); cnt++
        }
        return if (cnt == 0) Color.argb(235, 18, 22, 34)
        else Color.argb(242, (rSum / cnt).toInt(), (gSum / cnt).toInt(), (bSum / cnt).toInt())
    }

    private fun recognizeAuto(dataPath: String, processed: Bitmap, isSingleLine: Boolean): OcrResult {
        val (mixText, mixConf) = runPass(dataPath, processed, "eng+rus", isSingleLine)
        val (lat, cyr) = countScripts(mixText)
        val total = lat + cyr
        if (total == 0 || mixConf < 45) {
            val (engText, engConf) = runPass(dataPath, processed, "eng", isSingleLine)
            val (rusText, rusConf) = runPass(dataPath, processed, "rus", isSingleLine)
            return listOf(
                OcrResult(engText, "eng", engConf),
                OcrResult(rusText, "rus", rusConf),
                OcrResult(fixMixedWords(mixText), "eng+rus", mixConf)
            ).maxByOrNull { scoreResult(it.text, it.confidence) } ?: OcrResult(engText, "eng", engConf)
        }
        val latRatio = lat.toFloat() / total
        val cyrRatio = cyr.toFloat() / total
        if (latRatio >= 0.80f) {
            if (mixConf < 85 || hasMixedScriptWord(mixText)) {
                val (engText, engConf) = runPass(dataPath, processed, "eng", isSingleLine)
                if (scoreResult(engText, engConf) >= scoreResult(mixText, mixConf) - 4) return OcrResult(engText, "eng", engConf)
            }
            return OcrResult(fixMixedWords(mixText), "eng", mixConf)
        }
        if (cyrRatio >= 0.80f) {
            if (mixConf < 85 || hasMixedScriptWord(mixText)) {
                val (rusText, rusConf) = runPass(dataPath, processed, "rus", isSingleLine)
                if (scoreResult(rusText, rusConf) >= scoreResult(mixText, mixConf) - 4) return OcrResult(rusText, "rus", rusConf)
            }
            return OcrResult(fixMixedWords(mixText), "rus", mixConf)
        }
        return OcrResult(fixMixedWords(mixText), "eng+rus", mixConf)
    }

    private fun runPass(dataPath: String, processed: Bitmap, lang: String, isSingleLine: Boolean): Pair<String, Int> {
        val tess = TessBaseAPI()
        return try {
            if (!tess.init(dataPath, lang)) throw RuntimeException("Ошибка OCR ($lang)")
            tess.setVariable("user_defined_dpi", "300")
            tess.setImage(processed)
            tess.setPageSegMode(if (isSingleLine) TessBaseAPI.PageSegMode.PSM_SINGLE_LINE else TessBaseAPI.PageSegMode.PSM_SINGLE_BLOCK)
            val text1 = tess.getUTF8Text()?.trim().orEmpty()
            val conf1 = tess.meanConfidence()
            val (bestRaw, bestConf) = if (text1.length < 3 || conf1 < 60) {
                tess.setPageSegMode(TessBaseAPI.PageSegMode.PSM_SPARSE_TEXT)
                val text2 = tess.getUTF8Text()?.trim().orEmpty()
                val conf2 = tess.meanConfidence()
                if (text2.isNotBlank() && (text1.isBlank() || conf2 > conf1 + 5)) text2 to conf2 else text1 to conf1
            } else text1 to conf1
            cleanOcrText(bestRaw) to bestConf
        } finally {
            tess.recycle()
        }
    }

    private fun countScripts(text: String): Pair<Int, Int> {
        var lat = 0; var cyr = 0
        for (ch in text) when {
            ch in 'A'..'Z' || ch in 'a'..'z' -> lat++
            ch in 'А'..'Я' || ch in 'а'..'я' || ch == 'Ё' || ch == 'ё' -> cyr++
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

    private fun fixMixedWords(text: String): String = wordRegex.replace(text) { m ->
        val word = m.value
        val (lat, cyr) = countScripts(word)
        when {
            cyr > lat && lat in 1..2 -> word.map { latToCyr[it] ?: it }.joinToString("")
            lat > cyr && cyr in 1..2 -> word.map { cyrToLat[it] ?: it }.joinToString("")
            else -> word
        }
    }

    private fun scoreResult(text: String, conf: Int): Int {
        if (text.isBlank()) return -100
        var nonWs = 0; var valid = 0
        for (ch in text) if (!ch.isWhitespace()) {
            nonWs++
            if (ch.isLetterOrDigit() || ch in ".,!?:;()-—\"'«»%") valid++
        }
        if (nonWs == 0) return -100
        return conf + ((valid * 100) / nonWs) / 3 - (if (hasMixedScriptWord(text)) 8 else 0)
    }

    private fun preprocessForOcr(src: Bitmap, fastMode: Boolean): PreprocessedImage {
        val minDim = minOf(src.width, src.height).coerceAtLeast(1)
        val maxDim = maxOf(src.width, src.height).coerceAtLeast(1)
        val scale = if (fastMode) {
            if (maxDim > 1440) 1440f / maxDim else 1.0f
        } else {
            val rawScale = when {
                minDim < 220 -> 3.0f
                minDim < 500 -> 2.0f
                maxDim < 1200 -> 1.5f
                else -> 1.0f
            }
            minOf(rawScale, 2200f / maxDim).coerceAtLeast(1.0f)
        }
        val w = (src.width * scale).toInt().coerceAtLeast(1)
        val h = (src.height * scale).toInt().coerceAtLeast(1)
        val scaled = if (abs(scale - 1.0f) > 0.04f) Bitmap.createScaledBitmap(src, w, h, true) else src

        val pixels = IntArray(w * h)
        scaled.getPixels(pixels, 0, w, 0, 0, w, h)
        if (scaled !== src) scaled.recycle()

        val luma = IntArray(pixels.size)
        var borderSum = 0L; var borderCount = 0
        for (y in 0 until h) {
            val rowOff = y * w
            val isBorderY = y < 4 || y >= h - 4
            for (x in 0 until w) {
                val p = pixels[rowOff + x]
                val g = (((p shr 16) and 0xFF) * 77 + ((p shr 8) and 0xFF) * 150 + (p and 0xFF) * 29) shr 8
                luma[rowOff + x] = g
                if (isBorderY || x < 4 || x >= w - 4) { borderSum += g; borderCount++ }
            }
        }

        val isDarkBg = borderCount > 0 && (borderSum / borderCount) < 128
        val hist = IntArray(256)
        for (i in luma.indices) {
            val v = if (isDarkBg) 255 - luma[i] else luma[i]
            luma[i] = v; hist[v]++
        }

        val total = luma.size
        val lowTarget = (total * 0.02).toInt()
        val highTarget = (total * 0.98).toInt()
        var acc = 0; var lo = 0; var hi = 255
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

        val pad = if (fastMode) 16 else 36
        val padded = Bitmap.createBitmap(w + pad * 2, h + pad * 2, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(padded)
        canvas.drawColor(Color.WHITE)
        canvas.drawBitmap(core, pad.toFloat(), pad.toFloat(), null)
        core.recycle()
        return PreprocessedImage(padded, scale, pad)
    }

    private fun cleanOcrText(raw: String): String {
        val normalized = raw.replace("\r\n", "\n").replace("-\n", "").replace(Regex("[ \t]+"), " ").trim()
        if (normalized.isEmpty()) return ""
        return normalized.split(Regex("\n{2,}")).joinToString("\n\n") { para ->
            val lines = para.lines().map { it.trim() }.filter { it.isNotEmpty() }
            buildString {
                for (i in lines.indices) {
                    if (i > 0) {
                        val prev = lines[i - 1]
                        val ends = prev.endsWith(".") || prev.endsWith("!") || prev.endsWith("?") || prev.endsWith(":") || prev.endsWith("…")
                        append(if (ends) "\n" else " ")
                    }
                    append(lines[i])
                }
            }
        }
    }
}
