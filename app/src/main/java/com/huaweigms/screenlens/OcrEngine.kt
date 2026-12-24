package com.huaweigms.screenlens

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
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

internal data class ScriptCounts(val lat: Int, val cyr: Int, val cjk: Int)
internal data class DetectedLine(val rect: Rect, val text: String, val conf: Float)
internal data class DualPreprocessed(val normal: Bitmap, val inverted: Bitmap, val scale: Float, val pad: Int)

class GameOcrSession(private val context: Context, prefLang: String) {
    private var tess: TessBaseAPI? = null
    private var currentSpec: String = ""

    init {
        OcrEngine.ensureTessdata(context)
        initSpec(OcrEngine.gameLangSpec(prefLang))
    }

    @Synchronized
    fun switchLanguage(prefLang: String) {
        val nextSpec = OcrEngine.gameLangSpec(prefLang)
        if (nextSpec == currentSpec && tess != null) return
        initSpec(nextSpec)
    }

    private fun initSpec(spec: String) {
        try { tess?.recycle() } catch (_: Exception) {}
        tess = null
        val api = TessBaseAPI()
        val ok = api.init(context.filesDir.absolutePath, spec)
        if (ok) {
            api.setVariable("tessedit_parallelize", "0")
            api.setVariable("user_defined_dpi", "240")
            api.setPageSegMode(TessBaseAPI.PageSegMode.PSM_SPARSE_TEXT)
            tess = api
            currentSpec = spec
        } else {
            api.recycle()
        }
    }

    @Synchronized
    fun recognizeBlocks(bitmap: Bitmap, maskRects: List<Rect> = emptyList()): List<TextBlock> {
        val api = tess ?: return emptyList()
        val dual = OcrEngine.preprocessDual(bitmap, maskRects, scale = 1.0f, pad = 12)
        return try {
            // Проход 1: тёмный текст на светлом фоне
            api.setImage(dual.normal)
            api.getUTF8Text()
            val lightLines = OcrEngine.extractLinesFromApi(
                tess = api, src = bitmap, scale = dual.scale, pad = dual.pad, strictGameFilter = true
            )

            // Проход 2: светлый/белый текст на тёмном фоне
            api.setImage(dual.inverted)
            api.getUTF8Text()
            val darkLines = OcrEngine.extractLinesFromApi(
                tess = api, src = bitmap, scale = dual.scale, pad = dual.pad, strictGameFilter = true
            )

            val merged = OcrEngine.mergeDualLines(lightLines, darkLines)
            OcrEngine.mergeLinesToBlocks(merged, bitmap)
        } finally {
            dual.normal.recycle()
            dual.inverted.recycle()
        }
    }

    @Synchronized
    fun close() {
        try { tess?.recycle() } catch (_: Exception) {}
        tess = null
    }
}

object OcrEngine {

