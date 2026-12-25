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
    private val leadingDecor = Regex("""^[\s•·\-–—»>►▸★☆|_]+""")
    private val trailingDecor = Regex("""[\s•·\-–—|_]+$""")
    private val multiSpace = Regex("""[ \t]+""")
    private val punctSpace = Regex("""([,;:!?])([^\s\d.,;:!?)"'»])""")
    private val sentenceCap = Regex("""([.!?]\s+)(\p{Ll})""")

    private val gameGlossaryRu = mapOf(
        "settings" to "Настройки",
        "more settings" to "Доп. настройки",
        "credits" to "Авторы",
        "privacy policy" to "Политика конфиденциальности",
        "terms of service" to "Условия использования",
        "parent's guide" to "Для родителей",
        "parents guide" to "Для родителей",
        "help and support" to "Помощь и поддержка",
        "help & support" to "Помощь и поддержка",
        "sound effects" to "Звуковые эффекты",
        "music" to "Музыка",
        "language" to "Язык",
        "english" to "Английский",
        "my profile" to "Мой профиль",
        "my clan" to "Мой клан",
        "clans" to "Кланы",
        "social" to "Сообщество",
        "inbox" to "Входящие",
        "open" to "Открыть",
        "close" to "Закрыть",
        "manage" to "Управлять",
        "consent choices" to "Настройки согласия",
        "chest reward chances" to "Шансы наград из сундука",
        "battle" to "В бой",
        "build" to "Строить",
        "free" to "Бесплатно",
        "free!" to "Бесплатно!",
        "ended" to "Завершено",
        "shop" to "Магазин",
        "play" to "Играть",
        "start" to "Начать",
        "continue" to "Продолжить",
        "resume" to "Продолжить",
        "back" to "Назад",
        "next" to "Далее",
        "skip" to "Пропустить",
        "cancel" to "Отмена",
        "confirm" to "Подтвердить",
        "save" to "Сохранить",
        "load" to "Загрузить",
        "new game" to "Новая игра",
        "quit" to "Выход",
        "exit" to "Выход",
        "inventory" to "Инвентарь",
        "quests" to "Задания",
        "skills" to "Навыки",
        "upgrade" to "Улучшить",
        "equip" to "Надеть",
        "claim" to "Забрать",
        "collect" to "Собрать",
        "controls" to "Управление",
        "graphics" to "Графика",
        "audio" to "Звук",
        "attack" to "Атака",
        "defense" to "Защита",
        "damage" to "Урон",
        "health" to "Здоровье"
    )

    fun prepareForTranslation(raw: String): String {
        var s = leadingDecor.replace(raw.trim(), "")
        s = trailingDecor.replace(s, "")
            .replace(multiSpace, " ")
            .replace(punctSpace, "$1 $2")
            .trim()
        if (s.isEmpty()) return ""

        var upper = 0
        var lower = 0
        for (ch in s) {
            if (ch.isLetter()) {
                if (ch.isUpperCase()) upper++ else if (ch.isLowerCase()) lower++
            }
        }
        val total = upper + lower
        if (total >= 4 && upper.toFloat() / total >= 0.80f) {
            s = toSentenceCase(s)
        } else if (isTitleCasePhrase(s)) {
            s = toSentenceCase(s)
        }
        return s
    }

    private fun isTitleCasePhrase(s: String): Boolean {
        val words = s.split(' ').filter { it.any { c -> c.isLetter() } }
        if (words.size < 2 || words.size > 6) return false
        val capCount = words.count { w ->
            val first = w.firstOrNull { it.isLetter() }
            first != null && first.isUpperCase() && w.any { it.isLowerCase() }
        }
        return capCount >= 2 && capCount.toFloat() / words.size >= 0.65f
    }

    private fun toSentenceCase(s: String): String {
        val lowered = s.lowercase()
        val firstIdx = lowered.indexOfFirst { it.isLetter() }
        val base = if (firstIdx >= 0) {
            lowered.substring(0, firstIdx) +
                lowered[firstIdx].uppercaseChar() +
                lowered.substring(firstIdx + 1)
        } else lowered
        return sentenceCap.replace(base) { m -> m.groupValues[1] + m.groupValues[2].uppercase() }
    }

    fun getCachedGameTranslation(text: String, targetLang: String): Pair<Boolean, String?> {
        val prepared = prepareForTranslation(text)
        if (prepared.isEmpty()) return true to null
        if (targetLang.equals("ru", ignoreCase = true)) {
            val gloss = gameGlossaryRu[prepared.lowercase()]
            if (gloss != null) return true to gloss
        }
        val key = "$targetLang:${prepared.lowercase()}"
        val value = cache[key] ?: return false to null
        return true to (if (value == SKIP_MARKER) null else value)
    }

    fun translateGameBlock(text: String, targetLang: String): String? {
        val prepared = prepareForTranslation(text)
        if (prepared.isEmpty()) return null
        if (cache.size > 800) cache.clear()

        if (targetLang.equals("ru", ignoreCase = true)) {
            gameGlossaryRu[prepared.lowercase()]?.let { return it }
            if (isPureRussian(prepared)) {
                cache["$targetLang:${prepared.lowercase()}"] = SKIP_MARKER
                return null
            }
        }

        val key = "$targetLang:${prepared.lowercase()}"
        cache[key]?.let { return if (it == SKIP_MARKER) null else it }

        val (translatedRaw, detected) = requestTranslation(prepared, targetLang)
        val translated = polishUiTranslation(prepared, translatedRaw)
        val sameLang = detected.isNotBlank() && (
            detected.equals(targetLang, ignoreCase = true) ||
                (detected.startsWith("zh", ignoreCase = true) && targetLang.startsWith("zh", ignoreCase = true))
            )
        val normSrc = normalizeForCompare(prepared)
        val normDst = normalizeForCompare(translated)

        if (sameLang || normDst.isEmpty() || normSrc == normDst) {
            cache[key] = SKIP_MARKER
            return null
        }

        cache[key] = translated
        return translated
    }

    private fun polishUiTranslation(src: String, dst: String): String {
        val t = dst.trim()
        if (t.isEmpty()) return ""
        val firstSrc = src.firstOrNull { it.isLetter() }
        val firstDstIdx = t.indexOfFirst { it.isLetter() }
        return if (firstSrc != null && firstSrc.isUpperCase() && firstDstIdx >= 0 && t[firstDstIdx].isLowerCase()) {
            t.substring(0, firstDstIdx) + t[firstDstIdx].uppercaseChar() + t.substring(firstDstIdx + 1)
        } else t
    }

    fun translate(
        text: String,
        targetLang: String,
        autoSwitchIfSame: Boolean = true
    ): TranslationResult {
        val prepared = prepareForTranslation(text)
        if (prepared.isEmpty()) return TranslationResult("", "", targetLang)

        val (translated, detected) = requestTranslation(prepared, targetLang)
        val isSameLang = detected.isNotBlank() && (
            detected.equals(targetLang, ignoreCase = true) ||
                (detected.startsWith("zh", ignoreCase = true) && targetLang.startsWith("zh", ignoreCase = true))
            )

        if (autoSwitchIfSame && isSameLang) {
            val altTarget = if (targetLang.equals("ru", ignoreCase = true)) "en" else "ru"
            val (altTranslated, _) = requestTranslation(prepared, altTarget)
            return TranslationResult(altTranslated, detected, altTarget)
        }

        return TranslationResult(polishUiTranslation(prepared, translated), detected, targetLang)
    }

    fun translateBatchCached(texts: List<String>, targetLang: String): List<String> {
        if (texts.isEmpty()) return emptyList()
        if (cache.size > 800) cache.clear()

        val result = MutableList(texts.size) { "" }
        val missingIndices = mutableListOf<Int>()
        val missingTexts = mutableListOf<String>()

        for (i in texts.indices) {
            val item = prepareForTranslation(texts[i])
            if (item.isEmpty()) continue
            if (targetLang.equals("ru", ignoreCase = true)) {
                val gloss = gameGlossaryRu[item.lowercase()]
                if (gloss != null) {
                    result[i] = gloss
                    continue
                }
            }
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
                    val tr = polishUiTranslation(missingTexts[k], parts[k])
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
                polishUiTranslation(src, requestTranslation(src, targetLang).first)
            } catch (_: Exception) {
                src
            }
            result[idx] = tr
            cache["$targetLang:${src.lowercase()}"] = tr
        }
        return result
    }

    private fun isPureRussian(text: String): Boolean {
        var cyr = 0; var other = 0
        for (ch in text) {
            if (ch in "іїєґІЇЄҐ") return false
            when {
                ch in 'А'..'Я' || ch in 'а'..'я' || ch == 'Ё' || ch == 'ё' -> cyr++
                ch.isLetter() -> other++
            }
        }
        return cyr >= 3 && other == 0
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
