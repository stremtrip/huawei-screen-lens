package com.huaweigms.screenlens

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.googlecode.tesseract.android.TessBaseAPI
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs

data class OcrResult(val text: String, val usedLang: String, val confidence: Int)

data class TextBlock(
    val rect: Rect,
    val originalText: String,
    val bgColor: Int,
    var translatedText: String = ""
)

internal data class ScriptCounts(val lat: Int, val cyr: Int, val cjk: Int)
internal data class DetectedLine(val rect: Rect, val text: String, val conf: Float, val bgColor: Int)

class GameOcrSession(private val context: Context, prefLang: String, targetLang: String) {
    private var mlRecognizer: TextRecognizer? = null
    private var tessApi: TessBaseAPI? = null
    private var currentMode: String = ""

    init {
        switchLanguage(prefLang, targetLang)
    }

    @Synchronized
    fun switchLanguage(prefLang: String, targetLang: String) {
        val nextMode = resolveMode(prefLang, targetLang)
        if (nextMode == currentMode && (mlRecognizer != null || tessApi != null)) return
        releaseCurrent()
        currentMode = nextMode

        if (nextMode == "tess_rus") {
            initTess("rus_fast")
        } else {
            try {
                mlRecognizer = OcrEngine.createMlKitRecognizer(nextMode)
            } catch (_: Exception) {
                initTess("eng_fast")
            }
        }
    }

    private fun resolveMode(prefLang: String, targetLang: String): String = when (prefLang) {
        "rus" -> "tess_rus"
        "jpn" -> "ml_jpn"
        "chi_sim" -> "ml_chi"
        "kor" -> "ml_kor"
        "eng", "latin" -> "ml_latin"
        else -> if (targetLang.equals("en", ignoreCase = true)) "tess_rus" else "ml_latin"
    }

    private fun initTess(spec: String) {
        OcrEngine.ensureTessdata(context)
        val api = TessBaseAPI()
        if (api.init(context.filesDir.absolutePath, spec)) {
            api.setVariable("tessedit_parallelize", "0")
            api.setVariable("user_defined_dpi", "240")
            api.setPageSegMode(TessBaseAPI.PageSegMode.PSM_SPARSE_TEXT)
            tessApi = api
        } else {
            api.recycle()
        }
    }

    @Synchronized
    fun recognizeBlocks(bitmap: Bitmap, maskRects: List<Rect> = emptyList()): List<TextBlock> {
        val rec = mlRecognizer
        if (rec != null) {
            val masked = OcrEngine.applyMaskCopyIfNeeded(bitmap, maskRects)
            return try {
                val visionText = OcrEngine.runMlKitSync(rec, masked)
                if (visionText != null) {
                    val lines = OcrEngine.extractMlKitLines(visionText, bitmap, strictGameFilter = true)
                    OcrEngine.mergeLinesToBlocks(lines)
                } else {
                    emptyList()
                }
            } finally {
                if (masked !== bitmap) masked.recycle()
            }
        }

        val api = tessApi ?: return emptyList()
        val prep = OcrEngine.preprocessTesseractQuick(bitmap, maskRects)
        return try {
            api.setImage(prep)
            api.getUTF8Text()
            val lines = OcrEngine.extractTessLines(api, bitmap, pad = 12, strictGameFilter = true)
            OcrEngine.mergeLinesToBlocks(lines)
        } finally {
            prep.recycle()
        }
    }

    private fun releaseCurrent() {
        try { mlRecognizer?.close() } catch (_: Exception) {}
        mlRecognizer = null
        try { tessApi?.recycle() } catch (_: Exception) {}
        tessApi = null
    }

    @Synchronized
    fun close() {
        releaseCurrent()
    }
}

object OcrEngine {

