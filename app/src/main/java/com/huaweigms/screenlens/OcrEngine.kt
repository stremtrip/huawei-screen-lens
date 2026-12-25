package com.huaweigms.screenlens

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.os.Process
import com.googlecode.tesseract.android.TessBaseAPI
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.Executors
import kotlin.math.abs

data class OcrResult(val text: String, val usedLang: String, val confidence: Int)

data class TextBlock(
    val rect: Rect,
    val originalText: String,
    val bgColor: Int,
    var translatedText: String = ""
)

internal data class ScriptCounts(val lat: Int, val cyr: Int, val cjk: Int)
internal data class DetectedLine(val rect: Rect, val text: String, val conf: Float, val bgColor: Int, val priorityBonus: Float = 0f)
internal data class DualPreprocessed(val darkOnLight: Bitmap, val brightText: Bitmap, val scale: Float, val pad: Int)

class GameOcrSession(private val context: Context, prefLang: String, targetLang: String) {
    private var brightApi: TessBaseAPI? = null
    private var darkApi: TessBaseAPI? = null
    private var currentSpec: String = ""

    private val darkExecutor = Executors.newSingleThreadExecutor { r ->
        Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
            r.run()
        }, "GameOcrDarkWorker")
    }

    init {
        OcrEngine.ensureTessdata(context)
        initBoth(OcrEngine.gameLangSpec(prefLang, targetLang))
    }

    @Synchronized
    fun switchLanguage(prefLang: String, targetLang: String) {
        val nextSpec = OcrEngine.gameLangSpec(prefLang, targetLang)
        if (nextSpec == currentSpec && brightApi != null && darkApi != null) return
        initBoth(nextSpec)
    }

    private fun createApi(spec: String): TessBaseAPI? {
        val api = TessBaseAPI()
        return if (api.init(context.filesDir.absolutePath, spec)) {
            api.setVariable("tessedit_parallelize", "0")
            api.setVariable("user_defined_dpi", "240")
            api.setPageSegMode(TessBaseAPI.PageSegMode.PSM_SPARSE_TEXT)
            api
        } else {
            api.recycle()
            null
        }
    }

    private fun initBoth(spec: String) {
        try { brightApi?.recycle() } catch (_: Exception) {}
        brightApi = createApi(spec)
        try {
            darkExecutor.submit {
                try { darkApi?.recycle() } catch (_: Exception) {}
                darkApi = createApi(spec)
            }.get()
        } catch (_: Exception) {}
        currentSpec = spec
    }

    @Synchronized
    fun recognizeBlocks(bitmap: Bitmap, maskRects: List<Rect> = emptyList()): List<TextBlock> {
        val bApi = brightApi ?: return emptyList()
        val dual = OcrEngine.preprocessGameDual(bitmap, maskRects, scale = 1.0f, pad = 14)
        return try {
            val darkFuture = darkExecutor.submit<List<DetectedLine>> {
                val dApi = darkApi ?: return@submit emptyList()
                dApi.setImage(dual.darkOnLight)
                dApi.getUTF8Text()
                OcrEngine.extractLinesFromApi(
                    tess = dApi, src = bitmap, scale = dual.scale, pad = dual.pad,
                    isBrightPass = false, strictGameFilter = true
                )
            }

            bApi.setImage(dual.brightText)
            bApi.getUTF8Text()
            val brightLines = OcrEngine.extractLinesFromApi(
                tess = bApi, src = bitmap, scale = dual.scale, pad = dual.pad,
                isBrightPass = true, strictGameFilter = true
            )

            val darkLines = try { darkFuture.get() } catch (_: Exception) { emptyList() }
            val merged = OcrEngine.mergeDualLines(brightLines, darkLines)
            val horiz = OcrEngine.mergeHorizontalFragments(merged)
            OcrEngine.mergeLinesToBlocks(horiz)
        } finally {
            dual.darkOnLight.recycle()
            dual.brightText.recycle()
        }
    }

    @Synchronized
    fun close() {
        try { brightApi?.recycle() } catch (_: Exception) {}
        brightApi = null
        try {
            darkExecutor.submit {
                try { darkApi?.recycle() } catch (_: Exception) {}
                darkApi = null
            }.get()
        } catch (_: Exception) {}
        try { darkExecutor.shutdownNow() } catch (_: Exception) {}
    }
}

object OcrEngine {

