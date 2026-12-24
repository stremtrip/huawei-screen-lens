package com.huaweigms.screenlens

import org.json.JSONArray
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

data class TranslationResult(
    val translatedText: String,
    val detectedLang: String,
    val targetLang: String
)

object Translator {

    private val cache = ConcurrentHashMap<String, String>()
    private const val SKIP_MARKER = "__SKIP__"
    private const val BATCH_SEP = "\n====\n"
    private val splitRegex = Regex("""\s*====\s*""")
    private val nonAlphaNum = Regex("""[^\p{L}\p{N}]""")

    fun getCachedGameTranslation(text: String, targetLang: String): Pair<Boolean, String?> {
        val key = "$targetLang:${text.trim().lowercase()}"
        val value = cache[key] ?: return false to null
        return true to (if (value == SKIP_MARKER) null else value)
    }

    fun translateGameBlock(text: String, targetLang: String): String? {
        val cleaned = text.trim()
        if (cleaned.isEmpty()) return null
        if (cache.size > 600) cache.clear()

        val key = "$targetLang:${cleaned.lowercase()}"
        cache[key]?.let { return if (it == SKIP_MARKER) null else it }

        // Быстрый пропуск уже русского текста, если цель — русский
        if (targetLang.equals("ru", ignoreCase = true) && isPureRussian(cleaned)) {
            cache[key] = SKIP_MARKER
            return null
        }

        val (translated, detected) = requestTranslation(cleaned, targetLang)
        val sameLang = detected.isNotBlank() && (
            detected.equals(targetLang, ignoreCase = true) ||
                (detected.startsWith("zh", ignoreCase = true) && targetLang.startsWith("zh", ignoreCase = true))
            )
        val normSrc = normalizeForCompare(cleaned)
        val normDst = normalizeForCompare(translated)

        if (sameLang || normDst.isEmpty() || normSrc == normDst) {
            cache[key] = SKIP_MARKER
            return null
        }

        cache[key] = translated
        return translated
    }

    fun translate(
        text: String,
        targetLang: String,
        autoSwitchIfSame: Boolean = true
    ): TranslationResult {
        val cleaned = text.trim()
        if (cleaned.isEmpty()) return TranslationResult("", "", targetLang)

        val (translated, detected) = requestTranslation(cleaned, targetLang)
        val isSameLang = detected.isNotBlank() && (
            detected.equals(targetLang, ignoreCase = true) ||
                (detected.startsWith("zh", ignoreCase = true) && targetLang.startsWith("zh", ignoreCase = true))
            )

        if (autoSwitchIfSame && isSameLang) {
            val altTarget = if (targetLang.equals("ru", ignoreCase = true)) "en" else "ru"
            val (altTranslated, _) = requestTranslation(cleaned, altTarget)
            return TranslationResult(altTranslated, detected, altTarget)
        }

        return TranslationResult(translated, detected, targetLang)
    }

    fun translateBatchCached(texts: List<String>, targetLang: String): List<String> {
        if (texts.isEmpty()) return emptyList()
        if (cache.size > 600) cache.clear()

        val result = MutableList(texts.size) { "" }
        val missingIndices = mutableListOf<Int>()
        val missingTexts = mutableListOf<String>()

        for (i in texts.indices) {
            val item = texts[i].trim()
            val key = "$targetLang:${item.lowercase()}"
            val cached = cache[key]
            if (cached != null) {
                result[i] = if (cached == SKIP_MARKER) item else cached
            } else {
                missingIndices.add(i)
                missingTexts.add(item)
            }
        }

        if (missingTexts.isEmpty()) return result

        try {
            val joined = missingTexts.joinToString(BATCH_SEP)
            val (translatedJoined, _) = requestTranslation(joined, targetLang)
            val parts = translatedJoined.split(splitRegex)
            if (parts.size == missingTexts.size) {
                for (k in missingIndices.indices) {
                    val tr = parts[k].trim()
                    val idx = missingIndices[k]
                    result[idx] = tr
                    cache["$targetLang:${missingTexts[k].lowercase()}"] = tr
                }
                return result
            }
        } catch (_: Exception) {
        }

        for (k in missingIndices.indices) {
            val idx = missingIndices[k]
            val src = missingTexts[k]
            val tr = try {
                requestTranslation(src, targetLang).first
            } catch (_: Exception) {
                src
            }
            result[idx] = tr
            cache["$targetLang:${src.lowercase()}"] = tr
        }
        return result
    }

    private fun isPureRussian(text: String): Boolean {
        var cyr = 0; var lat = 0
        for (ch in text) {
            if (ch in "іїєґІЇЄҐ") return false
            when {
                ch in 'А'..'Я' || ch in 'а'..'я' || ch == 'Ё' || ch == 'ё' -> cyr++
                ch in 'A'..'Z' || ch in 'a'..'z' -> lat++
            }
        }
        return cyr >= 3 && cyr * 100 / (cyr + lat).coerceAtLeast(1) >= 85
    }

    private fun normalizeForCompare(s: String): String =
        nonAlphaNum.replace(s.lowercase(), "")

    private fun requestTranslation(cleaned: String, targetLang: String): Pair<String, String> {
        val encoded = URLEncoder.encode(cleaned, "UTF-8")
        val url = "https://translate.googleapis.com/translate_a/single?client=gtx&sl=auto&tl=$targetLang&dt=t&q=$encoded"
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 9000
            readTimeout = 11000
            setRequestProperty("User-Agent", "Mozilla/5.0")
        }
        return try {
            val code = conn.responseCode
            if (code !in 200..299) throw RuntimeException("HTTP $code")
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            val root = JSONArray(body)
            val chunks = root.getJSONArray(0)
            val resultText = buildString {
                for (i in 0 until chunks.length()) {
                    val part = chunks.optJSONArray(i)?.optString(0)
                    if (!part.isNullOrEmpty() && part != "null") append(part)
                }
            }.trim()
            val detected = root.optString(2, "").trim()
            resultText to detected
        } finally {
            conn.disconnect()
        }
    }
}