    private const val MODEL_MARKER = "tessdata_v7_mlkit_hybrid.flag"
    private val tessModels = listOf(
        "eng.traineddata", "rus.traineddata", "eng_fast.traineddata", "rus_fast.traineddata"
    )
    private val wordRegex = Regex("""[A-Za-zА-Яа-яЁёÀ-ÖØ-öø-ÿІіЇїЄєҐґ]+""")
    private val multiSpace = Regex("""\s+""")
    private val repeatChar = Regex("""(.)\1{3,}""")
    private val timerRegex = Regex("""^(\d+\s*[dhmsDHMS]\s*)+$""")
    private val playerTagRegex = Regex("""^#[A-Z0-9]{5,}$""")
    private val edgeJunk = charArrayOf('|', '_', '~', '^', '`', '[', ']', '{', '}', '\\', '/', '*', '=', '<', '>', '•', '·', ' ')
    private val hudNoise = setOf(
        "fps", "lte", "volte", "kbps", "mbps", "wifi", "gsm", "tele2", "mts", "beeline", "megafon",
        "ping", "ms", "hp", "mp", "xp", "sp", "lv", "lvl", "ok"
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
        for (name in tessModels) {
            val out = File(dir, name)
            if (forceCopy || !out.exists() || out.length() < 200_000L) {
                context.assets.open("tessdata/$name").use { input ->
                    FileOutputStream(out).use { output -> input.copyTo(output) }
                }
            }
        }
        if (forceCopy) marker.writeText("v7")
    }