    private const val MODEL_MARKER = "tessdata_v6_clean_ocr.flag"
    private val allModels = listOf(
        "eng.traineddata", "rus.traineddata", "eng_fast.traineddata", "rus_fast.traineddata",
        "latin_fast.traineddata", "jpn_fast.traineddata", "chi_sim_fast.traineddata", "kor_fast.traineddata"
    )
    private val wordRegex = Regex("""[A-Za-zА-Яа-яЁёÀ-ÖØ-öø-ÿІіЇїЄєҐґ]+""")
    private val multiSpace = Regex("""\s+""")
    private val repeatChar = Regex("""(.)\1{3,}""")
    private val weirdSymbols = Regex("""[@#$^~=_\\{}\[\]<>§±¤¦¬]""")
    private val playerTagRegex = Regex("""^#[A-Z0-9]{5,}$""")
    private val zeroInWord = Regex("""(?<=[A-Za-z])0(?=[A-Za-z])""")
    private val oneInWord = Regex("""(?<=[a-z])1(?=[a-z])""")
    private val pipeBeforeLower = Regex("""\|(?=[a-z])""")
    private val pipeInsideLower = Regex("""(?<=[a-z])\|(?=[a-z])""")
    private val edgeJunk = charArrayOf('|', '_', '~', '^', '`', '[', ']', '{', '}', '\\', '/', '*', '=', '<', '>', '•', '·', ' ')
    private val vowels = "aeiouyаеёиоуыэюяäöüéèêëàáâíìîóòôúùûıİїєії"
    private val hudNoise = setOf(
        "fps", "lte", "volte", "kbps", "mbps", "wifi", "gsm", "tele2", "mts", "beeline", "megafon",
        "ping", "ms", "hp", "mp", "xp", "sp", "lv", "lvl", "atk", "def", "dmg", "dps", "afk", "ok"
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
        if (forceCopy) marker.writeText("v6")
    }

    fun gameLangSpec(prefLang: String, targetLang: String = "ru"): String = when (prefLang) {
        "eng" -> "eng_fast"
        "latin" -> "latin_fast"
        "rus" -> "rus_fast"
        "jpn" -> "jpn_fast+eng_fast"
        "chi_sim" -> "chi_sim_fast+eng_fast"
        "kor" -> "kor_fast+eng_fast"
        else -> when {
            targetLang.equals("ru", ignoreCase = true) -> "eng_fast"
            targetLang.equals("en", ignoreCase = true) -> "rus_fast"
            else -> "eng_fast+rus_fast"
        }
    }

    fun recognize(context: Context, bitmap: Bitmap, lang: String): OcrResult {
        ensureTessdata(context)
        val dataPath = context.filesDir.absolutePath
        val isSingleLine = bitmap.width > bitmap.height * 4 && bitmap.height < 180
        val processed = preprocessSingleCrop(bitmap)
        return try {
            when (lang) {
                "jpn" -> runPass(dataPath, processed, "jpn_fast+eng_fast", isSingleLine).let { OcrResult(it.first, "jpn", it.second) }
                "chi_sim" -> runPass(dataPath, processed, "chi_sim_fast+eng_fast", isSingleLine).let { OcrResult(it.first, "chi_sim", it.second) }
                "kor" -> runPass(dataPath, processed, "kor_fast+eng_fast", isSingleLine).let { OcrResult(it.first, "kor", it.second) }
                "latin" -> runPass(dataPath, processed, "latin_fast", isSingleLine).let { OcrResult(it.first, "latin", it.second) }
                "eng" -> runPass(dataPath, processed, "eng", isSingleLine).let { OcrResult(it.first, "eng", it.second) }
                "rus" -> runPass(dataPath, processed, "rus", isSingleLine).let { OcrResult(it.first, "rus", it.second) }
                else -> recognizeAuto(dataPath, processed, isSingleLine)
            }
        } finally {
            if (processed !== bitmap) processed.recycle()
        }
    }