    private const val MODEL_MARKER = "tessdata_v5_multilang.flag"
    private val allModels = listOf(
        "eng.traineddata",
        "rus.traineddata",
        "latin_fast.traineddata",
        "rus_fast.traineddata",
        "jpn_fast.traineddata",
        "chi_sim_fast.traineddata",
        "kor_fast.traineddata"
    )
    private val wordRegex = Regex("""[A-Za-zА-Яа-яЁёÀ-ÖØ-öø-ÿІіЇїЄєҐґ]+""")
    private val multiSpace = Regex("""\s+""")
    private val repeatChar = Regex("""(.)\1{3,}""")
    private val edgeJunk = charArrayOf('|', '_', '~', '^', '`', '[', ']', '{', '}', '\\', '/', '*', '=', '<', '>', '•', '·', ' ')
    private val vowels = "aeiouyаеёиоуыэюяäöüéèêëàáâíìîóòôúùûıİїєії"
    private val hudNoise = setOf(
        "fps", "lte", "volte", "kbps", "mbps", "wifi", "gsm", "tele2", "mts", "beeline", "megafon", "ping"
    )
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
        for (name in allModels) {
            val out = File(dir, name)
            if (forceCopy || !out.exists() || out.length() < 200_000L) {
                context.assets.open("tessdata/$name").use { input ->
                    FileOutputStream(out).use { output -> input.copyTo(output) }
                }
            }
        }
        if (forceCopy) marker.writeText("v5")
    }

    fun gameLangSpec(prefLang: String): String = when (prefLang) {
        "latin", "eng" -> "latin_fast"
        "rus" -> "rus_fast"
        "jpn" -> "jpn_fast+latin_fast"
        "chi_sim" -> "chi_sim_fast+latin_fast"
        "kor" -> "kor_fast+latin_fast"
        else -> "latin_fast+rus_fast"
    }

    fun recognize(context: Context, bitmap: Bitmap, lang: String): OcrResult {
        ensureTessdata(context)
        val dataPath = context.filesDir.absolutePath
        val isSingleLine = bitmap.width > bitmap.height * 4 && bitmap.height < 180
        val processed = preprocessSingleCrop(bitmap)

        return try {
            when (lang) {
                "jpn" -> {
                    val (t, c) = runPass(dataPath, processed, "jpn_fast+latin_fast", isSingleLine)
                    OcrResult(t, "jpn", c)
                }
                "chi_sim" -> {
                    val (t, c) = runPass(dataPath, processed, "chi_sim_fast+latin_fast", isSingleLine)
                    OcrResult(t, "chi_sim", c)
                }
                "kor" -> {
                    val (t, c) = runPass(dataPath, processed, "kor_fast+latin_fast", isSingleLine)
                    OcrResult(t, "kor", c)
                }
                "latin", "eng" -> {
                    val (t, c) = runPass(dataPath, processed, "latin_fast", isSingleLine)
                    OcrResult(t, "latin", c)
                }
                "rus" -> {
                    val (t, c) = runPass(dataPath, processed, "rus", isSingleLine)
                    OcrResult(t, "rus", c)
                }
                else -> recognizeAuto(dataPath, processed, isSingleLine)
            }
        } finally {
            if (processed !== bitmap) processed.recycle()
        }
    }

    fun recognizeBlocks(
        context: Context,
        bitmap: Bitmap,
        lang: String = "auto",
        fastMode: Boolean = false
    ): List<TextBlock> {
        ensureTessdata(context)
        val spec = gameLangSpec(lang)
        val maxDim = maxOf(bitmap.width, bitmap.height).coerceAtLeast(1)
        val scale = if (fastMode) {
            if (maxDim > 1440) 1440f / maxDim else 1.0f
        } else {
            if (maxDim < 1200) minOf(1.6f, 1800f / maxDim) else if (maxDim > 1800) 1800f / maxDim else 1.0f
        }
        val dual = preprocessDual(bitmap, emptyList(), scale = scale, pad = 20)
        val tess = TessBaseAPI()
        return try {
            if (!tess.init(context.filesDir.absolutePath, spec)) return emptyList()
            tess.setVariable("user_defined_dpi", "300")
            tess.setPageSegMode(TessBaseAPI.PageSegMode.PSM_SPARSE_TEXT)

            tess.setImage(dual.normal)
            tess.getUTF8Text()
            val lightLines = extractLinesFromApi(tess, bitmap, dual.scale, dual.pad, strictGameFilter = false)

            tess.setImage(dual.inverted)
            tess.getUTF8Text()
            val darkLines = extractLinesFromApi(tess, bitmap, dual.scale, dual.pad, strictGameFilter = false)

            val merged = mergeDualLines(lightLines, darkLines)
            mergeLinesToBlocks(merged, bitmap)
        } finally {
            tess.recycle()
            dual.normal.recycle()
            dual.inverted.recycle()
        }
    }

    internal fun preprocessDual(
        src: Bitmap,
        maskRects: List<Rect>,
        scale: Float,
        pad: Int
    ): DualPreprocessed {
        val w = (src.width * scale).toInt().coerceAtLeast(1)
        val h = (src.height * scale).toInt().coerceAtLeast(1)
        val scaled = if (abs(scale - 1.0f) > 0.04f) Bitmap.createScaledBitmap(src, w, h, true) else src

        val pixels = IntArray(w * h)
        scaled.getPixels(pixels, 0, w, 0, 0, w, h)
        if (scaled !== src) scaled.recycle()

        val luma = IntArray(pixels.size)
        val hist = IntArray(256)
        for (i in pixels.indices) {
            val p = pixels[i]
            val g = (((p shr 16) and 0xFF) * 77 + ((p shr 8) and 0xFF) * 150 + (p and 0xFF) * 29) shr 8
            luma[i] = g
            hist[g]++
        }

        val total = luma.size
        val lowTarget = (total * 0.01).toInt()
        val highTarget = (total * 0.99).toInt()
        var acc = 0; var lo = 0; var hi = 255
        for (v in 0..255) { acc += hist[v]; if (acc >= lowTarget) { lo = v; break } }
        acc = 0
        for (v in 0..255) { acc += hist[v]; if (acc >= highTarget) { hi = v; break } }
        val span = (hi - lo).coerceAtLeast(1)

        val normPixels = IntArray(pixels.size)
        val invPixels = IntArray(pixels.size)
        for (i in luma.indices) {
            val v = if (span > 20) (((luma[i] - lo) * 255) / span).coerceIn(0, 255) else luma[i]
            normPixels[i] = Color.rgb(v, v, v)
            val iv = 255 - v
            invPixels[i] = Color.rgb(iv, iv, iv)
        }

        val normBmp = wrapPaddedWithMask(normPixels, w, h, pad, scale, maskRects)
        val invBmp = wrapPaddedWithMask(invPixels, w, h, pad, scale, maskRects)
        return DualPreprocessed(normBmp, invBmp, scale, pad)
    }

    private fun wrapPaddedWithMask(
        pixels: IntArray,
        w: Int,
        h: Int,
        pad: Int,
        scale: Float,
        maskRects: List<Rect>
    ): Bitmap {
        val core = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        core.setPixels(pixels, 0, w, 0, 0, w, h)
        val padded = Bitmap.createBitmap(w + pad * 2, h + pad * 2, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(padded)
        canvas.drawColor(Color.WHITE)
        canvas.drawBitmap(core, pad.toFloat(), pad.toFloat(), null)
        core.recycle()

        if (maskRects.isNotEmpty()) {
            val maskPaint = Paint().apply { color = Color.WHITE; style = Paint.Style.FILL }
            for (mr in maskRects) {
                canvas.drawRect(
                    mr.left * scale + pad - 4f,
                    mr.top * scale + pad - 4f,
                    mr.right * scale + pad + 4f,
                    mr.bottom * scale + pad + 4f,
                    maskPaint
                )
            }
        }
        return padded
    }

    internal fun mergeDualLines(
        lightLines: List<DetectedLine>,
        darkLines: List<DetectedLine>
    ): List<Pair<Rect, String>> {
        val all = (lightLines + darkLines).sortedByDescending { it.conf }
        val kept = mutableListOf<DetectedLine>()
        for (cand in all) {
            var dup = false
            for (ex in kept) {
                if (overlapRatio(ex.rect, cand.rect) > 0.42f) {
                    dup = true
                    break
                }
            }
            if (!dup) kept.add(cand)
        }
        return kept.map { it.rect to it.text }
    }

    internal fun overlapRatio(a: Rect, b: Rect): Float {
        val il = maxOf(a.left, b.left)
        val it = maxOf(a.top, b.top)
        val ir = minOf(a.right, b.right)
        val ib = minOf(a.bottom, b.bottom)
        if (ir <= il || ib <= it) return 0f
        val inter = (ir - il).toLong() * (ib - it).toLong()
        val minArea = minOf(a.width().toLong() * a.height().toLong(), b.width().toLong() * b.height().toLong()).coerceAtLeast(1L)
        return inter.toFloat() / minArea.toFloat()
    }

    internal fun extractLinesFromApi(
        tess: TessBaseAPI,
        src: Bitmap,
        scale: Float,
        pad: Int,
        strictGameFilter: Boolean
    ): List<DetectedLine> {
        val iter = tess.resultIterator ?: return emptyList()
        val lines = mutableListOf<DetectedLine>()
        val level = TessBaseAPI.PageIteratorLevel.RIL_TEXTLINE
        try {
            iter.begin()
            do {
                val conf = iter.confidence(level)
                val raw0 = iter.getUTF8Text(level)?.replace("\n", " ")?.replace(multiSpace, " ")?.trim().orEmpty()
                val cleaned = fixMixedWords(raw0.trim(*edgeJunk))
                if (cleaned.isEmpty()) continue

                val box = iter.getBoundingRect(level) ?: continue
                val l = ((box.left - pad) / scale).toInt().coerceIn(0, src.width - 1)
                val t = ((box.top - pad) / scale).toInt().coerceIn(0, src.height - 1)
                val r = ((box.right - pad) / scale).toInt().coerceIn(l + 1, src.width)
                val b = ((box.bottom - pad) / scale).toInt().coerceIn(t + 1, src.height)
                val rect = Rect(l, t, r, b)

                if (strictGameFilter) {
                    if (!isValidGameLine(cleaned, conf, rect, src.height)) continue
                } else {
                    val sc = countScripts(cleaned)
                    if (conf < 38f) continue
                    if (sc.cjk == 0 && (sc.lat + sc.cyr) < 2) continue
                    if (rect.width() < 8 || rect.height() < 6) continue
                }

                lines.add(DetectedLine(rect, cleaned, conf))
            } while (iter.next(level))
        } finally {
            iter.delete()
        }
        return lines
    }

    private fun isValidGameLine(text: String, conf: Float, rect: Rect, imgH: Int): Boolean {
        if (rect.width() < 12 || rect.height() < 8) return false
        if (rect.height() > imgH * 0.34f) return false

        val sc = countScripts(text)
        if (sc.cjk >= 1) {
            val minCjkConf = if (sc.cjk == 1) 55f else 40f
            return conf >= minCjkConf
        }

        val letters = sc.lat + sc.cyr
        if (letters < 2) return false
        if (rect.height() > rect.width() * 1.9f && text.length <= 4) return false

        var nonWs = 0
        val freq = HashMap<Char, Int>()
        for (ch in text) {
            if (!ch.isWhitespace()) {
                nonWs++
                if (ch.isLetter()) {
                    val low = ch.lowercaseChar()
                    freq[low] = (freq[low] ?: 0) + 1
                }
            }
        }
        if (nonWs == 0) return false
        if (letters.toFloat() / nonWs < 0.42f) return false

        val minConf = when {
            letters <= 3 -> 56f
            letters <= 6 -> 47f
            else -> 40f
        }
        if (conf < minConf) return false

        val maxSame = freq.values.maxOrNull() ?: 0
        if (letters >= 4 && maxSame.toFloat() / letters > 0.70f) return false
        if (repeatChar.containsMatchIn(text.lowercase())) return false

        val words = wordRegex.findAll(text).map { it.value }.toList()
        if (words.isEmpty()) return false
        if (words.size == 1 && words[0].lowercase() in hudNoise) return false

        val hasVowelWord = words.any { w ->
            w.length >= 2 && w.lowercase().any { it in vowels }
        }
        if (!hasVowelWord && conf < 72f) return false

        return true
    }

    internal fun mergeLinesToBlocks(lines: List<Pair<Rect, String>>, src: Bitmap): List<TextBlock> {
        if (lines.isEmpty()) return emptyList()
        val sorted = lines.sortedWith(compareBy<Pair<Rect, String>> { it.first.top }.thenBy { it.first.left })
        val groups = mutableListOf<MutableList<Pair<Rect, String>>>()

        for (item in sorted) {
            val (rect, _) = item
            var matched = false
            for (g in groups) {
                val lastRect = g.last().first
                val avgH = g.map { it.first.height() }.average().toFloat().coerceAtLeast(10f)
                val vGap = rect.top - lastRect.bottom
                val overlapX = minOf(rect.right, lastRect.right) - maxOf(rect.left, lastRect.left)
                val closeLeft = abs(rect.left - lastRect.left) < avgH * 3.2f
                if (vGap in (-avgH * 0.35f).toInt()..(avgH * 1.15f).toInt() && (overlapX > 0 || closeLeft)) {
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
            val text = g.joinToString(" ") { it.second }.replace(multiSpace, " ").trim()
            TextBlock(union, text, sampleBackgroundColor(src, union))
        }
    }

    private fun sampleBackgroundColor(src: Bitmap, rect: Rect): Int {
        var rSum = 0L; var gSum = 0L; var bSum = 0L; var cnt = 0
        val pad = 3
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
        return if (cnt == 0) Color.rgb(18, 22, 34)
        else Color.rgb((rSum / cnt).toInt(), (gSum / cnt).toInt(), (bSum / cnt).toInt())
    }

    private fun recognizeAuto(dataPath: String, processed: Bitmap, isSingleLine: Boolean): OcrResult {
        val (mixText, mixConf) = runPass(dataPath, processed, "latin_fast+rus_fast", isSingleLine)
        val sc = countScripts(mixText)
        val total = sc.lat + sc.cyr
        if (total == 0 || mixConf < 45) {
            val (latText, latConf) = runPass(dataPath, processed, "latin_fast", isSingleLine)
            val (rusText, rusConf) = runPass(dataPath, processed, "rus", isSingleLine)
            return listOf(
                OcrResult(latText, "latin", latConf),
                OcrResult(rusText, "rus", rusConf),
                OcrResult(fixMixedWords(mixText), "auto", mixConf)
            ).maxByOrNull { scoreResult(it.text, it.confidence) } ?: OcrResult(latText, "latin", latConf)
        }
        val latRatio = sc.lat.toFloat() / total
        val cyrRatio = sc.cyr.toFloat() / total
        if (latRatio >= 0.80f) {
            val hasDiacritics = mixText.any { it.code > 127 && it.isLetter() }
            if (!hasDiacritics && (mixConf < 85 || hasMixedScriptWord(mixText))) {
                val (engText, engConf) = runPass(dataPath, processed, "eng", isSingleLine)
                if (scoreResult(engText, engConf) >= scoreResult(mixText, mixConf) - 4) return OcrResult(engText, "latin", engConf)
            } else if (hasDiacritics) {
                val (latText, latConf) = runPass(dataPath, processed, "latin_fast", isSingleLine)
                if (scoreResult(latText, latConf) >= scoreResult(mixText, mixConf) - 4) return OcrResult(latText, "latin", latConf)
            }
            return OcrResult(fixMixedWords(mixText), "latin", mixConf)
        }
        if (cyrRatio >= 0.80f) {
            if (mixConf < 85 || hasMixedScriptWord(mixText)) {
                val (rusText, rusConf) = runPass(dataPath, processed, "rus", isSingleLine)
                if (scoreResult(rusText, rusConf) >= scoreResult(mixText, mixConf) - 4) return OcrResult(rusText, "rus", rusConf)
            }
            return OcrResult(fixMixedWords(mixText), "rus", mixConf)
        }
        return OcrResult(fixMixedWords(mixText), "auto", mixConf)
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

    internal fun isCjkChar(ch: Char): Boolean {
        val c = ch.code
        return (c in 0x3040..0x30FF) || (c in 0x4E00..0x9FFF) || (c in 0x3400..0x4DBF) || (c in 0xAC00..0xD7AF)
    }

    internal fun countScripts(text: String): ScriptCounts {
        var lat = 0; var cyr = 0; var cjk = 0
        for (ch in text) {
            when {
                isCjkChar(ch) -> cjk++
                ch in 'А'..'Я' || ch in 'а'..'я' || ch == 'Ё' || ch == 'ё' || ch in "ІіЇїЄєҐґ" -> cyr++
                ch in 'A'..'Z' || ch in 'a'..'z' || (ch.code in 0x00C0..0x024F && ch.isLetter()) -> lat++
            }
        }
        return ScriptCounts(lat, cyr, cjk)
    }

    private fun hasMixedScriptWord(text: String): Boolean {
        for (m in wordRegex.findAll(text)) {
            val sc = countScripts(m.value)
            if (sc.lat > 0 && sc.cyr > 0) return true
        }
        return false
    }

    internal fun fixMixedWords(text: String): String = wordRegex.replace(text) { m ->
        val word = m.value
        val sc = countScripts(word)
        when {
            sc.cyr > sc.lat && sc.lat in 1..2 -> word.map { latToCyr[it] ?: it }.joinToString("")
            sc.lat > sc.cyr && sc.cyr in 1..2 -> word.map { cyrToLat[it] ?: it }.joinToString("")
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

    private fun preprocessSingleCrop(src: Bitmap): Bitmap {
        val minDim = minOf(src.width, src.height).coerceAtLeast(1)
        val maxDim = maxOf(src.width, src.height).coerceAtLeast(1)
        val rawScale = when {
            minDim < 220 -> 3.0f
            minDim < 500 -> 2.0f
            maxDim < 1200 -> 1.5f
            else -> 1.0f
        }
        val scale = minOf(rawScale, 2200f / maxDim).coerceAtLeast(1.0f)
        val w = (src.width * scale).toInt().coerceAtLeast(1)
        val h = (src.height * scale).toInt().coerceAtLeast(1)
        val scaled = if (scale > 1.05f) Bitmap.createScaledBitmap(src, w, h, true) else src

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

        val pad = 36
        val padded = Bitmap.createBitmap(w + pad * 2, h + pad * 2, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(padded)
        canvas.drawColor(Color.WHITE)
        canvas.drawBitmap(core, pad.toFloat(), pad.toFloat(), null)
        core.recycle()
        return padded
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