    internal fun createMlKitRecognizer(mode: String): TextRecognizer = when (mode) {
        "ml_chi", "chi_sim" -> TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
        "ml_jpn", "jpn" -> TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build())
        "ml_kor", "kor" -> TextRecognition.getClient(KoreanTextRecognizerOptions.Builder().build())
        else -> TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    }

    internal fun runMlKitSync(recognizer: TextRecognizer, bitmap: Bitmap): Text? {
        val image = InputImage.fromBitmap(bitmap, 0)
        val latch = CountDownLatch(1)
        var result: Text? = null
        recognizer.process(image)
            .addOnSuccessListener { txt ->
                result = txt
                latch.countDown()
            }
            .addOnFailureListener {
                latch.countDown()
            }
        try {
            latch.await(3000, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
        }
        return result
    }

    internal fun applyMaskCopyIfNeeded(src: Bitmap, maskRects: List<Rect>): Bitmap {
        if (maskRects.isEmpty()) return src
        val copy = src.copy(Bitmap.Config.ARGB_8888, true)
        val canvas = Canvas(copy)
        val paint = Paint().apply {
            color = Color.rgb(128, 128, 128)
            style = Paint.Style.FILL
        }
        for (r in maskRects) {
            canvas.drawRect(
                (r.left - 8).toFloat(), (r.top - 6).toFloat(),
                (r.right + 8).toFloat(), (r.bottom + 6).toFloat(),
                paint
            )
        }
        return copy
    }

    internal fun extractMlKitLines(visionText: Text, src: Bitmap, strictGameFilter: Boolean): List<DetectedLine> {
        val lines = mutableListOf<DetectedLine>()
        for (mlBlock in visionText.textBlocks) {
            for (line in mlBlock.lines) {
                val box = line.boundingBox ?: continue
                val cleaned = line.text.replace("\n", " ").replace(multiSpace, " ").trim(*edgeJunk)
                if (cleaned.isEmpty()) continue

                val rect = Rect(
                    box.left.coerceIn(0, src.width - 1),
                    box.top.coerceIn(0, src.height - 1),
                    box.right.coerceIn(1, src.width),
                    box.bottom.coerceIn(1, src.height)
                )
                if (rect.width() < 10 || rect.height() < 7) continue

                val confPct = if (line.confidence > 0f) line.confidence * 100f else 82f
                if (strictGameFilter && !isValidMlKitGameLine(cleaned, confPct, rect, src.height)) continue

                val bgColor = sampleMedianBackgroundColor(src, rect)
                lines.add(DetectedLine(rect, cleaned, confPct, bgColor))
            }
        }
        return lines
    }

    private fun isValidMlKitGameLine(text: String, confPct: Float, rect: Rect, imgH: Int): Boolean {
        if (rect.height() > imgH * 0.28f) return false
        val compact = text.replace(" ", "")
        if (playerTagRegex.matches(compact)) return false
        if (timerRegex.matches(text)) return false

        val sc = countScripts(text)
        if (sc.cjk >= 1) return confPct >= 35f

        val letters = sc.lat + sc.cyr
        if (letters < 2) return false

        var nonWs = 0
        for (ch in text) if (!ch.isWhitespace()) nonWs++
        if (nonWs == 0 || letters.toFloat() / nonWs < 0.36f) return false
        if (repeatChar.containsMatchIn(text.lowercase())) return false

        val words = wordRegex.findAll(text).map { it.value }.toList()
        if (words.isEmpty()) return false
        if (words.size == 1 && words[0].lowercase() in hudNoise) return false

        val minConf = if (letters <= 3) 50f else 32f
        return confPct >= minConf
    }

    fun recognize(context: Context, bitmap: Bitmap, lang: String): OcrResult {
        if (lang in listOf("eng", "latin", "jpn", "chi_sim", "kor")) {
            try {
                val rec = createMlKitRecognizer(lang)
                try {
                    val vt = runMlKitSync(rec, bitmap)
                    val txt = vt?.text?.trim().orEmpty()
                    if (txt.isNotBlank()) return OcrResult(cleanOcrText(txt), lang, 92)
                } finally {
                    rec.close()
                }
            } catch (_: Exception) {
            }
        }

        ensureTessdata(context)
        val dataPath = context.filesDir.absolutePath
        val isSingleLine = bitmap.width > bitmap.height * 4 && bitmap.height < 180
        val processed = preprocessSingleCrop(bitmap)
        return try {
            when (lang) {
                "eng", "latin" -> runPass(dataPath, processed, "eng", isSingleLine).let { OcrResult(it.first, "eng", it.second) }
                "rus" -> runPass(dataPath, processed, "rus", isSingleLine).let { OcrResult(it.first, "rus", it.second) }
                else -> recognizeAuto(dataPath, processed, isSingleLine)
            }
        } finally {
            if (processed !== bitmap) processed.recycle()
        }
    }

    fun recognizeBlocks(context: Context, bitmap: Bitmap, lang: String = "auto", fastMode: Boolean = false): List<TextBlock> {
        if (lang != "rus") {
            try {
                val rec = createMlKitRecognizer(lang)
                try {
                    val vt = runMlKitSync(rec, bitmap)
                    if (vt != null) {
                        val lines = extractMlKitLines(vt, bitmap, strictGameFilter = false)
                        if (lines.isNotEmpty()) return mergeLinesToBlocks(lines)
                    }
                } finally {
                    rec.close()
                }
            } catch (_: Exception) {
            }
        }

        ensureTessdata(context)
        val prep = preprocessTesseractQuick(bitmap, emptyList())
        val tess = TessBaseAPI()
        return try {
            if (!tess.init(context.filesDir.absolutePath, "rus_fast")) return emptyList()
            tess.setVariable("user_defined_dpi", "240")
            tess.setPageSegMode(TessBaseAPI.PageSegMode.PSM_SPARSE_TEXT)
            tess.setImage(prep)
            tess.getUTF8Text()
            mergeLinesToBlocks(extractTessLines(tess, bitmap, pad = 12, strictGameFilter = false))
        } finally {
            tess.recycle()
            prep.recycle()
        }
    }

    internal fun preprocessTesseractQuick(src: Bitmap, maskRects: List<Rect>): Bitmap {
        val w = src.width; val h = src.height
        val pixels = IntArray(w * h)
        src.getPixels(pixels, 0, w, 0, 0, w, h)
        var borderSum = 0L; var borderCnt = 0
        val luma = IntArray(pixels.size)
        for (y in 0 until h) {
            val row = y * w; val edgeY = y < 4 || y >= h - 4
            for (x in 0 until w) {
                val p = pixels[row + x]
                val g = (((p shr 16) and 0xFF) * 77 + ((p shr 8) and 0xFF) * 150 + (p and 0xFF) * 29) shr 8
                luma[row + x] = g
                if (edgeY || x < 4 || x >= w - 4) { borderSum += g; borderCnt++ }
            }
        }
        val isDark = borderCnt > 0 && (borderSum / borderCnt) < 128
        for (i in pixels.indices) {
            val v = if (isDark) 255 - luma[i] else luma[i]
            pixels[i] = Color.rgb(v, v, v)
        }
        val core = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        core.setPixels(pixels, 0, w, 0, 0, w, h)
        val pad = 12
        val padded = Bitmap.createBitmap(w + pad * 2, h + pad * 2, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(padded)
        canvas.drawColor(Color.WHITE)
        canvas.drawBitmap(core, pad.toFloat(), pad.toFloat(), null)
        core.recycle()
        if (maskRects.isNotEmpty()) {
            val mp = Paint().apply { color = Color.WHITE; style = Paint.Style.FILL }
            for (mr in maskRects) {
                canvas.drawRect(
                    (mr.left + pad - 10).toFloat(), (mr.top + pad - 10).toFloat(),
                    (mr.right + pad + 10).toFloat(), (mr.bottom + pad + 10).toFloat(), mp
                )
            }
        }
        return padded
    }

    internal fun extractTessLines(tess: TessBaseAPI, src: Bitmap, pad: Int, strictGameFilter: Boolean): List<DetectedLine> {
        val iter = tess.resultIterator ?: return emptyList()
        val lines = mutableListOf<DetectedLine>()
        val level = TessBaseAPI.PageIteratorLevel.RIL_TEXTLINE
        try {
            iter.begin()
            do {
                val conf = iter.confidence(level)
                val cleaned = iter.getUTF8Text(level)?.replace("\n", " ")?.replace(multiSpace, " ")?.trim(*edgeJunk).orEmpty()
                if (cleaned.length < 2) continue
                val box = iter.getBoundingRect(level) ?: continue
                val l = (box.left - pad).coerceIn(0, src.width - 1)
                val t = (box.top - pad).coerceIn(0, src.height - 1)
                val r = (box.right - pad).coerceIn(l + 1, src.width)
                val b = (box.bottom - pad).coerceIn(t + 1, src.height)
                val rect = Rect(l, t, r, b)
                if (strictGameFilter && (conf < 54f || rect.width() < 14 || rect.height() < 8)) continue
                lines.add(DetectedLine(rect, cleaned, conf, sampleMedianBackgroundColor(src, rect)))
            } while (iter.next(level))
        } finally {
            iter.delete()
        }
        return lines
    }

    internal fun overlapRatio(a: Rect, b: Rect): Float {
        val il = maxOf(a.left, b.left); val it = maxOf(a.top, b.top)
        val ir = minOf(a.right, b.right); val ib = minOf(a.bottom, b.bottom)
        if (ir <= il || ib <= it) return 0f
        val inter = (ir - il).toLong() * (ib - it).toLong()
        val minArea = minOf(a.width().toLong() * a.height().toLong(), b.width().toLong() * b.height().toLong()).coerceAtLeast(1L)
        return inter.toFloat() / minArea.toFloat()
    }

    internal fun mergeLinesToBlocks(lines: List<DetectedLine>): List<TextBlock> {
        if (lines.isEmpty()) return emptyList()
        val sorted = lines.sortedWith(compareBy<DetectedLine> { it.rect.top }.thenBy { it.rect.left })
        val groups = mutableListOf<MutableList<DetectedLine>>()

        for (item in sorted) {
            val rect = item.rect
            var matched = false
            for (g in groups) {
                val last = g.last(); val lastRect = last.rect
                val h1 = rect.height().coerceAtLeast(1); val h2 = lastRect.height().coerceAtLeast(1)
                if (maxOf(h1, h2).toFloat() / minOf(h1, h2).toFloat() > 1.38f) continue
                if (colorDist(item.bgColor, last.bgColor) > 65) continue
                val avgH = ((h1 + h2) / 2f).coerceAtLeast(10f)
                val vGap = rect.top - lastRect.bottom
                if (vGap < (-avgH * 0.25f).toInt() || vGap > (avgH * 0.62f).toInt()) continue
                val overlapX = minOf(rect.right, lastRect.right) - maxOf(rect.left, lastRect.left)
                val minW = minOf(rect.width(), lastRect.width()).coerceAtLeast(1)
                if (overlapX >= minW * 0.45f || abs(rect.left - lastRect.left) < avgH * 1.4f || abs(rect.centerX() - lastRect.centerX()) < avgH * 1.4f) {
                    g.add(item); matched = true; break
                }
            }
            if (!matched) groups.add(mutableListOf(item))
        }
        return groups.map { g ->
            val union = Rect(g[0].rect)
            for (i in 1 until g.size) union.union(g[i].rect)
            val text = buildString {
                for (i in g.indices) {
                    if (i > 0) { if (endsWith("-")) deleteCharAt(length - 1) else append(" ") }
                    append(g[i].text)
                }
            }.replace(multiSpace, " ").trim()
            TextBlock(union, text, g[0].bgColor)
        }
    }

    private fun colorDist(c1: Int, c2: Int): Int =
        abs(Color.red(c1) - Color.red(c2)) + abs(Color.green(c1) - Color.green(c2)) + abs(Color.blue(c1) - Color.blue(c2))

    internal fun sampleMedianBackgroundColor(src: Bitmap, rect: Rect): Int {
        val rs = ArrayList<Int>(24); val gs = ArrayList<Int>(24); val bs = ArrayList<Int>(24)
        val allR = ArrayList<Int>(24); val allG = ArrayList<Int>(24); val allB = ArrayList<Int>(24)
        val l = rect.left.coerceIn(0, src.width - 1); val r = rect.right.coerceIn(l, src.width - 1)
        val t = rect.top.coerceIn(0, src.height - 1); val b = rect.bottom.coerceIn(t, src.height - 1)
        val yTop = (t - 3).coerceIn(0, src.height - 1); val yBot = (b + 3).coerceIn(0, src.height - 1)
        val xLeft = (l - 4).coerceIn(0, src.width - 1); val xRight = (r + 4).coerceIn(0, src.width - 1)
        val yMid = ((t + b) / 2).coerceIn(0, src.height - 1)

        fun addSample(x: Int, y: Int) {
            val p = src.getPixel(x, y)
            val cr = Color.red(p); val cg = Color.green(p); val cb = Color.blue(p)
            val lum = (cr * 30 + cg * 59 + cb * 11) / 100
            val sat = maxOf(cr, maxOf(cg, cb)) - minOf(cr, minOf(cg, cb))
            allR.add(cr); allG.add(cg); allB.add(cb)
            if (lum < 36 || (lum > 235 && sat < 20)) return
            rs.add(cr); gs.add(cg); bs.add(cb)
        }
        val step = ((r - l) / 5).coerceAtLeast(1)
        var x = l
        while (x <= r) { addSample(x, yTop); addSample(x, yBot); x += step }
        addSample(xLeft, yMid); addSample(xRight, yMid); addSample(xLeft, yTop); addSample(xRight, yBot)

        val useR = if (rs.size >= 4) rs else allR
        val useG = if (gs.size >= 4) gs else allG
        val useB = if (bs.size >= 4) bs else allB
        if (useR.isEmpty()) return Color.rgb(24, 28, 40)
        useR.sort(); useG.sort(); useB.sort()
        val m = useR.size / 2
        return Color.rgb(useR[m], useG[m], useB[m])
    }

    private fun recognizeAuto(dataPath: String, processed: Bitmap, isSingleLine: Boolean): OcrResult {
        val (mixText, mixConf) = runPass(dataPath, processed, "eng+rus", isSingleLine)
        val sc = countScripts(mixText)
        val total = sc.lat + sc.cyr
        if (total == 0 || mixConf < 45) {
            val (engText, engConf) = runPass(dataPath, processed, "eng", isSingleLine)
            val (rusText, rusConf) = runPass(dataPath, processed, "rus", isSingleLine)
            return listOf(OcrResult(engText, "eng", engConf), OcrResult(rusText, "rus", rusConf), OcrResult(fixMixedWords(mixText), "auto", mixConf))
                .maxByOrNull { scoreResult(it.text, it.confidence) } ?: OcrResult(engText, "eng", engConf)
        }
        val latRatio = sc.lat.toFloat() / total
        val cyrRatio = sc.cyr.toFloat() / total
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
        val rawScale = when { minDim < 220 -> 3.0f; minDim < 500 -> 2.0f; maxDim < 1200 -> 1.5f; else -> 1.0f }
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
            val rowOff = y * w; val isBorderY = y < 4 || y >= h - 4
            for (x in 0 until w) {
                val p = pixels[rowOff + x]
                val g = (((p shr 16) and 0xFF) * 77 + ((p shr 8) and 0xFF) * 150 + (p and 0xFF) * 29) shr 8
                luma[rowOff + x] = g
                if (isBorderY || x < 4 || x >= w - 4) { borderSum += g; borderCount++ }
            }
        }
        val isDarkBg = borderCount > 0 && (borderSum / borderCount) < 128
        val hist = IntArray(256)
        for (i in luma.indices) { val v = if (isDarkBg) 255 - luma[i] else luma[i]; luma[i] = v; hist[v]++ }

        val total = luma.size
        val lowTarget = (total * 0.02).toInt(); val highTarget = (total * 0.98).toInt()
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