    fun recognizeBlocks(context: Context, bitmap: Bitmap, lang: String = "auto", fastMode: Boolean = false): List<TextBlock> {
        ensureTessdata(context)
        val spec = gameLangSpec(lang, "ru")
        val maxDim = maxOf(bitmap.width, bitmap.height).coerceAtLeast(1)
        val scale = if (fastMode) {
            if (maxDim > 1500) 1500f / maxDim else 1.0f
        } else {
            if (maxDim < 1200) minOf(1.6f, 1800f / maxDim) else if (maxDim > 1800) 1800f / maxDim else 1.0f
        }
        val dual = preprocessGameDual(bitmap, emptyList(), scale = scale, pad = 20)
        val tess = TessBaseAPI()
        return try {
            if (!tess.init(context.filesDir.absolutePath, spec)) return emptyList()
            tess.setVariable("user_defined_dpi", "300")
            tess.setPageSegMode(TessBaseAPI.PageSegMode.PSM_SPARSE_TEXT)

            tess.setImage(dual.brightText)
            tess.getUTF8Text()
            val brightLines = extractLinesFromApi(tess, bitmap, dual.scale, dual.pad, isBrightPass = true, strictGameFilter = false)

            tess.setImage(dual.darkOnLight)
            tess.getUTF8Text()
            val darkLines = extractLinesFromApi(tess, bitmap, dual.scale, dual.pad, isBrightPass = false, strictGameFilter = false)

            mergeLinesToBlocks(mergeHorizontalFragments(mergeDualLines(brightLines, darkLines)))
        } finally {
            tess.recycle()
            dual.darkOnLight.recycle()
            dual.brightText.recycle()
        }
    }

