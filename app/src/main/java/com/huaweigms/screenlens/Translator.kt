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
    private const val BATCH_SEP = "\n====\n"
    private val splitRegex = Regex("""\s*====\s*""")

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
        if (cache.size > 400) cache.clear()

        val result = MutableList(texts.size) { "" }
        val missingIndices = mutableListOf<Int>()
        val missingTexts = mutableListOf<String>()

        for (i in texts.indices) {
            val item = texts[i].trim()
            val key = "$targetLang:$item"
            val cached = cache[key]
            if (cached != null) {
                result[i] = cached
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
                    cache["$targetLang:${missingTexts[k]}"] = tr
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
            cache["$targetLang:$src"] = tr
        }
        return result
    }

    private fun requestTranslation(cleaned: String, targetLang: String): Pair<String, String> {
        val encoded = URLEncoder.encode(cleaned, "UTF-8")
        val url = "https://translate.googleapis.com/translate_a/single?client=gtx&sl=auto&tl=$targetLang&dt=t&q=$encoded"
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 10000
            readTimeout = 12000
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