    internal fun preprocessGameDual(src: Bitmap, maskRects: List<Rect>, scale: Float, pad: Int): DualPreprocessed {
        val w = (src.width * scale).toInt().coerceAtLeast(1)
        val h = (src.height * scale).toInt().coerceAtLeast(1)
        val scaled = if (abs(scale - 1.0f) > 0.04f) Bitmap.createScaledBitmap(src, w, h, true) else src
        val size = w * h
        val pixels = IntArray(size)
        scaled.getPixels(pixels, 0, w, 0, 0, w, h)
        if (scaled !== src) scaled.recycle()

        val luma = IntArray(size)
        val satArr = IntArray(size)
        val hist = IntArray(256)

        // Грубая карта фона по тайлам 32x32, чтобы на светлых панелях не заливать дырки внутри букв a, e, o, g
        val tileStep = 32
        val tw = (w + tileStep - 1) / tileStep
        val th = (h + tileStep - 1) / tileStep
        val tLumSum = LongArray(tw * th)
        val tSatSum = LongArray(tw * th)
        val tCnt = IntArray(tw * th)

        for (y in 0 until h) {
            val row = y * w
            val tyRow = (y / tileStep) * tw
            for (x in 0 until w) {
                val i = row + x
                val p = pixels[i]
                val r = (p shr 16) and 0xFF
                val g = (p shr 8) and 0xFF
                val b = p and 0xFF
                val lum = (r * 77 + g * 150 + b * 29) shr 8
                val sat = maxOf(r, maxOf(g, b)) - minOf(r, minOf(g, b))
                luma[i] = lum
                satArr[i] = sat
                hist[lum]++
                if ((x and 1) == 0 && (y and 1) == 0) {
                    val ti = tyRow + (x / tileStep)
                    tLumSum[ti] += lum
                    tSatSum[ti] += sat
                    tCnt[ti]++
                }
            }
        }

        val tileIsLightPanel = BooleanArray(tw * th)
        val tileAvgLum = IntArray(tw * th)
        for (ti in tCnt.indices) {
            val c = tCnt[ti].coerceAtLeast(1)
            val avgL = (tLumSum[ti] / c).toInt()
            val avgS = (tSatSum[ti] / c).toInt()
            tileAvgLum[ti] = avgL
            tileIsLightPanel[ti] = avgL >= 195 && avgS <= 34
        }

        val isBright = BooleanArray(size)
        for (y in 0 until h) {
            val row = y * w
            val tyRow = (y / tileStep) * tw
            for (x in 0 until w) {
                val i = row + x
                val ti = tyRow + (x / tileStep)
                val lum = luma[i]
                val sat = satArr[i]
                isBright[i] = if (tileIsLightPanel[ti]) {
                    // На светлой панели берём только чисто белые буквы, заметно ярче самой панели
                    lum >= (tileAvgLum[ti] + 8).coerceAtMost(246) && lum >= 232 && sat <= 38
                } else {
                    lum >= 164 && sat <= 104
                }
            }
        }

        val distL = ByteArray(size)
        val distR = ByteArray(size)
        val distU = ByteArray(size)
        val distD = ByteArray(size)

        for (y in 0 until h) {
            val row = y * w
            var d = 120
            for (x in 0 until w) {
                val idx = row + x
                if (!isBright[idx]) d = 0 else if (d < 120) d++
                distL[idx] = d.toByte()
            }
            d = 120
            for (x in (w - 1) downTo 0) {
                val idx = row + x
                if (!isBright[idx]) d = 0 else if (d < 120) d++
                distR[idx] = d.toByte()
            }
        }
        val colD = IntArray(w) { 120 }
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                val idx = row + x
                if (!isBright[idx]) colD[x] = 0 else if (colD[x] < 120) colD[x]++
                distU[idx] = colD[x].toByte()
            }
        }
        colD.fill(120)
        for (y in (h - 1) downTo 0) {
            val row = y * w
            for (x in 0 until w) {
                val idx = row + x
                if (!isBright[idx]) colD[x] = 0 else if (colD[x] < 120) colD[x]++
                distD[idx] = colD[x].toByte()
            }
        }

        val shortSide = minOf(w, h).coerceAtLeast(1)
        val maxStroke = (shortSide * 0.036f).toInt().coerceIn(16, 32)
        val maxSpan = (shortSide * 0.105f).toInt().coerceIn(48, 88)

        val brightPixels = IntArray(size)
        for (i in 0 until size) {
            if (isBright[i]) {
                val hSpan = distL[i].toInt() + distR[i].toInt()
                val vSpan = distU[i].toInt() + distD[i].toInt()
                if ((hSpan <= maxStroke && vSpan <= maxSpan) || (vSpan <= maxStroke && hSpan <= maxSpan)) {
                    val outV = ((255 - luma[i]) * 2).coerceIn(0, 70)
                    brightPixels[i] = Color.rgb(outV, outV, outV)
                } else brightPixels[i] = Color.WHITE
            } else brightPixels[i] = Color.WHITE
        }

        val lowTarget = (size * 0.01).toInt()
        val highTarget = (size * 0.99).toInt()
        var acc = 0; var lo = 0; var hi = 255
        for (v in 0..255) { acc += hist[v]; if (acc >= lowTarget) { lo = v; break } }
        acc = 0
        for (v in 0..255) { acc += hist[v]; if (acc >= highTarget) { hi = v; break } }
        val span = (hi - lo).coerceAtLeast(1)

        val darkOnLightPixels = IntArray(size)
        for (i in 0 until size) {
            val v = if (span > 20) (((luma[i] - lo) * 255) / span).coerceIn(0, 255) else luma[i]
            darkOnLightPixels[i] = Color.rgb(v, v, v)
        }

        return DualPreprocessed(
            wrapPaddedWithMask(darkOnLightPixels, w, h, pad, scale, maskRects),
            wrapPaddedWithMask(brightPixels, w, h, pad, scale, maskRects),
            scale, pad
        )
    }

    private fun wrapPaddedWithMask(pixels: IntArray, w: Int, h: Int, pad: Int, scale: Float, maskRects: List<Rect>): Bitmap {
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
                    mr.left * scale + pad - 12f, mr.top * scale + pad - 12f,
                    mr.right * scale + pad + 12f, mr.bottom * scale + pad + 12f,
                    maskPaint
                )
            }
        }
        return padded
    }

    internal fun mergeDualLines(brightLines: List<DetectedLine>, darkLines: List<DetectedLine>): List<DetectedLine> {
        val all = (brightLines + darkLines).sortedByDescending { it.conf + it.priorityBonus }
        val kept = mutableListOf<DetectedLine>()
        for (cand in all) {
            var dup = false
            for (ex in kept) {
                if (overlapRatio(ex.rect, cand.rect) > 0.25f) { dup = true; break }
            }
            if (!dup) kept.add(cand)
        }
        return kept
    }

    internal fun mergeHorizontalFragments(lines: List<DetectedLine>): List<DetectedLine> {
        if (lines.size <= 1) return lines
        val sorted = lines.sortedWith(compareBy<DetectedLine> { it.rect.centerY() / 12 }.thenBy { it.rect.left })
        val result = mutableListOf<DetectedLine>()
        for (item in sorted) {
            var mergedIdx = -1
            for (i in result.indices) {
                val ex = result[i]
                val h1 = ex.rect.height().coerceAtLeast(1)
                val h2 = item.rect.height().coerceAtLeast(1)
                if (maxOf(h1, h2).toFloat() / minOf(h1, h2).toFloat() > 1.55f) continue
                val overlapY = minOf(ex.rect.bottom, item.rect.bottom) - maxOf(ex.rect.top, item.rect.top)
                if (overlapY < minOf(h1, h2) * 0.45f) continue
                if (colorDist(ex.bgColor, item.bgColor) > 60) continue
                val avgH = (h1 + h2) / 2f
                val hGap = item.rect.left - ex.rect.right
                if (hGap >= (-avgH * 0.35f).toInt() && hGap <= (avgH * 1.9f).toInt()) {
                    mergedIdx = i; break
                }
            }
            if (mergedIdx >= 0) {
                val ex = result[mergedIdx]
                val avgH = (ex.rect.height() + item.rect.height()) / 2f
                val sep = if (item.rect.left - ex.rect.right < avgH * 0.16f) "" else " "
                val union = Rect(ex.rect).apply { union(item.rect) }
                result[mergedIdx] = DetectedLine(
                    union, (ex.text + sep + item.text).replace(multiSpace, " ").trim(),
                    (ex.conf + item.conf) / 2f, ex.bgColor, maxOf(ex.priorityBonus, item.priorityBonus)
                )
            } else result.add(item)
        }
        return result
    }

    internal fun overlapRatio(a: Rect, b: Rect): Float {
        val il = maxOf(a.left, b.left); val it = maxOf(a.top, b.top)
        val ir = minOf(a.right, b.right); val ib = minOf(a.bottom, b.bottom)
        if (ir <= il || ib <= it) return 0f
        val inter = (ir - il).toLong() * (ib - it).toLong()
        val minArea = minOf(a.width().toLong() * a.height().toLong(), b.width().toLong() * b.height().toLong()).coerceAtLeast(1L)
        return inter.toFloat() / minArea.toFloat()
    }

    internal fun extractLinesFromApi(
        tess: TessBaseAPI, src: Bitmap, scale: Float, pad: Int,
        isBrightPass: Boolean, strictGameFilter: Boolean
    ): List<DetectedLine> {
        val iter = tess.resultIterator ?: return emptyList()
        val lines = mutableListOf<DetectedLine>()
        val level = TessBaseAPI.PageIteratorLevel.RIL_TEXTLINE
        try {
            iter.begin()
            do {
                val conf = iter.confidence(level)
                val raw0 = iter.getUTF8Text(level)?.replace("\n", " ")?.replace(multiSpace, " ")?.trim().orEmpty()
                val cleaned = fixOcrArtifacts(fixMixedWords(raw0.trim(*edgeJunk)))
                if (cleaned.isEmpty()) continue
                val box = iter.getBoundingRect(level) ?: continue
                val l = ((box.left - pad) / scale).toInt().coerceIn(0, src.width - 1)
                val t = ((box.top - pad) / scale).toInt().coerceIn(0, src.height - 1)
                val r = ((box.right - pad) / scale).toInt().coerceIn(l + 1, src.width)
                val b = ((box.bottom - pad) / scale).toInt().coerceIn(t + 1, src.height)
                val rect = Rect(l, t, r, b)

                val bgColor = sampleMedianBackgroundColor(src, rect)
                val bgLuma = (Color.red(bgColor) * 299 + Color.green(bgColor) * 587 + Color.blue(bgColor) * 114) / 1000
                val contrast = sampleLocalContrast(src, rect)

                if (strictGameFilter) {
                    val minContrast = if (isBrightPass) 42 else 36
                    if (contrast < minContrast) continue
                    if (!isBrightPass && bgLuma < 110) continue
                    if (!isValidGameLine(cleaned, conf, rect, src.height, isBrightPass)) continue
                } else {
                    val sc = countScripts(cleaned)
                    if (conf < 40f || contrast < 35) continue
                    if (sc.cjk == 0 && (sc.lat + sc.cyr) < 2) continue
                    if (rect.width() < 8 || rect.height() < 6) continue
                }

                // Небольшой приоритет белому проходу только на тёмных/цветных кнопках; на светлых панелях побеждает честная уверенность
                val bonus = if (isBrightPass && bgLuma < 178) 4f else 0f
                lines.add(DetectedLine(rect, cleaned, conf, bgColor, bonus))
            } while (iter.next(level))
        } finally {
            iter.delete()
        }
        return lines
    }

    private fun fixOcrArtifacts(s: String): String {
        var out = pipeInsideLower.replace(s, "l")
        out = pipeBeforeLower.replace(out, "I")
        out = zeroInWord.replace(out, "o")
        out = oneInWord.replace(out, "l")
        return out
    }

    private fun isValidGameLine(text: String, conf: Float, rect: Rect, imgH: Int, isBrightPass: Boolean): Boolean {
        val minH = if (isBrightPass) 9 else 8
        if (rect.width() < 14 || rect.height() < minH) return false
        if (rect.height() > imgH * 0.28f) return false
        if (playerTagRegex.matches(text.replace(" ", ""))) return false
        if (weirdSymbols.findAll(text).count() >= 2) return false

        val sc = countScripts(text)
        if (sc.cjk >= 1) return conf >= (if (sc.cjk == 1) 66f else 48f)

        val letters = sc.lat + sc.cyr
        if (letters < 2) return false
        if (rect.height() > rect.width() * 1.5f && text.length <= 5) return false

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
        if (nonWs == 0 || letters.toFloat() / nonWs < 0.56f) return false

        val bonus = if (isBrightPass) 3f else 0f
        val minConf = when {
            letters <= 2 -> 80f - bonus
            letters <= 4 -> 60f - bonus
            letters <= 8 -> 52f - bonus
            else -> 46f - bonus
        }
        if (conf < minConf) return false

        val maxSame = freq.values.maxOrNull() ?: 0
        if (letters >= 4 && maxSame.toFloat() / letters > 0.65f) return false
        if (repeatChar.containsMatchIn(text.lowercase())) return false

        val words = wordRegex.findAll(text).map { it.value }.toList()
        if (words.isEmpty()) return false
        if (words.size == 1 && words[0].lowercase() in hudNoise) return false
        if (words.size >= 3 && words.count { it.length == 1 }.toFloat() / words.size > 0.45f) return false

        var weirdCaseWords = 0
        for (w in words) {
            if (w.length >= 4 && !w.all { it.isUpperCase() } && !w.all { it.isLowerCase() }) {
                var flips = 0
                for (i in 1 until w.length) if (w[i].isUpperCase() != w[i - 1].isUpperCase()) flips++
                if (flips >= 3) weirdCaseWords++
            }
        }
        if (weirdCaseWords > 0 && weirdCaseWords.toFloat() / words.size >= 0.5f) return false

        return words.any { w -> w.length >= 2 && w.lowercase().any { it in vowels } && !hasLongConsonantRun(w) }
    }

    private fun hasLongConsonantRun(word: String): Boolean {
        var run = 0
        for (ch in word.lowercase()) {
            if (ch.isLetter() && ch !in vowels) {
                run++
                if (run >= 5 && word.length <= 7) return true
            } else run = 0
        }
        return false
    }

    private fun sampleLocalContrast(src: Bitmap, rect: Rect): Int {
        val l = rect.left.coerceIn(0, src.width - 1); val t = rect.top.coerceIn(0, src.height - 1)
        val r = rect.right.coerceIn(l + 1, src.width); val b = rect.bottom.coerceIn(t + 1, src.height)
        val stepX = ((r - l) / 8).coerceAtLeast(1); val stepY = ((b - t) / 5).coerceAtLeast(1)
        var minL = 255; var maxL = 0
        var y = t
        while (y < b) {
            var x = l
            while (x < r) {
                val p = src.getPixel(x, y)
                val lum = (Color.red(p) * 30 + Color.green(p) * 59 + Color.blue(p) * 11) / 100
                if (lum < minL) minL = lum; if (lum > maxL) maxL = lum
                x += stepX
            }
            y += stepY
        }
        return maxL - minL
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
                if (colorDist(item.bgColor, last.bgColor) > 55) continue
                val avgH = ((h1 + h2) / 2f).coerceAtLeast(10f)
                val vGap = rect.top - lastRect.bottom
                if (vGap < (-avgH * 0.20f).toInt() || vGap > (avgH * 0.58f).toInt()) continue
                val overlapX = minOf(rect.right, lastRect.right) - maxOf(rect.left, lastRect.left)
                val minW = minOf(rect.width(), lastRect.width()).coerceAtLeast(1)
                if (overlapX >= minW * 0.50f || abs(rect.left - lastRect.left) < avgH * 1.4f || abs(rect.centerX() - lastRect.centerX()) < avgH * 1.4f) {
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

    private fun sampleMedianBackgroundColor(src: Bitmap, rect: Rect): Int {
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
            if (lum < 38 || (lum > 235 && sat < 20)) return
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
            fixOcrArtifacts(cleanOcrText(bestRaw)) to bestConf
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
